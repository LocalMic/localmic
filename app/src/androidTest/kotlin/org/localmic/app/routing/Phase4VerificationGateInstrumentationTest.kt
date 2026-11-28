package org.localmic.app.routing

import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.Collections
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.LocalMicApplication
import org.localmic.app.MainActivity
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7

/**
 * On-device Verification Gate 4 instrumentation test:
 * 1. Launches a local HTTP webhook capture server and configures `RoutingSettingsScreen`.
 * 2. Toggles REAL Android Airplane Mode ON (`cmd connectivity airplane-mode enable`).
 * 3. Captures/routes 3 utterances while offline and verifies they are durably queued in Room
 *    `OutboxJobEntity` (`QUEUED`, 0 delivered while offline).
 * 4. Toggles REAL Android Airplane Mode OFF (`cmd connectivity airplane-mode disable`), waits for
 *    Wi-Fi reconnect + automatic `OutboxNetworkReconnectMonitor` / `OutboxDispatchWorker` flush,
 *    and verifies chronological delivery with matching `localmic.capture.v1` idempotency UUIDv7s.
 */
@RunWith(AndroidJUnit4::class)
class Phase4VerificationGateInstrumentationTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private data class CapturedWebhookCall(
        val idempotencyHeader: String,
        val utteranceId: String,
        val schema: String,
        val routedBody: String,
    )

    @Test
    fun airplaneModeQueuesWebhookJobsAndFlushesChronologicallyOnWifiReconnect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LocalMicApplication
        val receivedCalls = Collections.synchronizedList(ArrayList<CapturedWebhookCall>())
        val serverRunning = java.util.concurrent.atomic.AtomicBoolean(true)

        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        val acceptThread = thread(name = "Gate4WebhookServer", isDaemon = true) {
            while (serverRunning.get()) {
                val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
                try {
                    client.soTimeout = 5_000
                    val input = BufferedInputStream(client.getInputStream())
                    val headers = LinkedHashMap<String, String>()
                    var contentLength = 0

                    while (true) {
                        val line = readAsciiLine(input) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val name = line.substring(0, colon).trim().lowercase()
                            val value = line.substring(colon + 1).trim()
                            headers[name] = value
                            if (name == "content-length") {
                                contentLength = value.toIntOrNull() ?: 0
                            }
                        }
                    }

                    val bodyBytes = ByteArray(contentLength)
                    var offset = 0
                    while (offset < contentLength) {
                        val read = input.read(bodyBytes, offset, contentLength - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    val bodyStr = String(bodyBytes, 0, offset, StandardCharsets.UTF_8)
                    val jsonObj = Json.parseToJsonElement(bodyStr).jsonObject
                    receivedCalls += CapturedWebhookCall(
                        idempotencyHeader = headers["idempotency-key"].orEmpty(),
                        utteranceId = jsonObj["utterance_id"]?.jsonPrimitive?.content.orEmpty(),
                        schema = jsonObj["schema"]?.jsonPrimitive?.content.orEmpty(),
                        routedBody = jsonObj["routed_body"]?.jsonPrimitive?.content.orEmpty(),
                    )

                    val response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"ok\":true}"
                    client.getOutputStream().apply {
                        write(response.toByteArray(StandardCharsets.UTF_8))
                        flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { client.close() }
                }
            }
        }

        val webhookUrl = "http://127.0.0.1:$port/gate4/webhook"
        val expectedIds = ArrayList<String>(3)

        try {
            runBlocking {
                // Clean any prior outbox state
                app.database.outboxJobDao().listAllChronological().forEach {
                    app.database.outboxJobDao().deleteById(it.jobId)
                }
                app.preferencesRepository.completeOnboarding(consentAccepted = true)
                app.preferencesRepository.setWebhookSettings(
                    enabled = true,
                    url = webhookUrl,
                    authToken = "gate4-token",
                    includeAudio = false,
                )
            }

            // Verify RoutingSettingsScreen renders and navigates cleanly
            ActivityScenario.launch(MainActivity::class.java).use {
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("nav_tab_routing").assertIsDisplayed().performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("routing_settings_list").assertIsDisplayed()
            }

            // Step 1: Enable real Android Airplane Mode and wait until OS tears down active networks
            execShellCommand("cmd connectivity airplane-mode enable")
            runBlocking {
                var offlineConfirmed = false
                repeat(30) {
                    if (!app.outboxReconnectMonitor.refreshNow()) {
                        offlineConfirmed = true
                        return@repeat
                    }
                    delay(250L)
                }
                assertTrue("Expected device network to go offline in Airplane Mode", offlineConfirmed)

                // Step 2: Queue 3 utterances while in Airplane Mode
                val baseTs = System.currentTimeMillis()
                val utterances = listOf(
                    (baseTs + 10L) to "Task: gate4 utterance alpha in airplane mode",
                    (baseTs + 20L) to "Note: gate4 utterance beta in airplane mode",
                    (baseTs + 30L) to "Webhook: gate4 utterance gamma in airplane mode",
                )
                val prefs = app.preferencesRepository.currentPreferences()

                for ((ts, text) in utterances) {
                    val uid = UuidV7.generate(ts)
                    expectedIds += uid
                    val entity = app.routingEngine.commitAndRouteUtterance(
                        utteranceId = uid,
                        createdAtEpochMs = ts,
                        durationMs = 2_100L,
                        rawText = text,
                        captureMode = "PERFORMANCE",
                        modelId = "sherpa-onnx-moonshine-tiny-en-int8",
                        inferenceMs = 38L,
                        rtf = 0.018f,
                        persistedVaultFile = null,
                        persistedAudioFormat = null,
                        persistedAudioBytes = null,
                        prefs = prefs,
                    )
                    assertEquals(TranscriptEntity.ROUTING_QUEUED, entity.routingStatus)
                }

                // Confirm zero webhooks sent during Airplane Mode and all 3 jobs sit in OutboxJobEntity
                delay(400L)
                assertEquals(0, receivedCalls.size)
                val queuedJobs = app.database.outboxJobDao().listAllChronological()
                assertEquals(3, queuedJobs.size)
                assertEquals(expectedIds, queuedJobs.map { it.utteranceId })
            }

            // Step 3: Disable Airplane Mode -> Wi-Fi reconnects -> automatic chronological flush!
            execShellCommand("cmd connectivity airplane-mode disable")
            execShellCommand("svc wifi enable")

            runBlocking {
                var flushed = false
                repeat(80) {
                    if (receivedCalls.size >= 3 &&
                        app.database.outboxJobDao().listAllChronological().isEmpty()
                    ) {
                        flushed = true
                        return@repeat
                    }
                    delay(250L)
                }
                assertTrue(
                    "Expected all 3 queued outbox jobs to flush upon Wi-Fi reconnect, received=${receivedCalls.size}",
                    flushed,
                )

                assertEquals(3, receivedCalls.size)
                assertEquals(expectedIds, receivedCalls.map { it.utteranceId })
                assertEquals(expectedIds, receivedCalls.map { it.idempotencyHeader })
                receivedCalls.forEach { call ->
                    assertEquals("localmic.capture.v1", call.schema)
                }
                assertEquals(
                    listOf(
                        "gate4 utterance alpha in airplane mode",
                        "gate4 utterance beta in airplane mode",
                        "gate4 utterance gamma in airplane mode",
                    ),
                    receivedCalls.map { it.routedBody },
                )

                for (id in expectedIds) {
                    val updated = app.database.transcriptDao().getById(id)
                    assertEquals(TranscriptEntity.ROUTING_DELIVERED, updated?.routingStatus)
                }
            }
        } finally {
            // Always restore Airplane Mode OFF + Wi-Fi ON
            runCatching { execShellCommand("cmd connectivity airplane-mode disable") }
            runCatching { execShellCommand("svc wifi enable") }
            serverRunning.set(false)
            runCatching { serverSocket.close() }
            runCatching { acceptThread.join(1_000L) }
            runBlocking {
                runCatching {
                    app.preferencesRepository.setWebhookSettings(
                        enabled = false,
                        url = "",
                        authToken = "",
                        includeAudio = false,
                    )
                }
            }
        }
    }

    private fun execShellCommand(command: String): String {
        val pfd: ParcelFileDescriptor = InstrumentationRegistry.getInstrumentation()
            .uiAutomation
            .executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
            stream.readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }
}
