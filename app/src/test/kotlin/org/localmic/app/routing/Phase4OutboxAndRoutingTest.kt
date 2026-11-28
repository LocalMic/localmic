package org.localmic.app.routing

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.room.Room
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.asr.RemoteWhisperTranscriber
import org.localmic.app.asr.Transcriber
import org.localmic.app.asr.TranscriptResult
import org.localmic.app.billing.StaticEntitlementRepository
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.CaptureDatabase
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase4OutboxAndRoutingTest {

    private lateinit var context: Context
    private lateinit var database: CaptureDatabase
    private lateinit var mockServer: MockWebServer

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mockServer = MockWebServer()
        mockServer.start()
    }

    @After
    fun tearDown() {
        runCatching { mockServer.shutdown() }
        runCatching { database.close() }
    }

    @Test
    fun prefixCommandParser_stripsCaseInsensitivePrefixesAndPrefersLongestPhrase() {
        val parser = PrefixCommandParser()

        val taskRes = parser.parse("Task: add regression test for opus decoder")
        assertEquals("add regression test for opus decoder", taskRes.cleanText)
        assertEquals("task", taskRes.prefixTag)
        assertEquals("rule_task", taskRes.matchedRuleId)

        // Unpunctuated ASR output ("Note to Obsidian ...") must match longest phrase first
        val obsidianRes = parser.parse("note to obsidian ship phase 4 verification gate")
        assertEquals("ship phase 4 verification gate", obsidianRes.cleanText)
        assertEquals("obsidian", obsidianRes.prefixTag)
        assertEquals("rule_obsidian", obsidianRes.matchedRuleId)

        // Word-boundary check: "Taskbar" must NOT match "Task"
        val nonMatch = parser.parse("Taskbar latency looks nominal")
        assertEquals("Taskbar latency looks nominal", nonMatch.cleanText)
        assertNull(nonMatch.prefixTag)

        // Prefix-only utterance without body must not strip into empty string
        val prefixOnly = parser.parse("Task:")
        assertEquals("Task:", prefixOnly.cleanText)
        assertNull(prefixOnly.prefixTag)
    }

    @Test
    fun markdownFolderDestination_appendsTimestampedEntriesIdempotentlyWithAudioLinks() = runBlocking {
        val tempVaultDir = File(context.cacheDir, "md_vault_test_${System.nanoTime()}").apply { mkdirs() }
        val tempAudio = File(context.cacheDir, "utt_sample.ogg").apply {
            writeBytes(ByteArray(64) { 0x4F })
        }

        val destination = MarkdownFolderDestination(
            context = context,
            zoneIdProvider = { ZoneOffset.UTC },
        )
        val treeUri = Uri.fromFile(tempVaultDir).toString()
        // 2026-11-28T15:05:10Z
        val fixedEpochMs = 1795878310000L
        val utteranceId = UuidV7.generate(fixedEpochMs)

        val req1 = MarkdownAppendRequest(
            utteranceId = utteranceId,
            capturedAtEpochMs = fixedEpochMs,
            routedBody = "add regression test for opus decoder",
            prefixTag = "task",
            includeAudioLink = true,
            audioFilePath = tempAudio.absolutePath,
        )

        val firstOutcome = destination.appendEntry(treeUri, req1)
        assertTrue(firstOutcome is DestinationDeliveryResult.Delivered)

        // Retry with same utteranceId must be idempotent (no duplicate line)
        val duplicateOutcome = destination.appendEntry(treeUri, req1)
        assertTrue(duplicateOutcome is DestinationDeliveryResult.Delivered)

        // Second distinct utterance on same UTC day appends beneath the first
        val secondId = UuidV7.generate(fixedEpochMs + 5_000L)
        val req2 = MarkdownAppendRequest(
            utteranceId = secondId,
            capturedAtEpochMs = fixedEpochMs + 5_000L,
            routedBody = "second chronological note",
            prefixTag = null,
            includeAudioLink = false,
        )
        val secondOutcome = destination.appendEntry(treeUri, req2)
        assertTrue(secondOutcome is DestinationDeliveryResult.Delivered)

        val mdFile = File(tempVaultDir, "2026-11-28.md")
        assertTrue(mdFile.isFile)
        val content = mdFile.readText(StandardCharsets.UTF_8)
        assertTrue(content.startsWith("# 2026-11-28\n\n"))
        assertTrue(content.contains("- **[15:05:10]** [#task] add regression test for opus decoder ([audio](audio/utt_sample.ogg))"))
        assertTrue(content.contains("- **[15:05:15]** second chronological note"))
        assertTrue(File(tempVaultDir, "audio/utt_sample.ogg").isFile)

        val bulletLines = content.lines().filter { it.startsWith("- **[") }
        assertEquals(2, bulletLines.size)
    }

    @Test
    fun webhookDestination_sendsSchemaV1JsonAndMultipartWithIdempotencyHeaders() = runBlocking {
        mockServer.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
        mockServer.enqueue(MockResponse().setResponseCode(202).setBody("{\"queued\":true}"))

        val destination = WebhookDestination()
        val targetUrl = mockServer.url("/hooks/localmic").toString()
        val utteranceId = "019363b4-7c10-7000-8a12-4f91a2c3d4e5"
        val envelope = CaptureWebhookEnvelope(
            utteranceId = utteranceId,
            capturedAt = "2026-11-25T15:05:10.120Z",
            durationMs = 6420L,
            text = "Task: add regression test for opus decoder",
            routedBody = "add regression test for opus decoder",
            prefixTag = "task",
            engine = CaptureWebhookEngineInfo(
                mode = "PERFORMANCE",
                model = "parakeet-tdt-0.6b-v2-int8",
                rtf = 0.09f,
            ),
            device = "Pixel 11 Pro",
        )

        val jsonOutcome = destination.sendJson(
            jobId = "job-json-1",
            targetUrl = targetUrl,
            envelope = envelope,
            authToken = "sec_token_99",
        )
        assertTrue(jsonOutcome is DestinationDeliveryResult.Delivered)

        val recordedJson = mockServer.takeRequest()
        assertEquals(utteranceId, recordedJson.getHeader(WebhookDestination.HEADER_IDEMPOTENCY_KEY))
        assertEquals(utteranceId, recordedJson.getHeader(WebhookDestination.HEADER_UTTERANCE_ID))
        assertEquals("localmic.capture.v1", recordedJson.getHeader(WebhookDestination.HEADER_SCHEMA))
        assertEquals("Bearer sec_token_99", recordedJson.getHeader("Authorization"))

        val parsedJson = Json.parseToJsonElement(recordedJson.body.readUtf8()).jsonObject
        assertEquals("localmic.capture.v1", parsedJson["schema"]?.jsonPrimitive?.content)
        assertEquals(utteranceId, parsedJson["utterance_id"]?.jsonPrimitive?.content)
        assertEquals("add regression test for opus decoder", parsedJson["routed_body"]?.jsonPrimitive?.content)
        assertEquals("task", parsedJson["prefix_tag"]?.jsonPrimitive?.content)
        assertEquals("Pixel 11 Pro", parsedJson["device"]?.jsonPrimitive?.content)

        val audioClip = File(context.cacheDir, "clip_test.ogg").apply {
            writeBytes("OggS-mock-opus-payload".toByteArray(StandardCharsets.UTF_8))
        }
        val multipartOutcome = destination.sendMultipart(
            jobId = "job-mp-2",
            targetUrl = targetUrl,
            envelope = envelope,
            audioFile = audioClip,
        )
        assertTrue(multipartOutcome is DestinationDeliveryResult.Delivered)

        val recordedMp = mockServer.takeRequest()
        assertTrue(recordedMp.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data"))
        val mpBody = recordedMp.body.readUtf8()
        assertTrue(mpBody.contains("name=\"payload_json\""))
        assertTrue(mpBody.contains("localmic.capture.v1"))
        assertTrue(mpBody.contains("filename=\"clip_test.ogg\""))
        assertTrue(mpBody.contains("OggS-mock-opus-payload"))
    }

    @Test
    fun remoteWhisperTranscriber_succeedsAndAutomaticallyFallsBackOn3sTimeoutOrError() = runBlocking {
        assertEquals(3_000L, RemoteWhisperTranscriber.DEFAULT_TIMEOUT_MS)

        val fakeLocalFallback = object : Transcriber {
            override val modelId: String = "sherpa-onnx-moonshine-tiny-en-int8"
            override suspend fun transcribe(pcm16k: FloatArray): TranscriptResult {
                return TranscriptResult(
                    text = "local moonshine fallback transcript",
                    modelId = modelId,
                    audioDurationMs = 1000L,
                    inferenceMs = 18L,
                    rtf = 0.018f,
                    usedFallback = false,
                )
            }
        }

        val samplePcm = FloatArray(16_000) { idx -> kotlin.math.sin(idx * 0.04).toFloat() * 0.2f }
        val baseHostUrl = mockServer.url("").toString().trimEnd('/')

        // 1. Remote server responds fast with OpenAI JSON
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("{\"text\":\"transcribed by remote faster-whisper\"}"),
        )
        val remoteSuccess = RemoteWhisperTranscriber(
            endpointUrl = baseHostUrl, // Base URL should auto-normalize to /v1/audio/transcriptions
            apiKey = "sk-local-lan",
            remoteModelName = "faster-whisper-large-v3",
            fallbackTranscriber = fakeLocalFallback,
        ).transcribe(samplePcm)

        assertFalse(remoteSuccess.usedFallback)
        assertEquals("transcribed by remote faster-whisper", remoteSuccess.text)
        assertEquals("remote:faster-whisper-large-v3", remoteSuccess.modelId)

        val whisperReq = mockServer.takeRequest()
        assertEquals("/v1/audio/transcriptions", whisperReq.path)
        assertEquals("Bearer sk-local-lan", whisperReq.getHeader("Authorization"))
        val rawMp = whisperReq.body.readByteString().utf8()
        assertTrue(rawMp.contains("filename=\"utterance.wav\""))
        assertTrue(rawMp.contains("RIFF"))

        // 2. Remote server stalls beyond timeout -> automatic local fallback with zero failure
        mockServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val remoteTimeoutFallback = RemoteWhisperTranscriber(
            endpointUrl = baseHostUrl,
            fallbackTranscriber = fakeLocalFallback,
            timeoutMs = 250L,
        ).transcribe(samplePcm)

        assertTrue(remoteTimeoutFallback.usedFallback)
        assertEquals("local moonshine fallback transcript", remoteTimeoutFallback.text)
        assertEquals("sherpa-onnx-moonshine-tiny-en-int8", remoteTimeoutFallback.modelId)
    }

    @Test
    fun routingEngine_firesTranscriptReadyBroadcastAndRespectsFreeTierIsolation() = runBlocking {
        val capturedIntents = ArrayList<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent != null) capturedIntents += intent
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(RoutingEngine.ACTION_TRANSCRIPT_READY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        try {
            val proEntitlement = StaticEntitlementRepository(isProUnlocked = true)
            val proEngine = RoutingEngine(
                context = context,
                transcriptDao = database.transcriptDao(),
                outboxJobDao = database.outboxJobDao(),
                entitlementRepository = proEntitlement,
                markdownDestination = MarkdownFolderDestination(context),
                webhookDestination = WebhookDestination(),
                networkChecker = { true },
                scheduleWorkHooks = false,
            )

            val committedPro = proEngine.commitAndRouteUtterance(
                utteranceId = UuidV7.generate(1_700_000_000_000L),
                createdAtEpochMs = 1_700_000_000_000L,
                durationMs = 3_200L,
                rawText = "Note: verify tasker automation receiver",
                captureMode = "PERFORMANCE",
                modelId = "sherpa-onnx-moonshine-tiny-en-int8",
                inferenceMs = 55L,
                rtf = 0.017f,
                persistedVaultFile = null,
                persistedAudioFormat = null,
                persistedAudioBytes = null,
                prefs = AppPreferences(
                    prefixRoutingEnabled = true,
                    broadcastTranscriptReadyEnabled = true,
                ),
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals("verify tasker automation receiver", committedPro.cleanText)
            assertEquals("rule_note", committedPro.matchedPrefixRuleId)
            assertEquals(TranscriptEntity.ROUTING_DELIVERED, committedPro.routingStatus)
            assertEquals(1, capturedIntents.size)
            assertEquals("verify tasker automation receiver", capturedIntents[0].getStringExtra(RoutingEngine.EXTRA_ROUTED_BODY))
            assertEquals("note", capturedIntents[0].getStringExtra(RoutingEngine.EXTRA_PREFIX_TAG))

            // Free tier must gate Pro routing features cleanly
            val freeEntitlement = StaticEntitlementRepository(isProUnlocked = false)
            val freeEngine = RoutingEngine(
                context = context,
                transcriptDao = database.transcriptDao(),
                outboxJobDao = database.outboxJobDao(),
                entitlementRepository = freeEntitlement,
                markdownDestination = MarkdownFolderDestination(context),
                webhookDestination = WebhookDestination(),
                networkChecker = { true },
                scheduleWorkHooks = false,
            )

            val committedFree = freeEngine.commitAndRouteUtterance(
                utteranceId = UuidV7.generate(1_700_000_010_000L),
                createdAtEpochMs = 1_700_000_010_000L,
                durationMs = 2_000L,
                rawText = "Task: should stay local on free tier",
                captureMode = "PERFORMANCE",
                modelId = "sherpa-onnx-moonshine-tiny-en-int8",
                inferenceMs = 40L,
                rtf = 0.02f,
                persistedVaultFile = null,
                persistedAudioFormat = null,
                persistedAudioBytes = null,
                prefs = AppPreferences(
                    webhookEnabled = true,
                    webhookUrl = mockServer.url("/should-not-fire").toString(),
                    prefixRoutingEnabled = true,
                    broadcastTranscriptReadyEnabled = true,
                ),
            )
            assertEquals(TranscriptEntity.ROUTING_LOCAL_ONLY, committedFree.routingStatus)
            assertEquals("Task: should stay local on free tier", committedFree.cleanText)
            assertNull(committedFree.matchedPrefixRuleId)
            assertEquals(0, database.outboxJobDao().listAllChronological().size)
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun verificationGate4_airplaneModeQueuesWebhooksAndFlushesChronologicallyWithIdempotencyUuidsOnReconnect() = runBlocking {
        val isOnline = AtomicBoolean(false) // Start in Airplane Mode (offline)
        var simulatedClockMs = 1_795_880_000_000L

        val engine = RoutingEngine(
            context = context,
            transcriptDao = database.transcriptDao(),
            outboxJobDao = database.outboxJobDao(),
            entitlementRepository = StaticEntitlementRepository(isProUnlocked = true),
            markdownDestination = MarkdownFolderDestination(context),
            webhookDestination = WebhookDestination(),
            networkChecker = { isOnline.get() },
            clockEpochMs = { simulatedClockMs },
            scheduleWorkHooks = false,
        )

        val webhookUrl = mockServer.url("/v1/ingest").toString()
        val prefs = AppPreferences(
            webhookEnabled = true,
            webhookUrl = webhookUrl,
            prefixRoutingEnabled = true,
        )

        val inputs = listOf(
            (simulatedClockMs + 1_000L) to "Task: first offline utterance in airplane mode",
            (simulatedClockMs + 2_000L) to "Note: second offline utterance queued chronologically",
            (simulatedClockMs + 3_000L) to "Webhook: third offline utterance before wifi reconnect",
        )
        val expectedIds = ArrayList<String>(3)

        for ((ts, rawSpeech) in inputs) {
            simulatedClockMs = ts
            val uid = UuidV7.generate(ts)
            expectedIds += uid
            val saved = engine.commitAndRouteUtterance(
                utteranceId = uid,
                createdAtEpochMs = ts,
                durationMs = 2_500L,
                rawText = rawSpeech,
                captureMode = "PERFORMANCE",
                modelId = "sherpa-onnx-moonshine-tiny-en-int8",
                inferenceMs = 45L,
                rtf = 0.018f,
                persistedVaultFile = null,
                persistedAudioFormat = null,
                persistedAudioBytes = null,
                prefs = prefs,
                deviceLabel = "Pixel 11 Pro",
            )
            assertEquals(TranscriptEntity.ROUTING_QUEUED, saved.routingStatus)
        }

        // Verify UUIDv7 monotonic ordering and durable queuing while in Airplane Mode
        assertTrue(expectedIds[0] < expectedIds[1] && expectedIds[1] < expectedIds[2])
        assertEquals(0, mockServer.requestCount)
        val queuedWhileOffline = database.outboxJobDao().listAllChronological()
        assertEquals(3, queuedWhileOffline.size)
        assertEquals(expectedIds, queuedWhileOffline.map { it.utteranceId })

        // Simulate Wi-Fi reconnect where first delivery hits a transient 503 -> FIFO must NOT skip Job 1!
        isOnline.set(true)
        mockServer.enqueue(MockResponse().setResponseCode(503).setBody("gateway warming up"))
        val partialFlush = engine.flushDueJobs(ignoreRetryBackoff = true)
        assertEquals(1, partialFlush.attemptedCount)
        assertEquals(0, partialFlush.deliveredCount)
        assertEquals(1, partialFlush.retryScheduledCount)
        assertEquals(3, partialFlush.remainingCount)
        assertEquals(1, mockServer.requestCount)
        val firstAttemptReq = mockServer.takeRequest()
        assertEquals(expectedIds[0], firstAttemptReq.getHeader(WebhookDestination.HEADER_IDEMPOTENCY_KEY))

        // Now server is healthy: enqueue 200 OK for all 3 queued jobs and flush on Wi-Fi reconnect!
        repeat(3) {
            mockServer.enqueue(MockResponse().setResponseCode(200).setBody("{\"accepted\":true}"))
        }
        simulatedClockMs += 60_000L
        val fullFlush = engine.flushDueJobs(ignoreRetryBackoff = true)
        assertEquals(3, fullFlush.deliveredCount)
        assertEquals(0, fullFlush.remainingCount)
        assertEquals(0, database.outboxJobDao().listAllChronological().size)

        val deliveredIds = ArrayList<String>(3)
        val deliveredBodies = ArrayList<String>(3)
        repeat(3) {
            val req = mockServer.takeRequest()
            val headerKey = req.getHeader(WebhookDestination.HEADER_IDEMPOTENCY_KEY)
            assertNotNull(headerKey)
            val json = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
            assertEquals("localmic.capture.v1", json["schema"]?.jsonPrimitive?.content)
            val bodyUtteranceId = json["utterance_id"]?.jsonPrimitive?.content
            assertEquals(headerKey, bodyUtteranceId)
            deliveredIds += bodyUtteranceId!!
            deliveredBodies += json["routed_body"]?.jsonPrimitive?.content.orEmpty()
        }

        // Exact chronological order preserved end-to-end with matching idempotency UUIDs!
        assertEquals(expectedIds, deliveredIds)
        assertEquals(
            listOf(
                "first offline utterance in airplane mode",
                "second offline utterance queued chronologically",
                "third offline utterance before wifi reconnect",
            ),
            deliveredBodies,
        )

        for (id in expectedIds) {
            val row = database.transcriptDao().getById(id)
            assertNotNull(row)
            assertEquals(TranscriptEntity.ROUTING_DELIVERED, row!!.routingStatus)
        }
    }
}
