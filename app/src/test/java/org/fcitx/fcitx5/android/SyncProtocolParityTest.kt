/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.data.lexicon.LexiconCodec
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseMerge
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRecord
import org.fcitx.fcitx5.android.sync.SyncCrypto
import org.fcitx.fcitx5.android.sync.SyncProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SyncProtocolParityTest {

    @Test
    fun testVector1_domainSaltAndArgon2idAndPbkdf2() {
        val salt = SyncCrypto.domainSalt()
        assertEquals("8ff2c5c708fe8e33b2df26d52ac67127", SyncCrypto.toHexLower(salt))

        val argonKeys = SyncCrypto.deriveKeys("privacy-ime-test-passphrase-v1", SyncCrypto.KDF_ARGON2ID)
        assertEquals(
            "e26b2a4b679068cb39eeec9ff13ac3f7e21db55422634df9cae0a1773e3e551c",
            SyncCrypto.toHexLower(argonKeys.masterKey)
        )
        assertEquals(
            "a7c14b098eb6b265259457e9bb25aba31502121435a564d61a16ea62f640a066",
            SyncCrypto.toHexLower(argonKeys.encKey)
        )
        assertEquals("10d0e35276e0d2e2c8fd66dda12890b0", argonKeys.roomId)

        val pbkdf2Keys = SyncCrypto.deriveKeys("privacy-ime-test-passphrase-v1", SyncCrypto.KDF_PBKDF2)
        assertEquals(
            "f59c99f6ef2c788d5a99cf8d7aa6574704120f69ed0d21688009725f571c4467",
            SyncCrypto.toHexLower(pbkdf2Keys.masterKey)
        )
        assertEquals(
            "dedc457ab0bce52c5672000487bc513018a978dc862aec556697d149119f1fec",
            SyncCrypto.toHexLower(pbkdf2Keys.encKey)
        )
        assertEquals("702134849034715c333ae9dc71e1fc5d", pbkdf2Keys.roomId)
    }

    @Test
    fun testVector2_binaryFrameEncodeDecodeParity() {
        val encKey = SyncCrypto.fromHex("a7c14b098eb6b265259457e9bb25aba31502121435a564d61a16ea62f640a066")
        val nonce = SyncCrypto.fromHex("000102030405060708090a0b")
        val plaintext = "Hello 隐私输入法".toByteArray(Charsets.UTF_8)
        assertEquals(21, plaintext.size)
        assertEquals(
            "195477c1ec8fc3a5609f53c6fd655aea8e6d408008f114046f7bb9624364b798",
            SyncCrypto.sha256Hex(plaintext)
        )

        val frame = SyncCrypto.sealFrameWithNonce(
            encKey = encKey,
            msgType = SyncProtocol.MsgType.TEXT,
            timestampMs = 1700000000000L,
            plaintext = plaintext,
            nonce = nonce
        )

        val expectedHex =
            "01010000018bcfe56800195477c1ec8fc3a5609f53c6fd655aea8e6d408008f114046f7bb9624364b798" +
                "000102030405060708090a0b" +
                "aa740e0e688b4873f83368dbf353991cb515912194b4b510027f03ac0c0c471e0be13bc50b"
        assertEquals(91, frame.size)
        assertEquals(expectedHex, SyncCrypto.toHexLower(frame))

        val opened = SyncCrypto.openFrame(encKey, frame)
        assertEquals(SyncProtocol.VERSION, opened.version)
        assertEquals(SyncProtocol.MsgType.TEXT, opened.type)
        assertEquals(1700000000000L, opened.timestampMs)
        assertEquals("Hello 隐私输入法", String(opened.plaintext, Charsets.UTF_8))
    }

    @Test
    fun negativeParityChecks_rejectTamperingAndMalformedFrames() {
        val encKey = SyncCrypto.fromHex("a7c14b098eb6b265259457e9bb25aba31502121435a564d61a16ea62f640a066")
        val valid = SyncCrypto.sealFrame(encKey, SyncProtocol.MsgType.TEXT, 1700000000000L, "secret".toByteArray())

        // 1. Mutate timestamp LSB in AAD -> GCM auth failure
        val mutatedAad = valid.copyOf()
        mutatedAad[9] = (mutatedAad[9].toInt() xor 0x01).toByte()
        try {
            SyncCrypto.openFrame(encKey, mutatedAad)
            fail("Expected AEAD failure on mutated AAD")
        } catch (_: Exception) {
        }

        // 2. Forged plaintext_sha256 with matching GCM AAD -> post-decrypt SHA-256 check must reject
        val plaintext = "forged-payload".toByteArray()
        val forgedHash = ByteArray(32) { 0x42 }
        val nonce = ByteArray(12) { 0x11 }
        val header = ByteBuffer.allocate(54).order(ByteOrder.BIG_ENDIAN)
            .put(SyncProtocol.VERSION)
            .put(SyncProtocol.MsgType.TEXT.code)
            .putLong(1700000000000L)
            .put(forgedHash)
            .put(nonce)
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(header.copyOfRange(0, 42))
        val ct = cipher.doFinal(plaintext)
        val forgedFrame = header + ct
        try {
            SyncCrypto.openFrame(encKey, forgedFrame)
            fail("Expected SecurityException on mismatched SHA-256")
        } catch (_: SecurityException) {
        }

        // 3a. Too short (< 70 bytes)
        try {
            SyncCrypto.openFrame(encKey, ByteArray(69))
            fail("Expected short frame rejection")
        } catch (_: IllegalArgumentException) {
        }

        // 3b. Unknown version
        val badVer = valid.copyOf()
        badVer[0] = 0x02
        try {
            SyncCrypto.openFrame(encKey, badVer)
            fail("Expected bad version rejection")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun twoStageImageThumbAndMultiChunkReassemblyWithBounds() {
        val fullBytes = ByteArray(2_350_000) { i -> (i * 31 + 7).toByte() }
        val fullHash = SyncCrypto.sha256(fullBytes)
        val fakeWebp = ByteArray(1024) { 0x55 }

        // Thumb round-trip
        val thumbEncoded = SyncProtocol.encodeImageThumb(
            SyncProtocol.ImageThumbPayload(
                fullSha256 = fullHash,
                width = 1920,
                height = 1080,
                totalFullBytes = fullBytes.size,
                mime = "image/webp",
                webpBytes = fakeWebp
            )
        )
        val thumbDecoded = SyncProtocol.decodeImageThumb(thumbEncoded)
        assertArrayEquals(fullHash, thumbDecoded.fullSha256)
        assertEquals(1920, thumbDecoded.width)
        assertEquals(1080, thumbDecoded.height)
        assertEquals(fullBytes.size, thumbDecoded.totalFullBytes)
        assertArrayEquals(fakeWebp, thumbDecoded.webpBytes)

        // Chunked full image (3 chunks for 2.35 MB)
        val chunks = SyncProtocol.encodeImageFullChunks(fullHash, "image/png", fullBytes)
        assertEquals(3, chunks.size)

        var now = 1000L
        val reassembler = SyncProtocol.ImageReassembler(nowFn = { now })

        // Deliver chunks out of order: 2, 0, 1
        assertNull(reassembler.addChunk(SyncProtocol.decodeImageFullChunk(chunks[2])))
        assertNull(reassembler.addChunk(SyncProtocol.decodeImageFullChunk(chunks[0])))
        assertEquals(1, reassembler.activeCount())
        val done = reassembler.addChunk(SyncProtocol.decodeImageFullChunk(chunks[1]))
        assertNotNull(done)
        assertEquals(0, reassembler.activeCount())
        assertEquals("image/png", done!!.mime)
        assertArrayEquals(fullBytes, done.fullBytes)

        // Max 4 concurrent transfers + oldest eviction + 60s TTL
        for (idx in 1..5) {
            now += 100L
            val part = ByteArray(1_200_000) { idx.toByte() }
            val h = SyncCrypto.sha256(part)
            val c = SyncProtocol.encodeImageFullChunks(h, "image/jpeg", part)
            assertNull(reassembler.addChunk(SyncProtocol.decodeImageFullChunk(c[0])))
        }
        assertEquals(4, reassembler.activeCount())

        // Advance past 60s TTL -> all pruned
        now += 61_000L
        assertEquals(0, reassembler.activeCount())
    }

    @Test
    fun antiLoopGuard_threeSecondTtl() {
        var now = 10_000L
        val guard = SyncProtocol.AntiLoopGuard(nowFn = { now })
        val hash = SyncCrypto.sha256Hex("clipboard text".toByteArray())

        guard.recordRemote(hash)
        assertTrue(guard.isRecentRemote(hash))

        now += 2_999L
        assertTrue(guard.isRecentRemote(hash))

        now += 1L
        assertFalse(guard.isRecentRemote(hash))
    }

    @Test
    fun lexiconDelta_apostropheSpaceConversionAndMerge() {
        assertEquals("ren gong zhi neng", LexiconCodec.apostropheToSpace("ren'gong'zhi'neng"))
        assertEquals("ren'gong'zhi'neng", LexiconCodec.spaceToApostrophe("ren gong zhi neng"))

        val parsedLibime = LexiconCodec.parseLibimeText(
            "人工智能\tren'gong'zhi'neng\t-2.45\n隐私输入法 yin'si'shu'ru'fa 15\n",
            nowMs = 1000L
        )
        assertEquals(2, parsedLibime.size)
        assertEquals("ren gong zhi neng", parsedLibime[0].code)
        assertEquals(1, parsedLibime[0].freq)
        assertEquals("yin si shu ru fa", parsedLibime[1].code)
        assertEquals(15, parsedLibime[1].freq)

        val local = listOf(
            SyncProtocol.LexiconEntryDto("人工智能", "ren'gong'zhi'neng", freq = 10, updatedMs = 100L, deleted = false),
            SyncProtocol.LexiconEntryDto("旧词条", "jiu ci tiao", freq = 5, updatedMs = 100L, deleted = false)
        )
        val remote = listOf(
            SyncProtocol.LexiconEntryDto("人工智能", "ren gong zhi neng", freq = 42, updatedMs = 200L, deleted = false),
            SyncProtocol.LexiconEntryDto("旧词条", "jiu ci tiao", freq = 5, updatedMs = 300L, deleted = true)
        )
        val merged = LexiconCodec.mergeEntries(local, remote)
        assertEquals(2, merged.size)
        val ai = merged.first { it.word == "人工智能" }
        assertEquals(42, ai.freq)
        assertFalse(ai.deleted)
        val old = merged.first { it.word == "旧词条" }
        assertTrue(old.deleted)

        val tsv = LexiconCodec.formatNeutralTsv(merged)
        assertEquals("人工智能\tren gong zhi neng\t42\n", tsv)
    }

    @Test
    fun quickPhraseJsonMerge_lastWriteWins() {
        val local = listOf(
            QuickPhraseRecord("id-1", "邮箱", "yx", "old@example.com", updatedMs = 100L, deleted = false),
            QuickPhraseRecord("id-2", "地址", "dz", "Beijing", updatedMs = 500L, deleted = false)
        )
        val remoteJson = """
            {
              "version": 1,
              "sent_ms": 1700000000000,
              "entries": [
                { "id": "id-1", "group": "邮箱", "code": "yx", "phrase": "new@example.com", "updated_ms": 200, "deleted": false },
                { "id": "id-2", "group": "地址", "code": "dz", "phrase": "Beijing", "updated_ms": 300, "deleted": true },
                { "id": "id-3", "group": "常用", "code": "dh", "phrase": "10086", "updated_ms": 400, "deleted": false }
              ]
            }
        """.trimIndent()
        val remote = QuickPhraseMerge.decodeSyncJson(remoteJson)
        val merged = QuickPhraseMerge.merge(local, remote)

        assertEquals(3, merged.size)
        assertEquals("new@example.com", merged.first { it.id == "id-1" }.phrase)
        // id-2 local updatedMs (500) > remote tombstone updatedMs (300), so local active wins
        assertFalse(merged.first { it.id == "id-2" }.deleted)
        assertEquals("10086", merged.first { it.id == "id-3" }.phrase)

        val reEncoded = QuickPhraseMerge.encodeSyncJson(merged, sentMs = 1700000001000L)
        val roundTrip = QuickPhraseMerge.decodeSyncJson(reEncoded)
        assertEquals(3, roundTrip.size)
    }

    @Test
    fun spkiPinNormalization_supportsHexAndBase64AndRejectsInvalid() {
        val rawBytes = ByteArray(32) { it.toByte() }
        val hex = SyncCrypto.toHexLower(rawBytes)
        val expectedB64 = Base64.getEncoder().encodeToString(rawBytes)
        assertEquals(expectedB64, SyncProtocol.normalizeSpkiPinBase64(hex))
        assertEquals(expectedB64, SyncProtocol.normalizeSpkiPinBase64("sha256/$expectedB64"))
        assertEquals(expectedB64, SyncProtocol.normalizeSpkiPinBase64(expectedB64))
        assertNull(SyncProtocol.normalizeSpkiPinBase64("   "))
        assertNull(SyncProtocol.normalizeSpkiPinBase64("sha256/AAAA"))
        assertNull(SyncProtocol.normalizeSpkiPinBase64("sha256/!!!invalid!!!"))
        assertNull(SyncProtocol.normalizeSpkiPinBase64("deadbeef"))
    }
}
