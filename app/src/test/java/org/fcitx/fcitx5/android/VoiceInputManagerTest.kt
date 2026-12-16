/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.voice.PrivateHttpsAsrClient
import org.fcitx.fcitx5.android.voice.VoiceAudioCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceInputManagerTest {

    @Test
    fun wavEncoderProducesValid44BytePcm16Mono16kHeader() {
        val pcm = byteArrayOf(0x00, 0x00, 0x10, 0x00, 0xFF.toByte(), 0x7F.toByte(), 0x00, 0x80.toByte())
        val wav = VoiceAudioCodec.encodeWavPcm16Mono16k(pcm)
        assertEquals(44 + pcm.size, wav.size)

        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16000, buf.getInt(24)) // Sample rate
        assertEquals(32000, buf.getInt(28)) // Byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // Block align
        assertEquals(16.toShort(), buf.getShort(34)) // Bits per sample
        assertEquals(pcm.size, buf.getInt(40))
    }

    @Test
    fun pcm16ConversionAndRmsAreAccurate() {
        val silence = ByteArray(100)
        assertEquals(0f, VoiceAudioCodec.computePcm16BytesRmsNormalized(silence), 1e-6f)

        val pcm = byteArrayOf(
            0x00, 0x40, // +16384 -> +0.5
            0x00, 0xC0.toByte() // -16384 -> -0.5
        )
        val floats = VoiceAudioCodec.pcm16BytesToFloatArray(pcm)
        assertEquals(2, floats.size)
        assertEquals(0.5f, floats[0], 1e-4f)
        assertEquals(-0.5f, floats[1], 1e-4f)

        val rms = VoiceAudioCodec.computePcm16BytesRmsNormalized(pcm)
        assertTrue("Expected positive normalized RMS", rms > 0.5f && rms <= 1.0f)
    }

    @Test
    fun routingEnforcesOfflineSherpaUnlessPrivateAsrExplicitlyEnabled() {
        assertEquals(
            VoiceAudioCodec.AsrRoute.OFFLINE_SHERPA,
            VoiceAudioCodec.resolveAsrRoute(usePrivateAsr = false, privateAsrUrl = "https://asr.example.com/v1")
        )
        assertEquals(
            VoiceAudioCodec.AsrRoute.OFFLINE_SHERPA,
            VoiceAudioCodec.resolveAsrRoute(usePrivateAsr = true, privateAsrUrl = "   ")
        )
        assertEquals(
            VoiceAudioCodec.AsrRoute.PRIVATE_HTTPS,
            VoiceAudioCodec.resolveAsrRoute(usePrivateAsr = true, privateAsrUrl = "https://asr.example.com/v1")
        )

        assertFalse(VoiceAudioCodec.isValidPrivateHttpsUrl("http://asr.example.com/v1"))
        assertFalse(VoiceAudioCodec.isValidPrivateHttpsUrl(""))
        assertTrue(VoiceAudioCodec.isValidPrivateHttpsUrl("https://asr.example.com/v1"))
    }

    @Test
    fun privateAsrResponseParserHandlesJsonAndPlainText() {
        assertEquals("你好世界", PrivateHttpsAsrClient.extractTranscript("""{"text":" 你好世界 "}"""))
        assertEquals("hello", PrivateHttpsAsrClient.extractTranscript("""{"transcript":"hello"}"""))
        assertEquals("纯文本结果", PrivateHttpsAsrClient.extractTranscript("  纯文本结果  "))
    }
}
