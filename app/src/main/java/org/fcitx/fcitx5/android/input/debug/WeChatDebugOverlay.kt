/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.input.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.widget.AppCompatImageView
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.keyboard.WeChatLayoutSpec

/**
 * Non-interactive 30% alpha overlay rendering the reference WeChat IME layout
 * over the active InputView in debug builds for 1:1 pixel calibration.
 */
class WeChatDebugOverlay(context: Context) : AppCompatImageView(context) {

    private var cachedDrawable: Drawable? = null
    private var toggleReceiver: BroadcastReceiver? = null

    private val prefListener = ManagedPreferenceProvider.OnChangeListener { key ->
        if (key == ThemeManager.prefs.wechatDebugOverlay.key) {
            post { refreshVisibility() }
        }
    }

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ScaleType.FIT_XY
        alpha = WeChatLayoutSpec.DEBUG_OVERLAY_ALPHA
        refreshVisibility()
    }

    fun refreshVisibility() {
        val enabled = ThemeManager.prefs.wechatDebugOverlay.getValue()
        if (!enabled) {
            visibility = View.GONE
            return
        }
        val d = cachedDrawable ?: WeChatOverlayProvider.createReferenceDrawable(context).also {
            cachedDrawable = it
            setImageDrawable(it)
        }
        visibility = if (d != null) View.VISIBLE else View.GONE
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeManager.prefs.registerOnChangeListener(prefListener)
        if (toggleReceiver == null) {
            toggleReceiver = WeChatOverlayProvider.registerToggleReceiver(context) {
                refreshVisibility()
            }
        }
        refreshVisibility()
    }

    override fun onDetachedFromWindow() {
        ThemeManager.prefs.unregisterOnChangeListener(prefListener)
        WeChatOverlayProvider.unregisterToggleReceiver(context, toggleReceiver)
        toggleReceiver = null
        super.onDetachedFromWindow()
    }
}
