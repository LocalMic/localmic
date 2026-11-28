package org.localmic.app.routing

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import androidx.core.net.toUri
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.localmic.app.billing.EntitlementRepository
import org.localmic.app.billing.ProFeature
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.OutboxDispatchWorker
import org.localmic.app.data.OutboxJobDao
import org.localmic.app.data.OutboxJobEntity
import org.localmic.app.data.TranscriptDao
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7

fun interface NetworkConnectivityChecker {
    fun isNetworkOnline(): Boolean
}

@Serializable
data class OutboxJobPayload(
    val envelope: CaptureWebhookEnvelope,
    val targetUrl: String = "",
    val authToken: String = "",
    val treeUri: String = "",
    val includeAudioLink: Boolean = false,
    val audioFilePath: String? = null,
    val stagedOutboxAudioPath: String? = null,
    val intentAction: String = RoutingEngine.ACTION_TRANSCRIPT_READY,
    val targetPackage: String = "",
    val targetUriTemplate: String = "",
    val launchAsActivity: Boolean = false,
)

data class OutboxFlushReport(
    val attemptedCount: Int,
    val deliveredCount: Int,
    val retryScheduledCount: Int,
    val failedPermanentlyCount: Int,
    val remainingCount: Int,
)

/**
 * Evaluates [PrefixCommandParser], persists [TranscriptEntity] + durable [OutboxJobEntity] rows,
 * fires `org.localmic.TRANSCRIPT_READY` automation broadcasts, and flushes due outbox jobs in
 * strict chronological UUIDv7 order.
 */
class RoutingEngine(
    private val context: Context,
    private val transcriptDao: TranscriptDao,
    private val outboxJobDao: OutboxJobDao,
    private val entitlementRepository: EntitlementRepository,
    private val markdownDestination: MarkdownFolderDestination,
    private val webhookDestination: WebhookDestination,
    private val prefixParser: PrefixCommandParser = PrefixCommandParser(),
    private val networkChecker: NetworkConnectivityChecker = AndroidNetworkConnectivityChecker(context),
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val scheduleWorkHooks: Boolean = true,
) {
    private val dispatchMutex = Mutex()
    private val outboxAudioStagingDir: File = File(context.applicationContext.filesDir, OUTBOX_AUDIO_DIR)

    /**
     * Copies [sourceAudioFile] into durable `filesDir/outbox_audio/` if multipart webhook delivery
     * is enabled and Vault persistence will not retain a permanent copy.
     */
    fun stageOutboxAudioIfNeeded(
        utteranceId: String,
        sourceAudioFile: File?,
        willPersistInVault: Boolean,
        prefs: AppPreferences,
    ): File? {
        if (!prefs.webhookIncludeAudio) return null
        if (!entitlementRepository.hasFeature(ProFeature.OUTBOX_WEBHOOKS)) return null
        if (willPersistInVault) return null
        val validSource = sourceAudioFile?.takeIf { it.isFile && it.length() > 0L } ?: return null

        val hasAnyWebhookCandidate = (prefs.webhookEnabled && prefs.webhookUrl.isNotBlank()) ||
            prefs.resolvedPrefixRules().any {
                it.enabled && it.actionType == PrefixTargetAction.CUSTOM_WEBHOOK && it.targetWebhookUrl.isNotBlank()
            }
        if (!hasAnyWebhookCandidate) return null

        return runCatching {
            outboxAudioStagingDir.mkdirs()
            val ext = validSource.extension.ifEmpty { "ogg" }
            val dst = File(outboxAudioStagingDir, "$utteranceId.$ext")
            validSource.copyTo(dst, overwrite = true)
            dst
        }.getOrNull()
    }

    /**
     * Parses prefixes, persists [TranscriptEntity] and chronological [OutboxJobEntity] rows,
     * emits `org.localmic.TRANSCRIPT_READY`, and triggers local/network outbox workers.
     */
    suspend fun commitAndRouteUtterance(
        utteranceId: String,
        createdAtEpochMs: Long,
        durationMs: Long,
        rawText: String,
        captureMode: String,
        modelId: String,
        inferenceMs: Long,
        rtf: Float,
        persistedVaultFile: File?,
        persistedAudioFormat: String?,
        persistedAudioBytes: Long?,
        stagedOutboxAudioFile: File? = null,
        prefs: AppPreferences,
        deviceLabel: String = CaptureWebhookEnvelope.defaultDeviceLabel(),
    ): TranscriptEntity = withContext(Dispatchers.IO) {
        val trimmedRaw = rawText.trim()
        val canParsePrefixes = prefs.prefixRoutingEnabled &&
            entitlementRepository.hasFeature(ProFeature.PREFIX_COMMAND_ROUTER)

        val parseResult = if (canParsePrefixes) {
            prefixParser.parse(trimmedRaw, prefs.resolvedPrefixRules())
        } else {
            PrefixParseResult(rawText = trimmedRaw, cleanText = trimmedRaw, matchedRule = null)
        }
        val matchedRule = parseResult.matchedRule

        val envelope = CaptureWebhookEnvelope(
            utteranceId = utteranceId,
            capturedAt = CaptureWebhookEnvelope.formatCapturedAtIsoUtc(createdAtEpochMs),
            durationMs = durationMs,
            text = trimmedRaw,
            routedBody = parseResult.cleanText,
            prefixTag = parseResult.prefixTag,
            engine = CaptureWebhookEngineInfo(
                mode = captureMode,
                model = modelId,
                rtf = rtf,
            ),
            device = deviceLabel,
        )

        val effectiveAudioFile = persistedVaultFile?.takeIf { it.isFile && it.length() > 0L }
            ?: stagedOutboxAudioFile?.takeIf { it.isFile && it.length() > 0L }

        val jobs = ArrayList<OutboxJobEntity>(3)
        var monotonicOffset = 0L

        fun nextChronologicalJobId(): String {
            val id = UuidV7.generate(createdAtEpochMs + monotonicOffset)
            monotonicOffset += 1L
            return id
        }

        // 1. Markdown SAF Folder Destination
        val canSyncMarkdown = entitlementRepository.hasFeature(ProFeature.MARKDOWN_SAF_APPEND) &&
            prefs.markdownSyncEnabled &&
            prefs.markdownTreeUri.isNotBlank()
        if (canSyncMarkdown) {
            val payload = OutboxJobPayload(
                envelope = envelope,
                treeUri = prefs.markdownTreeUri,
                includeAudioLink = prefs.markdownIncludeAudioLink,
                audioFilePath = effectiveAudioFile?.absolutePath,
            )
            jobs += OutboxJobEntity(
                jobId = nextChronologicalJobId(),
                utteranceId = utteranceId,
                destinationType = DESTINATION_MARKDOWN_SAF,
                payloadJson = payloadJsonCodec.encodeToString(payload),
                attemptCount = 0,
                nextRetryEpochMs = 0L,
            )
        }

        // 2. Outbox Webhook Destination(s)
        if (entitlementRepository.hasFeature(ProFeature.OUTBOX_WEBHOOKS)) {
            val webhookUrls = LinkedHashSet<String>()
            when (matchedRule?.actionType) {
                PrefixTargetAction.MARKDOWN_SAF_ONLY -> Unit
                PrefixTargetAction.CUSTOM_WEBHOOK -> {
                    if (matchedRule.targetWebhookUrl.isNotBlank()) {
                        webhookUrls += matchedRule.targetWebhookUrl.trim()
                    } else if (prefs.webhookEnabled && prefs.webhookUrl.isNotBlank()) {
                        webhookUrls += prefs.webhookUrl.trim()
                    }
                }

                else -> {
                    if (prefs.webhookEnabled && prefs.webhookUrl.isNotBlank()) {
                        webhookUrls += prefs.webhookUrl.trim()
                    }
                }
            }

            for (targetUrl in webhookUrls) {
                val useMultipart = prefs.webhookIncludeAudio && effectiveAudioFile != null
                val destType = if (useMultipart) {
                    DESTINATION_WEBHOOK_MULTIPART
                } else {
                    DESTINATION_WEBHOOK_JSON
                }
                val payload = OutboxJobPayload(
                    envelope = envelope,
                    targetUrl = targetUrl,
                    authToken = prefs.webhookAuthToken,
                    audioFilePath = effectiveAudioFile?.absolutePath,
                    stagedOutboxAudioPath = stagedOutboxAudioFile?.absolutePath,
                )
                jobs += OutboxJobEntity(
                    jobId = nextChronologicalJobId(),
                    utteranceId = utteranceId,
                    destinationType = destType,
                    payloadJson = payloadJsonCodec.encodeToString(payload),
                    attemptCount = 0,
                    nextRetryEpochMs = 0L,
                )
            }
        }

        // Clean up unused staged outbox audio if no webhook job ended up referencing it
        if (stagedOutboxAudioFile != null &&
            jobs.none { it.destinationType == DESTINATION_WEBHOOK_MULTIPART }
        ) {
            runCatching { stagedOutboxAudioFile.delete() }
        }

        // 3. Immediate `org.localmic.TRANSCRIPT_READY` Broadcast & Prefix Android Intent Routing
        var immediateIntentDelivered = false
        if (entitlementRepository.hasFeature(ProFeature.SMART_AUTOMATION) &&
            prefs.broadcastTranscriptReadyEnabled
        ) {
            sendTranscriptReadyBroadcast(
                envelope = envelope,
                targetPackage = prefs.broadcastTargetPackage,
            )
            immediateIntentDelivered = true
        }

        if (matchedRule?.actionType == PrefixTargetAction.ANDROID_INTENT &&
            entitlementRepository.hasFeature(ProFeature.PREFIX_COMMAND_ROUTER)
        ) {
            val payload = OutboxJobPayload(
                envelope = envelope,
                intentAction = matchedRule.targetIntentAction.ifBlank { Intent.ACTION_SEND },
                targetPackage = matchedRule.targetPackageName,
                targetUriTemplate = matchedRule.targetUriTemplate,
                launchAsActivity = matchedRule.targetUriTemplate.isNotBlank() ||
                    matchedRule.targetIntentAction == Intent.ACTION_SEND ||
                    matchedRule.targetIntentAction == Intent.ACTION_VIEW,
            )
            jobs += OutboxJobEntity(
                jobId = nextChronologicalJobId(),
                utteranceId = utteranceId,
                destinationType = DESTINATION_INTENT_BROADCAST,
                payloadJson = payloadJsonCodec.encodeToString(payload),
                attemptCount = 0,
                nextRetryEpochMs = 0L,
            )
        }

        val initialStatus = when {
            jobs.isNotEmpty() -> TranscriptEntity.ROUTING_QUEUED
            immediateIntentDelivered -> TranscriptEntity.ROUTING_DELIVERED
            else -> TranscriptEntity.ROUTING_LOCAL_ONLY
        }

        val transcript = TranscriptEntity(
            id = utteranceId,
            createdAtEpochMs = createdAtEpochMs,
            durationMs = durationMs,
            text = trimmedRaw,
            cleanText = parseResult.cleanText,
            matchedPrefixRuleId = parseResult.matchedRuleId,
            captureMode = captureMode,
            modelId = modelId,
            inferenceMs = inferenceMs,
            rtf = rtf,
            audioVaultPath = persistedVaultFile?.absolutePath,
            audioFormat = persistedAudioFormat,
            audioBytes = persistedAudioBytes,
            routingStatus = initialStatus,
        )
        transcriptDao.upsert(transcript)

        for (job in jobs) {
            outboxJobDao.upsert(job)
        }

        if (jobs.isNotEmpty()) {
            val hasLocalJobs = jobs.any { !isNetworkDestination(it.destinationType) }
            val hasNetworkJobs = jobs.any { isNetworkDestination(it.destinationType) }

            if (hasLocalJobs) {
                flushDueJobs(localOnly = true)
            }

            if (hasNetworkJobs) {
                if (scheduleWorkHooks) {
                    OutboxDispatchWorker.enqueueWhenNetworkConnected(context)
                }
                if (networkChecker.isNetworkOnline()) {
                    if (scheduleWorkHooks) {
                        OutboxDispatchWorker.enqueueImmediate(context)
                    } else {
                        flushDueJobs(ignoreRetryBackoff = false)
                    }
                }
            }
        }

        transcriptDao.getById(utteranceId) ?: transcript
    }

    fun sendTranscriptReadyBroadcast(
        envelope: CaptureWebhookEnvelope,
        targetPackage: String = "",
    ) {
        val intent = Intent(ACTION_TRANSCRIPT_READY).apply {
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            if (targetPackage.isNotBlank()) {
                setPackage(targetPackage.trim())
            }
            putExtra(EXTRA_SCHEMA, envelope.schema)
            putExtra(EXTRA_UTTERANCE_ID, envelope.utteranceId)
            putExtra(EXTRA_CAPTURED_AT, envelope.capturedAt)
            putExtra(EXTRA_DURATION_MS, envelope.durationMs)
            putExtra(EXTRA_TEXT, envelope.text)
            putExtra(EXTRA_ROUTED_BODY, envelope.routedBody)
            envelope.prefixTag?.let { putExtra(EXTRA_PREFIX_TAG, it) }
            putExtra(EXTRA_MODE, envelope.engine.mode)
            putExtra(EXTRA_MODEL, envelope.engine.model)
            putExtra(EXTRA_RTF, envelope.engine.rtf)
        }
        runCatching { context.sendBroadcast(intent) }
    }

    /**
     * Sequentially dispatches due [OutboxJobEntity] rows in strict chronological (`jobId ASC`) order.
     *
     * When [ignoreRetryBackoff] is `true` (e.g. fresh Wi-Fi reconnect or manual user flush), all
     * queued jobs are eligible immediately. If a network job encounters a retryable transport error,
     * the network loop halts to preserve head-of-line FIFO ordering across webhook deliveries.
     */
    suspend fun flushDueJobs(
        ignoreRetryBackoff: Boolean = false,
        localOnly: Boolean = false,
    ): OutboxFlushReport = withContext(Dispatchers.IO) {
        dispatchMutex.withLock {
            val nowMs = clockEpochMs()
            val candidateJobs = if (ignoreRetryBackoff) {
                outboxJobDao.listAllChronological()
            } else {
                outboxJobDao.listDueJobs(nowMs)
            }

            var attempted = 0
            var delivered = 0
            var retryScheduled = 0
            var failedPermanently = 0
            var haltNetworkQueueForFifo = false

            for (job in candidateJobs) {
                val requiresNetwork = isNetworkDestination(job.destinationType)
                if (localOnly && requiresNetwork) continue
                if (requiresNetwork && haltNetworkQueueForFifo) continue
                if (requiresNetwork && !networkChecker.isNetworkOnline()) {
                    // Stay queued cleanly while Airplane Mode / offline is active without burning attempts
                    haltNetworkQueueForFifo = true
                    continue
                }

                val payload = runCatching {
                    payloadJsonCodec.decodeFromString<OutboxJobPayload>(job.payloadJson)
                }.getOrNull()

                if (payload == null) {
                    outboxJobDao.deleteById(job.jobId)
                    failedPermanently += 1
                    syncTranscriptStatusAfterJobTerminal(
                        utteranceId = job.utteranceId,
                        terminalFailed = true,
                        stagedOutboxAudioPath = null,
                    )
                    continue
                }

                attempted += 1
                val outcome = try {
                    executeSingleJob(job, payload)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    DestinationDeliveryResult.RetryableFailure(
                        reason = "${err.javaClass.simpleName}: ${err.message ?: "dispatch error"}",
                    )
                }

                when (outcome) {
                    is DestinationDeliveryResult.Delivered -> {
                        outboxJobDao.deleteById(job.jobId)
                        delivered += 1
                        syncTranscriptStatusAfterJobTerminal(
                            utteranceId = job.utteranceId,
                            terminalFailed = false,
                            stagedOutboxAudioPath = payload.stagedOutboxAudioPath,
                        )
                    }

                    is DestinationDeliveryResult.RetryableFailure -> {
                        val nextAttempt = job.attemptCount + 1
                        if (nextAttempt >= MAX_OUTBOX_ATTEMPTS) {
                            outboxJobDao.deleteById(job.jobId)
                            failedPermanently += 1
                            syncTranscriptStatusAfterJobTerminal(
                                utteranceId = job.utteranceId,
                                terminalFailed = true,
                                stagedOutboxAudioPath = payload.stagedOutboxAudioPath,
                            )
                        } else {
                            val backoffMs = computeBackoffMs(nextAttempt)
                            outboxJobDao.upsert(
                                job.copy(
                                    attemptCount = nextAttempt,
                                    nextRetryEpochMs = clockEpochMs() + backoffMs,
                                    lastError = outcome.reason,
                                )
                            )
                            retryScheduled += 1
                            if (requiresNetwork) {
                                // Stop dispatching subsequent webhook jobs so FIFO chronological order holds
                                haltNetworkQueueForFifo = true
                            }
                        }
                    }

                    is DestinationDeliveryResult.PermanentFailure -> {
                        outboxJobDao.deleteById(job.jobId)
                        failedPermanently += 1
                        syncTranscriptStatusAfterJobTerminal(
                            utteranceId = job.utteranceId,
                            terminalFailed = true,
                            stagedOutboxAudioPath = payload.stagedOutboxAudioPath,
                        )
                    }
                }
            }

            val remaining = outboxJobDao.listAllChronological().size
            OutboxFlushReport(
                attemptedCount = attempted,
                deliveredCount = delivered,
                retryScheduledCount = retryScheduled,
                failedPermanentlyCount = failedPermanently,
                remainingCount = remaining,
            )
        }
    }

    private suspend fun executeSingleJob(
        job: OutboxJobEntity,
        payload: OutboxJobPayload,
    ): DestinationDeliveryResult {
        return when (job.destinationType) {
            DESTINATION_MARKDOWN_SAF -> {
                markdownDestination.appendEntry(
                    treeUriString = payload.treeUri,
                    request = MarkdownAppendRequest(
                        utteranceId = payload.envelope.utteranceId,
                        capturedAtEpochMs = runCatching {
                            java.time.Instant.parse(payload.envelope.capturedAt).toEpochMilli()
                        }.getOrDefault(clockEpochMs()),
                        routedBody = payload.envelope.routedBody,
                        prefixTag = payload.envelope.prefixTag,
                        includeAudioLink = payload.includeAudioLink,
                        audioFilePath = payload.audioFilePath,
                    ),
                )
            }

            DESTINATION_WEBHOOK_JSON -> {
                webhookDestination.sendJson(
                    jobId = job.jobId,
                    targetUrl = payload.targetUrl,
                    envelope = payload.envelope,
                    authToken = payload.authToken,
                )
            }

            DESTINATION_WEBHOOK_MULTIPART -> {
                val audioFile = payload.audioFilePath?.let(::File)
                webhookDestination.sendMultipart(
                    jobId = job.jobId,
                    targetUrl = payload.targetUrl,
                    envelope = payload.envelope,
                    audioFile = audioFile,
                    authToken = payload.authToken,
                )
            }

            DESTINATION_INTENT_BROADCAST -> {
                dispatchCustomAndroidIntent(payload)
            }

            else -> DestinationDeliveryResult.PermanentFailure(
                reason = "Unknown destinationType: ${job.destinationType}",
            )
        }
    }

    private fun dispatchCustomAndroidIntent(payload: OutboxJobPayload): DestinationDeliveryResult {
        return try {
            val action = payload.intentAction.ifBlank { ACTION_TRANSCRIPT_READY }
            val intent = Intent(action)
            if (payload.targetUriTemplate.isNotBlank()) {
                val encodedBody = Uri.encode(payload.envelope.routedBody)
                val resolvedUri = payload.targetUriTemplate
                    .replace("{encoded_text}", encodedBody)
                    .replace("{text}", encodedBody)
                intent.data = resolvedUri.toUri()
            } else if (action == Intent.ACTION_SEND) {
                intent.type = "text/plain"
            }

            if (payload.targetPackage.isNotBlank()) {
                intent.setPackage(payload.targetPackage.trim())
            }
            intent.putExtra(Intent.EXTRA_TEXT, payload.envelope.routedBody)
            intent.putExtra(EXTRA_UTTERANCE_ID, payload.envelope.utteranceId)
            intent.putExtra(EXTRA_ROUTED_BODY, payload.envelope.routedBody)
            payload.envelope.prefixTag?.let { intent.putExtra(EXTRA_PREFIX_TAG, it) }

            if (payload.launchAsActivity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } else {
                intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                context.sendBroadcast(intent)
            }
            DestinationDeliveryResult.Delivered("Intent($action)")
        } catch (err: Throwable) {
            DestinationDeliveryResult.PermanentFailure(
                reason = "${err.javaClass.simpleName}: ${err.message ?: "intent failed"}",
            )
        }
    }

    private suspend fun syncTranscriptStatusAfterJobTerminal(
        utteranceId: String,
        terminalFailed: Boolean,
        stagedOutboxAudioPath: String?,
    ) {
        val remainingForUtterance = outboxJobDao.countForUtterance(utteranceId)
        if (remainingForUtterance == 0) {
            val current = transcriptDao.getById(utteranceId)
            if (current != null) {
                val nextStatus = if (terminalFailed || current.routingStatus == TranscriptEntity.ROUTING_FAILED) {
                    TranscriptEntity.ROUTING_FAILED
                } else {
                    TranscriptEntity.ROUTING_DELIVERED
                }
                transcriptDao.updateRoutingStatus(utteranceId, nextStatus)
            }
            stagedOutboxAudioPath?.let { path ->
                runCatching {
                    val f = File(path)
                    if (f.exists() && f.parentFile?.name == OUTBOX_AUDIO_DIR) {
                        f.delete()
                    }
                }
            }
        } else if (terminalFailed) {
            transcriptDao.updateRoutingStatus(utteranceId, TranscriptEntity.ROUTING_FAILED)
        }
    }

    companion object {
        const val ACTION_TRANSCRIPT_READY = "org.localmic.TRANSCRIPT_READY"

        const val DESTINATION_MARKDOWN_SAF = "MARKDOWN_SAF"
        const val DESTINATION_WEBHOOK_JSON = "WEBHOOK_JSON"
        const val DESTINATION_WEBHOOK_MULTIPART = "WEBHOOK_MULTIPART"
        const val DESTINATION_INTENT_BROADCAST = "INTENT_BROADCAST"

        const val EXTRA_SCHEMA = "schema"
        const val EXTRA_UTTERANCE_ID = "utterance_id"
        const val EXTRA_CAPTURED_AT = "captured_at"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_TEXT = "text"
        const val EXTRA_ROUTED_BODY = "routed_body"
        const val EXTRA_PREFIX_TAG = "prefix_tag"
        const val EXTRA_MODE = "mode"
        const val EXTRA_MODEL = "model"
        const val EXTRA_RTF = "rtf"

        const val MAX_OUTBOX_ATTEMPTS = 8
        private const val BASE_RETRY_BACKOFF_MS = 5_000L
        private const val MAX_RETRY_BACKOFF_MS = 300_000L
        private const val OUTBOX_AUDIO_DIR = "outbox_audio"

        val payloadJsonCodec: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        fun isNetworkDestination(destinationType: String): Boolean {
            return destinationType == DESTINATION_WEBHOOK_JSON ||
                destinationType == DESTINATION_WEBHOOK_MULTIPART
        }

        fun computeBackoffMs(attemptNumber: Int): Long {
            val shift = (attemptNumber - 1).coerceIn(0, 6)
            return (BASE_RETRY_BACKOFF_MS shl shift).coerceAtMost(MAX_RETRY_BACKOFF_MS)
        }
    }
}

class AndroidNetworkConnectivityChecker(
    private val context: Context,
) : NetworkConnectivityChecker {

    override fun isNetworkOnline(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val activeNetwork = cm.activeNetwork
        if (activeNetwork == null) {
            return false
        }
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (!hasTransport) return false

        // Guard against race right as Airplane Mode turns on before link teardown finishes
        val airplaneModeOn = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)
        if (airplaneModeOn && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return false
        }
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
}

/**
 * Observes OS network availability transitions (`Airplane Mode -> Wi-Fi Connected`) and
 * immediately wakes [OutboxDispatchWorker] + live UI telemetry.
 */
class OutboxNetworkReconnectMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onNetworkRestored: suspend () -> Unit,
) {
    private val checker = AndroidNetworkConnectivityChecker(context)
    private val _isOnline = MutableStateFlow(checker.isNetworkOnline())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    @Volatile
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val onlineNow = checker.isNetworkOnline()
            _isOnline.value = onlineNow
            if (onlineNow) {
                scope.launch {
                    runCatching { onNetworkRestored() }
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val onlineNow = checker.isNetworkOnline()
            val wasOffline = !_isOnline.value
            _isOnline.value = onlineNow
            if (wasOffline && onlineNow) {
                scope.launch {
                    runCatching { onNetworkRestored() }
                }
            }
        }

        override fun onLost(network: Network) {
            _isOnline.value = checker.isNetworkOnline()
        }
    }

    fun register() {
        if (registered) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            registered = true
            _isOnline.value = checker.isNetworkOnline()
        }
    }

    fun refreshNow(): Boolean {
        val online = checker.isNetworkOnline()
        _isOnline.value = online
        return online
    }
}
