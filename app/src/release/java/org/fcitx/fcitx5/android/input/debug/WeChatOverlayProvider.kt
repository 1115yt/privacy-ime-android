/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.input.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.drawable.Drawable

object WeChatOverlayProvider {

    fun createReferenceDrawable(context: Context): Drawable? = null

    fun registerToggleReceiver(context: Context, onToggle: (Boolean) -> Unit): BroadcastReceiver? = null

    fun unregisterToggleReceiver(context: Context, receiver: BroadcastReceiver?) {
        // no-op in release
    }
}
