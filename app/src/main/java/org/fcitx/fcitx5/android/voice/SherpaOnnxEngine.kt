/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * 100% offline Sherpa-ONNX ASR engine supporting SenseVoice and Paraformer int8 models
 * stored under `<externalFilesDir>/models/asr/`.
 */
object SherpaOnnxEngine {

    enum class ModelKind {
        SenseVoice,
        Paraformer
    }

    sealed class ModelStatus {
        data class Ready(
            val kind: ModelKind,
            val modelDir: File,
            val modelFile: File,
            val tokensFile: File
        ) : ModelStatus()

        data class Missing(
            val expectedRootDir: File,
            val message: String
        ) : ModelStatus()
    }

    private val mutex = Mutex()
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelPath: String? = null

    fun getAsrModelsRoot(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "models/asr").also {
            if (!it.exists()) it.mkdirs()
        }
    }

    fun inspectModelStatus(context: Context): ModelStatus {
        val root = getAsrModelsRoot(context)
        val candidateDirs = buildList {
            add(root)
            root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.let(::addAll)
        }

        for (dir in candidateDirs) {
            val tokens = File(dir, "tokens.txt")
            if (!tokens.exists() || !tokens.isFile) continue
            val modelFile = File(dir, "model.int8.onnx").takeIf { it.exists() && it.isFile }
                ?: File(dir, "model.onnx").takeIf { it.exists() && it.isFile }
                ?: continue
            val kind = if (dir.name.contains("paraformer", ignoreCase = true)) {
                ModelKind.Paraformer
            } else {
                ModelKind.SenseVoice
            }
            return ModelStatus.Ready(kind, dir, modelFile, tokens)
        }

        return ModelStatus.Missing(
            expectedRootDir = root,
            message = "未检测到离线语音模型，请将 SenseVoice 或 Paraformer 的 model.int8.onnx 与 tokens.txt 放入：${root.absolutePath}"
        )
    }

    suspend fun transcribe(context: Context, pcmBytes: ByteArray): Result<String> =
        withContext(Dispatchers.Default) {
            if (pcmBytes.size < 3200) { // < 100 ms of 16kHz 16-bit mono
                return@withContext Result.success("")
            }
            val status = inspectModelStatus(context)
            if (status is ModelStatus.Missing) {
                return@withContext Result.failure(IllegalStateException(status.message))
            }
            val ready = status as ModelStatus.Ready

            mutex.withLock {
                try {
                    val rec = ensureRecognizerLocked(ready)
                    val samples = VoiceAudioCodec.pcm16BytesToFloatArray(pcmBytes)
                    val stream = rec.createStream()
                    try {
                        stream.acceptWaveform(samples, VoiceAudioCodec.SAMPLE_RATE)
                        rec.decode(stream)
                        val result = rec.getResult(stream)
                        Result.success(result.text.trim())
                    } finally {
                        stream.release()
                    }
                } catch (e: Throwable) {
                    Timber.w(e, "Sherpa-ONNX offline transcription failed")
                    Result.failure(e)
                }
            }
        }

    private fun ensureRecognizerLocked(ready: ModelStatus.Ready): OfflineRecognizer {
        val current = recognizer
        if (current != null && loadedModelPath == ready.modelFile.absolutePath) {
            return current
        }
        current?.release()
        recognizer = null
        loadedModelPath = null

        val featConfig = FeatureConfig().apply {
            sampleRate = VoiceAudioCodec.SAMPLE_RATE
            featureDim = 80
        }

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val modelConfig = OfflineModelConfig().apply {
            tokens = ready.tokensFile.absolutePath
            numThreads = threads
            provider = "cpu"
            debug = false
            when (ready.kind) {
                ModelKind.SenseVoice -> {
                    senseVoice = OfflineSenseVoiceModelConfig().apply {
                        model = ready.modelFile.absolutePath
                        language = "auto"
                        useInverseTextNormalization = true
                    }
                }
                ModelKind.Paraformer -> {
                    paraformer = OfflineParaformerModelConfig().apply {
                        model = ready.modelFile.absolutePath
                    }
                }
            }
        }

        val config = OfflineRecognizerConfig().apply {
            this.featConfig = featConfig
            this.modelConfig = modelConfig
            decodingMethod = "greedy_search"
        }

        return OfflineRecognizer(null, config).also {
            recognizer = it
            loadedModelPath = ready.modelFile.absolutePath
        }
    }

    suspend fun release() {
        mutex.withLock {
            recognizer?.release()
            recognizer = null
            loadedModelPath = null
        }
    }
}
