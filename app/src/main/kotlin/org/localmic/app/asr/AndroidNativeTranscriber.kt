package org.localmic.app.asr

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface NativeSpeechAttemptOutcome {
    data class Success(val text: String) : NativeSpeechAttemptOutcome
    data class RecoverableFailure(val errorCode: Int, val reason: String) : NativeSpeechAttemptOutcome
}

interface OnDeviceSpeechSessionDriver {
    fun isOnDeviceRecognitionAvailable(context: Context): Boolean

    /**
     * Invoked strictly on [Dispatchers.Main]. Implementations MUST create, start, and destroy
     * Android [SpeechRecognizer] on the main thread while consuming 16kHz PCM_16BIT from [readPipeFd].
     */
    suspend fun recognizeFromPipeOnMain(
        context: Context,
        readPipeFd: ParcelFileDescriptor,
        languageTag: String,
    ): NativeSpeechAttemptOutcome
}

object RealAndroidOnDeviceSpeechDriver : OnDeviceSpeechSessionDriver {
    override fun isOnDeviceRecognitionAvailable(context: Context): Boolean {
        return SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    }

    override suspend fun recognizeFromPipeOnMain(
        context: Context,
        readPipeFd: ParcelFileDescriptor,
        languageTag: String,
    ): NativeSpeechAttemptOutcome {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "SpeechRecognizer MUST be created, invoked, and destroyed strictly on Dispatchers.Main"
        }

        val outcomeDeferred = CompletableDeferred<NativeSpeechAttemptOutcome>()
        val recognizer = runCatching {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }.getOrElse { err ->
            return NativeSpeechAttemptOutcome.RecoverableFailure(
                errorCode = SpeechRecognizer.ERROR_CLIENT,
                reason = err.message ?: "createOnDeviceSpeechRecognizer threw",
            )
        }

        var latestPartial = ""
        recognizer.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onPartialResults(partialResults: Bundle?) {
                    val candidate = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (candidate.isNotEmpty()) {
                        latestPartial = candidate
                    }
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                        .ifEmpty { latestPartial }
                    outcomeDeferred.complete(NativeSpeechAttemptOutcome.Success(text))
                }

                override fun onError(error: Int) {
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        outcomeDeferred.complete(NativeSpeechAttemptOutcome.Success(latestPartial))
                    } else {
                        outcomeDeferred.complete(
                            NativeSpeechAttemptOutcome.RecoverableFailure(
                                errorCode = error,
                                reason = "SpeechRecognizer error=$error",
                            ),
                        )
                    }
                }
            },
        )

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPipeFd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE_HZ)
        }

        return try {
            recognizer.startListening(intent)
            outcomeDeferred.await()
        } catch (t: Throwable) {
            NativeSpeechAttemptOutcome.RecoverableFailure(
                errorCode = SpeechRecognizer.ERROR_CLIENT,
                reason = t.message ?: "startListening threw",
            )
        } finally {
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
    }

    private const val SAMPLE_RATE_HZ = 16_000
}

/**
 * `BALANCED` mode transcriber using Android 13+ `SpeechRecognizer.createOnDeviceSpeechRecognizer(context)`.
 *
 * Threading & Hardware Mic Contract:
 * 1. Invokes `SpeechRecognizer` strictly on [mainDispatcher] (`Dispatchers.Main`).
 * 2. Streams buffered `16kHz` mono `PCM_16BIT` via `ParcelFileDescriptor.createPipe()` passed to
 *    `RecognizerIntent.EXTRA_AUDIO_SOURCE` so `CaptureForegroundService` never releases `AudioRecord`.
 * 3. Transparently falls back to bundled `Moonshine Tiny` ([fallbackTranscriber]) if
 *    `isOnDeviceRecognitionAvailable()` is `false` or recognizer emits `ERROR_CLIENT`,
 *    `ERROR_RECOGNIZER_BUSY`, or any fatal recognizer failure/timeout.
 */
class AndroidNativeTranscriber(
    context: Context,
    private val fallbackTranscriber: SherpaOfflineTranscriber,
    private val driver: OnDeviceSpeechSessionDriver = RealAndroidOnDeviceSpeechDriver,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val recognitionTimeoutMs: Long = DEFAULT_RECOGNITION_TIMEOUT_MS,
    private val languageTag: String = Locale.US.toLanguageTag(),
    private val clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
) : Transcriber {
    private val appContext = context.applicationContext

    override val modelId: String = MODEL_ANDROID_ON_DEVICE

    override suspend fun transcribe(pcm16k: FloatArray): TranscriptResult {
        if (pcm16k.isEmpty()) {
            return TranscriptResult(
                text = "",
                modelId = modelId,
                audioDurationMs = 0L,
                inferenceMs = 0L,
                rtf = 0.0f,
                usedFallback = false,
            )
        }

        val available = runCatching {
            withContext(mainDispatcher) {
                driver.isOnDeviceRecognitionAvailable(appContext)
            }
        }.getOrDefault(false)

        if (!available) {
            return fallbackTranscriber.transcribeAsFallback(pcm16k)
        }

        val audioDurationMs = ((pcm16k.size * 1000L) / SAMPLE_RATE_HZ).coerceAtLeast(1L)
        val startedMs = clockElapsedMs()

        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]

        val writerScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val writerJob = writerScope.launch {
            streamFloatPcm16kToPipe(pcm16k, writeFd)
        }

        val attemptOutcome = try {
            withContext(mainDispatcher) {
                withTimeoutOrNull(recognitionTimeoutMs) {
                    driver.recognizeFromPipeOnMain(
                        context = appContext,
                        readPipeFd = readFd,
                        languageTag = languageTag,
                    )
                } ?: NativeSpeechAttemptOutcome.RecoverableFailure(
                    errorCode = SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    reason = "On-device SpeechRecognizer timed out after ${recognitionTimeoutMs}ms",
                )
            }
        } finally {
            writerJob.cancel()
            runCatching { writeFd.close() }
            runCatching { readFd.close() }
        }

        return when (attemptOutcome) {
            is NativeSpeechAttemptOutcome.Success -> {
                val inferenceMs = (clockElapsedMs() - startedMs).coerceAtLeast(1L)
                TranscriptResult(
                    text = attemptOutcome.text,
                    modelId = modelId,
                    audioDurationMs = audioDurationMs,
                    inferenceMs = inferenceMs,
                    rtf = inferenceMs.toFloat() / audioDurationMs.toFloat(),
                    usedFallback = false,
                )
            }

            is NativeSpeechAttemptOutcome.RecoverableFailure -> {
                fallbackTranscriber.transcribeAsFallback(pcm16k)
            }
        }
    }

    companion object {
        const val MODEL_ANDROID_ON_DEVICE = "android-on-device-asr"
        const val SAMPLE_RATE_HZ = 16_000
        const val DEFAULT_RECOGNITION_TIMEOUT_MS = 15_000L
        private const val PIPE_CHUNK_SAMPLES = 2_048

        internal fun streamFloatPcm16kToPipe(
            pcm16k: FloatArray,
            writeFd: ParcelFileDescriptor,
        ) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { output ->
                    val byteBuffer = ByteBuffer
                        .allocate(PIPE_CHUNK_SAMPLES * 2)
                        .order(ByteOrder.LITTLE_ENDIAN)
                    var offset = 0
                    while (offset < pcm16k.size) {
                        byteBuffer.clear()
                        val end = minOf(offset + PIPE_CHUNK_SAMPLES, pcm16k.size)
                        for (i in offset until end) {
                            val clamped = pcm16k[i].let { if (it.isFinite()) it.coerceIn(-1.0f, 1.0f) else 0.0f }
                            val pcmShort = (clamped * 32767.0f).roundToInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                .toShort()
                            byteBuffer.putShort(pcmShort)
                        }
                        output.write(byteBuffer.array(), 0, byteBuffer.position())
                        offset = end
                    }
                    output.flush()
                }
            }
        }
    }
}
