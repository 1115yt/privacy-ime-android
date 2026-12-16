/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.sms

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class OtpEntry(
    val code: String,
    val sourcePackage: String = "",
    val receivedAtMs: Long,
    val expiresAtMs: Long
)

class OtpStore(
    val ttlMs: Long = DEFAULT_TTL_MS,
    private val nowFn: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val _activeOtp = MutableStateFlow<OtpEntry?>(null)
    val activeOtp: StateFlow<OtpEntry?> = _activeOtp.asStateFlow()

    fun offer(code: String, sourcePackage: String = ""): OtpEntry? {
        val clean = code.trim()
        if (clean.length !in 4..8) return null
        val now = nowFn()
        val entry = OtpEntry(
            code = clean,
            sourcePackage = sourcePackage,
            receivedAtMs = now,
            expiresAtMs = now + ttlMs
        )
        synchronized(lock) {
            _activeOtp.value = entry
        }
        return entry
    }

    fun getActive(): OtpEntry? {
        val now = nowFn()
        synchronized(lock) {
            val current = _activeOtp.value ?: return null
            if (now >= current.expiresAtMs) {
                _activeOtp.value = null
                return null
            }
            return current
        }
    }

    fun consume(): OtpEntry? {
        val now = nowFn()
        synchronized(lock) {
            val current = _activeOtp.value ?: return null
            _activeOtp.value = null
            if (now >= current.expiresAtMs) {
                return null
            }
            return current
        }
    }

    fun clear() {
        synchronized(lock) {
            _activeOtp.value = null
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 180_000L // 3 minutes
    }
}

object OtpCandidateStore {
    const val TTL_MS = OtpStore.DEFAULT_TTL_MS

    private val store = OtpStore(TTL_MS)

    val activeOtp: StateFlow<OtpEntry?>
        get() = store.activeOtp

    fun offer(code: String, sourcePackage: String = ""): OtpEntry? =
        store.offer(code, sourcePackage)

    fun getActive(): OtpEntry? = store.getActive()

    fun consume(): OtpEntry? = store.consume()

    fun clear() = store.clear()
}
