/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Optional user-configured self-hosted HTTPS ASR client.
 *
 * Strictly invoked ONLY when `AppPrefs.voice.usePrivateAsr` is explicitly enabled
 * and a valid `https://` endpoint URL is provided. Never calls any commercial cloud API.
 */
object PrivateHttpsAsrClient {

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun transcribe(endpointUrl: String, pcmBytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            val url = endpointUrl.trim()
            if (!VoiceAudioCodec.isValidPrivateHttpsUrl(url)) {
                return@withContext Result.failure(
                    IllegalArgumentException("私有语音识别地址必须以 https:// 开头")
                )
            }
            if (pcmBytes.size < 3200) {
                return@withContext Result.success("")
            }

            try {
                val wav = VoiceAudioCodec.encodeWavPcm16Mono16k(pcmBytes)
                val body = wav.toRequestBody("audio/wav".toMediaType())
                val request = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()

                client.newCall(request).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(
                            IllegalStateException("私有 ASR 服务返回 HTTP ${resp.code}")
                        )
                    }
                    val parsed = extractTranscript(respText)
                    Result.success(parsed)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    internal fun extractTranscript(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("{")) {
            runCatching {
                val obj = json.parseToJsonElement(trimmed).jsonObject
                obj["text"]?.jsonPrimitive?.content?.trim()?.let { return it }
                obj["transcript"]?.jsonPrimitive?.content?.trim()?.let { return it }
            }
        }
        return trimmed
    }
}
