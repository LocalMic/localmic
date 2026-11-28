package org.localmic.app.billing

import android.util.Log
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.LocalMicApplication
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelManager
import org.localmic.app.audio.AudioVaultManager
import org.localmic.app.audio.CommittedUtteranceAudio
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionPolicy
import org.localmic.app.audio.VaultRetentionTtl
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.AudioRetentionWorker
import org.localmic.app.data.CaptureDatabase
import org.localmic.app.data.OutboxJobEntity
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7
import org.localmic.app.routing.CaptureWebhookEngineInfo
import org.localmic.app.routing.CaptureWebhookEnvelope
import org.localmic.app.routing.OutboxJobPayload
import org.localmic.app.routing.RoutingEngine
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase5RetentionAndEntitlementTest {

    private lateinit var app: LocalMicApplication
    private lateinit var database: CaptureDatabase

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as LocalMicApplication
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, config)

        database = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        runCatching { database.close() }
        File(app.cacheDir, AudioVaultManager.EPHEMERAL_DIR_NAME).deleteRecursively()
        File(app.filesDir, AudioVaultManager.VAULT_DIR_NAME).deleteRecursively()
        File(app.filesDir, "outbox_audio").deleteRecursively()
    }

    @Test
    fun audioRetentionWorker_schedulePeriodic_enqueuesHourlyUniquePeriodicWork() {
        AudioRetentionWorker.schedulePeriodic(app)

        val workInfos = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork(AudioRetentionWorker.UNIQUE_PERIODIC_WORK)
            .get()

        assertEquals(1, workInfos.size)
        val info = workInfos.single()
        assertTrue(
            "Expected periodic work to be ENQUEUED or RUNNING, got ${info.state}",
            info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING,
        )
        assertNotNull(info.periodicityInfo)
        assertEquals(60L * 60L * 1_000L, info.periodicityInfo?.repeatIntervalMillis)
    }

    @Test
    fun audioRetentionWorker_sweepsEphemeralOrphans_enforcesTtlAndQuota_reconcilesRoomAndOutbox() = runBlocking {
        val nowMs = 1_765_000_000_000L
        val unlockedEntitlement = StaticEntitlementRepository(isUnlocked = true)
        val vaultManager = AudioVaultManager(
            context = app,
            entitlementRepository = unlockedEntitlement,
            clockEpochMs = { nowMs },
        )

        // 1. Ephemeral cache: 1 stale (>1h) orphan + 1 fresh (<1h) active chunk
        val staleEphemeral = vaultManager.createEphemeralChunkFile("orphan_stale", "ogg").apply {
            writeBytes(ByteArray(256) { 0x11 })
            setLastModified(nowMs - 2L * 60L * 60L * 1_000L) // 2 hours old -> prune
        }
        val freshEphemeral = vaultManager.createEphemeralChunkFile("active_fresh", "ogg").apply {
            writeBytes(ByteArray(256) { 0x22 })
            setLastModified(nowMs - 15L * 60L * 1_000L) // 15 minutes old -> preserve
        }

        // 2. Vault files:
        //    - expiredFile: 10 days old (exceeds 7d TTL -> prune)
        //    - oldestWithinTtl: 3 days old, 700 bytes (pruned by 1000-byte quota cap)
        //    - newestWithinTtl: 1 day old, 700 bytes (survives TTL & 1000-byte quota cap)
        vaultManager.vaultDir.mkdirs()
        val expiredFile = File(vaultManager.vaultDir, "utt_expired.ogg").apply {
            writeBytes(ByteArray(500) { 0x33 })
            setLastModified(nowMs - 10L * AudioVaultManager.MILLIS_PER_DAY)
        }
        val oldestWithinTtl = File(vaultManager.vaultDir, "utt_quota_oldest.ogg").apply {
            writeBytes(ByteArray(700) { 0x44 })
            setLastModified(nowMs - 3L * AudioVaultManager.MILLIS_PER_DAY)
        }
        val newestWithinTtl = File(vaultManager.vaultDir, "utt_survivor.ogg").apply {
            writeBytes(ByteArray(700) { 0x55 })
            setLastModified(nowMs - 1L * AudioVaultManager.MILLIS_PER_DAY)
        }

        // Seed Room transcripts referencing all 3 vault files + 1 already-missing ghost path
        val transcriptDao = database.transcriptDao()
        val rowExpired = buildTranscript("utt_expired", nowMs - 10_000L, expiredFile)
        val rowQuota = buildTranscript("utt_quota_oldest", nowMs - 5_000L, oldestWithinTtl)
        val rowSurvivor = buildTranscript("utt_survivor", nowMs - 1_000L, newestWithinTtl)
        val rowGhost = buildTranscript(
            "utt_ghost",
            nowMs - 2_000L,
            File(vaultManager.vaultDir, "non_existent_clip.ogg"),
        )
        transcriptDao.upsert(rowExpired)
        transcriptDao.upsert(rowQuota)
        transcriptDao.upsert(rowSurvivor)
        transcriptDao.upsert(rowGhost)

        // 3. Outbox staged audio:
        //    - referencedStaged (>2h old, but referenced by pending OutboxJobEntity -> preserve)
        //    - unreferencedStaged (>2h old, not referenced -> prune)
        //    - freshUnreferenced (<1h old -> preserve)
        val outboxDir = File(app.filesDir, "outbox_audio").apply { mkdirs() }
        val referencedStaged = File(outboxDir, "utt_queued_webhook.ogg").apply {
            writeBytes(ByteArray(320) { 0x66 })
            setLastModified(nowMs - 3L * 60L * 60L * 1_000L)
        }
        val unreferencedStaged = File(outboxDir, "utt_orphan_webhook.ogg").apply {
            writeBytes(ByteArray(320) { 0x77 })
            setLastModified(nowMs - 3L * 60L * 60L * 1_000L)
        }
        val freshUnreferencedStaged = File(outboxDir, "utt_fresh_staging.ogg").apply {
            writeBytes(ByteArray(320) { 0x7A })
            setLastModified(nowMs - 10L * 60L * 1_000L)
        }

        val queuedPayload = OutboxJobPayload(
            envelope = CaptureWebhookEnvelope(
                utteranceId = "utt_queued_webhook",
                capturedAt = CaptureWebhookEnvelope.formatCapturedAtIsoUtc(nowMs),
                durationMs = 1500L,
                text = "Queued offline multipart utterance",
                routedBody = "Queued offline multipart utterance",
                engine = CaptureWebhookEngineInfo(
                    mode = CaptureMode.PERFORMANCE.name,
                    model = ModelManager.MODEL_MOONSHINE_TINY_EN,
                    rtf = 0.04f,
                ),
            ),
            targetUrl = "https://example.org/webhook",
            stagedOutboxAudioPath = referencedStaged.absolutePath,
        )
        database.outboxJobDao().upsert(
            OutboxJobEntity(
                jobId = UuidV7.generate(nowMs),
                utteranceId = "utt_queued_webhook",
                destinationType = RoutingEngine.DESTINATION_WEBHOOK_MULTIPART,
                payloadJson = RoutingEngine.payloadJsonCodec.encodeToString(queuedPayload),
            )
        )

        // Execute sweep with 7-day TTL and 1,000-byte Vault cap via direct sweep helper
        val customVaultPolicy = VaultRetentionPolicy(
            ttl = VaultRetentionTtl.DAYS_7,
            maxStorageBytes = 1_000L,
            preferredFormat = VaultAudioFormat.OGG_OPUS,
        )
        // First prune with custom byte-level quota, then run full worker reconciliation
        val customPrefs = AppPreferences(
            vaultEnabled = true,
            vaultRetentionTtl = VaultRetentionTtl.DAYS_7,
            vaultMaxStorageGb = 1,
        )
        val prePrune = vaultManager.pruneVault(policy = customVaultPolicy)
        assertEquals(1, prePrune.deletedOrphanCacheCount)
        assertEquals(1, prePrune.deletedExpiredCount)
        assertEquals(1, prePrune.deletedQuotaCount)
        assertEquals(700L, prePrune.remainingVaultBytes)

        val sweepSummary = AudioRetentionWorker.executeRetentionSweep(
            app = app,
            vaultManager = vaultManager,
            database = database,
            preferences = customPrefs,
        )

        // Ephemeral assertions
        assertFalse("Stale >1h ephemeral file must be swept", staleEphemeral.exists())
        assertTrue("Fresh <1h ephemeral file must be preserved", freshEphemeral.exists())

        // Vault file assertions
        assertFalse(expiredFile.exists())
        assertFalse(oldestWithinTtl.exists())
        assertTrue(newestWithinTtl.exists())

        // Room reconciliation assertions (3 pruned/ghost rows cleared; 1 survivor retained)
        assertEquals(3, sweepSummary.reconciledDbRows)
        assertNull(transcriptDao.getById("utt_expired")?.audioVaultPath)
        assertNull(transcriptDao.getById("utt_expired")?.audioBytes)
        assertNull(transcriptDao.getById("utt_quota_oldest")?.audioVaultPath)
        assertNull(transcriptDao.getById("utt_ghost")?.audioVaultPath)

        val survivingRow = transcriptDao.getById("utt_survivor")
        assertNotNull(survivingRow)
        assertEquals(newestWithinTtl.absolutePath, survivingRow?.audioVaultPath)
        assertEquals(700L, survivingRow?.audioBytes)

        // Outbox staging orphan assertions
        assertEquals(1, sweepSummary.deletedOutboxOrphans)
        assertTrue("Pending outbox audio must be preserved", referencedStaged.exists())
        assertFalse("Unreferenced >1h outbox audio must be swept", unreferencedStaged.exists())
        assertTrue("Fresh <1h outbox staging file must be preserved", freshUnreferencedStaged.exists())

        // Also verify ListenableWorker execution path via TestListenableWorkerBuilder
        val worker = TestListenableWorkerBuilder<AudioRetentionWorker>(app).build()
        val workerResult = worker.doWork()
        assertTrue(workerResult is ListenableWorker.Result.Success)
    }

    @Test
    fun freeTierEntitlement_gatesAllFiveProFeatures_andPurgesEphemeralAudioOnCommit() = runBlocking {
        val lockedEntitlement = StaticEntitlementRepository(isUnlocked = false, channel = "PLAY")

        for (feature in ProFeature.entries) {
            assertFalse(
                "Expected $feature to be locked on Free tier",
                lockedEntitlement.hasFeature(feature),
            )
        }
        assertEquals(5, ProFeature.entries.size)

        val vaultManager = AudioVaultManager(
            context = app,
            entitlementRepository = lockedEntitlement,
        )
        val pcm = FloatArray(8_000) { idx -> kotlin.math.sin(idx * 0.05).toFloat() * 0.2f }
        val stagedWav = vaultManager.stageEphemeralUtterance(
            utteranceId = "free_utt_01",
            pcm16k = pcm,
            format = VaultAudioFormat.WAV_PCM16,
        )
        assertTrue(stagedWav.exists())

        val outcome = vaultManager.finalizeUtteranceAudio(
            utteranceId = "free_utt_01",
            pcm16k = pcm,
            stagedCacheFile = stagedWav,
            vaultEnabledByUser = true,
            policy = VaultRetentionPolicy(preferredFormat = VaultAudioFormat.WAV_PCM16),
        )

        assertEquals(CommittedUtteranceAudio.DeletedEphemeral, outcome)
        assertFalse("Free tier must immediately purge staged ephemeral audio", stagedWav.exists())
        assertEquals(0L, vaultManager.computeVaultUsageBytesBlocking())
    }

    private fun buildTranscript(id: String, createdAtMs: Long, vaultFile: File): TranscriptEntity {
        return TranscriptEntity(
            id = id,
            createdAtEpochMs = createdAtMs,
            durationMs = 2_000L,
            text = "Transcript for $id",
            cleanText = "Transcript for $id",
            captureMode = CaptureMode.PERFORMANCE.name,
            modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
            inferenceMs = 120L,
            rtf = 0.06f,
            audioVaultPath = vaultFile.absolutePath,
            audioFormat = "ogg",
            audioBytes = vaultFile.length().takeIf { it > 0L } ?: 512L,
        )
    }

    private class StaticEntitlementRepository(
        isUnlocked: Boolean,
        channel: String = "PLAY",
    ) : EntitlementRepository {
        private val state = MutableStateFlow(
            EntitlementState(
                isProUnlocked = isUnlocked,
                distributionChannel = channel,
            )
        )
        override val entitlementState: StateFlow<EntitlementState> = state
        override fun hasFeature(feature: ProFeature): Boolean = state.value.isProUnlocked
        override suspend fun refreshEntitlements() = Unit
    }
}
