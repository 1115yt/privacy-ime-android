/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.db

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import org.fcitx.fcitx5.android.data.clipboard.ClipboardImageStore
import org.fcitx.fcitx5.android.sync.SyncCrypto
import org.fcitx.fcitx5.android.utils.timestamp

@Entity(
    tableName = ClipboardEntry.TABLE_NAME,
    indices = [Index(value = ["contentHash"])]
)
data class ClipboardEntry(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val text: String,
    val pinned: Boolean = false,
    @ColumnInfo(defaultValue = "-1")
    val timestamp: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = ClipDescription.MIMETYPE_TEXT_PLAIN)
    val type: String = ClipDescription.MIMETYPE_TEXT_PLAIN,
    @ColumnInfo(defaultValue = "0")
    val deleted: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val sensitive: Boolean = false,
    @ColumnInfo(defaultValue = "''")
    val contentHash: String = "",
    val imagePath: String? = null,
    val thumbPath: String? = null,
    @ColumnInfo(defaultValue = "0")
    val width: Int = 0,
    @ColumnInfo(defaultValue = "0")
    val height: Int = 0,
    @ColumnInfo(defaultValue = "0")
    val status: Int = STATUS_TEXT,
    @ColumnInfo(defaultValue = "0")
    val expiryAt: Long = 0L
) {
    val isImage: Boolean
        get() = status != STATUS_TEXT || type.startsWith("image/")

    companion object {
        const val BULLET = "•"

        const val TABLE_NAME = "clipboard"

        const val STATUS_TEXT = 0
        const val STATUS_IMAGE_PENDING = 1
        const val STATUS_IMAGE_READY = 2

        private val IS_SENSITIVE = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }

        fun fromClipData(
            clipData: ClipData,
            transformer: ((String) -> String)? = null,
            context: Context? = null,
            expiryAt: Long = 0L
        ): ClipboardEntry? {
            val desc = clipData.description
            val item = clipData.getItemAt(0) ?: return null
            val sensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                desc.extras?.getBoolean(IS_SENSITIVE) ?: false
            } else {
                false
            }
            val ts = clipData.timestamp()

            // Check for image URI first when context is available
            val uri = item.uri
            if (uri != null && context != null) {
                val resolvedMime = context.contentResolver.getType(uri)
                    ?: (0 until desc.mimeTypeCount).asSequence()
                        .map { desc.getMimeType(it) }
                        .firstOrNull { it.startsWith("image/") }
                if (resolvedMime?.startsWith("image/") == true || desc.hasMimeType("image/*")) {
                    val saved = ClipboardImageStore.saveLocalImage(context, uri, resolvedMime)
                    if (saved != null) {
                        return ClipboardEntry(
                            text = "",
                            timestamp = ts,
                            type = saved.mime,
                            sensitive = sensitive,
                            contentHash = saved.fullSha256Hex,
                            imagePath = saved.fullFile.absolutePath,
                            thumbPath = saved.thumbFile.absolutePath,
                            width = saved.width,
                            height = saved.height,
                            status = STATUS_IMAGE_READY,
                            expiryAt = expiryAt
                        )
                    }
                }
            }

            val str = item.text?.toString() ?: return null
            val finalText = if (transformer != null) transformer(str) else str
            val hash = SyncCrypto.sha256Hex(finalText.toByteArray(Charsets.UTF_8))
            return ClipboardEntry(
                text = finalText,
                timestamp = ts,
                type = if (desc.mimeTypeCount > 0) desc.getMimeType(0) else ClipDescription.MIMETYPE_TEXT_PLAIN,
                sensitive = sensitive,
                contentHash = hash,
                status = STATUS_TEXT,
                expiryAt = expiryAt
            )
        }
    }
}
