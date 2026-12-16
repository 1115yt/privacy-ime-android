/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object SyncCrypto {

    const val DOMAIN_SALT_LABEL = "privacy-ime-e2ee-salt-v1"
    const val HKDF_ENC_INFO = "privclip-aes256gcm-v1"
    const val HMAC_ROOM_MSG = "privclip-room-v1"

    const val ARGON2_MEMORY_KIB = 65536
    const val ARGON2_ITERATIONS = 3
    const val ARGON2_PARALLELISM = 4
    const val PBKDF2_ITERATIONS = 600_000
    const val KEY_LEN = 32

    const val KDF_ARGON2ID = "argon2id"
    const val KDF_PBKDF2 = "pbkdf2"

    private val secureRandom = SecureRandom()

    data class DerivedKeys(
        val masterKey: ByteArray,
        val encKey: ByteArray,
        val roomId: String,
        val kdfMode: String
    )

    data class DecryptedFrame(
        val version: Byte,
        val type: SyncProtocol.MsgType,
        val timestampMs: Long,
        val plaintextSha256: ByteArray,
        val nonce: ByteArray,
        val plaintext: ByteArray
    )

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = toHexLower(sha256(data))

    fun toHexLower(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * Deterministic 16-byte salt: SHA-256("privacy-ime-e2ee-salt-v1")[0:16].
     */
    fun domainSalt(): ByteArray =
        sha256(DOMAIN_SALT_LABEL.toByteArray(Charsets.UTF_8)).copyOfRange(0, 16)

    fun deriveKeys(passphrase: String, kdfMode: String = KDF_ARGON2ID): DerivedKeys {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }
        val mode = kdfMode.trim().lowercase().ifEmpty { KDF_ARGON2ID }
        val salt = domainSalt()
        val passBytes = passphrase.toByteArray(Charsets.UTF_8)
        val masterKey = when (mode) {
            KDF_ARGON2ID -> {
                val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(ARGON2_MEMORY_KIB)
                    .withIterations(ARGON2_ITERATIONS)
                    .withParallelism(ARGON2_PARALLELISM)
                    .withSalt(salt)
                    .build()
                val gen = Argon2BytesGenerator()
                gen.init(params)
                ByteArray(KEY_LEN).also { out ->
                    gen.generateBytes(passBytes, out, 0, KEY_LEN)
                }
            }
            KDF_PBKDF2 -> {
                val gen = PKCS5S2ParametersGenerator(SHA256Digest())
                gen.init(passBytes, salt, PBKDF2_ITERATIONS)
                (gen.generateDerivedParameters(KEY_LEN * 8) as KeyParameter).key
            }
            else -> throw IllegalArgumentException("Unsupported KDF mode: $kdfMode")
        }
        val encKey = deriveEncKey(masterKey)
        val roomId = deriveRoomId(masterKey)
        return DerivedKeys(
            masterKey = masterKey,
            encKey = encKey,
            roomId = roomId,
            kdfMode = mode
        )
    }

    /**
     * RFC 5869 HKDF-SHA256(ikm=masterKey, salt=nil (32 zero bytes), info="privclip-aes256gcm-v1", len=32).
     */
    fun deriveEncKey(masterKey: ByteArray): ByteArray {
        require(masterKey.size == KEY_LEN) { "masterKey must be 32 bytes" }
        val zeroSalt = ByteArray(32)
        val prk = hmacSha256(zeroSalt, masterKey)
        val info = HKDF_ENC_INFO.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01.toByte())
        return mac.doFinal().copyOfRange(0, KEY_LEN)
    }

    /**
     * room_id = HexLower(HMAC-SHA256(key=masterKey, msg="privclip-room-v1")[0:16]).
     */
    fun deriveRoomId(masterKey: ByteArray): String {
        require(masterKey.size == KEY_LEN) { "masterKey must be 32 bytes" }
        val sum = hmacSha256(masterKey, HMAC_ROOM_MSG.toByteArray(Charsets.UTF_8))
        return toHexLower(sum.copyOfRange(0, 16))
    }

    private fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg)
    }

    fun sealFrame(
        encKey: ByteArray,
        msgType: SyncProtocol.MsgType,
        timestampMs: Long,
        plaintext: ByteArray
    ): ByteArray {
        val nonce = ByteArray(SyncProtocol.NONCE_LEN)
        secureRandom.nextBytes(nonce)
        return sealFrameWithNonce(encKey, msgType, timestampMs, plaintext, nonce)
    }

    fun sealFrameWithNonce(
        encKey: ByteArray,
        msgType: SyncProtocol.MsgType,
        timestampMs: Long,
        plaintext: ByteArray,
        nonce: ByteArray
    ): ByteArray {
        require(encKey.size == KEY_LEN) { "encKey must be 32 bytes" }
        require(nonce.size == SyncProtocol.NONCE_LEN) { "nonce must be 12 bytes" }
        val totalLen = SyncProtocol.HEADER_LEN + plaintext.size + SyncProtocol.GCM_TAG_LEN
        require(totalLen <= SyncProtocol.MAX_FRAME_LEN) { "Frame exceeds 12 MB limit" }

        val sha = sha256(plaintext)
        val header = ByteBuffer.allocate(SyncProtocol.HEADER_LEN).order(ByteOrder.BIG_ENDIAN)
        header.put(SyncProtocol.VERSION)
        header.put(msgType.code)
        header.putLong(timestampMs)
        header.put(sha)
        header.put(nonce)
        val headerBytes = header.array()
        val aad = headerBytes.copyOfRange(0, SyncProtocol.AAD_LEN)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(encKey, "AES"),
            GCMParameterSpec(SyncProtocol.GCM_TAG_LEN * 8, nonce)
        )
        cipher.updateAAD(aad)
        val ctAndTag = cipher.doFinal(plaintext)

        return ByteArray(headerBytes.size + ctAndTag.size).also { out ->
            System.arraycopy(headerBytes, 0, out, 0, headerBytes.size)
            System.arraycopy(ctAndTag, 0, out, headerBytes.size, ctAndTag.size)
        }
    }

    fun openFrame(encKey: ByteArray, raw: ByteArray): DecryptedFrame {
        require(encKey.size == KEY_LEN) { "encKey must be 32 bytes" }
        require(raw.size >= SyncProtocol.MIN_FRAME_LEN) { "Frame shorter than 70 bytes" }
        require(raw.size <= SyncProtocol.MAX_FRAME_LEN) { "Frame exceeds 12 MB limit" }
        require(raw[0] == SyncProtocol.VERSION) { "Unsupported protocol version: ${raw[0]}" }
        val msgType = SyncProtocol.MsgType.fromByte(raw[1])
            ?: throw IllegalArgumentException("Invalid message type: ${raw[1]}")

        val timestampMs = ByteBuffer.wrap(raw, 2, 8).order(ByteOrder.BIG_ENDIAN).long
        val expectedSha = raw.copyOfRange(10, 42)
        val nonce = raw.copyOfRange(42, 54)
        val aad = raw.copyOfRange(0, SyncProtocol.AAD_LEN)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(encKey, "AES"),
            GCMParameterSpec(SyncProtocol.GCM_TAG_LEN * 8, nonce)
        )
        cipher.updateAAD(aad)
        val plaintext = cipher.doFinal(raw, SyncProtocol.HEADER_LEN, raw.size - SyncProtocol.HEADER_LEN)

        val actualSha = sha256(plaintext)
        if (!MessageDigest.isEqual(actualSha, expectedSha)) {
            throw SecurityException("Post-decrypt SHA-256 integrity mismatch")
        }

        return DecryptedFrame(
            version = raw[0],
            type = msgType,
            timestampMs = timestampMs,
            plaintextSha256 = expectedSha,
            nonce = nonce,
            plaintext = plaintext
        )
    }
}
