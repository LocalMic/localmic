package org.localmic.app.data

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.localmic.app.LocalMicApplication
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelManager
import org.localmic.app.asr.RemoteWhisperTranscriber
import org.localmic.app.asr.SherpaOfflineTranscriber
import org.localmic.app.audio.AudioChunkDecoder
import org.localmic.app.audio.CaptureForegroundService
import org.localmic.app.audio.CommittedUtteranceAudio
import org.localmic.app.billing.ProFeature

/**
 * Drains queued `ECO` mode `.ogg` chunks into transcripts when charging (or on manual trigger)
 * and dispatches resulting utterances through [org.localmic.app.routing.RoutingEngine].
 */
class EcoDrainWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val app = applicationContext as? LocalMicApplication ?: return@withContext Result.success()
        val pendingDao = app.database.pendingChunkDao()

        val queued = pendingDao.listOldestFirst()
        if (queued.isEmpty()) {
            CaptureForegroundService.syncStorageAndEcoQueueTelemetry(
                pendingCount = 0,
                vaultBytes = app.audioVaultManager.computeVaultUsageBytesBlocking(),
            )
            return@withContext Result.success()
        }

        val prefs = app.preferencesRepository.currentPreferences()
        val resolvedModelId = prefs.activeModelId.takeIf { candidate ->
            candidate == ModelManager.MODEL_MOONSHINE_TINY_EN || app.modelManager.isModelInstalled(candidate)
        } ?: ModelManager.MODEL_MOONSHINE_TINY_EN

        val decoder = AudioChunkDecoder()
        val localTranscriber = SherpaOfflineTranscriber(
            engineActor = app.asrEngineActor,
            modelManager = app.modelManager,
            modelId = resolvedModelId,
        )
        val transcriber = if (prefs.remoteAsrEnabled &&
            prefs.remoteAsrUrl.isNotBlank() &&
            app.entitlementRepository.hasFeature(ProFeature.OUTBOX_WEBHOOKS)
        ) {
            RemoteWhisperTranscriber(
                endpointUrl = prefs.remoteAsrUrl,
                apiKey = prefs.remoteAsrApiKey,
                remoteModelName = prefs.remoteAsrModel,
                fallbackTranscriber = localTranscriber,
            )
        } else {
            localTranscriber
        }

        var shouldRetryLater = false

        for (chunk in queued) {
            val stagingFile = File(chunk.oggFilePath)
            if (!stagingFile.isFile || stagingFile.length() <= 0L) {
                pendingDao.deleteById(chunk.id)
                continue
            }

            try {
                val pcm16k = decoder.decodeFile(stagingFile)
                val asrResult = transcriber.transcribe(pcm16k)
                val trimmedText = asrResult.text.trim()

                if (trimmedText.isNotEmpty()) {
                    val willPersistVault = prefs.vaultEnabled &&
                        app.entitlementRepository.hasFeature(ProFeature.RAW_AUDIO_VAULT)
                    val stagedOutboxAudio = app.routingEngine.stageOutboxAudioIfNeeded(
                        utteranceId = chunk.id,
                        sourceAudioFile = stagingFile,
                        willPersistInVault = willPersistVault,
                        prefs = prefs,
                    )

                    val committedAudio = app.audioVaultManager.finalizeUtteranceAudio(
                        utteranceId = chunk.id,
                        pcm16k = pcm16k,
                        stagedCacheFile = stagingFile,
                        vaultEnabledByUser = prefs.vaultEnabled,
                        policy = prefs.toVaultRetentionPolicy(),
                        capturedAtEpochMs = chunk.createdAtEpochMs,
                    )
                    val persisted = committedAudio as? CommittedUtteranceAudio.PersistedInVault

                    app.routingEngine.commitAndRouteUtterance(
                        utteranceId = chunk.id,
                        createdAtEpochMs = chunk.createdAtEpochMs,
                        durationMs = chunk.durationMs.takeIf { it > 0L } ?: asrResult.audioDurationMs,
                        rawText = trimmedText,
                        captureMode = CaptureMode.ECO.name,
                        modelId = asrResult.modelId,
                        inferenceMs = asrResult.inferenceMs,
                        rtf = asrResult.rtf,
                        persistedVaultFile = persisted?.file,
                        persistedAudioFormat = persisted?.format?.extension,
                        persistedAudioBytes = persisted?.sizeBytes,
                        stagedOutboxAudioFile = stagedOutboxAudio,
                        prefs = prefs,
                    )
                }

                pendingDao.deleteById(chunk.id)
                if (stagingFile.exists() &&
                    stagingFile.parentFile?.canonicalPath != app.audioVaultManager.vaultDir.canonicalPath
                ) {
                    runCatching { stagingFile.delete() }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (chunk.retryCount + 1 >= MAX_CHUNK_RETRIES) {
                    pendingDao.deleteById(chunk.id)
                    runCatching {
                        if (stagingFile.exists()) stagingFile.delete()
                    }
                } else {
                    pendingDao.incrementRetry(chunk.id)
                    shouldRetryLater = true
                }
            }
        }

        val remainingCount = pendingDao.listOldestFirst().size
        CaptureForegroundService.syncStorageAndEcoQueueTelemetry(
            pendingCount = remainingCount,
            vaultBytes = app.audioVaultManager.computeVaultUsageBytesBlocking(),
        )

        if (shouldRetryLater) Result.retry() else Result.success()
    }

    companion object {
        const val UNIQUE_WORK_CHARGING = "localmic_eco_drain_charging"
        const val UNIQUE_WORK_IMMEDIATE = "localmic_eco_drain_immediate"
        private const val MAX_CHUNK_RETRIES = 5

        fun enqueueWhenCharging(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .build()
            val request = OneTimeWorkRequestBuilder<EcoDrainWorker>()
                .setConstraints(constraints)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_CHARGING,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
            }
        }

        fun enqueueImmediateDrain(context: Context) {
            val request = OneTimeWorkRequestBuilder<EcoDrainWorker>()
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_IMMEDIATE,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }
        }
    }
}

/**
 * Periodic sweeper enforcing Pro Audio Vault TTL (`7d`, `30d`, `90d`, `Unlimited`),
 * GB quota caps, and ephemeral cache orphan cleanup.
 */
class AudioRetentionWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? LocalMicApplication ?: return@withContext Result.success()
        val prefs = app.preferencesRepository.currentPreferences()
        val report = app.audioVaultManager.pruneVault(prefs.toVaultRetentionPolicy())
        CaptureForegroundService.syncVaultBytesTelemetry(report.remainingVaultBytes)
        Result.success()
    }

    companion object {
        const val UNIQUE_PERIODIC_WORK = "localmic_audio_retention_periodic"

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<AudioRetentionWorker>(
                1L,
                TimeUnit.HOURS,
            ).build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_PERIODIC_WORK,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}

/**
 * Durable outbox dispatcher flushing SAF Markdown, `localmic.capture.v1` JSON/Multipart Webhooks,
 * and Android Intent jobs in strict chronological order with idempotency keys.
 */
class OutboxDispatchWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? LocalMicApplication ?: return@withContext Result.success()
        val ignoreBackoff = inputData.getBoolean(KEY_IGNORE_BACKOFF, false)
        val report = app.routingEngine.flushDueJobs(ignoreRetryBackoff = ignoreBackoff)
        if (report.retryScheduledCount > 0 || report.remainingCount > 0) {
            enqueueWhenNetworkConnected(applicationContext)
            if (report.retryScheduledCount > 0) {
                return@withContext Result.retry()
            }
        }
        Result.success()
    }

    companion object {
        const val UNIQUE_WORK_NAME = "localmic_outbox_dispatch"
        const val UNIQUE_CONNECTED_WORK_NAME = "localmic_outbox_dispatch_connected"
        const val KEY_IGNORE_BACKOFF = "ignore_backoff"

        fun enqueueImmediate(context: Context, ignoreBackoff: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<OutboxDispatchWorker>()
                .setInputData(workDataOf(KEY_IGNORE_BACKOFF to ignoreBackoff))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10L, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }
        }

        fun enqueueWhenNetworkConnected(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<OutboxDispatchWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_IGNORE_BACKOFF to true))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10L, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_CONNECTED_WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}
