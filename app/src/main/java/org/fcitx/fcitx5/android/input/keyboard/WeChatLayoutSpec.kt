/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure Kotlin 1:1 WeChat IME layout specification and hit-testing geometry.
 * Contains zero Android framework dependencies so JVM unit tests verify exact production constants.
 */
object WeChatLayoutSpec {

    // Vertical height fractions of full screen height H (sum = 0.378)
    const val TOP_BAR_HEIGHT_FRACTION = 0.072f
    const val KEYBOARD_AREA_HEIGHT_FRACTION = 0.250f
    const val BOTTOM_SAFE_HEIGHT_FRACTION = 0.056f
    const val TOTAL_HEIGHT_FRACTION =
        TOP_BAR_HEIGHT_FRACTION + KEYBOARD_AREA_HEIGHT_FRACTION + BOTTOM_SAFE_HEIGHT_FRACTION // 0.378

    // 4 rows * 5.3% + 3 gaps * 1.26667% = 21.2% + 3.8% = 25.0%
    const val ROW_HEIGHT_SCREEN_FRACTION = 0.053f
    const val ROW_GAP_SCREEN_FRACTION =
        (KEYBOARD_AREA_HEIGHT_FRACTION - 4f * ROW_HEIGHT_SCREEN_FRACTION) / 3f

    // Proportions inside the 25.0% keyboard area
    const val ROW_HEIGHT_OF_KEYBOARD_FRACTION =
        ROW_HEIGHT_SCREEN_FRACTION / KEYBOARD_AREA_HEIGHT_FRACTION // 0.212
    const val ROW_GAP_OF_KEYBOARD_FRACTION =
        ROW_GAP_SCREEN_FRACTION / KEYBOARD_AREA_HEIGHT_FRACTION // 0.05066667

    // Exact HEX Palette
    const val COLOR_MAIN_BG = 0xFFDFE0E5.toInt()
    const val COLOR_BOTTOM_BAR_BG = 0xFFD8D9DE.toInt()
    const val COLOR_KEY_WHITE = 0xFFFCFCFC.toInt()
    const val COLOR_KEY_GRAY = 0xFFB7BBC4.toInt()
    const val COLOR_ACCENT_GREEN = 0xFF23C890.toInt()
    const val COLOR_TEXT_MAIN = 0xFF191919.toInt()
    const val COLOR_TEXT_ACCENT = 0xFFFFFFFF.toInt()
    const val COLOR_SUB_LABEL = 0xFF888B93.toInt()
    const val COLOR_KEY_SHADOW = 0x22000000

    const val KEY_CORNER_RADIUS_DP = 5.5f
    const val DEBUG_OVERLAY_ALPHA = 0.30f

    fun barHeightPx(screenHeightPx: Int): Int =
        (screenHeightPx * TOP_BAR_HEIGHT_FRACTION).roundToInt()

    fun keyboardAreaHeightPx(screenHeightPx: Int): Int =
        (screenHeightPx * KEYBOARD_AREA_HEIGHT_FRACTION).roundToInt()

    fun bottomPaddingHeightPx(screenHeightPx: Int, navBarInsetPx: Int): Int =
        max((screenHeightPx * BOTTOM_SAFE_HEIGHT_FRACTION).roundToInt(), navBarInsetPx)

    fun totalHeightPx(screenHeightPx: Int, navBarInsetPx: Int = 0): Int =
        barHeightPx(screenHeightPx) +
            keyboardAreaHeightPx(screenHeightPx) +
            bottomPaddingHeightPx(screenHeightPx, navBarInsetPx)

    data class FloatRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    data class KeySlotGeometry(
        val visualWidth: Float,
        val visualLeft: Float,
        val visualRight: Float,
        val touchLeft: Float,
        val touchRight: Float
    ) {
        val touchWidth: Float get() = touchRight - touchLeft
        val layoutMarginLeft: Float get() = (visualLeft - touchLeft) / touchWidth
        val layoutMarginRight: Float get() = (touchRight - visualRight) / touchWidth
    }

    data class RowSpec(
        val leftMargin: Float,
        val rightMargin: Float,
        val visualWidths: List<Float>,
        val gaps: List<Float>
    ) {
        init {
            require(visualWidths.isNotEmpty()) { "Row must have at least one key" }
            require(gaps.size == visualWidths.size - 1) {
                "Expected ${visualWidths.size - 1} gaps, got ${gaps.size}"
            }
        }

        val totalWidthFraction: Float
            get() = leftMargin + rightMargin + visualWidths.sum() + gaps.sum()

        val slots: List<KeySlotGeometry> by lazy {
            val n = visualWidths.size
            val visLefts = FloatArray(n)
            val visRights = FloatArray(n)
            var cursor = leftMargin
            for (i in 0 until n) {
                visLefts[i] = cursor
                visRights[i] = cursor + visualWidths[i]
                cursor = visRights[i] + if (i < n - 1) gaps[i] else 0f
            }
            List(n) { i ->
                val touchLeft = if (i == 0) 0f else (visRights[i - 1] + visLefts[i]) / 2f
                val touchRight = if (i == n - 1) 1f else (visRights[i] + visLefts[i + 1]) / 2f
                KeySlotGeometry(
                    visualWidth = visualWidths[i],
                    visualLeft = visLefts[i],
                    visualRight = visRights[i],
                    touchLeft = touchLeft,
                    touchRight = touchRight
                )
            }
        }
    }

    // Row 1: margins 1.1% / 1.1%, 10 keys Q..P 8.7%, 9 gaps 1.20% -> 100.0%
    val Row1 = RowSpec(
        leftMargin = 0.011f,
        rightMargin = 0.011f,
        visualWidths = List(10) { 0.087f },
        gaps = List(9) { 0.012f }
    )

    // Row 2: margins 5.8% / 6.0%, 9 keys A..L 8.7%, 8 gaps 1.2375% -> 100.0%
    val Row2 = RowSpec(
        leftMargin = 0.058f,
        rightMargin = 0.060f,
        visualWidths = List(9) { 0.087f },
        gaps = List(8) { 0.012375f }
    )

    // Row 3: margins 1.1% / 1.1%, Shift 12.2%, 7 keys Z..M 8.7%, Backspace 12.2%,
    // widened Shift-Z and M-Backspace gaps 2.35%, 6 inner letter gaps 1.30% -> 100.0%
    val Row3 = RowSpec(
        leftMargin = 0.011f,
        rightMargin = 0.011f,
        visualWidths = listOf(0.122f) + List(7) { 0.087f } + listOf(0.122f),
        gaps = listOf(0.0235f) + List(6) { 0.013f } + listOf(0.0235f)
    )

    // Row 4: margins 1.1% / 1.1%, 123 13.6%, Emoji 8.9%, . 8.4%, Space 31.1%, 中/英 9.8%, 前往 20.4%,
    // 5 gaps 1.12% -> 100.0%
    val Row4 = RowSpec(
        leftMargin = 0.011f,
        rightMargin = 0.011f,
        visualWidths = listOf(0.136f, 0.089f, 0.084f, 0.311f, 0.098f, 0.204f),
        gaps = List(5) { 0.0112f }
    )

    val Rows: List<RowSpec> = listOf(Row1, Row2, Row3, Row4)

    val Row1SubLabels: List<Pair<String, String>> = listOf(
        "Q" to "1", "W" to "2", "E" to "3", "R" to "4", "T" to "5",
        "Y" to "6", "U" to "7", "I" to "8", "O" to "9", "P" to "0"
    )

    val Row2SubLabels: List<Pair<String, String>> = listOf(
        "A" to "-", "S" to "/", "D" to ":", "F" to ";", "G" to "(",
        "H" to ")", "J" to "~", "K" to "“", "L" to "”"
    )

    val Row3SubLabels: List<Pair<String, String>> = listOf(
        "Z" to "@", "X" to ".", "C" to "#", "V" to "、", "B" to "?",
        "N" to "!", "M" to "…"
    )

    val All26SubLabels: Map<String, String> =
        (Row1SubLabels + Row2SubLabels + Row3SubLabels).toMap()

    fun isAsciiPrintable(text: String): Boolean =
        text.length == 1 && text[0].code in 0x20..0x7E

    /**
     * Resolves any coordinate `(x, y)` to the index of the rect with minimum squared Euclidean
     * distance. Points strictly inside a rect have distance 0 and resolve directly to that rect.
     */
    fun resolveNearestRectIndex(x: Float, y: Float, rects: List<FloatRect>): Int {
        if (rects.isEmpty()) return -1
        var bestIdx = 0
        var bestDistSq = Float.MAX_VALUE
        for (i in rects.indices) {
            val r = rects[i]
            val dx = when {
                x < r.left -> r.left - x
                x > r.right -> x - r.right
                else -> 0f
            }
            val dy = when {
                y < r.top -> r.top - y
                y > r.bottom -> y - r.bottom
                else -> 0f
            }
            val distSq = dx * dx + dy * dy
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                bestIdx = i
                if (distSq == 0f) break
            }
        }
        return bestIdx
    }
}
