/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.WeChatLayoutSpec
import org.fcitx.fcitx5.android.input.keyboard.punctuationKeyAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatLayoutSpecTest {

    @Test
    fun verticalHeightPercentagesSumTo37Point8Percent() {
        assertEquals(0.072f, WeChatLayoutSpec.TOP_BAR_HEIGHT_FRACTION, 1e-6f)
        assertEquals(0.250f, WeChatLayoutSpec.KEYBOARD_AREA_HEIGHT_FRACTION, 1e-6f)
        assertEquals(0.056f, WeChatLayoutSpec.BOTTOM_SAFE_HEIGHT_FRACTION, 1e-6f)
        assertEquals(0.378f, WeChatLayoutSpec.TOTAL_HEIGHT_FRACTION, 1e-6f)

        val rowsAndGapsScreenFraction =
            4f * WeChatLayoutSpec.ROW_HEIGHT_SCREEN_FRACTION +
                3f * WeChatLayoutSpec.ROW_GAP_SCREEN_FRACTION
        assertEquals(0.250f, rowsAndGapsScreenFraction, 1e-6f)

        val rowsAndGapsWithinKeyboard =
            4f * WeChatLayoutSpec.ROW_HEIGHT_OF_KEYBOARD_FRACTION +
                3f * WeChatLayoutSpec.ROW_GAP_OF_KEYBOARD_FRACTION
        assertEquals(1.0f, rowsAndGapsWithinKeyboard, 1e-5f)
    }

    @Test
    fun pixelComputationsOn1080x2340And1440x3200() {
        // 1080x2340
        assertEquals(168, WeChatLayoutSpec.barHeightPx(2340))
        assertEquals(585, WeChatLayoutSpec.keyboardAreaHeightPx(2340))
        assertEquals(131, WeChatLayoutSpec.bottomPaddingHeightPx(2340, 0))
        assertEquals(131, WeChatLayoutSpec.bottomPaddingHeightPx(2340, 66))
        assertEquals(180, WeChatLayoutSpec.bottomPaddingHeightPx(2340, 180))
        assertEquals(884, WeChatLayoutSpec.totalHeightPx(2340, 0))
        assertEquals(884, WeChatLayoutSpec.totalHeightPx(2340, 66))

        // 1440x3200
        assertEquals(230, WeChatLayoutSpec.barHeightPx(3200))
        assertEquals(800, WeChatLayoutSpec.keyboardAreaHeightPx(3200))
        assertEquals(179, WeChatLayoutSpec.bottomPaddingHeightPx(3200, 0))
        assertEquals(179, WeChatLayoutSpec.bottomPaddingHeightPx(3200, 96))
        assertEquals(240, WeChatLayoutSpec.bottomPaddingHeightPx(3200, 240))
        assertEquals(1209, WeChatLayoutSpec.totalHeightPx(3200, 0))
    }

    @Test
    fun allFourRowsSumTo100PercentWithContiguousTouchSlots() {
        assertEquals(4, WeChatLayoutSpec.Rows.size)
        assertEquals(10, WeChatLayoutSpec.Row1.visualWidths.size)
        assertEquals(9, WeChatLayoutSpec.Row2.visualWidths.size)
        assertEquals(9, WeChatLayoutSpec.Row3.visualWidths.size)
        assertEquals(6, WeChatLayoutSpec.Row4.visualWidths.size)

        WeChatLayoutSpec.Rows.forEachIndexed { rowIdx, row ->
            assertEquals("Row $rowIdx total width", 1.0f, row.totalWidthFraction, 1e-5f)
            val slots = row.slots
            assertEquals(0f, slots.first().touchLeft, 1e-6f)
            assertEquals(1f, slots.last().touchRight, 1e-6f)
            var touchSum = 0f
            for (i in slots.indices) {
                val slot = slots[i]
                touchSum += slot.touchWidth
                if (i < slots.lastIndex) {
                    assertEquals(slot.touchRight, slots[i + 1].touchLeft, 1e-6f)
                }
                val reconstructedVisualWidth =
                    slot.touchWidth * (1f - slot.layoutMarginLeft - slot.layoutMarginRight)
                assertEquals(slot.visualWidth, reconstructedVisualWidth, 1e-5f)
            }
            assertEquals("Row $rowIdx touch coverage", 1.0f, touchSum, 1e-5f)
        }
    }

    @Test
    fun invisibleGapNearestKeyResolverHitsClosestKeyAcrossBoundaries() {
        val screenWidth = 1080f
        val rowHeight = 124f

        WeChatLayoutSpec.Rows.forEachIndexed { rowIdx, row ->
            val rects = row.slots.map { slot ->
                WeChatLayoutSpec.FloatRect(
                    left = slot.visualLeft * screenWidth,
                    top = 0f,
                    right = slot.visualRight * screenWidth,
                    bottom = rowHeight
                )
            }

            // Outer left margin -> first key
            assertEquals(
                "Row $rowIdx outer left margin",
                0,
                WeChatLayoutSpec.resolveNearestRectIndex(1f, rowHeight / 2f, rects)
            )
            // Outer right margin -> last key
            assertEquals(
                "Row $rowIdx outer right margin",
                rects.lastIndex,
                WeChatLayoutSpec.resolveNearestRectIndex(screenWidth - 1f, rowHeight / 2f, rects)
            )

            // Interior of every key -> that key
            for (i in rects.indices) {
                val cx = (rects[i].left + rects[i].right) / 2f
                assertEquals(
                    "Row $rowIdx key $i center",
                    i,
                    WeChatLayoutSpec.resolveNearestRectIndex(cx, rowHeight / 2f, rects)
                )
            }

            // Gap boundaries between key i and i+1
            for (i in 0 until rects.lastIndex) {
                val gapMid = (rects[i].right + rects[i + 1].left) / 2f
                assertEquals(
                    "Row $rowIdx gap $i left side",
                    i,
                    WeChatLayoutSpec.resolveNearestRectIndex(gapMid - 1f, rowHeight / 2f, rects)
                )
                assertEquals(
                    "Row $rowIdx gap $i right side",
                    i + 1,
                    WeChatLayoutSpec.resolveNearestRectIndex(gapMid + 1f, rowHeight / 2f, rects)
                )
            }
        }
    }

    @Test
    fun all26SubLabelsAndNonAsciiActionsAreExact() {
        val expected = mapOf(
            "Q" to "1", "W" to "2", "E" to "3", "R" to "4", "T" to "5",
            "Y" to "6", "U" to "7", "I" to "8", "O" to "9", "P" to "0",
            "A" to "-", "S" to "/", "D" to ":", "F" to ";", "G" to "(",
            "H" to ")", "J" to "~", "K" to "“", "L" to "”",
            "Z" to "@", "X" to ".", "C" to "#", "V" to "、", "B" to "?",
            "N" to "!", "M" to "…"
        )
        assertEquals(26, expected.size)
        assertEquals(expected, WeChatLayoutSpec.All26SubLabels)

        val nonAsciiKeys = setOf("K", "L", "V", "M")
        expected.forEach { (letter, subLabel) ->
            val action = punctuationKeyAction(subLabel)
            if (letter in nonAsciiKeys) {
                assertTrue(
                    "Sub-label '$subLabel' on $letter must dispatch CommitAction",
                    action is KeyAction.CommitAction && action.text == subLabel
                )
            } else {
                assertTrue(
                    "Sub-label '$subLabel' on $letter must dispatch FcitxKeyAction",
                    action is KeyAction.FcitxKeyAction && action.act == subLabel
                )
            }
        }
    }

    @Test
    fun weChatLightHexPaletteMatchesSpecification() {
        val theme = ThemePreset.WeChatLight
        assertEquals("WeChatLight", theme.name)
        assertEquals(false, theme.isDark)
        assertTrue(theme.isWeChatTheme)
        assertEquals(0xFFDFE0E5.toInt(), theme.backgroundColor)
        assertEquals(0xFFDFE0E5.toInt(), theme.barColor)
        assertEquals(0xFFDFE0E5.toInt(), theme.keyboardColor)
        assertEquals(0xFFD8D9DE.toInt(), theme.bottomBarColor)
        assertEquals(0xFFFCFCFC.toInt(), theme.keyBackgroundColor)
        assertEquals(0xFFFCFCFC.toInt(), theme.spaceBarColor)
        assertEquals(0xFFB7BBC4.toInt(), theme.altKeyBackgroundColor)
        assertEquals(0xFF23C890.toInt(), theme.accentKeyBackgroundColor)
        assertEquals(0xFFFFFFFF.toInt(), theme.accentKeyTextColor)
        assertEquals(0xFF191919.toInt(), theme.keyTextColor)
        assertEquals(0xFF191919.toInt(), theme.altKeyTextColor)
        assertEquals(0xFF888B93.toInt(), theme.candidateCommentColor)
        assertEquals(0x22000000, theme.keyShadowColor)
        assertEquals(0xFF888B93.toInt(), WeChatLayoutSpec.COLOR_SUB_LABEL)
    }
}
