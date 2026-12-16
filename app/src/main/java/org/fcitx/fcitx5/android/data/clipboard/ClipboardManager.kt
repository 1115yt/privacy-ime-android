/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.annotation.Keep
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDao
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDatabase
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.sync.SyncCrypto
import org.fcitx.fcitx5.android.sync.SyncProtocol
import org.fcitx.fcitx5.android.sync.SyncService
import org.fcitx.fcitx5.android.sync.SyncTransportManager
import org.fcitx.fcitx5.android.utils.WeakHashSet
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.clipboardManager
import timber.log.Timber
import java.io.File

object ClipboardManager : ClipboardManager.OnPrimaryClipChangedListener,
    CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {
    private lateinit var clbDb: ClipboardDatabase
    private lateinit var clbDao: ClipboardDao
    private lateinit var dbContext: Context

    fun interface OnClipboardUpdateListener {
        fun onUpdate(entry: ClipboardEntry)
    }

    private val clipboardManager = appContext.clipboardManager

    private val mutex = Mutex()

    val antiLoopGuard = SyncProtocol.AntiLoopGuard()

    var itemCount: Int = 0
        private set

    private suspend fun updateItemCount() {
        itemCount = clbDao.itemCount()
    }

    private val onUpdateListeners = WeakHashSet<OnClipboardUpdateListener>()

    var transformer: ((String) -> String)? = null

    fun addOnUpdateListener(listener: OnClipboardUpdateListener) {
        onUpdateListeners.add(listener)
    }

    fun removeOnUpdateListener(listener: OnClipboardUpdateListener) {
        onUpdateListeners.remove(listener)
    }

    private val enabledPref = AppPrefs.getInstance().clipboard.clipboardListening

    @Keep
    private val enabledListener = ManagedPreference.OnChangeListener<Boolean> { _, value ->
        if (value) {
            clipboardManager.addPrimaryClipChangedListener(this)
        } else {
            clipboardManager.removePrimaryClipChangedListener(this)
        }
    }

    private val limitPref = AppPrefs.getInstance().clipboard.clipboardHistoryLimit

    @Keep
    private val limitListener = ManagedPreference.OnChangeListener<Int> { _, _ ->
        launch { removeOutdated() }
    }

    private val retentionDaysPref = AppPrefs.getInstance().clipboard.clipboardRetentionDays

    var lastEntry: ClipboardEntry? = null

    private fun updateLastEntry(entry: ClipboardEntry) {
        lastEntry = entry
        onUpdateListeners.forEach { it.onUpdate(entry) }
    }

    fun init(context: Context) {
        dbContext = context
        ClipboardImageStore.init(context)
        clbDb = Room
            .databaseBuilder(context, ClipboardDatabase::class.java, "clbdb")
            .addMigrations(ClipboardDatabase.MIGRATION_4_5)
            // allow wipe the database instead of crashing when downgrade
            .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
            .build()
        clbDao = clbDb.clipboardDao()
        enabledListener.onChange(enabledPref.key, enabledPref.getValue())
        enabledPref.registerOnChangeListener(enabledListener)
        limitListener.onChange(limitPref.key, limitPref.getValue())
        limitPref.registerOnChangeListener(limitListener)
        launch {
            sweepExpired()
            updateItemCount()
        }
        SyncService.init(context)
    }

    private fun computeExpiryAt(nowMs: Long = System.currentTimeMillis()): Long {
        val days = retentionDaysPref.getValue()
        return if (days > 0) nowMs + days.toLong() * 86_400_000L else 0L
    }

    suspend fun get(id: Int) = clbDao.get(id)

    suspend fun haveUnpinned() = clbDao.haveUnpinned()

    fun allEntries() = clbDao.allEntries()

    fun queryEntries(query: String, filterMode: Int) = clbDao.queryEntries(query.trim(), filterMode)

    suspend fun pin(id: Int) {
        clbDao.updatePinStatus(id, true)
        clbDao.get(id)?.let { entry ->
            if (!entry.sensitive && entry.contentHash.isNotEmpty()) {
                SyncTransportManager.broadcastPin(entry.contentHash, true, System.currentTimeMillis())
            }
        }
    }

    suspend fun unpin(id: Int) {
        clbDao.updatePinStatus(id, false)
        clbDao.get(id)?.let { entry ->
            if (!entry.sensitive && entry.contentHash.isNotEmpty()) {
                SyncTransportManager.broadcastPin(entry.contentHash, false, System.currentTimeMillis())
            }
        }
    }

    suspend fun updateText(id: Int, text: String) {
        val hash = SyncCrypto.sha256Hex(text.toByteArray(Charsets.UTF_8))
        lastEntry?.let {
            if (id == it.id) updateLastEntry(it.copy(text = text, contentHash = hash))
        }
        clbDao.updateText(id, text, hash)
    }

    suspend fun delete(id: Int) {
        val existing = clbDao.get(id)
        clbDao.markAsDeleted(id)
        updateItemCount()
        if (existing != null && !existing.sensitive && existing.contentHash.isNotEmpty()) {
            SyncTransportManager.broadcastDelete(existing.contentHash, System.currentTimeMillis())
        }
    }

    suspend fun deleteAll(skipPinned: Boolean = true): IntArray {
        val ids = if (skipPinned) {
            clbDao.findUnpinnedIds()
        } else {
            clbDao.findAllIds()
        }
        clbDao.markAsDeleted(*ids)
        updateItemCount()
        return ids
    }

    suspend fun undoDelete(vararg ids: Int) {
        clbDao.undoDelete(*ids)
        updateItemCount()
    }

    suspend fun realDelete() {
        val deleted = clbDao.getDeletedEntries()
        clbDao.realDelete()
        cleanupOrphanedFiles(deleted)
    }

    suspend fun nukeTable() {
        withContext(coroutineContext) {
            clbDb.clearAllTables()
            ClipboardImageStore.clearAll(dbContext)
            updateItemCount()
        }
    }

    suspend fun sweepExpired() {
        val now = System.currentTimeMillis()
        val changed = clbDao.markExpiredAsDeleted(now)
        if (changed > 0) {
            realDelete()
            updateItemCount()
        }
    }

    private suspend fun cleanupOrphanedFiles(removed: List<ClipboardEntry>) {
        if (removed.isEmpty()) return
        val activePaths = (clbDao.getActiveImagePaths() + clbDao.getActiveThumbPaths()).toHashSet()
        for (entry in removed) {
            ClipboardImageStore.deleteFileIfUnreferenced(entry.imagePath, activePaths)
            ClipboardImageStore.deleteFileIfUnreferenced(entry.thumbPath, activePaths)
        }
    }

    private var lastClipTimestamp = -1L
    private var lastClipHash = 0

    override fun onPrimaryClipChanged() {
        val clip = clipboardManager.primaryClip ?: return
        /**
         * skip duplicate ClipData
         * https://developer.android.com/reference/android/content/ClipboardManager.OnPrimaryClipChangedListener#onPrimaryClipChanged()
         */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val timestamp = clip.description.timestamp
            if (timestamp == lastClipTimestamp) return
            lastClipTimestamp = timestamp
        } else {
            val timestamp = System.currentTimeMillis()
            val hash = clip.hashCode()
            if (timestamp - lastClipTimestamp < 100L && hash == lastClipHash) return
            lastClipTimestamp = timestamp
            lastClipHash = hash
        }
        launch {
            handleLocalClip(clip)
        }
    }

    private suspend fun handleLocalClip(clip: ClipData) {
        mutex.withLock {
            val expiryAt = computeExpiryAt()
            val entry = ClipboardEntry.fromClipData(clip, transformer, dbContext, expiryAt) ?: return@withLock
            if (entry.status == ClipboardEntry.STATUS_TEXT && entry.text.isBlank()) return@withLock

            val hash = entry.contentHash
            if (hash.isNotEmpty() && antiLoopGuard.isRecentRemote(hash)) {
                Timber.d("Suppressing remote echo clipboard event for hash=${hash.take(8)}")
                return@withLock
            }

            try {
                val existing = if (hash.isNotEmpty()) {
                    clbDao.findByHash(hash)
                } else {
                    clbDao.find(entry.text, entry.sensitive)
                }
                if (existing != null) {
                    updateLastEntry(existing.copy(timestamp = entry.timestamp))
                    clbDao.updateTime(existing.id, entry.timestamp)
                    if (!entry.sensitive && hash.isNotEmpty() && !antiLoopGuard.isRecentLocal(hash)) {
                        antiLoopGuard.recordLocal(hash)
                        broadcastEntry(entry)
                    }
                    return@withLock
                }
                val insertedEntry = clbDb.withTransaction {
                    val rowId = clbDao.insert(entry)
                    removeOutdated()
                    clbDao.get(rowId) ?: entry
                }
                updateLastEntry(insertedEntry)
                updateItemCount()

                if (!insertedEntry.sensitive && hash.isNotEmpty()) {
                    antiLoopGuard.recordLocal(hash)
                    broadcastEntry(insertedEntry)
                }
            } catch (exception: Exception) {
                Timber.w("Failed to update clipboard database: $exception")
                updateLastEntry(entry)
            }
        }
    }

    suspend fun onRootClipboardText(rawText: String) {
        if (!enabledPref.getValue()) return
        val finalText = transformer?.invoke(rawText) ?: rawText
        if (finalText.isBlank()) return
        val hash = SyncCrypto.sha256Hex(finalText.toByteArray(Charsets.UTF_8))
        mutex.withLock {
            if (antiLoopGuard.isRecentRemote(hash)) {
                Timber.d("Suppressing remote echo from root clipboard watcher")
                return@withLock
            }
            val now = System.currentTimeMillis()
            val expiryAt = computeExpiryAt(now)
            val existing = clbDao.findByHash(hash) ?: clbDao.find(finalText, false)
            if (existing != null) {
                updateLastEntry(existing.copy(timestamp = now))
                clbDao.updateTime(existing.id, now)
                if (!existing.sensitive && !antiLoopGuard.isRecentLocal(hash)) {
                    antiLoopGuard.recordLocal(hash)
                    SyncTransportManager.broadcastText(existing.text, now)
                }
                return@withLock
            }
            val entry = ClipboardEntry(
                text = finalText,
                timestamp = now,
                contentHash = hash,
                status = ClipboardEntry.STATUS_TEXT,
                expiryAt = expiryAt
            )
            val inserted = clbDb.withTransaction {
                val rowId = clbDao.insert(entry)
                removeOutdated()
                clbDao.get(rowId) ?: entry
            }
            updateLastEntry(inserted)
            updateItemCount()
            antiLoopGuard.recordLocal(hash)
            SyncTransportManager.broadcastText(inserted.text, inserted.timestamp)
        }
    }

    private fun broadcastEntry(entry: ClipboardEntry) {
        if (entry.status == ClipboardEntry.STATUS_TEXT) {
            SyncTransportManager.broadcastText(entry.text, entry.timestamp)
        } else if (entry.status == ClipboardEntry.STATUS_IMAGE_READY && entry.imagePath != null) {
            val fullFile = File(entry.imagePath)
            val thumbFile = entry.thumbPath?.let { File(it) }
            if (fullFile.exists() && fullFile.length() <= SyncProtocol.MAX_IMAGE_BYTES) {
                val fullBytes = fullFile.readBytes()
                val thumbBytes = if (thumbFile != null && thumbFile.exists()) {
                    thumbFile.readBytes()
                } else {
                    ClipboardImageStore.encodeWebPThumb(fullBytes, entry.width.coerceAtLeast(1), entry.height.coerceAtLeast(1))
                        ?: return
                }
                val fullHash = SyncCrypto.fromHex(entry.contentHash)
                SyncTransportManager.broadcastImage(
                    fullSha256 = fullHash,
                    width = entry.width,
                    height = entry.height,
                    mime = entry.type,
                    webpThumbBytes = thumbBytes,
                    fullBytes = fullBytes,
                    timestampMs = entry.timestamp
                )
            }
        }
    }

    suspend fun onRemoteText(text: String, contentHash: String, timestampMs: Long) {
        if (text.isBlank()) return
        mutex.withLock {
            antiLoopGuard.recordRemote(contentHash)
            val expiryAt = computeExpiryAt()
            val existing = clbDao.findByHash(contentHash) ?: clbDao.find(text, false)
            val updated = if (existing != null) {
                clbDao.updateTime(existing.id, timestampMs)
                existing.copy(timestamp = timestampMs)
            } else {
                val entry = ClipboardEntry(
                    text = text,
                    timestamp = timestampMs,
                    contentHash = contentHash,
                    status = ClipboardEntry.STATUS_TEXT,
                    expiryAt = expiryAt
                )
                val inserted = clbDb.withTransaction {
                    val rowId = clbDao.insert(entry)
                    removeOutdated()
                    clbDao.get(rowId) ?: entry
                }
                updateItemCount()
                inserted
            }
            updateLastEntry(updated)
            writeSystemTextClipboard(text)
        }
    }

    suspend fun onRemoteImageThumb(
        fullShaHex: String,
        width: Int,
        height: Int,
        webpBytes: ByteArray,
        timestampMs: Long
    ) {
        mutex.withLock {
            val existing = clbDao.findByHash(fullShaHex)
            if (existing != null) return@withLock
            val thumbFile = ClipboardImageStore.saveRemoteThumb(dbContext, fullShaHex, webpBytes)
            val entry = ClipboardEntry(
                text = "",
                timestamp = timestampMs,
                type = "image/webp",
                contentHash = fullShaHex,
                thumbPath = thumbFile.absolutePath,
                width = width,
                height = height,
                status = ClipboardEntry.STATUS_IMAGE_PENDING,
                expiryAt = computeExpiryAt()
            )
            val inserted = clbDb.withTransaction {
                val rowId = clbDao.insert(entry)
                removeOutdated()
                clbDao.get(rowId) ?: entry
            }
            updateLastEntry(inserted)
            updateItemCount()
        }
    }

    suspend fun onRemoteImageFull(
        fullShaHex: String,
        mime: String,
        fullBytes: ByteArray,
        timestampMs: Long
    ) {
        mutex.withLock {
            antiLoopGuard.recordRemote(fullShaHex)
            val (fullFile, decodedW, decodedH) = ClipboardImageStore.saveRemoteFull(
                dbContext, fullShaHex, mime, fullBytes
            )
            val existing = clbDao.findByHash(fullShaHex)
            val thumbPath = existing?.thumbPath ?: run {
                val thumbBytes = ClipboardImageStore.encodeWebPThumb(
                    fullBytes, decodedW.coerceAtLeast(1), decodedH.coerceAtLeast(1)
                )
                if (thumbBytes != null) {
                    ClipboardImageStore.saveRemoteThumb(dbContext, fullShaHex, thumbBytes).absolutePath
                } else null
            }

            val updatedEntry = if (existing != null) {
                val w = if (decodedW > 0) decodedW else existing.width
                val h = if (decodedH > 0) decodedH else existing.height
                clbDao.updateImageReadyByHash(
                    contentHash = fullShaHex,
                    imagePath = fullFile.absolutePath,
                    thumbPath = thumbPath,
                    width = w,
                    height = h,
                    mime = mime,
                    status = ClipboardEntry.STATUS_IMAGE_READY,
                    timestamp = timestampMs
                )
                existing.copy(
                    imagePath = fullFile.absolutePath,
                    thumbPath = thumbPath,
                    width = w,
                    height = h,
                    type = mime,
                    status = ClipboardEntry.STATUS_IMAGE_READY,
                    timestamp = timestampMs
                )
            } else {
                val entry = ClipboardEntry(
                    text = "",
                    timestamp = timestampMs,
                    type = mime,
                    contentHash = fullShaHex,
                    imagePath = fullFile.absolutePath,
                    thumbPath = thumbPath,
                    width = decodedW,
                    height = decodedH,
                    status = ClipboardEntry.STATUS_IMAGE_READY,
                    expiryAt = computeExpiryAt()
                )
                val inserted = clbDb.withTransaction {
                    val rowId = clbDao.insert(entry)
                    removeOutdated()
                    clbDao.get(rowId) ?: entry
                }
                updateItemCount()
                inserted
            }
            updateLastEntry(updatedEntry)
            writeSystemImageClipboard(fullFile.absolutePath)
        }
    }

    suspend fun onRemotePin(contentHash: String, pinned: Boolean, updatedMs: Long) {
        mutex.withLock {
            clbDao.updatePinStatusByHash(contentHash, pinned, updatedMs)
        }
    }

    suspend fun onRemoteDelete(contentHash: String) {
        if (contentHash.isBlank()) return
        mutex.withLock {
            val targets = clbDao.findAllByHash(contentHash)
            if (targets.isEmpty()) return@withLock
            clbDao.markAsDeletedByHash(contentHash)
            cleanupOrphanedFiles(targets)
            updateItemCount()
        }
    }

    private fun writeSystemTextClipboard(text: String) {
        try {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("privacy-ime", text))
        } catch (e: Exception) {
            Timber.d(e, "System clipboard text write deferred/denied")
        }
    }

    fun writeSystemImageClipboard(imagePath: String) {
        try {
            val uri = ClipboardImageStore.getShareableUri(dbContext, imagePath) ?: return
            clipboardManager.setPrimaryClip(ClipData.newUri(dbContext.contentResolver, "image", uri))
        } catch (e: Exception) {
            Timber.d(e, "System clipboard image write deferred/denied")
        }
    }

    private suspend fun removeOutdated() {
        val limit = limitPref.getValue()
        val unpinned = clbDao.getAllUnpinned()
        if (unpinned.size > limit) {
            val last = unpinned
                .sortedBy { it.id }
                .getOrNull(unpinned.size - limit)
            clbDao.markUnpinnedAsDeletedEarlierThan(last?.timestamp ?: System.currentTimeMillis())
        }
        val deleted = clbDao.getDeletedEntries()
        if (deleted.isNotEmpty()) {
            clbDao.realDelete()
            cleanupOrphanedFiles(deleted)
        }
    }
}
