/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import timber.log.Timber
import java.io.ByteArrayOutputStream

/**
 * Coordinates 16 kHz mono 16-bit PCM [AudioRecord] capture, real-time RMS metering,
 * and offline-first transcription via [SherpaOnnxEngine] (or optional [PrivateHttpsAsrClient]).
 */
class VoiceInputManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val voicePrefs = AppPrefs.getInstance().voice

    @Volatile
    var isRecording: Boolean = false
        private set

    private var recordJob: Job? = null
    private var transcribeJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private val pcmBuffer = ByteArrayOutputStream()
    private val bufferLock = Any()

    fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startRecording(
        onStarted: () -> Unit,
        onRms: (Float) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (isRecording) return true
        if (!hasRecordPermission()) {
            onError(context.getString(R.string.voice_permission_required))
            return false
        }

        val usePrivate = voicePrefs.usePrivateAsr.getValue()
        val privateUrl = voicePrefs.privateAsrUrl.getValue()
        val route = VoiceAudioCodec.resolveAsrRoute(usePrivate, privateUrl)
        if (route == VoiceAudioCodec.AsrRoute.OFFLINE_SHERPA) {
            val status = SherpaOnnxEngine.inspectModelStatus(context)
            if (status is SherpaOnnxEngine.ModelStatus.Missing) {
                onError(status.message)
                return false
            }
        } else if (!VoiceAudioCodec.isValidPrivateHttpsUrl(privateUrl)) {
            onError(context.getString(R.string.voice_private_url_invalid))
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            VoiceAudioCodec.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val recorder = try {
            @Suppress("MissingPermission")
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                VoiceAudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Exception) {
            Timber.w(e, "Failed to construct AudioRecord")
            onError("无法启动麦克风录音：${e.message ?: "AudioRecord 初始化失败"}")
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            onError("麦克风初始化失败，请检查系统录音权限。")
            return false
        }

        synchronized(bufferLock) {
            pcmBuffer.reset()
        }
        audioRecord = recorder
        isRecording = true
        onStarted()

        recordJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(1600) // 50ms at 16kHz 16-bit mono
            try {
                recorder.startRecording()
                while (isActive && isRecording) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        val reachedCap: Boolean
                        synchronized(bufferLock) {
                            if (pcmBuffer.size() + read <= VoiceAudioCodec.MAX_RECORDING_BYTES) {
                                pcmBuffer.write(chunk, 0, read)
                                reachedCap = false
                            } else {
                                reachedCap = true
                            }
                        }
                        val rms = VoiceAudioCodec.computePcm16BytesRmsNormalized(
                            if (read == chunk.size) chunk else chunk.copyOf(read)
                        )
                        withContext(Dispatchers.Main) {
                            if (isRecording) onRms(rms)
                        }
                        if (reachedCap) break
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "AudioRecord loop error")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
        return true
    }

    fun stopAndTranscribe(
        onTranscribing: (isPrivateHttps: Boolean) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isRecording) return
        isRecording = false
        val job = recordJob
        recordJob = null
        val rec = audioRecord
        audioRecord = null

        val usePrivate = voicePrefs.usePrivateAsr.getValue()
        val privateUrl = voicePrefs.privateAsrUrl.getValue()
        val route = VoiceAudioCodec.resolveAsrRoute(usePrivate, privateUrl)
        onTranscribing(route == VoiceAudioCodec.AsrRoute.PRIVATE_HTTPS)

        transcribeJob?.cancel()
        transcribeJob = scope.launch {
            runCatching { rec?.stop() }
            job?.join()
            val pcmBytes = synchronized(bufferLock) {
                val data = pcmBuffer.toByteArray()
                pcmBuffer.reset()
                data
            }

            val result = when (route) {
                VoiceAudioCodec.AsrRoute.PRIVATE_HTTPS -> {
                    PrivateHttpsAsrClient.transcribe(privateUrl, pcmBytes)
                }
                VoiceAudioCodec.AsrRoute.OFFLINE_SHERPA -> {
                    SherpaOnnxEngine.transcribe(context, pcmBytes)
                }
            }
            result.fold(
                onSuccess = { text -> onResult(text) },
                onFailure = { err -> onError(err.message ?: "语音识别失败") }
            )
        }
    }

    fun cancelRecording() {
        val wasRecording = isRecording
        isRecording = false
        recordJob?.cancel()
        recordJob = null
        transcribeJob?.cancel()
        transcribeJob = null
        audioRecord?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        audioRecord = null
        if (wasRecording) {
            synchronized(bufferLock) {
                pcmBuffer.reset()
            }
        }
    }
}
