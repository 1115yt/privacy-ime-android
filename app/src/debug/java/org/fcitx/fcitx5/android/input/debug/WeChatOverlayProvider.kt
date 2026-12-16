/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.input.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.keyboard.WeChatLayoutSpec
import timber.log.Timber
import kotlin.math.roundToInt

object WeChatOverlayProvider {

    const val ACTION_TOGGLE_OVERLAY = "org.fcitx.fcitx5.android.action.TOGGLE_WECHAT_OVERLAY"
    const val EXTRA_ENABLED = "enabled"

    fun createReferenceDrawable(context: Context): Drawable? {
        val fullBitmap = BitmapFactory.decodeResource(
            context.resources,
            R.drawable.wechat_ime_reference
        ) ?: return null
        val topY = ((1f - WeChatLayoutSpec.TOTAL_HEIGHT_FRACTION) * fullBitmap.height)
            .roundToInt()
            .coerceIn(0, fullBitmap.height - 1)
        val cropHeight = fullBitmap.height - topY
        val cropped = Bitmap.createBitmap(fullBitmap, 0, topY, fullBitmap.width, cropHeight)
        if (cropped !== fullBitmap) {
            fullBitmap.recycle()
        }
        return BitmapDrawable(context.resources, cropped)
    }

    fun registerToggleReceiver(context: Context, onToggle: (Boolean) -> Unit): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION_TOGGLE_OVERLAY) return
                val current = ThemeManager.prefs.wechatDebugOverlay.getValue()
                val next = if (intent.hasExtra(EXTRA_ENABLED)) {
                    intent.getBooleanExtra(EXTRA_ENABLED, !current)
                } else {
                    !current
                }
                Timber.i("WeChatDebugOverlay toggled via broadcast: $next")
                ThemeManager.prefs.wechatDebugOverlay.setValue(next)
                onToggle(next)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION_TOGGLE_OVERLAY),
            ContextCompat.RECEIVER_EXPORTED
        )
        return receiver
    }

    fun unregisterToggleReceiver(context: Context, receiver: BroadcastReceiver?) {
        if (receiver == null) return
        runCatching { context.unregisterReceiver(receiver) }
    }
}
