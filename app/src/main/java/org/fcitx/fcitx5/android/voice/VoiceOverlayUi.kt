/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.WeChatLayoutSpec
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import splitties.views.setPaddingDp

/**
 * Touch-transparent floating voice HUD displaying recording status and real-time RMS waveform bars.
 */
class VoiceOverlayUi(override val ctx: Context, private val theme: Theme) : Ui {

    private class WaveformView(context: Context, accentColor: Int) : View(context) {
        private val barCount = 15
        private val levels = FloatArray(barCount) { 0.12f }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
        }
        private val rect = RectF()

        fun updateRms(rms: Float) {
            val clamped = rms.coerceIn(0.08f, 1f)
            // Shift outward from center for symmetric pulse
            val mid = barCount / 2
            for (i in 0 until mid) {
                levels[i] = levels[i + 1]
                levels[barCount - 1 - i] = levels[barCount - 2 - i]
            }
            levels[mid] = clamped
            invalidate()
        }

        fun reset() {
            levels.fill(0.12f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val slotW = w / barCount
            val barW = (slotW * 0.5f).coerceAtLeast(2f)
            val radius = barW / 2f
            val centerY = h / 2f
            for (i in 0 until barCount) {
                val barH = (h * levels[i]).coerceAtLeast(barW)
                val cx = i * slotW + slotW / 2f
                rect.set(cx - barW / 2f, centerY - barH / 2f, cx + barW / 2f, centerY + barH / 2f)
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
        }
    }

    private val statusText = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(theme.keyTextColor)
        gravity = Gravity.CENTER
    }

    private val waveformView = WaveformView(
        ctx,
        if (theme.isWeChatTheme) WeChatLayoutSpec.COLOR_ACCENT_GREEN else theme.accentKeyBackgroundColor
    )

    private val card = ctx.verticalLayout {
        gravity = Gravity.CENTER_HORIZONTAL
        setPaddingDp(20, 12, 20, 12)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(14f)
            setColor(theme.popupBackgroundColor)
            setStroke(ctx.dp(1), theme.dividerColor)
        }
        elevation = ctx.dp(4f)
        add(statusText, lParams(wrapContent, wrapContent))
        add(waveformView, lParams(ctx.dp(180), ctx.dp(34)) {
            topMargin = ctx.dp(8)
        })
    }

    override val root = android.widget.FrameLayout(ctx).apply {
        isClickable = false
        isFocusable = false
        visibility = View.GONE
        add(card, android.widget.FrameLayout.LayoutParams(wrapContent, wrapContent, Gravity.CENTER))
    }

    fun showListening(label: String) {
        statusText.text = label
        waveformView.visibility = View.VISIBLE
        waveformView.reset()
        root.visibility = View.VISIBLE
    }

    fun showTranscribing(label: String) {
        statusText.text = label
        waveformView.visibility = View.GONE
        root.visibility = View.VISIBLE
    }

    fun updateRms(rms: Float) {
        waveformView.updateRms(rms)
    }

    fun hide() {
        waveformView.reset()
        root.visibility = View.GONE
    }
}
