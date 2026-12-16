/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.fcitx.fcitx5.android.sync.SyncCrypto
import org.fcitx.fcitx5.android.sync.SyncProtocol
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

object ClipboardImageStore {

    private const val DIR_NAME = "clipboard_images"
    private const val THUMB_MAX_EDGE = 256

    @Volatile
    private var imageDir: File? = null

    fun init(context: Context) {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        imageDir = dir
    }

    private fun ensureDir(context: Context? = null): File {
        imageDir?.let {
            if (!it.exists()) it.mkdirs()
            return it
        }
        val ctx = context ?: throw IllegalStateException("ClipboardImageStore not initialized")
        return File(ctx.filesDir, DIR_NAME).also {
            it.mkdirs()
            imageDir = it
        }
    }

    data class SavedImage(
        val fullSha256Hex: String,
        val fullBytes: ByteArray,
        val webpThumbBytes: ByteArray,
        val fullFile: File,
        val thumbFile: File,
        val width: Int,
        val height: Int,
        val mime: String
    )

    fun saveLocalImage(context: Context, uri: Uri, hintMime: String? = null): SavedImage? {
        return try {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { input ->
                readBounded(input, SyncProtocol.MAX_IMAGE_BYTES + 1)
            } ?: return null
            if (rawBytes.isEmpty()) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                Timber.w("Clipboard URI is not a decodable image: $uri")
                return null
            }

            val fullBytes = if (rawBytes.size <= SyncProtocol.MAX_IMAGE_BYTES) {
                rawBytes
            } else {
                // Re-encode oversized image to JPEG to fit within 10 MB cap
                val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
                try {
                    val out = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    val encoded = out.toByteArray()
                    if (encoded.size > SyncProtocol.MAX_IMAGE_BYTES) return null
                    encoded
                } finally {
                    bmp.recycle()
                }
            }

            val mime = normalizeMime(hintMime ?: bounds.outMimeType, fullBytes)
            val fullShaHex = SyncCrypto.sha256Hex(fullBytes)
            val thumbBytes = encodeWebPThumb(fullBytes, bounds.outWidth, bounds.outHeight) ?: return null
            val dir = ensureDir(context)
            val ext = extensionForMime(mime)
            val fullFile = File(dir, "full_${fullShaHex}.$ext")
            val thumbFile = File(dir, "thumb_${fullShaHex}.webp")
            fullFile.writeBytes(fullBytes)
            thumbFile.writeBytes(thumbBytes)

            SavedImage(
                fullSha256Hex = fullShaHex,
                fullBytes = fullBytes,
                webpThumbBytes = thumbBytes,
                fullFile = fullFile,
                thumbFile = thumbFile,
                width = bounds.outWidth,
                height = bounds.outHeight,
                mime = mime
            )
        } catch (e: Exception) {
            Timber.w(e, "Failed to save clipboard image from URI")
            null
        }
    }

    fun saveRemoteThumb(context: Context, fullShaHex: String, webpBytes: ByteArray): File {
        val dir = ensureDir(context)
        val thumbFile = File(dir, "thumb_${fullShaHex}.webp")
        thumbFile.writeBytes(webpBytes)
        return thumbFile
    }

    fun saveRemoteFull(
        context: Context,
        fullShaHex: String,
        mime: String,
        fullBytes: ByteArray
    ): Triple<File, Int, Int> {
        val dir = ensureDir(context)
        val normMime = normalizeMime(mime, fullBytes)
        val ext = extensionForMime(normMime)
        val fullFile = File(dir, "full_${fullShaHex}.$ext")
        fullFile.writeBytes(fullBytes)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(fullBytes, 0, fullBytes.size, bounds)
        val w = bounds.outWidth.coerceAtLeast(0)
        val h = bounds.outHeight.coerceAtLeast(0)
        return Triple(fullFile, w, h)
    }

    fun encodeWebPThumb(fullBytes: ByteArray, origWidth: Int, origHeight: Int): ByteArray? {
        val sampleSize = calculateInSampleSize(origWidth, origHeight, THUMB_MAX_EDGE)
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(fullBytes, 0, fullBytes.size, opts) ?: return null
        val maxDim = max(decoded.width, decoded.height)
        val scaled = if (maxDim > THUMB_MAX_EDGE) {
            val scale = THUMB_MAX_EDGE.toFloat() / maxDim.toFloat()
            val tw = max(1, (decoded.width * scale).roundToInt())
            val th = max(1, (decoded.height * scale).roundToInt())
            Bitmap.createScaledBitmap(decoded, tw, th, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        try {
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            val out = ByteArrayOutputStream()
            for (quality in intArrayOf(60, 45, 30, 20, 10)) {
                out.reset()
                scaled.compress(format, quality, out)
                if (out.size() <= SyncProtocol.MAX_THUMB_BYTES) {
                    return out.toByteArray()
                }
            }
            return null
        } finally {
            scaled.recycle()
        }
    }

    fun getShareableUri(context: Context, imagePath: String): Uri? {
        val file = File(imagePath)
        if (!file.exists()) return null
        return try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (e: Exception) {
            Timber.w(e, "Failed to get FileProvider URI for $imagePath")
            null
        }
    }

    fun deleteFileIfUnreferenced(path: String?, activePaths: Set<String>) {
        if (path.isNullOrBlank() || path in activePaths) return
        try {
            val file = File(path)
            if (file.exists()) {
                file.delete()
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to delete orphaned clipboard file $path")
        }
    }

    fun clearAll(context: Context) {
        val dir = ensureDir(context)
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun readBounded(input: java.io.InputStream, maxRead: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
            if (total >= maxRead) break
        }
        return out.toByteArray()
    }

    private fun calculateInSampleSize(width: Int, height: Int, targetMaxEdge: Int): Int {
        var inSampleSize = 1
        var maxEdge = max(width, height)
        while (maxEdge / 2 >= targetMaxEdge) {
            inSampleSize *= 2
            maxEdge /= 2
        }
        return inSampleSize
    }

    private fun normalizeMime(hint: String?, bytes: ByteArray): String {
        if (!hint.isNullOrBlank() && hint.startsWith("image/") && hint != "image/*") {
            return hint.lowercase()
        }
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) return "image/jpeg"
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return "image/webp"
        return "image/png"
    }

    fun extensionForMime(mime: String): String = when (mime.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "png"
    }
}
