package org.localmic.app.data

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioDeviceInfo
import android.os.BatteryManager
import androidx.room.Room
import java.io.File
import java.time.ZoneOffset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.asr.AsrEngineActor
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelManager
import org.localmic.app.asr.NativeOfflineRecognizerSession
import org.localmic.app.asr.NativeVadSession
import org.localmic.app.asr.SherpaModelSpec
import org.localmic.app.asr.SherpaNativeBackend
import org.localmic.app.audio.AudioChunkDecoder
import org.localmic.app.audio.AudioInputDeviceDescriptor
import org.localmic.app.audio.BatteryEcoPolicyEvaluator
import org.localmic.app.audio.BluetoothConnectPromptMonitor
import org.localmic.app.audio.CaptureState
import org.localmic.app.billing.EntitlementRepository
import org.localmic.app.billing.EntitlementState
import org.localmic.app.billing.ProFeature
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3DataAndAutomationTest {

    private lateinit var app: Application
    private lateinit var db: CaptureDatabase

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun uuidV7_generatesChronologicallyMonotonicRfc9562Identifiers() {
        val sameMs = 1_764_353_867_123L
        val burst = (0 until 512).map { UuidV7.generate(sameMs) }
        val later = UuidV7.generate(sameMs + 50L)

        // Every UUIDv7 must match 8-4-7xxx-[89ab]xxx-12
        val uuidV7Pattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        for (id in burst) {
            assertTrue("Invalid UUIDv7 format: $id", uuidV7Pattern.matches(id))
        }
        assertTrue(uuidV7Pattern.matches(later))

        // Strictly increasing lexicographically even within the exact same millisecond
        assertEquals(512, burst.toSet().size)
        for (i in 1 until burst.size) {
            assertTrue(
                "Expected burst[${i - 1}]=${burst[i - 1]} < burst[$i]=${burst[i]}",
                burst[i - 1] < burst[i],
            )
        }
        assertTrue(burst.last() < later)
    }

    @Test
    fun captureDatabase_transcriptDaoFts4Search_andBenchmarkRunPersistence() = runBlocking {
        val transcriptDao = db.transcriptDao()
        val benchmarkDao = db.benchmarkRunDao()

        val t1 = TranscriptEntity(
            id = UuidV7.generate(1_700_000_001_000L),
            createdAtEpochMs = 1_700_000_001_000L,
            durationMs = 4_200L,
            text = "Task: add regression test for opus decoder",
            cleanText = "add regression test for opus decoder",
            matchedPrefixRuleId = "rule_task",
            captureMode = CaptureMode.PERFORMANCE.name,
            modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
            inferenceMs = 210L,
            rtf = 0.05f,
        )
        val t2 = TranscriptEntity(
            id = UuidV7.generate(1_700_000_005_000L),
            createdAtEpochMs = 1_700_000_005_000L,
            durationMs = 5_100L,
            text = "The birch canoe slid on the smooth planks.",
            cleanText = "The birch canoe slid on the smooth planks.",
            captureMode = CaptureMode.PERFORMANCE.name,
            modelId = ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8,
            inferenceMs = 460L,
            rtf = 0.09f,
            audioVaultPath = "/data/user/0/org.localmic.app/files/audio_vault/sample.ogg",
            audioFormat = "ogg",
            audioBytes = 15_360L,
        )

        transcriptDao.upsert(t1)
        transcriptDao.upsert(t2)

        val all = transcriptDao.observeAll().first()
        assertEquals(listOf(t2.id, t1.id), all.map { it.id })

        val vaultOnly = transcriptDao.observeVaultItems().first()
        assertEquals(listOf(t2.id), vaultOnly.map { it.id })

        // FTS4 prefix query with sanitized user input (including uppercase operator keyword "AND")
        val ftsQuery = TranscriptDao.sanitizeFtsQuery("regression AND opus")
        assertEquals("regression* and* opus*", ftsQuery)
        assertNull(TranscriptDao.sanitizeFtsQuery("   !!! ---   "))

        val opusMatches = transcriptDao.searchFts(requireNotNull(TranscriptDao.sanitizeFtsQuery("regres decod"))).first()
        assertEquals(1, opusMatches.size)
        assertEquals(t1.id, opusMatches.first().id)

        val canoeMatches = transcriptDao.searchFts(requireNotNull(TranscriptDao.sanitizeFtsQuery("birch canoe"))).first()
        assertEquals(1, canoeMatches.size)
        assertEquals(t2.id, canoeMatches.first().id)

        // BenchmarkRunDao persistence & clear
        val benchEntries = listOf(
            BenchmarkRunEntity(
                id = UuidV7.generate(1_700_000_010_000L),
                batchId = "batch_1",
                createdAtEpochMs = 1_700_000_010_000L,
                clipLabel = "Calibration 5s",
                modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
                modelName = "Moonshine Tiny EN (int8)",
                audioDurationSeconds = 5.0f,
                decodeWallTimeMs = 310L,
                rtf = 0.062f,
                nativeHeapDeltaMb = 14.5f,
                transcriptText = "The birch canoe slid on the smooth planks",
            ),
            BenchmarkRunEntity(
                id = UuidV7.generate(1_700_000_010_001L),
                batchId = "batch_1",
                createdAtEpochMs = 1_700_000_010_001L,
                clipLabel = "Calibration 5s",
                modelId = ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8,
                modelName = "NeMo Parakeet TDT 0.6B v2 (int8)",
                audioDurationSeconds = 5.0f,
                decodeWallTimeMs = 640L,
                rtf = 0.128f,
                nativeHeapDeltaMb = 48.2f,
                transcriptText = "The birch canoe slid on the smooth planks.",
            ),
        )
        benchmarkDao.insertAll(benchEntries)
        val storedBench = benchmarkDao.observeAllRuns().first()
        assertEquals(2, storedBench.size)

        benchmarkDao.clearAll()
        assertTrue(benchmarkDao.observeAllRuns().first().isEmpty())
    }

    @Test
    fun batteryEcoPolicyEvaluator_triggersBelow25PercentOnlyWhenDischargingAndNotAlreadyEco() {
        // 24% discharging in PERFORMANCE -> true
        assertTrue(
            BatteryEcoPolicyEvaluator.shouldTriggerAutoEco(
                batteryPercent = 24,
                isCharging = false,
                autoEcoEnabled = true,
                smartAutomationUnlocked = true,
                activeMode = CaptureMode.PERFORMANCE,
            )
        )

        // 25% discharging -> false
        assertFalse(
            BatteryEcoPolicyEvaluator.shouldTriggerAutoEco(
                batteryPercent = 25,
                isCharging = false,
                autoEcoEnabled = true,
                smartAutomationUnlocked = true,
                activeMode = CaptureMode.PERFORMANCE,
            )
        )

        // 15% charging -> false
        assertFalse(
            BatteryEcoPolicyEvaluator.shouldTriggerAutoEco(
                batteryPercent = 15,
                isCharging = true,
                autoEcoEnabled = true,
                smartAutomationUnlocked = true,
                activeMode = CaptureMode.BALANCED,
            )
        )

        // 18% discharging but already ECO -> false
        assertFalse(
            BatteryEcoPolicyEvaluator.shouldTriggerAutoEco(
                batteryPercent = 18,
                isCharging = false,
                autoEcoEnabled = true,
                smartAutomationUnlocked = true,
                activeMode = CaptureMode.ECO,
            )
        )

        // Pro Smart Automation locked -> false
        assertFalse(
            BatteryEcoPolicyEvaluator.shouldTriggerAutoEco(
                batteryPercent = 10,
                isCharging = false,
                autoEcoEnabled = true,
                smartAutomationUnlocked = false,
                activeMode = CaptureMode.PERFORMANCE,
            )
        )

        val batteryIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 22)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        }
        assertEquals(22 to false, BatteryEcoPolicyEvaluator.extractBatteryStatus(batteryIntent))
    }

    @Test
    fun transcriptExporter_formatsMarkdownAndTxt_grantsFileProviderReadPermission_andRetranscribes() = runBlocking {
        val exporter = TranscriptExporter(app, zoneId = ZoneOffset.UTC)

        val vaultDir = File(app.filesDir, "audio_vault").apply { mkdirs() }
        val wavFile = File(vaultDir, "utt_vault_1.wav")
        val sineSamples = FloatArray(16_000) { i -> (i % 100) / 200.0f }
        AudioChunkDecoder.writePcm16kMonoWavBlocking(sineSamples, wavFile)

        val item = TranscriptEntity(
            id = "019363b4-7c10-7000-8a12-4f91a2c3d4e5",
            createdAtEpochMs = 1_764_083_110_000L, // 2025-11-25T15:05:10Z
            durationMs = 5_000L,
            text = "Initial moonshine draft",
            cleanText = "Initial moonshine draft",
            captureMode = CaptureMode.PERFORMANCE.name,
            modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
            inferenceMs = 200L,
            rtf = 0.04f,
            audioVaultPath = wavFile.absolutePath,
            audioFormat = "wav",
            audioBytes = wavFile.length(),
        )
        db.transcriptDao().upsert(item)

        val txt = exporter.formatAsTxt(listOf(item))
        assertTrue(txt.contains("[15:05:10] 2025-11-25"))
        assertTrue(txt.contains("Initial moonshine draft"))

        val md = exporter.formatAsMarkdown(listOf(item))
        assertTrue(md.contains("# LOCALMIC TRANSCRIPT EXPORT"))
        assertTrue(md.contains("## [15:05:10] 2025-11-25"))
        assertTrue(md.contains("Initial moonshine draft"))

        val mdShareChooser = exporter.createShareFileIntent(listOf(item), asMarkdown = true)
        assertTrue((mdShareChooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        @Suppress("DEPRECATION")
        val innerSendIntent = mdShareChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(innerSendIntent)
        assertTrue(((innerSendIntent!!.flags) and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals("text/markdown", innerSendIntent.type)
        assertNotNull(innerSendIntent.clipData)

        val audioShareChooser = exporter.createShareAudioVaultIntent(item)
        assertNotNull(audioShareChooser)
        assertTrue((audioShareChooser!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        @Suppress("DEPRECATION")
        val innerAudioIntent = audioShareChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(innerAudioIntent)
        assertEquals("audio/wav", innerAudioIntent!!.type)
        assertTrue((innerAudioIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        // Verify retranscribeVaultItem updates text, modelId, and persists into TranscriptDao
        val fakeActor = AsrEngineActor(
            backend = object : SherpaNativeBackend {
                override fun createVad(
                    modelPath: String,
                    threshold: Float,
                    windowSize: Int,
                    sampleRateHz: Int,
                ): NativeVadSession = error("VAD unused in retranscribe test")

                override fun createRecognizer(spec: SherpaModelSpec): NativeOfflineRecognizerSession {
                    return object : NativeOfflineRecognizerSession {
                        override val modelSpec: SherpaModelSpec = spec
                        override fun decodeWaveform(pcm16k: FloatArray, sampleRateHz: Int): String {
                            return "Re-transcribed with Parakeet punctuation."
                        }
                        override fun close() {}
                    }
                }
            }
        )
        val modelManager = ModelManager(app)
        val updated = exporter.retranscribeVaultItem(
            item = item,
            targetModelId = ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8,
            decoder = AudioChunkDecoder(),
            engineActor = fakeActor,
            modelManager = modelManager,
            transcriptDao = db.transcriptDao(),
        )
        assertEquals("Re-transcribed with Parakeet punctuation.", updated.text)
        assertEquals(ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8, updated.modelId)
        assertEquals(
            "Re-transcribed with Parakeet punctuation.",
            db.transcriptDao().getById(item.id)?.text,
        )

        // Also verify bundled calibration sample helper decodes 5s @ 16kHz PCM cleanly
        val calibrationPcm = modelManager.loadCalibrationSamplePcm16k()
        assertTrue("Expected ~5s 16kHz PCM (>= 75000 samples), got ${calibrationPcm.size}", calibrationPcm.size >= 75_000)
    }

    @Test
    fun bluetoothConnectPromptMonitor_postsActionableNotificationWhenIdle_andNeverStartsServiceDirectly() {
        val shadowApp = Shadows.shadowOf(app)
        // Drain any stale started-service records before test
        while (shadowApp.nextStartedService != null) {
            // clear queue
        }

        val proEntitlementRepo = object : EntitlementRepository {
            override val entitlementState: StateFlow<EntitlementState> =
                MutableStateFlow(EntitlementState(isProUnlocked = true, distributionChannel = "OSS"))
            override fun hasFeature(feature: ProFeature): Boolean = true
            override suspend fun refreshEntitlements() {}
        }

        var currentCaptureState = CaptureState.IDLE
        val monitor = BluetoothConnectPromptMonitor(
            context = app,
            entitlementRepository = proEntitlementRepo,
            preferencesProvider = { AppPreferences(bluetoothConnectPromptEnabled = true) },
            captureStateProvider = { currentCaptureState },
        )

        val notifManager = app.getSystemService(NotificationManager::class.java)
        val shadowNotifManager = Shadows.shadowOf(notifManager)
        notifManager.cancelAll()

        // Connect BLE headset while IDLE -> MUST post actionable notification and NEVER start FGS directly
        monitor.onInputDevicesAdded(
            listOf(
                AudioInputDeviceDescriptor(
                    id = 501,
                    type = AudioDeviceInfo.TYPE_BLE_HEADSET,
                    productName = "Pixel Buds Pro 2",
                )
            )
        )

        assertNull(
            "BluetoothConnectPromptMonitor MUST NOT auto-start CaptureForegroundService in background",
            shadowApp.nextStartedService,
        )

        val posted: Notification? =
            shadowNotifManager.getNotification(BluetoothConnectPromptMonitor.NOTIFICATION_ID_BT_PROMPT)
        assertNotNull("Expected Bluetooth Mic Ready notification to be posted", posted)
        assertEquals(
            "Bluetooth Mic Ready",
            posted!!.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(1, posted.actions?.size ?: 0)
        assertEquals("START LOCALMIC", posted.actions[0].title.toString())
        assertNotNull(posted.actions[0].actionIntent)

        // Dismiss and verify connecting while already LISTENING does NOT post prompt
        monitor.dismissPromptNotification()
        assertNull(shadowNotifManager.getNotification(BluetoothConnectPromptMonitor.NOTIFICATION_ID_BT_PROMPT))

        currentCaptureState = CaptureState.LISTENING
        monitor.onInputDevicesAdded(
            listOf(
                AudioInputDeviceDescriptor(
                    id = 502,
                    type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    productName = "Sony LinkBuds",
                )
            )
        )
        assertNull(shadowNotifManager.getNotification(BluetoothConnectPromptMonitor.NOTIFICATION_ID_BT_PROMPT))
        assertNull(shadowApp.nextStartedService)
    }
}
