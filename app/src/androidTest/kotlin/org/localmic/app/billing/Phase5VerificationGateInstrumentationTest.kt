package org.localmic.app.billing

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.BuildConfig
import org.localmic.app.LocalMicApplication
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionTtl
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.AudioRetentionWorker
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7

@RunWith(AndroidJUnit4::class)
class Phase5VerificationGateInstrumentationTest {

    @Test
    fun gate5_openCoreFlavorEntitlementAndAudioRetentionSweepOnDevice() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LocalMicApplication>()
        val entitlement = app.entitlementRepository.entitlementState.value

        assertEquals(BuildConfig.DISTRIBUTION_CHANNEL, entitlement.distributionChannel)
        if (BuildConfig.DISTRIBUTION_CHANNEL == "OSS") {
            assertTrue(entitlement.isProUnlocked)
            assertTrue(app.entitlementRepository.hasFeature(ProFeature.RAW_AUDIO_VAULT))
        }

        // Seed an >1h orphaned ephemeral cache file + over-cap vault file + Room row
        val nowMs = System.currentTimeMillis()
        val staleOrphan = File(app.audioVaultManager.ephemeralCacheDir.apply { mkdirs() }, "gate5_orphan.ogg").apply {
            writeBytes(ByteArray(2_048) { 0x11 })
            setLastModified(nowMs - 2L * 60L * 60L * 1_000L)
        }
        val freshEphemeral = File(app.audioVaultManager.ephemeralCacheDir, "gate5_inflight.ogg").apply {
            writeBytes(ByteArray(1_024) { 0x22 })
            setLastModified(nowMs)
        }

        val expiredId = UuidV7.generate(nowMs - 10L * 24L * 60L * 60L * 1_000L)
        val expiredVaultFile = File(app.audioVaultManager.vaultDir.apply { mkdirs() }, "$expiredId.ogg").apply {
            writeBytes(ByteArray(4_096) { 0x33 })
            setLastModified(nowMs - 10L * 24L * 60L * 60L * 1_000L)
        }

        app.database.transcriptDao().upsert(
            TranscriptEntity(
                id = expiredId,
                createdAtEpochMs = nowMs - 10L * 24L * 60L * 60L * 1_000L,
                durationMs = 2_000L,
                text = "Phase 5 retention sweep test",
                cleanText = "Phase 5 retention sweep test",
                captureMode = "PERFORMANCE",
                modelId = "sherpa-onnx-moonshine-tiny-en-int8",
                inferenceMs = 45L,
                rtf = 0.02f,
                audioVaultPath = expiredVaultFile.absolutePath,
                audioFormat = VaultAudioFormat.OGG_OPUS.extension,
                audioBytes = expiredVaultFile.length(),
            )
        )

        try {
            val summary = AudioRetentionWorker.executeRetentionSweep(
                app = app,
                preferences = AppPreferences(
                    vaultRetentionTtl = VaultRetentionTtl.DAYS_7,
                    vaultMaxStorageGb = 2,
                    vaultAudioFormat = VaultAudioFormat.OGG_OPUS,
                ),
            )

            assertFalse("Stale >1h ephemeral cache file must be swept", staleOrphan.exists())
            assertTrue("Fresh <1h ephemeral file must remain untouched", freshEphemeral.exists())
            assertFalse("Expired >7d vault file must be pruned", expiredVaultFile.exists())
            assertTrue(summary.deletedEphemeralOrphans >= 1)
            assertTrue(summary.deletedExpiredVault >= 1)

            val updatedRow = app.database.transcriptDao().getById(expiredId)
            assertNull("Pruned vault file reference must be cleared in Room", updatedRow?.audioVaultPath)
        } finally {
            staleOrphan.delete()
            freshEphemeral.delete()
            expiredVaultFile.delete()
            app.database.transcriptDao().deleteById(expiredId)
        }
    }
}
