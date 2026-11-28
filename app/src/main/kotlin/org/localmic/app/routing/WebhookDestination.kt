package org.localmic.app.routing

import android.os.Build
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

sealed interface DestinationDeliveryResult {
    data class Delivered(val detail: String = "OK") : DestinationDeliveryResult

    data class RetryableFailure(
        val reason: String,
        val httpCode: Int? = null,
    ) : DestinationDeliveryResult

    data class PermanentFailure(
        val reason: String,
        val httpCode: Int? = null,
    ) : DestinationDeliveryResult
}

@Serializable
data class CaptureWebhookEngineInfo(
    val mode: String,
    val model: String,
    val rtf: Float,
)

/**
 * Standard outbound `localmic.capture.v1` JSON webhook payload.
 */
@Serializable
data class CaptureWebhookEnvelope(
    val schema: String = SCHEMA_V1,
    @SerialName("utterance_id") val utteranceId: String,
    @SerialName("captured_at") val capturedAt: String,
    @SerialName("duration_ms") val durationMs: Long,
    val text: String,
    @SerialName("routed_body") val routedBody: String,
    @SerialName("prefix_tag") val prefixTag: String? = null,
    val engine: CaptureWebhookEngineInfo,
    val device: String = defaultDeviceLabel(),
) {
    companion object {
        const val SCHEMA_V1 = "localmic.capture.v1"

        fun formatCapturedAtIsoUtc(epochMs: Long): String {
            return Instant.ofEpochMilli(epochMs).toString()
        }

        fun defaultDeviceLabel(): String {
            val model = Build.MODEL?.trim().orEmpty()
            if (model.isNotEmpty() && model != "robolectric") return model
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            return listOf(manufacturer, model)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .ifEmpty { "Android" }
        }
    }
}

/**
 * Dispatches `localmic.capture.v1` JSON envelopes and optional multipart audio chunks
 * to user-configured webhooks (Zapier, Make, n8n, Slack, Discord, or LAN/Tailscale servers)
 * with idempotency headers.
 */
class WebhookDestination(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {

    fun encodeEnvelopeJson(envelope: CaptureWebhookEnvelope): String {
        return webhookJson.encodeToString(envelope)
    }

    suspend fun sendJson(
        jobId: String,
        targetUrl: String,
        envelope: CaptureWebhookEnvelope,
        authToken: String = "",
    ): DestinationDeliveryResult = withContext(Dispatchers.IO) {
        val parsedUrl = targetUrl.trim().toHttpUrlOrNull()
            ?: return@withContext DestinationDeliveryResult.PermanentFailure(
                reason = "Invalid webhook URL: $targetUrl",
            )

        val jsonBody = encodeEnvelopeJson(envelope)
        val requestBuilder = Request.Builder()
            .url(parsedUrl)
            .header(HEADER_IDEMPOTENCY_KEY, envelope.utteranceId)
            .header(HEADER_UTTERANCE_ID, envelope.utteranceId)
            .header(HEADER_JOB_ID, jobId)
            .header(HEADER_SCHEMA, CaptureWebhookEnvelope.SCHEMA_V1)
            .header("User-Agent", USER_AGENT)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))

        if (authToken.isNotBlank()) {
            requestBuilder.header("Authorization", formatAuthorizationHeader(authToken))
        }

        executeRequest(requestBuilder.build())
    }

    suspend fun sendMultipart(
        jobId: String,
        targetUrl: String,
        envelope: CaptureWebhookEnvelope,
        audioFile: File?,
        authToken: String = "",
    ): DestinationDeliveryResult = withContext(Dispatchers.IO) {
        val parsedUrl = targetUrl.trim().toHttpUrlOrNull()
            ?: return@withContext DestinationDeliveryResult.PermanentFailure(
                reason = "Invalid webhook URL: $targetUrl",
            )

        val validAudioFile = audioFile?.takeIf { it.isFile && it.length() > 0L }
        val jsonBody = encodeEnvelopeJson(envelope)

        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "payload_json",
                null,
                jsonBody.toRequestBody(JSON_MEDIA_TYPE),
            )
            .addFormDataPart("utterance_id", envelope.utteranceId)

        if (validAudioFile != null) {
            val audioMime = when (validAudioFile.extension.lowercase()) {
                "wav" -> AUDIO_WAV_MEDIA_TYPE
                else -> AUDIO_OGG_MEDIA_TYPE
            }
            multipartBuilder.addFormDataPart(
                "audio",
                validAudioFile.name,
                validAudioFile.asRequestBody(audioMime),
            )
        }

        val requestBuilder = Request.Builder()
            .url(parsedUrl)
            .header(HEADER_IDEMPOTENCY_KEY, envelope.utteranceId)
            .header(HEADER_UTTERANCE_ID, envelope.utteranceId)
            .header(HEADER_JOB_ID, jobId)
            .header(HEADER_SCHEMA, CaptureWebhookEnvelope.SCHEMA_V1)
            .header("User-Agent", USER_AGENT)
            .post(multipartBuilder.build())

        if (authToken.isNotBlank()) {
            requestBuilder.header("Authorization", formatAuthorizationHeader(authToken))
        }

        executeRequest(requestBuilder.build())
    }

    private fun executeRequest(request: Request): DestinationDeliveryResult {
        return try {
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                when {
                    code in 200..299 -> DestinationDeliveryResult.Delivered("HTTP $code")
                    code == 408 || code == 425 || code == 429 || code in 500..599 -> {
                        DestinationDeliveryResult.RetryableFailure(
                            reason = "HTTP $code ${response.message}".trim(),
                            httpCode = code,
                        )
                    }

                    else -> DestinationDeliveryResult.PermanentFailure(
                        reason = "HTTP $code ${response.message}".trim(),
                        httpCode = code,
                    )
                }
            }
        } catch (ioe: IOException) {
            DestinationDeliveryResult.RetryableFailure(
                reason = "${ioe.javaClass.simpleName}: ${ioe.message ?: "network unreachable"}",
            )
        } catch (err: Throwable) {
            DestinationDeliveryResult.PermanentFailure(
                reason = "${err.javaClass.simpleName}: ${err.message ?: "unexpected error"}",
            )
        }
    }

    private fun formatAuthorizationHeader(rawToken: String): String {
        val trimmed = rawToken.trim()
        return if (trimmed.startsWith("Bearer ", ignoreCase = true) ||
            trimmed.startsWith("Basic ", ignoreCase = true)
        ) {
            trimmed
        } else {
            "Bearer $trimmed"
        }
    }

    companion object {
        const val HEADER_IDEMPOTENCY_KEY = "Idempotency-Key"
        const val HEADER_UTTERANCE_ID = "X-LocalMic-Utterance-Id"
        const val HEADER_JOB_ID = "X-LocalMic-Job-Id"
        const val HEADER_SCHEMA = "X-LocalMic-Schema"
        private const val USER_AGENT = "LocalMic/0.1.0 (org.localmic.app)"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val AUDIO_OGG_MEDIA_TYPE = "audio/ogg".toMediaType()
        private val AUDIO_WAV_MEDIA_TYPE = "audio/wav".toMediaType()

        val webhookJson: Json = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = true
        }

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(8_000L, TimeUnit.MILLISECONDS)
                .writeTimeout(15_000L, TimeUnit.MILLISECONDS)
                .readTimeout(15_000L, TimeUnit.MILLISECONDS)
                .callTimeout(20_000L, TimeUnit.MILLISECONDS)
                .build()
        }
    }
}
