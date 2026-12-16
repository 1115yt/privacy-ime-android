/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.sms

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Local-only NotificationListenerService that extracts SMS/verification OTP codes in memory
 * and forwards them to [OtpCandidateStore] (3-minute TTL).
 *
 * Notification contents and OTP codes are never logged, persisted to disk, or sent over network.
 */
class SmsNotificationListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val extras = notification.extras ?: return

        val parts = ArrayList<String>(4)
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add)
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add)
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add)
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add)

        if (parts.isEmpty()) return
        val combined = parts.distinct().joinToString(" ")
        val code = SmsCodeExtractor.extract(combined) ?: return
        OtpCandidateStore.offer(code, sbn.packageName.orEmpty())
    }
}
