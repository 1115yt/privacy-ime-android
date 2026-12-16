/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import android.content.Context
import android.os.Build
import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.data.lexicon.LexiconSyncManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRepository
import org.fcitx.fcitx5.android.utils.userManager
import timber.log.Timber

/**
 * Lifecycle & privacy kill-switch controller for E2EE sync.
 *
 * When `AppPrefs.sync.enableSync` is `false` (default), guarantees 0 bytes of external network
 * traffic by refusing to start any socket, mDNS discovery/advertisement, MulticastLock,
 * or NetworkCallback, and tearing everything down immediately when toggled off.
 */
object SyncService {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialized = false

    private lateinit var appCtx: Context

    @Keep
    private val syncPrefListener = ManagedPreference.OnChangeListener<Any> { _, _ ->
        evaluateState()
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            appCtx = context.applicationContext ?: context
            initialized = true
        }

        val syncPrefs = AppPrefs.getInstance().sync
        syncPrefs.enableSync.registerOnChangeListener(syncPrefListener)
        syncPrefs.relayUrl.registerOnChangeListener(syncPrefListener)
        syncPrefs.tlsPinSha256.registerOnChangeListener(syncPrefListener)
        syncPrefs.kdfMode.registerOnChangeListener(syncPrefListener)

        evaluateState()
    }

    fun evaluateState() {
        if (!initialized) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !appCtx.userManager.isUserUnlocked) {
            SyncTransportManager.stopAll()
            return
        }

        val syncPrefs = AppPrefs.getInstance().sync
        if (!syncPrefs.enableSync.getValue()) {
            SyncTransportManager.stopAll()
            return
        }

        val passphrase = syncPrefs.getPassphrase(appCtx)
        if (passphrase.isBlank()) {
            Timber.d("Sync enabled but passphrase is empty; transport idle")
            SyncTransportManager.stopAll()
            return
        }

        val deviceId = syncPrefs.getOrCreateDeviceId(appCtx)
        SyncTransportManager.start(
            context = appCtx,
            passphrase = passphrase,
            kdfMode = syncPrefs.kdfMode.getValue().protocolName,
            relayUrl = syncPrefs.relayUrl.getValue(),
            tlsPinSha256 = syncPrefs.tlsPinSha256.getValue(),
            deviceId = deviceId
        )
    }

    fun syncNow(fcitx: FcitxAPI? = null) {
        if (!initialized) return
        val syncPrefs = AppPrefs.getInstance().sync
        if (!syncPrefs.enableSync.getValue()) return
        scope.launch {
            try {
                val deviceId = syncPrefs.getOrCreateDeviceId(appCtx)
                val quickPhrases = QuickPhraseRepository.listAll(appCtx, includeDeleted = true)
                SyncTransportManager.broadcastQuickPhraseSync(quickPhrases)
                val lexiconDelta = LexiconSyncManager.exportLocalDelta(appCtx, deviceId, fcitx)
                SyncTransportManager.broadcastLexiconDelta(lexiconDelta)
            } catch (e: Exception) {
                Timber.w(e, "syncNow failed")
            }
        }
    }
}
