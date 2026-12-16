/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import timber.log.Timber
import java.util.UUID

/**
 * Stores sensitive sync secrets (E2EE room passphrase and ephemeral install UUID)
 * in Android Keystore-backed [EncryptedSharedPreferences].
 *
 * Secrets are never written to plaintext SharedPreferences or Device-Encrypted storage.
 */
object SyncSecretStore {

    private const val PREF_FILE = "privacy_sync_secrets"
    private const val KEY_PASSPHRASE = "room_passphrase"
    private const val KEY_DEVICE_ID = "ephemeral_device_id"

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Suppress("DEPRECATION")
    private fun prefs(context: Context): SharedPreferences? {
        cachedPrefs?.let { return it }
        return synchronized(this) {
            cachedPrefs?.let { return it }
            try {
                val appCtx = context.applicationContext ?: context
                val masterKey = MasterKey.Builder(appCtx)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appCtx,
                    PREF_FILE,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                ).also { cachedPrefs = it }
            } catch (e: Exception) {
                Timber.w(e, "EncryptedSharedPreferences unavailable (direct boot or keystore error)")
                null
            }
        }
    }

    fun getPassphrase(context: Context): String {
        return try {
            prefs(context)?.getString(KEY_PASSPHRASE, "") ?: ""
        } catch (e: Exception) {
            Timber.w(e, "Failed to read passphrase")
            ""
        }
    }

    fun setPassphrase(context: Context, passphrase: String) {
        try {
            prefs(context)?.edit {
                if (passphrase.isEmpty()) {
                    remove(KEY_PASSPHRASE)
                } else {
                    putString(KEY_PASSPHRASE, passphrase)
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to save passphrase")
        }
    }

    fun getOrCreateDeviceId(context: Context): String {
        val sp = prefs(context) ?: return UUID.randomUUID().toString()
        val existing = try {
            sp.getString(KEY_DEVICE_ID, null)
        } catch (_: Exception) {
            null
        }
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString()
        try {
            sp.edit { putString(KEY_DEVICE_ID, generated) }
        } catch (e: Exception) {
            Timber.w(e, "Failed to persist ephemeral device_id")
        }
        return generated
    }
}
