/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Pure-Kotlin audio & routing utilities for offline/private ASR.
 * Zero Android framework dependencies so JVM unit tests verify WAV framing, RMS, and routing.
 */
object VoiceAudioCodec {

    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val MAX_RECORDING_BYTES = SAMPLE_RATE * CHANNELS * (BITS_PER_SAMPLE / 8) * 60 // 60s cap

    enum class AsrRoute {
        OFFLINE_SHERPA,
        PRIVATE_HTTPS
    }

    fun resolveAsrRoute(usePrivateAsr: Boolean, privateAsrUrl: String): AsrRoute {
        return if (usePrivateAsr && privateAsrUrl.trim().isNotEmpty()) {
            AsrRoute.PRIVATE_HTTPS
        } else {
            AsrRoute.OFFLINE_SHERPA
        }
    }

    fun isValidPrivateHttpsUrl(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("https://", ignoreCase = true) && trimmed.length > "https://".length
    }

    fun encodeWavPcm16Mono16k(pcmBytes: ByteArray): ByteArray {
        val dataLen = pcmBytes.size
        val byteRate = SAMPLE_RATE * CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = CHANNELS * (BITS_PER_SAMPLE / 8)
        val out = ByteArray(44 + dataLen)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF chunk descriptor
        out[0] = 'R'.code.toByte()
        out[1] = 'I'.code.toByte()
        out[2] = 'F'.code.toByte()
        out[3] = 'F'.code.toByte()
        buf.putInt(4, 36 + dataLen)
        out[8] = 'W'.code.toByte()
        out[9] = 'A'.code.toByte()
        out[10] = 'V'.code.toByte()
        out[11] = 'E'.code.toByte()

        // fmt sub-chunk
        out[12] = 'f'.code.toByte()
        out[13] = 'm'.code.toByte()
        out[14] = 't'.code.toByte()
        out[15] = ' '.code.toByte()
        buf.putInt(16, 16) // PCM subchunk size
        buf.putShort(20, 1) // AudioFormat = 1 (PCM)
        buf.putShort(22, CHANNELS.toShort())
        buf.putInt(24, SAMPLE_RATE)
        buf.putInt(28, byteRate)
        buf.putShort(32, blockAlign.toShort())
        buf.putShort(34, BITS_PER_SAMPLE.toShort())

        // data sub-chunk
        out[36] = 'd'.code.toByte()
        out[37] = 'a'.code.toByte()
        out[38] = 't'.code.toByte()
        out[39] = 'a'.code.toByte()
        buf.putInt(40, dataLen)

        if (dataLen > 0) {
            System.arraycopy(pcmBytes, 0, out, 44, dataLen)
        }
        return out
    }

    fun pcm16BytesToFloatArray(pcmBytes: ByteArray): FloatArray {
        val sampleCount = pcmBytes.size / 2
        val floats = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            floats[i] = sample / 32768.0f
        }
        return floats
    }

    fun computeRmsNormalized(samples: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        val n = count.coerceAtMost(samples.size)
        var sumSq = 0.0
        for (i in 0 until n) {
            val s = samples[i].toDouble() / 32768.0
            sumSq += s * s
        }
        val rms = sqrt(sumSq / n)
        // Boost slightly so typical speech fills [0.1..1.0] cleanly
        return (rms * 3.5).toFloat().coerceIn(0f, 1f)
    }

    fun computePcm16BytesRmsNormalized(pcmBytes: ByteArray): Float {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            val s = sample.toDouble() / 32768.0
            sumSq += s * s
        }
        val rms = sqrt(sumSq / sampleCount)
        return (rms * 3.5).toFloat().coerceIn(0f, 1f)
    }
}
