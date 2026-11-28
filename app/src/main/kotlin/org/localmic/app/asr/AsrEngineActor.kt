package org.localmic.app.asr

import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface SherpaModelSpec {
    val modelId: String
    val numThreads: Int

    data class Moonshine(
        override val modelId: String,
        val preprocessorPath: String,
        val encoderPath: String,
        val uncachedDecoderPath: String,
        val cachedDecoderPath: String,
        val tokensPath: String,
        override val numThreads: Int = ModelManager.DEFAULT_ASR_THREADS,
    ) : SherpaModelSpec

    data class NemoTransducer(
        override val modelId: String,
        val encoderPath: String,
        val decoderPath: String,
        val joinerPath: String,
        val tokensPath: String,
        override val numThreads: Int = ModelManager.DEFAULT_ASR_THREADS,
    ) : SherpaModelSpec

    fun toOfflineRecognizerConfig(): OfflineRecognizerConfig {
        val modelConfig = when (this) {
            is Moonshine -> OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    preprocessor = preprocessorPath,
                    encoder = encoderPath,
                    uncachedDecoder = uncachedDecoderPath,
                    cachedDecoder = cachedDecoderPath,
                ),
                tokens = tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "moonshine",
            )

            is NemoTransducer -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = encoderPath,
                    decoder = decoderPath,
                    joiner = joinerPath,
                ),
                tokens = tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "nemo_transducer",
            )
        }
        return OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
    }
}

interface NativeVadSession : Closeable {
    fun computeProbability(window512: FloatArray): Float
    fun reset()
    override fun close()
}

interface NativeOfflineRecognizerSession : Closeable {
    val modelSpec: SherpaModelSpec
    fun decodeWaveform(pcm16k: FloatArray, sampleRateHz: Int): String
    override fun close()
}

interface SherpaNativeBackend {
    fun createVad(modelPath: String, threshold: Float, windowSize: Int, sampleRateHz: Int): NativeVadSession
    fun createRecognizer(spec: SherpaModelSpec): NativeOfflineRecognizerSession
}

object RealSherpaNativeBackend : SherpaNativeBackend {
    override fun createVad(
        modelPath: String,
        threshold: Float,
        windowSize: Int,
        sampleRateHz: Int,
    ): NativeVadSession {
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelPath,
                threshold = threshold,
                minSilenceDuration = 0.25f,
                minSpeechDuration = 0.25f,
                windowSize = windowSize,
            ),
            sampleRate = sampleRateHz,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        val vad = Vad(assetManager = null, config = config)
        return object : NativeVadSession {
            private var released = false

            override fun computeProbability(window512: FloatArray): Float {
                check(!released) { "NativeVadSession already released" }
                return vad.compute(window512)
            }

            override fun reset() {
                if (!released) {
                    vad.reset()
                }
            }

            override fun close() {
                if (!released) {
                    released = true
                    vad.release()
                }
            }
        }
    }

    override fun createRecognizer(spec: SherpaModelSpec): NativeOfflineRecognizerSession {
        val recognizer = OfflineRecognizer(
            assetManager = null,
            config = spec.toOfflineRecognizerConfig(),
        )
        return object : NativeOfflineRecognizerSession {
            private var released = false
            override val modelSpec: SherpaModelSpec = spec

            override fun decodeWaveform(pcm16k: FloatArray, sampleRateHz: Int): String {
                check(!released) { "NativeOfflineRecognizerSession already released" }
                val stream = recognizer.createStream()
                try {
                    stream.acceptWaveform(pcm16k, sampleRateHz)
                    recognizer.decode(stream)
                    return recognizer.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }
            }

            override fun close() {
                if (!released) {
                    released = true
                    recognizer.release()
                }
            }
        }
    }
}

/**
 * Single-thread JNI confinement guard (`Dispatchers.Default.limitedParallelism(1)` + `Mutex`).
 * Guarantees `Vad` and `OfflineRecognizer` native pointers are never accessed concurrently
 * and `.release()` only executes after any in-flight `compute`/`acceptWaveform`/`decode` completes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AsrEngineActor(
    private val backend: SherpaNativeBackend = RealSherpaNativeBackend,
    private val singleThreadDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val mutex = Mutex()

    private var isShutDown = false
    private var activeVadPath: String? = null
    private var activeVadSession: NativeVadSession? = null
    private var activeRecognizerSession: NativeOfflineRecognizerSession? = null

    suspend fun initializeVad(
        sileroModelPath: String,
        threshold: Float = DEFAULT_VAD_THRESHOLD,
        windowSize: Int = VAD_WINDOW_SAMPLES,
    ) = withNativeGuard {
        check(!isShutDown) { "AsrEngineActor has been shut down" }
        if (activeVadSession != null && activeVadPath == sileroModelPath) {
            return@withNativeGuard
        }
        activeVadSession?.close()
        activeVadSession = null
        activeVadPath = null

        activeVadSession = backend.createVad(
            modelPath = sileroModelPath,
            threshold = threshold,
            windowSize = windowSize,
            sampleRateHz = SAMPLE_RATE_HZ,
        )
        activeVadPath = sileroModelPath
    }

    suspend fun computeVadProbability(window512: FloatArray): Float = withNativeGuard {
        check(!isShutDown) { "AsrEngineActor has been shut down" }
        require(window512.size == VAD_WINDOW_SAMPLES) {
            "Silero VAD expects $VAD_WINDOW_SAMPLES-sample window, got ${window512.size}"
        }
        val session = requireNotNull(activeVadSession) {
            "Silero VAD session not initialized. Call initializeVad() first."
        }
        val safeWindow = normalizeCopyIfOutOfRange(window512)
        session.computeProbability(safeWindow).coerceIn(0.0f, 1.0f)
    }

    suspend fun resetVadState() = withNativeGuard {
        if (!isShutDown) {
            activeVadSession?.reset()
        }
    }

    suspend fun loadModel(spec: SherpaModelSpec) = withNativeGuard {
        check(!isShutDown) { "AsrEngineActor has been shut down" }
        val existing = activeRecognizerSession
        if (existing != null && existing.modelSpec == spec) {
            return@withNativeGuard
        }
        // Release old native instance strictly inside mutex AFTER any in-flight decode completes
        existing?.close()
        activeRecognizerSession = null
        activeRecognizerSession = backend.createRecognizer(spec)
    }

    suspend fun transcribeWithModel(
        spec: SherpaModelSpec,
        pcm16k: FloatArray,
        usedFallback: Boolean = false,
    ): TranscriptResult = withNativeGuard {
        check(!isShutDown) { "AsrEngineActor has been shut down" }
        val existing = activeRecognizerSession
        val session = if (existing != null && existing.modelSpec == spec) {
            existing
        } else {
            existing?.close()
            activeRecognizerSession = null
            backend.createRecognizer(spec).also { activeRecognizerSession = it }
        }
        decodeInternalLocked(session, pcm16k, usedFallback)
    }

    suspend fun transcribeLoaded(
        pcm16k: FloatArray,
        usedFallback: Boolean = false,
    ): TranscriptResult = withNativeGuard {
        check(!isShutDown) { "AsrEngineActor has been shut down" }
        val session = requireNotNull(activeRecognizerSession) {
            "OfflineRecognizer model not loaded. Call loadModel() or transcribeWithModel() first."
        }
        decodeInternalLocked(session, pcm16k, usedFallback)
    }

    suspend fun releaseRecognizer() = withNativeGuard {
        activeRecognizerSession?.close()
        activeRecognizerSession = null
    }

    suspend fun releaseAll() = withNativeGuard {
        activeRecognizerSession?.close()
        activeRecognizerSession = null
        activeVadSession?.close()
        activeVadSession = null
        activeVadPath = null
    }

    suspend fun shutdown() = withNativeGuard {
        isShutDown = true
        activeRecognizerSession?.close()
        activeRecognizerSession = null
        activeVadSession?.close()
        activeVadSession = null
        activeVadPath = null
    }

    suspend fun activeModelId(): String? = withNativeGuard {
        activeRecognizerSession?.modelSpec?.modelId
    }

    private fun decodeInternalLocked(
        session: NativeOfflineRecognizerSession,
        pcm16k: FloatArray,
        usedFallback: Boolean,
    ): TranscriptResult {
        val audioDurationMs = ((pcm16k.size * 1000L) / SAMPLE_RATE_HZ).coerceAtLeast(1L)
        if (pcm16k.isEmpty()) {
            return TranscriptResult(
                text = "",
                modelId = session.modelSpec.modelId,
                audioDurationMs = 0L,
                inferenceMs = 0L,
                rtf = 0.0f,
                usedFallback = usedFallback,
            )
        }
        val normalizedPcm = normalizeCopyIfOutOfRange(pcm16k)
        val startedMs = clockElapsedMs()
        val text = session.decodeWaveform(normalizedPcm, SAMPLE_RATE_HZ)
        val inferenceMs = (clockElapsedMs() - startedMs).coerceAtLeast(1L)
        val rtf = inferenceMs.toFloat() / audioDurationMs.toFloat()
        return TranscriptResult(
            text = text,
            modelId = session.modelSpec.modelId,
            audioDurationMs = audioDurationMs,
            inferenceMs = inferenceMs,
            rtf = rtf,
            usedFallback = usedFallback,
        )
    }

    private fun normalizeCopyIfOutOfRange(samples: FloatArray): FloatArray {
        var needsClamp = false
        for (v in samples) {
            if (!v.isFinite() || v < -1.0f || v > 1.0f) {
                needsClamp = true
                break
            }
        }
        if (!needsClamp) return samples
        return FloatArray(samples.size) { idx ->
            val v = samples[idx]
            if (!v.isFinite()) 0.0f else v.coerceIn(-1.0f, 1.0f)
        }
    }

    private suspend inline fun <T> withNativeGuard(crossinline block: () -> T): T {
        return mutex.withLock {
            withContext(singleThreadDispatcher) {
                block()
            }
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val VAD_WINDOW_SAMPLES = 512
        const val DEFAULT_VAD_THRESHOLD = 0.50f
    }
}
