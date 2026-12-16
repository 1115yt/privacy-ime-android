/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.quickphrase

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.reloadPinyinCustomPhrase
import org.fcitx.fcitx5.android.data.pinyin.CustomPhraseManager
import org.fcitx.fcitx5.android.data.pinyin.customphrase.PinyinCustomPhrase
import org.fcitx.fcitx5.android.sync.SyncProtocol
import org.fcitx.fcitx5.android.sync.SyncTransportManager
import timber.log.Timber
import java.util.UUID

object QuickPhraseRepository {

    private val mutex = Mutex()

    @Volatile
    private var db: QuickPhraseDb? = null

    private fun requireDb(context: Context): QuickPhraseDb {
        db?.let { return it }
        return synchronized(this) {
            db?.let { return it }
            QuickPhraseDb(context).also { db = it }
        }
    }

    fun init(context: Context) {
        requireDb(context)
    }

    suspend fun listActive(
        context: Context,
        group: String? = null,
        query: String = ""
    ): List<QuickPhraseRecord> = mutex.withLock {
        val all = requireDb(context).listAll(includeDeleted = false)
        val q = query.trim().lowercase()
        all.filter { entry ->
            (group.isNullOrBlank() || entry.group == group) &&
                (q.isEmpty() ||
                    entry.phrase.lowercase().contains(q) ||
                    entry.code.lowercase().contains(q) ||
                    entry.group.lowercase().contains(q))
        }
    }

    suspend fun listAll(context: Context, includeDeleted: Boolean = true): List<QuickPhraseRecord> =
        mutex.withLock {
            requireDb(context).listAll(includeDeleted)
        }

    suspend fun listGroups(context: Context): List<String> = mutex.withLock {
        requireDb(context).listAll(includeDeleted = false)
            .map { it.group }
            .distinct()
            .sorted()
    }

    suspend fun upsert(
        context: Context,
        group: String,
        code: String,
        phrase: String,
        id: String? = null,
        fcitx: FcitxAPI? = null,
        broadcast: Boolean = true
    ): QuickPhraseRecord {
        val record = QuickPhraseRecord(
            id = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
            group = group.trim().ifEmpty { "默认" },
            code = code.trim(),
            phrase = phrase,
            updatedMs = System.currentTimeMillis(),
            deleted = false
        )
        val snapshot = mutex.withLock {
            val store = requireDb(context)
            store.upsert(record)
            val all = store.listAll(includeDeleted = true)
            saveCustomPhrasesLocked(all)
            all
        }
        reloadFcitxCustomPhrases(fcitx)
        if (broadcast) {
            SyncTransportManager.broadcastQuickPhraseSync(snapshot)
        }
        return record
    }

    suspend fun delete(
        context: Context,
        id: String,
        fcitx: FcitxAPI? = null,
        broadcast: Boolean = true
    ) {
        val snapshot = mutex.withLock {
            val store = requireDb(context)
            val existing = store.listAll(includeDeleted = true).firstOrNull { it.id == id } ?: return
            val tombstone = existing.copy(
                deleted = true,
                updatedMs = System.currentTimeMillis()
            )
            store.upsert(tombstone)
            val all = store.listAll(includeDeleted = true)
            saveCustomPhrasesLocked(all)
            all
        }
        reloadFcitxCustomPhrases(fcitx)
        if (broadcast) {
            SyncTransportManager.broadcastQuickPhraseSync(snapshot)
        }
    }

    suspend fun exportJson(context: Context, includeDeleted: Boolean = false): String =
        mutex.withLock {
            val entries = requireDb(context).listAll(includeDeleted)
            QuickPhraseMerge.encodeSyncJson(entries)
        }

    suspend fun importJson(
        context: Context,
        rawJson: String,
        fcitx: FcitxAPI? = null,
        broadcast: Boolean = true
    ): Int {
        val nowMs = System.currentTimeMillis()
        val incoming = QuickPhraseMerge.decodeSyncJson(rawJson, nowMs)
        val snapshot = mutex.withLock {
            val store = requireDb(context)
            val merged = QuickPhraseMerge.merge(store.listAll(includeDeleted = true), incoming)
            store.replaceAll(merged)
            saveCustomPhrasesLocked(merged)
            merged
        }
        reloadFcitxCustomPhrases(fcitx)
        if (broadcast) {
            SyncTransportManager.broadcastQuickPhraseSync(snapshot)
        }
        return incoming.size
    }

    suspend fun applyRemoteSync(
        context: Context,
        payload: SyncProtocol.QuickPhraseSyncPayload,
        fcitx: FcitxAPI? = null
    ): Int {
        val nowMs = System.currentTimeMillis()
        val incoming = payload.entries.map { QuickPhraseRecord.fromDto(it, nowMs) }
        val changed = mutex.withLock {
            val store = requireDb(context)
            val merged = QuickPhraseMerge.merge(store.listAll(includeDeleted = true), incoming)
            store.replaceAll(merged)
            saveCustomPhrasesLocked(merged)
        }
        if (changed) {
            reloadFcitxCustomPhrases(fcitx)
        }
        return incoming.size
    }

    suspend fun syncToCustomPhraseManager(context: Context, fcitx: FcitxAPI? = null) {
        val changed = mutex.withLock {
            val all = requireDb(context).listAll(includeDeleted = true)
            saveCustomPhrasesLocked(all)
        }
        if (changed) {
            reloadFcitxCustomPhrases(fcitx)
        }
    }

    private fun saveCustomPhrasesLocked(
        allRecords: List<QuickPhraseRecord>
    ): Boolean {
        val activeCoded = allRecords.filter { !it.deleted && it.code.isNotBlank() && it.phrase.isNotBlank() }
        val knownCodes = allRecords.mapNotNull { it.code.trim().lowercase().takeIf(String::isNotEmpty) }.toHashSet()

        return try {
            val existing = CustomPhraseManager.load()?.toList().orEmpty()
            // Preserve user custom phrases whose code isn't managed by QuickPhraseRepository
            val preserved = existing.filter { it.key.lowercase() !in knownCodes }
            val mirrored = activeCoded.mapNotNull { rec ->
                val cleanKey = rec.code.trim().lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
                if (cleanKey.isEmpty()) return@mapNotNull null
                val cleanPhrase = rec.phrase.replace("\r\n", " ").replace('\n', ' ').replace('\t', ' ')
                PinyinCustomPhrase(key = cleanKey, order = 1, value = cleanPhrase)
            }
            val combined = (preserved + mirrored)
                .distinctBy { it.key to it.value }
                .toTypedArray()
            CustomPhraseManager.save(combined)
            true
        } catch (e: UnsatisfiedLinkError) {
            Timber.d(e, "CustomPhraseManager native library unavailable in current environment")
            false
        } catch (e: Exception) {
            Timber.w(e, "Failed to mirror QuickPhrases to CustomPhraseManager")
            false
        }
    }

    private suspend fun reloadFcitxCustomPhrases(fcitx: FcitxAPI?) {
        if (fcitx != null && fcitx.isReady) {
            try {
                fcitx.reloadPinyinCustomPhrase()
                fcitx.reloadConfig()
            } catch (e: Exception) {
                Timber.w(e, "Failed to reload fcitx config after QuickPhrase mirror")
            }
        }
    }
}
