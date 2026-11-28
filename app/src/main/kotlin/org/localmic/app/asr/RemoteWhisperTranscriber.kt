package org.localmic.app.asr

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
internal data class OpenAiTranscriptionResponse(
    val text: String = "",
)

/**
 * OpenAI-compatible `/v1/audio/transcriptions` client for LAN/Tailscale Whisper offload
 * (`faster-whisper-server`, `whisper.cpp`, `speaches`, OpenAI API).
 *
 * Enforces a strict `3000ms` timeout by default and transparently falls back to on-device
 * [SherpaOfflineTranscriber] on timeout or unreachable host so zero utterances are lost.
 */
class RemoteWhisperTranscriber(
    private val endpointUrl: String,
    private val apiKey: String = "",
    private val remoteModelName: String = DEFAULT_REMOTE_MODEL,
    private val language: String = "en",
    private val fallbackTranscriber: Transcriber? = null,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    baseClient: OkHttpClient = sharedBaseClient,
) : Transcriber {

    override val modelId: String = "remote:${remoteModelName.trim().ifEmpty { DEFAULT_REMOTE_MODEL }}"

    private val client: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun transcribe(pcm16k: FloatArray): TranscriptResult {
        if (pcm16k.isEmpty()) {
            return TranscriptResult(
                text = "",
                modelId = modelId,
                audioDurationMs = 0L,
                inferenceMs = 0L,
                rtf = 0f,
                usedFallback = false,
            )
        }

        return try {
            transcribeRemoteOnly(pcm16k)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            val fallback = fallbackTranscriber ?: throw err
            fallback.transcribe(pcm16k).copy(usedFallback = true)
        }
    }

    /**
     * Executes only the remote `/v1/audio/transcriptions` call without invoking [fallbackTranscriber].
     * Used directly by `"Send Test Utterance"` diagnostics in `RoutingSettingsScreen`.
     */
    suspend fun transcribeRemoteOnly(pcm16k: FloatArray): TranscriptResult = withContext(Dispatchers.IO) {
        val resolvedUrl = normalizeTranscriptionUrl(endpointUrl)
        val wavBytes = encodePcm16kToWavBytes(pcm16k)
        val effectiveModel = remoteModelName.trim().ifEmpty { DEFAULT_REMOTE_MODEL }

        val formBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "utterance.wav",
                wavBytes.toRequestBody(WAV_MEDIA_TYPE),
            )
            .addFormDataPart("model", effectiveModel)
            .addFormDataPart("response_format", "json")

        if (language.isNotBlank()) {
            formBuilder.addFormDataPart("language", language.trim())
        }

        val requestBuilder = Request.Builder()
            .url(resolvedUrl)
            .post(formBuilder.build())

        if (apiKey.isNotBlank()) {
            val cleanKey = apiKey.trim()
            val headerVal = if (cleanKey.startsWith("Bearer ", ignoreCase = true)) {
                cleanKey
            } else {
                "Bearer $cleanKey"
            }
            requestBuilder.header("Authorization", headerVal)
        }

        val mark = TimeSource.Monotonic.markNow()
        val rawBody = client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Remote ASR HTTP ${response.code}: ${response.message}")
            }
            response.body.string()
        }
        val inferenceMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L)

        val parsedText = parseTranscriptionBody(rawBody)
        val audioDurationMs = ((pcm16k.size * 1000L) / SAMPLE_RATE_HZ).coerceAtLeast(1L)
        val rtf = inferenceMs.toFloat() / audioDurationMs.toFloat()

        TranscriptResult(
            text = parsedText,
            modelId = modelId,
            audioDurationMs = audioDurationMs,
            inferenceMs = inferenceMs,
            rtf = rtf,
            usedFallback = false,
        )
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 3_000L
        const val DEFAULT_REMOTE_MODEL = "whisper-1"
        private const val SAMPLE_RATE_HZ = 16_000L

        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private val responseJson = Json { ignoreUnknownKeys = true }
        private val sharedBaseClient = OkHttpClient()

        fun normalizeTranscriptionUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            require(trimmed.isNotEmpty()) { "Remote ASR endpoint URL is blank" }
            val parsed = trimmed.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid Remote ASR URL: $trimmed")

            val trimmedPath = parsed.encodedPath.trimEnd('/')
            return when (trimmedPath) {
                "" -> parsed.newBuilder().encodedPath("/v1/audio/transcriptions").build().toString()
                "/v1" -> parsed.newBuilder().encodedPath("/v1/audio/transcriptions").build().toString()
                else -> parsed.toString()
            }
        }

        internal fun parseTranscriptionBody(rawBody: String): String {
            val trimmed = rawBody.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.startsWith("{")) {
                val decoded = runCatching {
                    responseJson.decodeFromString<OpenAiTranscriptionResponse>(trimmed).text
                }.getOrNull()
                if (decoded != null) return decoded.trim()
            }
            return trimmed
        }

        fun encodePcm16kToWavBytes(pcm16k: FloatArray): ByteArray {
            val dataBytes = pcm16k.size * 2
            val buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            val byteRate = 16_000 * 1 * 2

            buffer.put('R'.code.toByte())
            buffer.put('I'.code.toByte())
            buffer.put('F'.code.toByte())
            buffer.put('F'.code.toByte())
            buffer.putInt(36 + dataBytes)
            buffer.put('W'.code.toByte())
            buffer.put('A'.code.toByte())
            buffer.put('V'.code.toByte())
            buffer.put('E'.code.toByte())

            buffer.put('f'.code.toByte())
            buffer.put('m'.code.toByte())
            buffer.put('t'.code.toByte())
            buffer.put(' '.code.toByte())
            buffer.putInt(16)
            buffer.putShort(1) // PCM
            buffer.putShort(1) // Mono
            buffer.putInt(16_000)
            buffer.putInt(byteRate)
            buffer.putShort(2) // Block align
            buffer.putShort(16) // Bits per sample

            buffer.put('d'.code.toByte())
            buffer.put('a'.code.toByte())
            buffer.put('t'.code.toByte())
            buffer.put('a'.code.toByte())
            buffer.putInt(dataBytes)

            for (sample in pcm16k) {
                val clamped = sample.coerceIn(-1.0f, 1.0f)
                val pcm16 = (clamped * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(pcm16)
            }
            return buffer.array()
        }
    }
}
