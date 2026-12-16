/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object SyncProtocol {

    const val VERSION: Byte = 0x01

    const val HEADER_LEN = 54
    const val AAD_LEN = 42
    const val NONCE_LEN = 12
    const val GCM_TAG_LEN = 16
    const val MIN_FRAME_LEN = HEADER_LEN + GCM_TAG_LEN // 70 bytes
    const val MAX_FRAME_LEN = 12 * 1024 * 1024 // 12 MB

    const val MAX_THUMB_BYTES = 15360 // 15 KB
    const val MAX_IMAGE_BYTES = 10 * 1024 * 1024 // 10 MB
    const val IMAGE_CHUNK_SIZE = 1024 * 1024 // 1 MB
    const val PARTIAL_TRANSFER_TTL_MS = 60_000L
    const val MAX_CONCURRENT_TRANSFERS = 4

    const val ANTI_LOOP_REMOTE_TTL_MS = 3_000L
    const val ANTI_LOOP_LOCAL_TTL_MS = 500L

    const val MDNS_SERVICE_TYPE = "_privclip._tcp."

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    enum class MsgType(val code: Byte) {
        TEXT(0x01),
        IMAGE_THUMB(0x02),
        IMAGE_FULL(0x03),
        QUICK_PHRASE_SYNC(0x04),
        LEXICON_DELTA(0x05),
        CLIPBOARD_PIN(0x06),
        CLIPBOARD_DELETE(0x07),
        HEARTBEAT(0x08),
        ACK(0x09);

        companion object {
            fun fromByte(b: Byte): MsgType? = entries.firstOrNull { it.code == b }
        }
    }

    @Serializable
    data class QuickPhraseEntryDto(
        val id: String,
        val group: String = "默认",
        val code: String = "",
        val phrase: String,
        @SerialName("updated_ms") val updatedMs: Long,
        val deleted: Boolean = false
    )

    @Serializable
    data class QuickPhraseSyncPayload(
        val version: Int = 1,
        @SerialName("sent_ms") val sentMs: Long,
        val entries: List<QuickPhraseEntryDto> = emptyList()
    )

    @Serializable
    data class LexiconEntryDto(
        val word: String,
        val code: String,
        val freq: Int = 1,
        @SerialName("updated_ms") val updatedMs: Long,
        val deleted: Boolean = false
    )

    @Serializable
    data class LexiconDeltaPayload(
        val version: Int = 1,
        @SerialName("sender_dev") val senderDev: String,
        @SerialName("sent_ms") val sentMs: Long,
        val entries: List<LexiconEntryDto> = emptyList()
    )

    @Serializable
    data class ClipboardPinPayload(
        @SerialName("content_sha256") val contentSha256: String,
        val pinned: Boolean,
        @SerialName("updated_ms") val updatedMs: Long
    )

    @Serializable
    data class ClipboardDeletePayload(
        @SerialName("content_sha256") val contentSha256: String,
        @SerialName("updated_ms") val updatedMs: Long
    )

    @Serializable
    data class HeartbeatPayload(
        @SerialName("device_id") val deviceId: String,
        val seq: Long,
        val ts: Long
    )

    @Serializable
    data class AckPayload(
        @SerialName("ref_sha256") val refSha256: String,
        val type: Int,
        val ts: Long
    )

    data class ImageThumbPayload(
        val fullSha256: ByteArray,
        val width: Int,
        val height: Int,
        val totalFullBytes: Int,
        val mime: String,
        val webpBytes: ByteArray
    ) {
        init {
            require(fullSha256.size == 32) { "fullSha256 must be 32 bytes" }
            require(webpBytes.size <= MAX_THUMB_BYTES) { "thumbnail exceeds 15 KB limit" }
        }
    }

    data class ImageFullChunk(
        val fullSha256: ByteArray,
        val totalBytes: Int,
        val chunkOffset: Int,
        val chunkLen: Int,
        val mime: String,
        val chunkBytes: ByteArray
    ) {
        init {
            require(fullSha256.size == 32) { "fullSha256 must be 32 bytes" }
        }
    }

    fun encodeImageThumb(payload: ImageThumbPayload): ByteArray {
        require(payload.webpBytes.size <= MAX_THUMB_BYTES) { "thumbnail exceeds 15 KB limit" }
        val mime = payload.mime.ifEmpty { "image/webp" }.toByteArray(Charsets.UTF_8)
        require(mime.size <= 65535) { "mime too long" }
        val buf = ByteBuffer.allocate(32 + 4 + 4 + 4 + 2 + mime.size + payload.webpBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.put(payload.fullSha256)
        buf.putInt(payload.width)
        buf.putInt(payload.height)
        buf.putInt(payload.totalFullBytes)
        buf.putShort(mime.size.toShort())
        buf.put(mime)
        buf.put(payload.webpBytes)
        return buf.array()
    }

    fun decodeImageThumb(data: ByteArray): ImageThumbPayload {
        require(data.size >= 46) { "ImageThumb payload too short" }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val fullHash = ByteArray(32)
        buf.get(fullHash)
        val width = buf.int
        val height = buf.int
        val totalFullBytes = buf.int
        val mimeLen = buf.short.toInt() and 0xFFFF
        require(46 + mimeLen <= data.size) { "ImageThumb invalid mime length" }
        val mimeBytes = ByteArray(mimeLen)
        buf.get(mimeBytes)
        val webpBytes = ByteArray(data.size - 46 - mimeLen)
        buf.get(webpBytes)
        require(webpBytes.size <= MAX_THUMB_BYTES) { "ImageThumb exceeds 15 KB" }
        return ImageThumbPayload(
            fullSha256 = fullHash,
            width = width,
            height = height,
            totalFullBytes = totalFullBytes,
            mime = String(mimeBytes, Charsets.UTF_8),
            webpBytes = webpBytes
        )
    }

    fun encodeImageFullChunks(
        fullSha256: ByteArray,
        mime: String,
        fullBytes: ByteArray
    ): List<ByteArray> {
        require(fullSha256.size == 32) { "fullSha256 must be 32 bytes" }
        require(fullBytes.isNotEmpty() && fullBytes.size <= MAX_IMAGE_BYTES) {
            "Image size ${fullBytes.size} out of bounds (1..$MAX_IMAGE_BYTES)"
        }
        val mimeBytes = mime.ifEmpty { "image/png" }.toByteArray(Charsets.UTF_8)
        require(mimeBytes.size <= 65535) { "mime too long" }

        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < fullBytes.size) {
            val end = minOf(offset + IMAGE_CHUNK_SIZE, fullBytes.size)
            val chunkLen = end - offset
            val buf = ByteBuffer.allocate(32 + 4 + 4 + 4 + 2 + mimeBytes.size + chunkLen)
                .order(ByteOrder.BIG_ENDIAN)
            buf.put(fullSha256)
            buf.putInt(fullBytes.size)
            buf.putInt(offset)
            buf.putInt(chunkLen)
            buf.putShort(mimeBytes.size.toShort())
            buf.put(mimeBytes)
            buf.put(fullBytes, offset, chunkLen)
            chunks.add(buf.array())
            offset = end
        }
        return chunks
    }

    fun decodeImageFullChunk(data: ByteArray): ImageFullChunk {
        require(data.size >= 46) { "ImageFull payload too short" }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val fullHash = ByteArray(32)
        buf.get(fullHash)
        val totalBytesLong = buf.int.toLong() and 0xFFFFFFFFL
        val chunkOffsetLong = buf.int.toLong() and 0xFFFFFFFFL
        val chunkLenLong = buf.int.toLong() and 0xFFFFFFFFL
        val mimeLen = buf.short.toInt() and 0xFFFF
        require(46 + mimeLen <= data.size) { "ImageFull invalid mime length" }
        val mimeBytes = ByteArray(mimeLen)
        buf.get(mimeBytes)
        val payloadLen = data.size - 46 - mimeLen
        require(totalBytesLong in 1L..MAX_IMAGE_BYTES.toLong()) { "ImageFull totalBytes out of range" }
        require(chunkLenLong > 0L && chunkOffsetLong + chunkLenLong <= totalBytesLong) {
            "ImageFull invalid chunk range"
        }
        require(payloadLen.toLong() == chunkLenLong) { "ImageFull chunk length mismatch" }
        val chunkBytes = ByteArray(payloadLen)
        buf.get(chunkBytes)
        return ImageFullChunk(
            fullSha256 = fullHash,
            totalBytes = totalBytesLong.toInt(),
            chunkOffset = chunkOffsetLong.toInt(),
            chunkLen = chunkLenLong.toInt(),
            mime = String(mimeBytes, Charsets.UTF_8),
            chunkBytes = chunkBytes
        )
    }

    class ImageReassembler(
        private val nowFn: () -> Long = System::currentTimeMillis,
        private val ttlMs: Long = PARTIAL_TRANSFER_TTL_MS,
        private val maxConcurrent: Int = MAX_CONCURRENT_TRANSFERS
    ) {
        data class ReassembledImage(
            val fullSha256Hex: String,
            val mime: String,
            val fullBytes: ByteArray
        )

        private data class ByteRange(val start: Int, val end: Int)

        private class PartialTransfer(
            val fullSha256: ByteArray,
            val shaHex: String,
            var mime: String,
            val totalBytes: Int,
            val buf: ByteArray,
            val createdAt: Long,
            var lastActivity: Long,
            var ranges: MutableList<ByteRange> = mutableListOf()
        )

        private val active = LinkedHashMap<String, PartialTransfer>()
        private val lock = Any()

        fun activeCount(): Int = synchronized(lock) {
            pruneExpiredLocked(nowFn())
            active.size
        }

        fun addChunk(chunk: ImageFullChunk): ReassembledImage? {
            if (chunk.totalBytes <= 0 || chunk.totalBytes > MAX_IMAGE_BYTES ||
                chunk.chunkLen <= 0 ||
                chunk.chunkOffset.toLong() + chunk.chunkLen.toLong() > chunk.totalBytes.toLong()
            ) {
                throw IllegalArgumentException("Invalid ImageFull chunk bounds")
            }

            val shaHex = SyncCrypto.toHexLower(chunk.fullSha256)

            // Fast path for single-frame image
            if (chunk.chunkOffset == 0 && chunk.chunkLen == chunk.totalBytes) {
                val actual = SyncCrypto.sha256(chunk.chunkBytes)
                if (!MessageDigest.isEqual(actual, chunk.fullSha256)) {
                    throw SecurityException("Reassembled single-frame image SHA-256 mismatch")
                }
                return ReassembledImage(shaHex, chunk.mime, chunk.chunkBytes.copyOf())
            }

            synchronized(lock) {
                val now = nowFn()
                pruneExpiredLocked(now)

                var pt = active[shaHex]
                if (pt == null) {
                    if (active.size >= maxConcurrent) {
                        evictOldestLocked()
                    }
                    pt = PartialTransfer(
                        fullSha256 = chunk.fullSha256.copyOf(),
                        shaHex = shaHex,
                        mime = chunk.mime,
                        totalBytes = chunk.totalBytes,
                        buf = ByteArray(chunk.totalBytes),
                        createdAt = now,
                        lastActivity = now
                    )
                    active[shaHex] = pt
                } else {
                    if (pt.totalBytes != chunk.totalBytes) {
                        active.remove(shaHex)
                        throw IllegalArgumentException("Inconsistent totalBytes for transfer $shaHex")
                    }
                    if (pt.mime.isEmpty() && chunk.mime.isNotEmpty()) {
                        pt.mime = chunk.mime
                    }
                    pt.lastActivity = now
                }

                System.arraycopy(chunk.chunkBytes, 0, pt.buf, chunk.chunkOffset, chunk.chunkLen)
                pt.ranges = mergeRanges(pt.ranges, ByteRange(chunk.chunkOffset, chunk.chunkOffset + chunk.chunkLen))

                if (pt.ranges.size == 1 && pt.ranges[0].start == 0 && pt.ranges[0].end == pt.totalBytes) {
                    active.remove(shaHex)
                    val actual = SyncCrypto.sha256(pt.buf)
                    if (!MessageDigest.isEqual(actual, pt.fullSha256)) {
                        throw SecurityException("Reassembled multi-chunk image SHA-256 mismatch")
                    }
                    return ReassembledImage(shaHex, pt.mime, pt.buf)
                }
                return null
            }
        }

        fun clear() = synchronized(lock) {
            active.clear()
        }

        private fun pruneExpiredLocked(now: Long) {
            val it = active.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (now - entry.value.lastActivity >= ttlMs) {
                    it.remove()
                }
            }
        }

        private fun evictOldestLocked() {
            val oldest = active.entries.minByOrNull { it.value.createdAt }
            if (oldest != null) {
                active.remove(oldest.key)
            }
        }

        private fun mergeRanges(ranges: MutableList<ByteRange>, add: ByteRange): MutableList<ByteRange> {
            ranges.add(add)
            ranges.sortWith(compareBy<ByteRange> { it.start }.thenBy { it.end })
            val merged = mutableListOf<ByteRange>()
            for (r in ranges) {
                if (merged.isEmpty() || r.start > merged.last().end) {
                    merged.add(r)
                } else if (r.end > merged.last().end) {
                    merged[merged.lastIndex] = ByteRange(merged.last().start, r.end)
                }
            }
            return merged
        }
    }

    /**
     * Thread-safe anti-loop deduplication map (`lastRemoteHash` 3s TTL + `lastLocalBroadcastHash` 500ms TTL).
     */
    class AntiLoopGuard(
        private val nowFn: () -> Long = System::currentTimeMillis
    ) {
        private val lastRemoteHash = ConcurrentHashMap<String, Long>()
        private val lastLocalHash = ConcurrentHashMap<String, Long>()

        fun recordRemote(sha256Hex: String, ttlMs: Long = ANTI_LOOP_REMOTE_TTL_MS) {
            if (sha256Hex.isBlank()) return
            val now = nowFn()
            pruneExpired(lastRemoteHash, now)
            lastRemoteHash[sha256Hex.lowercase()] = now + ttlMs
        }

        fun isRecentRemote(sha256Hex: String): Boolean {
            if (sha256Hex.isBlank()) return false
            val key = sha256Hex.lowercase()
            val exp = lastRemoteHash[key] ?: return false
            val now = nowFn()
            if (now < exp) return true
            lastRemoteHash.remove(key, exp)
            return false
        }

        fun recordLocal(sha256Hex: String, ttlMs: Long = ANTI_LOOP_LOCAL_TTL_MS) {
            if (sha256Hex.isBlank()) return
            val now = nowFn()
            pruneExpired(lastLocalHash, now)
            lastLocalHash[sha256Hex.lowercase()] = now + ttlMs
        }

        fun isRecentLocal(sha256Hex: String): Boolean {
            if (sha256Hex.isBlank()) return false
            val key = sha256Hex.lowercase()
            val exp = lastLocalHash[key] ?: return false
            val now = nowFn()
            if (now < exp) return true
            lastLocalHash.remove(key, exp)
            return false
        }

        fun clear() {
            lastRemoteHash.clear()
            lastLocalHash.clear()
        }

        private fun pruneExpired(map: ConcurrentHashMap<String, Long>, now: Long) {
            if (map.size < 64) return
            for ((k, exp) in map) {
                if (now >= exp) {
                    map.remove(k, exp)
                }
            }
        }
    }

    fun normalizeSpkiPinBase64(raw: String): String? {
        val trimmed = raw.trim().removePrefix("sha256/").removePrefix("SHA256/").trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val bytes = SyncCrypto.fromHex(trimmed)
            return java.util.Base64.getEncoder().encodeToString(bytes)
        }
        val decoded = try {
            java.util.Base64.getDecoder().decode(trimmed)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.size != 32) return null
        return java.util.Base64.getEncoder().encodeToString(decoded)
    }
}
