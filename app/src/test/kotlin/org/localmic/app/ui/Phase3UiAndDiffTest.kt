package org.localmic.app.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.nio.file.Files
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelInstallStatus
import org.localmic.app.asr.ModelManager
import org.localmic.app.data.BenchmarkRunEntity
import org.localmic.app.data.BlueprintThemeMode
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.ui.theme.BlueprintTheme
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w420dp-h1200dp-xhdpi")
class Phase3UiAndDiffTest {

    @Test
    fun computeTranscriptWordDiff_handlesExactMatchInsertionDeletionAndSubstitution() {
        // 1. Exact match
        val exact = computeTranscriptWordDiff(
            baseline = "after early nightfall the yellow lamps",
            candidate = "after early nightfall the yellow lamps",
        )
        assertEquals(6, exact.size)
        assertTrue(exact.all { it.op == DiffOp.EQUAL })
        assertEquals(
            listOf("after", "early", "nightfall", "the", "yellow", "lamps"),
            exact.map { it.word },
        )

        // 2. Insertion
        val insertion = computeTranscriptWordDiff(
            baseline = "after nightfall",
            candidate = "after early nightfall",
        )
        assertEquals(
            listOf(
                WordDiffToken(DiffOp.EQUAL, "after"),
                WordDiffToken(DiffOp.ADDED, "early"),
                WordDiffToken(DiffOp.EQUAL, "nightfall"),
            ),
            insertion,
        )

        // 3. Deletion
        val deletion = computeTranscriptWordDiff(
            baseline = "after early nightfall",
            candidate = "after nightfall",
        )
        assertEquals(
            listOf(
                WordDiffToken(DiffOp.EQUAL, "after"),
                WordDiffToken(DiffOp.REMOVED, "early"),
                WordDiffToken(DiffOp.EQUAL, "nightfall"),
            ),
            deletion,
        )

        // 4. Single-word & multi-word substitution
        val singleWordSub = computeTranscriptWordDiff(
            baseline = "the yellow lamps",
            candidate = "the bright lamps",
        )
        assertEquals(
            listOf(
                WordDiffToken(DiffOp.EQUAL, "the"),
                WordDiffToken(DiffOp.REMOVED, "yellow"),
                WordDiffToken(DiffOp.ADDED, "bright"),
                WordDiffToken(DiffOp.EQUAL, "lamps"),
            ),
            singleWordSub,
        )

        val spanSubstitution = computeTranscriptWordDiff(
            baseline = "the yellow lamps",
            candidate = "the bright lamps.",
        )
        assertEquals(
            listOf(
                WordDiffToken(DiffOp.EQUAL, "the"),
                WordDiffToken(DiffOp.REMOVED, "yellow"),
                WordDiffToken(DiffOp.REMOVED, "lamps"),
                WordDiffToken(DiffOp.ADDED, "bright"),
                WordDiffToken(DiffOp.ADDED, "lamps."),
            ),
            spanSubstitution,
        )

        // 5. Empty edge cases
        assertTrue(computeTranscriptWordDiff("", "   ").isEmpty())
        assertEquals(
            listOf(WordDiffToken(DiffOp.ADDED, "hello")),
            computeTranscriptWordDiff("", "hello"),
        )
        assertEquals(
            listOf(WordDiffToken(DiffOp.REMOVED, "hello")),
            computeTranscriptWordDiff("hello", ""),
        )
    }

    @Test
    fun onboardingScreenContent_requiresBothMicGrantedAndConsentCheckedBeforeComplete() =
        runRobolectricComposeTest {
            var micGranted by mutableStateOf(false)
            var consentChecked by mutableStateOf(false)
            var completedCalls = 0

            setContent {
                BlueprintTheme(themeMode = BlueprintThemeMode.DARK) {
                    OnboardingScreenContent(
                        status = OnboardingSystemStatus(
                            micGranted = micGranted,
                            notificationsGranted = true,
                            bluetoothConnectGranted = true,
                            batteryUnrestricted = false,
                        ),
                        consentChecked = consentChecked,
                        onRequestMicPermissions = { micGranted = true },
                        onRequestTelemetryPermissions = {},
                        onRequestBatteryExemption = {},
                        onToggleConsent = { consentChecked = !consentChecked },
                        onCompleteOnboarding = { completedCalls++ },
                    )
                }
            }

            // Case 1: micGranted = false, consentChecked = false -> disabled
            assertNotNull(nodeWithTag("onboarding_screen"))
            assertTrue(SemanticsProperties.Disabled in requireNodeWithTag("onboarding_complete_btn").config)

            // Case 2: micGranted = false, consentChecked = true -> still disabled
            clickTag("onboarding_consent_checkbox")
            assertTrue(consentChecked)
            assertTrue(SemanticsProperties.Disabled in requireNodeWithTag("onboarding_complete_btn").config)
            assertEquals(0, completedCalls)

            // Case 3: micGranted = true, consentChecked = false -> still disabled
            consentChecked = false
            micGranted = true
            settle()
            assertTrue(SemanticsProperties.Disabled in requireNodeWithTag("onboarding_complete_btn").config)
            assertEquals(0, completedCalls)

            // Case 4: micGranted = true AND consentChecked = true -> enabled & triggers callback
            clickTag("onboarding_consent_checkbox")
            assertTrue(consentChecked)
            assertFalse(SemanticsProperties.Disabled in requireNodeWithTag("onboarding_complete_btn").config)

            clickTag("onboarding_complete_btn")
            assertEquals(1, completedCalls)
        }

    @Test
    fun transcriptFeedScreen_rendersBlueprintScrubberEphemeralBadgeAndOneTapRetranscribe() {
        val tempDir = Files.createTempDirectory("localmic_ui_feed_test").toFile()
        try {
            val vaultOgg = File(tempDir, "utt_vault_1.ogg").apply {
                writeBytes(ByteArray(12 * 1024) { 0x4F })
            }
            val vaultTranscript = TranscriptEntity(
                id = "utt_vault_1",
                createdAtEpochMs = 1_764_350_000_000L,
                durationMs = 5_000L,
                text = "After early nightfall the yellow lamps would light up.",
                cleanText = "After early nightfall the yellow lamps would light up.",
                captureMode = CaptureMode.PERFORMANCE.name,
                modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
                inferenceMs = 240L,
                rtf = 0.05f,
                audioVaultPath = vaultOgg.absolutePath,
                audioFormat = "ogg",
                audioBytes = vaultOgg.length(),
                routingStatus = TranscriptEntity.ROUTING_LOCAL_ONLY,
            )
            val ephemeralTranscript = TranscriptEntity(
                id = "utt_ephemeral_2",
                createdAtEpochMs = 1_764_349_000_000L,
                durationMs = 3_200L,
                text = "Quick ephemeral thought without vault persistence.",
                cleanText = "Quick ephemeral thought without vault persistence.",
                captureMode = CaptureMode.BALANCED.name,
                modelId = "android-speech-recognizer",
                inferenceMs = 190L,
                rtf = 0.06f,
                audioVaultPath = null,
            )

            val installedModels = ModelManager.CATALOG.take(2).map { descriptor ->
                ModelInstallStatus(
                    descriptor = descriptor,
                    isInstalled = true,
                    directory = File(tempDir, descriptor.id),
                    bytesOnDisk = descriptor.approximateSizeMb * 1024L * 1024L,
                )
            }

            val retranscribeInvocations = mutableListOf<Pair<String, String>>()
            var playToggledId: String? = null

            runRobolectricComposeTest {
                setContent {
                    BlueprintTheme(themeMode = BlueprintThemeMode.DARK) {
                        TranscriptFeedScreen(
                            transcripts = listOf(vaultTranscript, ephemeralTranscript),
                            searchQuery = "",
                            onSearchQueryChange = {},
                            installedModels = installedModels,
                            playbackState = AudioPlaybackUiState(
                                activeTranscriptId = "utt_vault_1",
                                isPlaying = false,
                                positionMs = 1_200L,
                                durationMs = 5_000L,
                            ),
                            retranscribingIds = emptySet(),
                            onTogglePlayAudio = { playToggledId = it.id },
                            onSeekAudio = {},
                            onShareText = {},
                            onShareMarkdown = {},
                            onShareAudio = {},
                            onExportAllMarkdown = {},
                            onExportAllText = {},
                            onRetranscribeWithModel = { item, modelId ->
                                retranscribeInvocations += (item.id to modelId)
                            },
                        )
                    }
                }

                assertNotNull(nodeWithTag("transcript_feed_screen"))
                assertNotNull(nodeWithTag("feed_search_input"))
                assertNotNull(nodeWithTag("btn_export_all_md"))
                assertNotNull(nodeWithTag("btn_export_all_txt"))
                assertNotNull(nodeWithTag("audio_scrubber_utt_vault_1"))

                clickTag("btn_play_utt_vault_1")
                assertEquals("utt_vault_1", playToggledId)

                val texts = allTexts()
                assertTrue(texts.any { it.contains("2 ITEMS") })
                assertTrue(texts.any { it.contains("OGG 12 KB") })
                assertTrue(texts.any { it.contains("EPHEMERAL // AUDIO PURGED") })
                assertTrue(texts.any { it.contains("After early nightfall") })

                // Expand 1-tap Re-Transcribe selector and trigger Moonshine Base EN
                clickTag("btn_retranscribe_utt_vault_1")
                clickTag("retranscribe_opt_utt_vault_1_${ModelManager.MODEL_MOONSHINE_BASE_EN}")

                assertEquals(
                    listOf("utt_vault_1" to ModelManager.MODEL_MOONSHINE_BASE_EN),
                    retranscribeInvocations,
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun modelLabScreen_rendersCatalogScorecardAndInlineWordDiff() {
        val tempDir = Files.createTempDirectory("localmic_ui_lab_test").toFile()
        try {
            val modelsStatus = ModelManager.CATALOG.mapIndexed { idx, descriptor ->
                ModelInstallStatus(
                    descriptor = descriptor,
                    isInstalled = idx == 0,
                    directory = File(tempDir, descriptor.id),
                    bytesOnDisk = if (idx == 0) 118L * 1024L * 1024L else 0L,
                )
            }
            val runs = listOf(
                BenchmarkRunEntity(
                    id = "run_1",
                    batchId = "batch_alpha",
                    createdAtEpochMs = 1_764_355_000_000L,
                    clipLabel = "CALIBRATION 5.0S EN",
                    modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
                    modelName = "Moonshine Tiny EN (int8)",
                    audioDurationSeconds = 5.0f,
                    decodeWallTimeMs = 310L,
                    rtf = 0.062f,
                    nativeHeapDeltaMb = 14.5f,
                    transcriptText = "after early nightfall the yellow lamps",
                ),
                BenchmarkRunEntity(
                    id = "run_2",
                    batchId = "batch_alpha",
                    createdAtEpochMs = 1_764_355_000_001L,
                    clipLabel = "CALIBRATION 5.0S EN",
                    modelId = ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8,
                    modelName = "NeMo Parakeet TDT 0.6B v2 (int8)",
                    audioDurationSeconds = 5.0f,
                    decodeWallTimeMs = 640L,
                    rtf = 0.128f,
                    nativeHeapDeltaMb = 48.2f,
                    transcriptText = "After early nightfall, the yellow lamps.",
                ),
            )

            var benchmarkTriggered = false
            runRobolectricComposeTest {
                setContent {
                    BlueprintTheme(themeMode = BlueprintThemeMode.LIGHT) {
                        ModelLabScreen(
                            modelsStatus = modelsStatus,
                            activeModelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
                            downloadProgress = emptyMap(),
                            downloadingModelIds = emptySet(),
                            downloadErrorByModel = emptyMap(),
                            vaultClips = emptyList(),
                            selectedVaultClipId = null,
                            isBenchmarkRunning = false,
                            benchmarkRuns = runs,
                            onSetActiveModel = {},
                            onDownloadModel = {},
                            onCancelDownload = {},
                            onSelectClipSource = {},
                            onRunBenchmark = { benchmarkTriggered = true },
                        )
                    }
                }

                assertNotNull(nodeWithTag("model_lab_screen"))
                assertNotNull(nodeWithTag("chip_calibration_clip"))
                assertNotNull(nodeWithTag("benchmark_results_panel"))
                assertNotNull(nodeWithTag("benchmark_row_${ModelManager.MODEL_MOONSHINE_TINY_EN}"))
                assertNotNull(nodeWithTag("benchmark_row_${ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8}"))
                assertNotNull(nodeWithTag("btn_download_${ModelManager.MODEL_MOONSHINE_BASE_EN}"))

                clickTag("btn_run_benchmark")
                assertTrue(benchmarkTriggered)

                val texts = allTexts()
                assertTrue(texts.any { it.contains("0.062x") })
                assertTrue(texts.any { it.contains("+14.5 MB") })
                assertTrue(texts.any { it.contains("0.128x") })
                assertTrue(texts.any { it.contains("+48.2 MB") })
                assertTrue(texts.any { it.contains("[-after]") && it.contains("[+After]") })
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private class ComposeHarness(
        val activity: ComponentActivity,
        private val composeView: ComposeView,
        private val pumpFrames: () -> Unit,
    ) {
        fun setContent(content: @Composable () -> Unit) {
            composeView.setContent(content)
            settle()
        }

        fun settle() {
            pumpFrames()
        }

        fun nodeWithTag(tag: String): SemanticsNode? {
            return findNodeByTag(semanticsRoot(), tag)
        }

        fun requireNodeWithTag(tag: String): SemanticsNode {
            return requireNotNull(nodeWithTag(tag)) {
                "Expected node with testTag='$tag'"
            }
        }

        fun clickTag(tag: String) {
            val node = requireNodeWithTag(tag)
            val action = requireNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action) {
                "Expected OnClick semantics action on testTag='$tag'"
            }
            assertTrue(action.invoke())
            settle()
        }

        fun allTexts(): List<String> = collectAllText(semanticsRoot())

        @OptIn(InternalComposeUiApi::class)
        private fun semanticsRoot(): SemanticsNode {
            val root = requireNotNull(findRootForTest(activity.window.decorView)) {
                "Expected Compose RootForTest inside decorView"
            }
            root.measureAndLayoutForTest()
            return root.semanticsOwner.unmergedRootSemanticsNode
        }

        @OptIn(InternalComposeUiApi::class)
        private fun findRootForTest(view: View): RootForTest? {
            if (view is RootForTest) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val found = findRootForTest(view.getChildAt(i))
                    if (found != null) return found
                }
            }
            return null
        }

        private fun findNodeByTag(node: SemanticsNode, tag: String): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) {
                return node
            }
            for (child in node.children) {
                val match = findNodeByTag(child, tag)
                if (match != null) return match
            }
            return null
        }

        private fun collectAllText(node: SemanticsNode): List<String> {
            val out = mutableListOf<String>()
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { annotated ->
                out += annotated.text
            }
            for (child in node.children) {
                out += collectAllText(child)
            }
            return out
        }
    }

    private fun runRobolectricComposeTest(block: ComposeHarness.() -> Unit) {
        val frameClock = BroadcastFrameClock()
        val recomposerContext = Dispatchers.Main.immediate + frameClock
        val recomposer = Recomposer(recomposerContext)
        val recomposerScope = CoroutineScope(recomposerContext + SupervisorJob())
        recomposerScope.launch {
            recomposer.runRecomposeAndApplyChanges()
        }

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val composeView = ComposeView(activity).apply {
            setParentCompositionContext(recomposer)
        }
        activity.setContentView(composeView)

        var frameTimeNanos = 16_000_000L
        val harness = ComposeHarness(
            activity = activity,
            composeView = composeView,
            pumpFrames = {
                repeat(2) {
                    Snapshot.sendApplyNotifications()
                    frameTimeNanos += 16_000_000L
                    frameClock.sendFrame(frameTimeNanos)
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                }
            },
        )

        try {
            harness.block()
        } finally {
            controller.pause().stop().destroy()
            recomposer.cancel()
            recomposerScope.cancel()
        }
    }
}
