/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.db

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface ClipboardDao {
    @Insert
    suspend fun insert(clipboardEntry: ClipboardEntry): Long

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET pinned=:pinned WHERE id=:id")
    suspend fun updatePinStatus(id: Int, pinned: Boolean)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET pinned=:pinned, timestamp=:timestamp WHERE contentHash=:contentHash AND deleted=0")
    suspend fun updatePinStatusByHash(contentHash: String, pinned: Boolean, timestamp: Long)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET text=:text, contentHash=:contentHash WHERE id=:id")
    suspend fun updateText(id: Int, text: String, contentHash: String)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET timestamp=:timestamp WHERE id=:id")
    suspend fun updateTime(id: Int, timestamp: Long)

    @Query(
        "UPDATE ${ClipboardEntry.TABLE_NAME} " +
            "SET imagePath=:imagePath, thumbPath=COALESCE(thumbPath, :thumbPath), " +
            "width=:width, height=:height, type=:mime, status=:status, timestamp=:timestamp " +
            "WHERE contentHash=:contentHash AND deleted=0"
    )
    suspend fun updateImageReadyByHash(
        contentHash: String,
        imagePath: String,
        thumbPath: String?,
        width: Int,
        height: Int,
        mime: String,
        status: Int,
        timestamp: Long
    ): Int

    @Query("SELECT COUNT(*) FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0")
    suspend fun itemCount(): Int

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE id=:id AND deleted=0 LIMIT 1")
    suspend fun get(id: Int): ClipboardEntry?

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE rowId=:rowId AND deleted=0 LIMIT 1")
    suspend fun get(rowId: Long): ClipboardEntry?

    @Query("SELECT EXISTS(SELECT 1 FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0)")
    suspend fun haveUnpinned(): Boolean

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0")
    suspend fun getAllUnpinned(): List<ClipboardEntry>

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY pinned DESC, timestamp DESC")
    fun allEntries(): PagingSource<Int, ClipboardEntry>

    /**
     * @param filterMode 0 = All, 1 = Text only (status == 0), 2 = Image only (status != 0)
     */
    @Query(
        "SELECT * FROM ${ClipboardEntry.TABLE_NAME} " +
            "WHERE deleted=0 " +
            "AND (:filterMode = 0 OR (:filterMode = 1 AND status = 0) OR (:filterMode = 2 AND status != 0)) " +
            "AND (:query = '' OR text LIKE '%' || :query || '%' OR (:filterMode != 1 AND status != 0 AND type LIKE '%' || :query || '%')) " +
            "ORDER BY pinned DESC, timestamp DESC"
    )
    fun queryEntries(query: String, filterMode: Int): PagingSource<Int, ClipboardEntry>

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE text=:text AND sensitive=:sensitive AND deleted=0 LIMIT 1")
    suspend fun find(text: String, sensitive: Boolean = false): ClipboardEntry?

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE contentHash=:contentHash AND contentHash != '' AND deleted=0 LIMIT 1")
    suspend fun findByHash(contentHash: String): ClipboardEntry?

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE contentHash=:contentHash AND contentHash != '' AND deleted=0")
    suspend fun findAllByHash(contentHash: String): List<ClipboardEntry>

    @Query("SELECT id FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0")
    suspend fun findAllIds(): IntArray

    @Query("SELECT id FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0")
    suspend fun findUnpinnedIds(): IntArray

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=1 WHERE id in (:ids)")
    suspend fun markAsDeleted(vararg ids: Int)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=1 WHERE contentHash=:contentHash AND contentHash != '' AND deleted=0")
    suspend fun markAsDeletedByHash(contentHash: String)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=1 WHERE timestamp<:timestamp AND pinned=0 AND deleted=0")
    suspend fun markUnpinnedAsDeletedEarlierThan(timestamp: Long)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=1 WHERE expiryAt > 0 AND expiryAt < :nowMs AND pinned=0 AND deleted=0")
    suspend fun markExpiredAsDeleted(nowMs: Long): Int

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=0 WHERE id in (:ids) AND deleted=1")
    suspend fun undoDelete(vararg ids: Int)

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=1")
    suspend fun getDeletedEntries(): List<ClipboardEntry>

    @Query("SELECT imagePath FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND imagePath IS NOT NULL")
    suspend fun getActiveImagePaths(): List<String>

    @Query("SELECT thumbPath FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND thumbPath IS NOT NULL")
    suspend fun getActiveThumbPaths(): List<String>

    @Query("DELETE FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=1")
    suspend fun realDelete()
}
