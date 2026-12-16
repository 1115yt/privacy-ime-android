/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.lexicon

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.reloadPinyinDict
import org.fcitx.fcitx5.android.sync.SyncProtocol
import timber.log.Timber
import java.io.File

object LexiconSyncManager {

    private const val STORE_FILE = "lexicon_sync.json"
    private const val SYNC_DICT_NAME = "privacy_ime_sync.dict"

    private val mutex = Mutex()

    @JvmStatic
    external fun exportLibimeUserDict(userDictPath: String, outTextPath: String)

    @JvmStatic
    external fun importLibimeTextToSystemDict(inTextPath: String, outDictPath: String)

    fun apostropheToSpace(code: String): String = LexiconCodec.apostropheToSpace(code)

    fun spaceToApostrophe(code: String): String = LexiconCodec.spaceToApostrophe(code)

    fun parseLibimeText(raw: String, nowMs: Long = System.currentTimeMillis()) =
        LexiconCodec.parseLibimeText(raw, nowMs)

    fun formatLibimeText(entries: List<SyncProtocol.LexiconEntryDto>) =
        LexiconCodec.formatLibimeText(entries)

    fun parseNeutralTsv(raw: String, nowMs: Long = System.currentTimeMillis()) =
        LexiconCodec.parseNeutralTsv(raw, nowMs)

    fun formatNeutralTsv(entries: List<SyncProtocol.LexiconEntryDto>) =
        LexiconCodec.formatNeutralTsv(entries)

    fun mergeEntries(
        local: List<SyncProtocol.LexiconEntryDto>,
        remote: List<SyncProtocol.LexiconEntryDto>
    ) = LexiconCodec.mergeEntries(local, remote)

    private fun storeFile(context: Context): File =
        File(context.filesDir, STORE_FILE)

    private fun extDataRoot(context: Context): File =
        context.getExternalFilesDir(null) ?: context.filesDir

    private fun userDictFile(context: Context): File =
        File(extDataRoot(context), "data/pinyin/user.dict")

    private fun syncDictFile(context: Context): File =
        File(extDataRoot(context), "data/pinyin/dictionaries/$SYNC_DICT_NAME").also {
            it.parentFile?.mkdirs()
        }

    private fun loadStoredEntries(context: Context): List<SyncProtocol.LexiconEntryDto> {
        val file = storeFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val payload = SyncProtocol.json.decodeFromString(
                SyncProtocol.LexiconDeltaPayload.serializer(),
                file.readText()
            )
            payload.entries
        } catch (e: Exception) {
            Timber.w(e, "Failed to read lexicon sync store")
            emptyList()
        }
    }

    private fun saveStoredEntries(context: Context, deviceId: String, entries: List<SyncProtocol.LexiconEntryDto>) {
        val payload = SyncProtocol.LexiconDeltaPayload(
            version = 1,
            senderDev = deviceId,
            sentMs = System.currentTimeMillis(),
            entries = entries
        )
        val tmp = File(context.filesDir, "$STORE_FILE.tmp")
        tmp.writeText(SyncProtocol.json.encodeToString(SyncProtocol.LexiconDeltaPayload.serializer(), payload))
        tmp.renameTo(storeFile(context))
    }

    suspend fun exportLocalDelta(
        context: Context,
        deviceId: String,
        fcitx: FcitxAPI? = null
    ): SyncProtocol.LexiconDeltaPayload = mutex.withLock {
        if (fcitx != null && fcitx.isReady) {
            try {
                fcitx.save()
            } catch (e: Exception) {
                Timber.w(e, "fcitx.save() failed before lexicon export")
            }
        }
        val stored = loadStoredEntries(context)
        val userDict = userDictFile(context)
        val exported = if (userDict.exists() && userDict.length() > 0) {
            val tmpTxt = File(context.cacheDir, "user_dict_export.txt")
            try {
                exportLibimeUserDict(userDict.absolutePath, tmpTxt.absolutePath)
                if (tmpTxt.exists()) parseLibimeText(tmpTxt.readText()) else emptyList()
            } catch (e: UnsatisfiedLinkError) {
                Timber.d(e, "Native exportLibimeUserDict unavailable")
                emptyList()
            } catch (e: Exception) {
                Timber.w(e, "Failed to export libime user.dict")
                emptyList()
            } finally {
                tmpTxt.delete()
            }
        } else {
            emptyList()
        }

        val merged = mergeEntries(stored, exported)
        saveStoredEntries(context, deviceId, merged)
        SyncProtocol.LexiconDeltaPayload(
            version = 1,
            senderDev = deviceId,
            sentMs = System.currentTimeMillis(),
            entries = merged
        )
    }

    suspend fun applyRemoteDelta(
        context: Context,
        deviceId: String,
        payload: SyncProtocol.LexiconDeltaPayload,
        fcitx: FcitxAPI? = null
    ) {
        mutex.withLock {
            val stored = loadStoredEntries(context)
            val merged = mergeEntries(stored, payload.entries)
            saveStoredEntries(context, deviceId, merged)

            val libimeText = formatLibimeText(merged)
            val outDict = syncDictFile(context)
            if (libimeText.isBlank()) {
                if (outDict.exists()) outDict.delete()
            } else {
                val tmpTxt = File(context.cacheDir, "privacy_ime_sync.txt")
                val tmpDict = File(context.cacheDir, "$SYNC_DICT_NAME.tmp")
                try {
                    tmpTxt.writeText(libimeText)
                    importLibimeTextToSystemDict(tmpTxt.absolutePath, tmpDict.absolutePath)
                    if (tmpDict.exists() && tmpDict.length() > 0) {
                        tmpDict.copyTo(outDict, overwrite = true)
                    }
                } catch (e: UnsatisfiedLinkError) {
                    Timber.d(e, "Native importLibimeTextToSystemDict unavailable")
                } catch (e: Exception) {
                    Timber.w(e, "Failed to compile remote lexicon to system dict")
                } finally {
                    tmpTxt.delete()
                    tmpDict.delete()
                }
            }
        }

        if (fcitx != null && fcitx.isReady) {
            try {
                fcitx.reloadPinyinDict()
                fcitx.reloadConfig()
            } catch (e: Exception) {
                Timber.w(e, "Failed to reload fcitx config after lexicon import")
            }
        }
    }
}
