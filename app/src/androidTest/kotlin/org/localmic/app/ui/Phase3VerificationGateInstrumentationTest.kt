package org.localmic.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.localmic.app.LocalMicApplication
import org.localmic.app.MainActivity
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelManager
import org.localmic.app.audio.CaptureForegroundService
import org.localmic.app.audio.CaptureState
import org.localmic.app.audio.SileroVadProcessor
import org.localmic.app.data.AppPreferencesRepository

/**
 * End-to-End Verification Gate 3 Instrumentation Test:
 * 1. Resets onboarding state -> verifies Onboarding commissioning flow -> transitions to Capture Dashboard
 *    with live Silero VAD Oscilloscope Canvas displayed.
 * 2. Starts [CaptureForegroundService], feeds `600ms` leading silence + `5.0s` LibriSpeech calibration clip
 *    (`"After early nightfall..."`) + `1400ms` trailing silence, and verifies:
 *    - Live `vadProbabilityHistory` oscilloscope buffer contains speech probabilities `> 0.50f`.
 *    - Committed [org.localmic.app.data.TranscriptEntity] preserves the very first word `"after"`,
 *      proving the `400ms` pre-roll ring buffer prevented leading consonant/syllable clipping.
 * 3. Navigates to `[03 MODEL LAB]`, executes a live on-device benchmark, and verifies persisted
 *    [org.localmic.app.data.BenchmarkRunEntity] for `sherpa-onnx-moonshine-tiny-en-int8` achieves `0 < RTF < 1.0`.
 */
@RunWith(AndroidJUnit4::class)
class Phase3VerificationGateInstrumentationTest {

    @get:Rule(order = 0)
    val permissionRule = object : ExternalResource() {
        override fun before() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val pkg = instrumentation.targetContext.packageName
            val permissions = listOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
            for (perm in permissions) {
                runCatching {
                    instrumentation.uiAutomation.grantRuntimePermission(pkg, perm)
                }
            }
        }
    }

    @get:Rule(order = 1)
    val composeRule = createEmptyComposeRule()

    @Test
    fun gate3_onboardingToLiveVadPreRollCaptureAndModelLabBenchmark() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val app = targetContext.applicationContext as LocalMicApplication

        var serviceBound = false
        val serviceDeferred = CompletableDeferred<CaptureForegroundService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val localBinder = service as? CaptureForegroundService.LocalBinder
                if (localBinder != null && !serviceDeferred.isCompleted) {
                    serviceDeferred.complete(localBinder.service)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        try {
            // 1. Pre-flight reset: stop any active session, clear DB tables, pre-extract models,
            //    and reset onboardingCompleted = false before launching MainActivity.
            CaptureForegroundService.stopCaptureFromUi(targetContext)
            waitForCondition(timeoutMs = 5_000L) {
                CaptureForegroundService.telemetry.value.captureState == CaptureState.IDLE
            }

            runBlocking {
                app.modelManager.ensureBundledModelsExtracted()
                val existingTranscripts = app.database.transcriptDao().observeAll().first()
                for (item in existingTranscripts) {
                    app.database.transcriptDao().deleteById(item.id)
                }
                app.database.benchmarkRunDao().clearAll()

                app.preferencesRepository.setCaptureMode(CaptureMode.PERFORMANCE)
                app.preferencesRepository.setActiveModelId(ModelManager.MODEL_MOONSHINE_TINY_EN)
                app.preferencesRepository.setVadThreshold(SileroVadProcessor.DEFAULT_SPEECH_THRESHOLD)
                resetOnboardingCompleted(app.preferencesRepository)
            }

            ActivityScenario.launch(MainActivity::class.java).use {
                // 2. Verify Onboarding screen, toggle consent checkbox, complete commissioning,
                //    and assert transition to Capture Dashboard with VAD Oscilloscope displayed.
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    composeRule.onAllNodesWithTag("onboarding_screen").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("onboarding_screen").assertIsDisplayed()

                composeRule.onNodeWithTag("onboarding_consent_checkbox")
                    .performScrollTo()
                    .performClick()

                composeRule.onNodeWithTag("onboarding_complete_btn")
                    .performScrollTo()
                    .performClick()

                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    composeRule.onAllNodesWithTag("capture_dashboard_screen").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("capture_dashboard_screen").assertIsDisplayed()
                composeRule.onNodeWithTag("vad_oscilloscope_canvas")
                    .performScrollTo()
                    .assertIsDisplayed()

                // 3. Bind CaptureForegroundService + start capture from UI, wait for LISTENING,
                //    and feed 600ms silence + 5.0s calibration speech + 1400ms trailing silence.
                val bindIntent = Intent(targetContext, CaptureForegroundService::class.java)
                serviceBound = targetContext.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE)
                assertTrue("Expected LocalBinder connection to CaptureForegroundService", serviceBound)

                composeRule.onNodeWithTag("btn_start_capture")
                    .performScrollTo()
                    .performClick()

                waitForCondition(timeoutMs = 10_000L) {
                    val s = CaptureForegroundService.telemetry.value.captureState
                    s == CaptureState.LISTENING || s == CaptureState.RECORDING_SPEECH
                }

                val vadHistoryAfterIngest: List<Float> = runBlocking {
                    val boundService = withTimeout(10_000L) { serviceDeferred.await() }
                    val speechPcm = app.modelManager.loadCalibrationSamplePcm16k()
                    val leadingSilence = FloatArray(LEADING_SILENCE_SAMPLES_600MS)
                    val trailingSilence = FloatArray(TRAILING_SILENCE_SAMPLES_1400MS)

                    val testStream = FloatArray(
                        leadingSilence.size + speechPcm.size + trailingSilence.size,
                    )
                    leadingSilence.copyInto(testStream, destinationOffset = 0)
                    speechPcm.copyInto(testStream, destinationOffset = leadingSilence.size)
                    trailingSilence.copyInto(
                        testStream,
                        destinationOffset = leadingSilence.size + speechPcm.size,
                    )

                    boundService.ingestSyntheticPcmForTesting(
                        pcm16k = testStream,
                        flushAtEnd = true,
                    )
                    val capturedHistory = CaptureForegroundService.telemetry.value.vadProbabilityHistory
                    CaptureForegroundService.stopCaptureFromUi(targetContext)
                    capturedHistory
                }

                // 4. Verify live VAD oscilloscope history (> 0.50f) AND committed transcript
                //    starts with "after" (400ms pre-roll prevented leading syllable clipping).
                assertFalse(
                    "Expected non-empty vadProbabilityHistory after ingesting speech",
                    vadHistoryAfterIngest.isEmpty(),
                )
                val peakVadProb = vadHistoryAfterIngest.maxOrNull() ?: 0.0f
                assertTrue(
                    "Expected live Silero VAD peak probability > 0.50f in oscilloscope buffer, got $peakVadProb",
                    peakVadProb > 0.50f,
                )

                val committedTranscript = runBlocking {
                    withTimeout(15_000L) {
                        app.database.transcriptDao().observeAll().first { it.isNotEmpty() }.first()
                    }
                }
                val normalizedText = committedTranscript.text.trim().lowercase(Locale.US)
                assertFalse("Committed transcript must not be blank", normalizedText.isBlank())
                assertTrue(
                    "Expected 400ms pre-roll to preserve leading word 'after', got: '${committedTranscript.text}'",
                    normalizedText.startsWith("after"),
                )

                // 5. Navigate to Model Lab -> Run Benchmark -> Verify persisted Moonshine Tiny RTF < 1.0f.
                composeRule.onNodeWithTag("nav_tab_lab").performClick()
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    composeRule.onAllNodesWithTag("model_lab_screen").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("model_lab_screen").assertIsDisplayed()

                composeRule.onNodeWithTag("btn_run_benchmark")
                    .performScrollTo()
                    .performClick()

                val expectedBenchmarkRowTag = "benchmark_row_${ModelManager.MODEL_MOONSHINE_TINY_EN}"
                composeRule.waitUntil(timeoutMillis = 30_000L) {
                    composeRule.onAllNodesWithTag(expectedBenchmarkRowTag).fetchSemanticsNodes().isNotEmpty()
                }

                val persistedMoonshineRun = runBlocking {
                    val allRuns = app.database.benchmarkRunDao().observeAllRuns().first()
                    allRuns.firstOrNull { it.modelId == ModelManager.MODEL_MOONSHINE_TINY_EN }
                }
                assertNotNull(
                    "Expected persisted BenchmarkRunEntity for ${ModelManager.MODEL_MOONSHINE_TINY_EN}",
                    persistedMoonshineRun,
                )
                val rtf = requireNotNull(persistedMoonshineRun).rtf
                assertTrue(
                    "Expected sub-realtime RTF (0 < rtf < 1.0) on Moonshine Tiny benchmark, got $rtf",
                    rtf > 0.0f && rtf < 1.0f,
                )
                assertFalse(
                    "Expected non-blank benchmark transcript",
                    persistedMoonshineRun.transcriptText.isBlank(),
                )
            }
        } finally {
            if (serviceBound) {
                runCatching { targetContext.unbindService(connection) }
            }
            runCatching { CaptureForegroundService.stopCaptureFromUi(targetContext) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun resetOnboardingCompleted(repo: AppPreferencesRepository) {
        repo.setRecordingConsentAccepted(false)
        val field = AppPreferencesRepository::class.java.getDeclaredField("dataStore").apply {
            isAccessible = true
        }
        val dataStore = field.get(repo) as DataStore<Preferences>
        dataStore.edit { prefs ->
            prefs[booleanPreferencesKey("onboarding_completed")] = false
            prefs[booleanPreferencesKey("recording_consent_accepted")] = false
        }
        withTimeout(5_000L) {
            repo.state.first { !it.onboardingCompleted }
        }
    }

    private fun waitForCondition(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(50L)
        }
        assertTrue("Condition did not become true within ${timeoutMs}ms", predicate())
    }

    companion object {
        private const val LEADING_SILENCE_SAMPLES_600MS = 9_600
        private const val TRAILING_SILENCE_SAMPLES_1400MS = 22_400
    }
}
