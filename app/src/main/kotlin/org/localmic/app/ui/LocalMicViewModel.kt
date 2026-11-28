package org.localmic.app.ui

import android.app.Activity
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.localmic.app.LocalMicApplication
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelInstallStatus
import org.localmic.app.asr.ModelManager
import org.localmic.app.asr.RemoteWhisperTranscriber
import org.localmic.app.asr.SherpaOfflineTranscriber
import org.localmic.app.audio.AudioChunkDecoder
import org.localmic.app.audio.CaptureForegroundService
import org.localmic.app.audio.CaptureTelemetrySnapshot
import org.localmic.app.audio.MicSourcePolicy
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionTtl
import org.localmic.app.billing.EntitlementState
import org.localmic.app.billing.ProPlanSku
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.AudioRetentionWorker
import org.localmic.app.data.BenchmarkRunEntity
import org.localmic.app.data.BlueprintThemeMode
import org.localmic.app.data.EcoDrainWorker
import org.localmic.app.data.OutboxDispatchWorker
import org.localmic.app.data.OutboxJobEntity
import org.localmic.app.data.TranscriptDao
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7
import org.localmic.app.routing.CaptureWebhookEngineInfo
import org.localmic.app.routing.CaptureWebhookEnvelope
import org.localmic.app.routing.DestinationDeliveryResult
import org.localmic.app.routing.MarkdownAppendRequest
import org.localmic.app.routing.PrefixRouteRule

enum class MainNavTab {
    CAPTURE,
    FEED,
    MODEL_LAB,
    ROUTING,
}

class LocalMicViewModel(application: Application) : AndroidViewModel(application) {

    private val app: LocalMicApplication = application as LocalMicApplication
    private val preferencesRepository = app.preferencesRepository
    private val entitlementRepository = app.entitlementRepository
    private val transcriptDao = app.database.transcriptDao()
    private val pendingChunkDao = app.database.pendingChunkDao()
    private val outboxJobDao = app.database.outboxJobDao()
    private val benchmarkRunDao = app.database.benchmarkRunDao()
    private val modelManager = app.modelManager
    private val asrEngineActor = app.asrEngineActor
    private val routingEngine = app.routingEngine
    private val markdownDestination = app.markdownFolderDestination
    private val webhookDestination = app.webhookDestination
    val transcriptExporter = app.transcriptExporter

    private val audioPlayerController = VaultAudioPlayerController(app)
    private val downloadJobs = LinkedHashMap<String, Job>()

    val preferences: StateFlow<AppPreferences> = preferencesRepository.state
    val telemetry: StateFlow<CaptureTelemetrySnapshot> = CaptureForegroundService.telemetry
    val entitlement: StateFlow<EntitlementState> = entitlementRepository.entitlementState
    val playbackState: StateFlow<AudioPlaybackUiState> = audioPlayerController.state
    val downloadProgress: StateFlow<Map<String, Float>> = modelManager.downloadProgress
    val isNetworkOnline: StateFlow<Boolean> = app.outboxReconnectMonitor.isOnline

    private val _selectedTab = MutableStateFlow(MainNavTab.CAPTURE)
    val selectedTab: StateFlow<MainNavTab> = _selectedTab.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val feedTranscripts: StateFlow<List<TranscriptEntity>> = _searchQuery
        .flatMapLatest { query ->
            val sanitized = TranscriptDao.sanitizeFtsQuery(query)
            if (sanitized == null) {
                transcriptDao.observeAll()
            } else {
                transcriptDao.searchFts(sanitized)
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    val recentTranscripts: StateFlow<List<TranscriptEntity>> = transcriptDao
        .observeRecent(RECENT_STREAM_LIMIT)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    val vaultClips: StateFlow<List<TranscriptEntity>> = transcriptDao
        .observeVaultItems()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    val benchmarkRuns: StateFlow<List<BenchmarkRunEntity>> = benchmarkRunDao
        .observeAllRuns()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    val pendingOutboxCount: StateFlow<Int> = outboxJobDao
        .observePendingCount()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = 0,
        )

    val queuedOutboxJobs: StateFlow<List<OutboxJobEntity>> = outboxJobDao
        .observeAllJobs()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    private val _routingDiagnostics = MutableStateFlow(RoutingDiagnosticsUiState())
    val routingDiagnostics: StateFlow<RoutingDiagnosticsUiState> = _routingDiagnostics.asStateFlow()

    private val _modelsStatus = MutableStateFlow<List<ModelInstallStatus>>(modelManager.listModelsStatus())
    val modelsStatus: StateFlow<List<ModelInstallStatus>> = _modelsStatus.asStateFlow()

    private val _downloadingModelIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingModelIds: StateFlow<Set<String>> = _downloadingModelIds.asStateFlow()

    private val _downloadErrorByModel = MutableStateFlow<Map<String, String>>(emptyMap())
    val downloadErrorByModel: StateFlow<Map<String, String>> = _downloadErrorByModel.asStateFlow()

    private val _retranscribingIds = MutableStateFlow<Set<String>>(emptySet())
    val retranscribingIds: StateFlow<Set<String>> = _retranscribingIds.asStateFlow()

    private val _selectedVaultClipId = MutableStateFlow<String?>(null)
    val selectedVaultClipId: StateFlow<String?> = _selectedVaultClipId.asStateFlow()

    private val _isBenchmarkRunning = MutableStateFlow(false)
    val isBenchmarkRunning: StateFlow<Boolean> = _isBenchmarkRunning.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                modelManager.ensureBundledModelsExtracted()
            }
            _modelsStatus.value = modelManager.listModelsStatus()
            app.outboxReconnectMonitor.refreshNow()

            val pendingCount = runCatching { pendingChunkDao.listOldestFirst().size }.getOrDefault(0)
            val vaultBytes = runCatching { app.audioVaultManager.computeVaultUsageBytesBlocking() }.getOrDefault(0L)
            CaptureForegroundService.syncStorageAndEcoQueueTelemetry(
                pendingCount = pendingCount,
                vaultBytes = vaultBytes,
            )
        }
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            preferencesRepository.completeOnboarding(consentAccepted = true)
        }
    }

    fun selectTab(tab: MainNavTab) {
        if (_selectedTab.value == MainNavTab.FEED && tab != MainNavTab.FEED) {
            audioPlayerController.stop()
        }
        if (tab == MainNavTab.ROUTING) {
            app.outboxReconnectMonitor.refreshNow()
        }
        _selectedTab.value = tab
    }

    fun setThemeMode(mode: BlueprintThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun toggleThemeMode(currentlyDark: Boolean) {
        val next = if (currentlyDark) BlueprintThemeMode.LIGHT else BlueprintThemeMode.DARK
        setThemeMode(next)
    }

    fun setCaptureMode(mode: CaptureMode) {
        CaptureForegroundService.updateCaptureMode(app, mode)
    }

    fun setMicSourcePolicy(policy: MicSourcePolicy) {
        CaptureForegroundService.updateMicSourcePolicy(app, policy)
    }

    fun setVadThreshold(threshold: Float) {
        CaptureForegroundService.updateVadThreshold(app, threshold)
    }

    fun drainEcoNow() {
        EcoDrainWorker.enqueueImmediateDrain(app)
    }

    fun setAutoEcoBelow25(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAutoEcoBelow25Percent(enabled)
        }
    }

    fun setBluetoothConnectPrompt(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setBluetoothConnectPromptEnabled(enabled)
        }
    }

    fun onSearchQueryChange(query: String) {
        _searchQuery.value = query
    }

    fun togglePlayAudio(item: TranscriptEntity) {
        val path = item.audioVaultPath ?: return
        audioPlayerController.togglePlayPause(
            transcriptId = item.id,
            filePath = path,
        )
    }

    fun seekAudio(fraction: Float) {
        audioPlayerController.seekToFraction(fraction)
    }

    fun retranscribeVaultItem(item: TranscriptEntity, targetModelId: String) {
        if (item.id in _retranscribingIds.value) return
        viewModelScope.launch {
            _retranscribingIds.update { it + item.id }
            try {
                transcriptExporter.retranscribeVaultItem(
                    item = item,
                    targetModelId = targetModelId,
                    decoder = AudioChunkDecoder(),
                    engineActor = asrEngineActor,
                    modelManager = modelManager,
                    transcriptDao = transcriptDao,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Keep existing transcript intact if model/file decode fails
            } finally {
                _retranscribingIds.update { it - item.id }
            }
        }
    }

    fun setActiveModel(modelId: String) {
        if (modelManager.isModelInstalled(modelId)) {
            CaptureForegroundService.updateActiveModel(app, modelId)
        }
    }

    fun startModelDownload(modelId: String) {
        if (downloadJobs[modelId]?.isActive == true) return
        _downloadErrorByModel.update { it - modelId }
        _downloadingModelIds.update { it + modelId }

        val job = viewModelScope.launch {
            try {
                modelManager.downloadAndInstallModel(modelId)
                _modelsStatus.value = modelManager.listModelsStatus()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _downloadErrorByModel.update { current ->
                    current + (modelId to (err.message ?: "Download failed"))
                }
            } finally {
                _downloadingModelIds.update { it - modelId }
                downloadJobs.remove(modelId)
            }
        }
        downloadJobs[modelId] = job
    }

    fun cancelModelDownload(modelId: String) {
        downloadJobs.remove(modelId)?.cancel()
        _downloadingModelIds.update { it - modelId }
    }

    fun selectBenchmarkClipSource(clipId: String?) {
        _selectedVaultClipId.value = clipId
    }

    fun runBenchmark() {
        if (_isBenchmarkRunning.value) return
        viewModelScope.launch(Dispatchers.Default) {
            _isBenchmarkRunning.value = true
            try {
                runCatching { modelManager.ensureBundledModelsExtracted() }
                _modelsStatus.value = modelManager.listModelsStatus()

                val decoder = AudioChunkDecoder()
                val selectedClipId = _selectedVaultClipId.value
                val (pcm16k, clipLabel) = resolveBenchmarkClip(selectedClipId, decoder)

                val benchmarkEntries = modelManager.runBenchmark(
                    pcm16k = pcm16k,
                    engineActor = asrEngineActor,
                )
                if (benchmarkEntries.isNotEmpty()) {
                    val nowEpochMs = System.currentTimeMillis()
                    val batchId = UuidV7.generate(nowEpochMs)
                    val persistedRuns = benchmarkEntries.map { entry ->
                        BenchmarkRunEntity(
                            id = UuidV7.generate(nowEpochMs),
                            batchId = batchId,
                            createdAtEpochMs = nowEpochMs,
                            clipLabel = clipLabel,
                            modelId = entry.modelId,
                            modelName = entry.modelName,
                            audioDurationSeconds = entry.audioDurationSeconds,
                            decodeWallTimeMs = entry.decodeWallTimeMs,
                            rtf = entry.rtf,
                            nativeHeapDeltaMb = entry.nativeHeapDeltaMb,
                            transcriptText = entry.transcriptText,
                        )
                    }
                    benchmarkRunDao.insertAll(persistedRuns)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Keep previous benchmark results visible if decode fails
            } finally {
                _isBenchmarkRunning.value = false
            }
        }
    }

    // ========================================================================
    // Phase 4: Routing Settings & "Send Test Utterance" Diagnostics
    // ========================================================================

    fun selectMarkdownTreeUri(uri: Uri) {
        viewModelScope.launch {
            preferencesRepository.setMarkdownSettings(
                enabled = true,
                treeUri = uri.toString(),
            )
        }
    }

    fun updateMarkdownSettings(enabled: Boolean, includeAudioLink: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setMarkdownSettings(
                enabled = enabled,
                includeAudioLink = includeAudioLink,
            )
        }
    }

    fun updateWebhookSettings(
        enabled: Boolean,
        url: String,
        authToken: String,
        includeAudio: Boolean,
    ) {
        viewModelScope.launch {
            preferencesRepository.setWebhookSettings(
                enabled = enabled,
                url = url,
                authToken = authToken,
                includeAudio = includeAudio,
            )
        }
    }

    fun updateRemoteAsrSettings(
        enabled: Boolean,
        url: String,
        model: String,
        apiKey: String,
    ) {
        viewModelScope.launch {
            preferencesRepository.setRemoteAsrSettings(
                enabled = enabled,
                url = url,
                model = model,
                apiKey = apiKey,
            )
        }
    }

    fun updatePrefixSettings(enabled: Boolean, rules: List<PrefixRouteRule>?) {
        viewModelScope.launch {
            preferencesRepository.setPrefixRoutingSettings(
                enabled = enabled,
                rules = rules,
            )
        }
    }

    fun updateBroadcastSettings(enabled: Boolean, targetPackage: String) {
        viewModelScope.launch {
            preferencesRepository.setBroadcastSettings(
                enabled = enabled,
                targetPackage = targetPackage,
            )
        }
    }

    fun updateVaultSettings(
        enabled: Boolean,
        ttl: VaultRetentionTtl,
        maxGb: Int,
        format: VaultAudioFormat,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            preferencesRepository.setVaultSettings(
                vaultEnabled = enabled,
                retentionTtl = ttl,
                maxStorageGb = maxGb,
                audioFormat = format,
            )
            runCatching {
                AudioRetentionWorker.executeRetentionSweep(app)
            }
            AudioRetentionWorker.enqueueImmediateSweep(app)
        }
    }

    fun purchaseProPlan(activity: Activity, plan: ProPlanSku) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                entitlementRepository.purchasePlan(activity, plan)
            }
        }
    }

    fun restoreProPurchases() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                entitlementRepository.restorePurchases()
            }
        }
    }

    fun flushOutboxNow() {
        viewModelScope.launch(Dispatchers.IO) {
            app.outboxReconnectMonitor.refreshNow()
            routingEngine.flushDueJobs(ignoreRetryBackoff = true)
            OutboxDispatchWorker.enqueueImmediate(app, ignoreBackoff = true)
        }
    }

    fun sendTestMarkdownUtterance() {
        val prefs = preferencesRepository.currentPreferences()
        if (prefs.markdownTreeUri.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            _routingDiagnostics.update {
                it.copy(
                    markdownSaf = RoutingDiagnosticReceipt(
                        status = DiagnosticRunStatus.RUNNING,
                        summary = "WRITING YYYY-MM-DD.MD...",
                    ),
                )
            }
            val mark = TimeSource.Monotonic.markNow()
            val utteranceId = UuidV7.generate()
            val outcome = markdownDestination.appendEntry(
                treeUriString = prefs.markdownTreeUri,
                request = MarkdownAppendRequest(
                    utteranceId = utteranceId,
                    capturedAtEpochMs = System.currentTimeMillis(),
                    routedBody = "LocalMic diagnostic test utterance verified.",
                    prefixTag = "diagnostic",
                    includeAudioLink = false,
                ),
            )
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L)
            val receipt = when (outcome) {
                is DestinationDeliveryResult.Delivered -> RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.PASS,
                    latencyMs = elapsedMs,
                    summary = "APPENDED -> ${outcome.detail}",
                )

                is DestinationDeliveryResult.RetryableFailure -> RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.FAIL,
                    latencyMs = elapsedMs,
                    summary = outcome.reason,
                )

                is DestinationDeliveryResult.PermanentFailure -> RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.FAIL,
                    latencyMs = elapsedMs,
                    summary = outcome.reason,
                )
            }
            _routingDiagnostics.update { it.copy(markdownSaf = receipt) }
        }
    }

    fun sendTestWebhookUtterance() {
        val prefs = preferencesRepository.currentPreferences()
        if (prefs.webhookUrl.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            _routingDiagnostics.update {
                it.copy(
                    webhook = RoutingDiagnosticReceipt(
                        status = DiagnosticRunStatus.RUNNING,
                        summary = "DISPATCHING LOCALMIC.CAPTURE.V1...",
                    ),
                )
            }
            val nowMs = System.currentTimeMillis()
            val utteranceId = UuidV7.generate(nowMs)
            val jobId = UuidV7.generate(nowMs)
            val envelope = CaptureWebhookEnvelope(
                utteranceId = utteranceId,
                capturedAt = CaptureWebhookEnvelope.formatCapturedAtIsoUtc(nowMs),
                durationMs = 2400L,
                text = "Task: LocalMic webhook diagnostic test utterance",
                routedBody = "LocalMic webhook diagnostic test utterance",
                prefixTag = "task",
                engine = CaptureWebhookEngineInfo(
                    mode = prefs.captureMode.name,
                    model = prefs.activeModelId,
                    rtf = 0.02f,
                ),
            )

            val mark = TimeSource.Monotonic.markNow()
            var tempWav: File? = null
            val outcome = try {
                if (prefs.webhookIncludeAudio) {
                    val samplePcm = FloatArray(16_000) { idx ->
                        kotlin.math.sin(idx * 0.05).toFloat() * 0.1f
                    }
                    val wavBytes = RemoteWhisperTranscriber.encodePcm16kToWavBytes(samplePcm)
                    tempWav = File(app.cacheDir, "diag_$utteranceId.wav").apply {
                        writeBytes(wavBytes)
                    }
                    webhookDestination.sendMultipart(
                        jobId = jobId,
                        targetUrl = prefs.webhookUrl,
                        envelope = envelope,
                        audioFile = tempWav,
                        authToken = prefs.webhookAuthToken,
                    )
                } else {
                    webhookDestination.sendJson(
                        jobId = jobId,
                        targetUrl = prefs.webhookUrl,
                        envelope = envelope,
                        authToken = prefs.webhookAuthToken,
                    )
                }
            } finally {
                tempWav?.let { runCatching { it.delete() } }
            }
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L)

            val receipt = when (outcome) {
                is DestinationDeliveryResult.Delivered -> RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.PASS,
                    latencyMs = elapsedMs,
                    summary = "${outcome.detail} // ID:${utteranceId.takeLast(8)}",
                )

                is DestinationDeliveryResult.RetryableFailure -> RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.FAIL,
                    latencyMs = elapsedMs,
                    summary = outcome.reason,
                )

                is DestinationDeliveryResult.PermanentFailure -> RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.FAIL,
                    latencyMs = elapsedMs,
                    summary = outcome.reason,
                )
            }
            _routingDiagnostics.update { it.copy(webhook = receipt) }
        }
    }

    fun sendTestRemoteAsrUtterance() {
        val prefs = preferencesRepository.currentPreferences()
        if (prefs.remoteAsrUrl.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            _routingDiagnostics.update {
                it.copy(
                    remoteAsr = RoutingDiagnosticReceipt(
                        status = DiagnosticRunStatus.RUNNING,
                        summary = "PROBING /V1/AUDIO/TRANSCRIPTIONS (3S CAP)...",
                    ),
                )
            }

            val pcm16k = runCatching {
                modelManager.loadCalibrationSamplePcm16k(AudioChunkDecoder())
            }.getOrElse {
                FloatArray(16_000) { idx -> kotlin.math.sin(idx * 0.08).toFloat() * 0.15f }
            }

            val remote = RemoteWhisperTranscriber(
                endpointUrl = prefs.remoteAsrUrl,
                apiKey = prefs.remoteAsrApiKey,
                remoteModelName = prefs.remoteAsrModel,
            )

            val mark = TimeSource.Monotonic.markNow()
            val receipt = try {
                val res = remote.transcribeRemoteOnly(pcm16k)
                RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.PASS,
                    latencyMs = res.inferenceMs,
                    summary = String.format(
                        Locale.US,
                        "RTF %.2fx // \"%s\"",
                        res.rtf,
                        res.text.ifBlank { "(empty)" }.take(48),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                val elapsedMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L)
                // Also verify that local Sherpa fallback is extracted & operational
                val fallbackReady = runCatching {
                    modelManager.ensureBundledModelsExtracted()
                    modelManager.isModelInstalled(ModelManager.MODEL_MOONSHINE_TINY_EN)
                }.getOrDefault(false)
                val fallbackNote = if (fallbackReady) "LOCAL FALLBACK VERIFIED" else "FALLBACK UNAVAILABLE"
                RoutingDiagnosticReceipt(
                    status = DiagnosticRunStatus.FAIL,
                    latencyMs = elapsedMs,
                    summary = "${err.message ?: err.javaClass.simpleName} ($fallbackNote)",
                )
            }
            _routingDiagnostics.update { it.copy(remoteAsr = receipt) }
        }
    }

    fun sendTestBroadcastUtterance() {
        val prefs = preferencesRepository.currentPreferences()
        viewModelScope.launch(Dispatchers.IO) {
            val nowMs = System.currentTimeMillis()
            val utteranceId = UuidV7.generate(nowMs)
            val envelope = CaptureWebhookEnvelope(
                utteranceId = utteranceId,
                capturedAt = CaptureWebhookEnvelope.formatCapturedAtIsoUtc(nowMs),
                durationMs = 1500L,
                text = "Note: LocalMic broadcast diagnostic test utterance",
                routedBody = "LocalMic broadcast diagnostic test utterance",
                prefixTag = "note",
                engine = CaptureWebhookEngineInfo(
                    mode = prefs.captureMode.name,
                    model = prefs.activeModelId,
                    rtf = 0.02f,
                ),
            )
            val mark = TimeSource.Monotonic.markNow()
            routingEngine.sendTranscriptReadyBroadcast(
                envelope = envelope,
                targetPackage = prefs.broadcastTargetPackage,
            )
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L)
            _routingDiagnostics.update {
                it.copy(
                    broadcast = RoutingDiagnosticReceipt(
                        status = DiagnosticRunStatus.PASS,
                        latencyMs = elapsedMs,
                        summary = "DISPATCHED org.localmic.TRANSCRIPT_READY // ID:${utteranceId.takeLast(8)}",
                    ),
                )
            }
        }
    }

    private suspend fun resolveBenchmarkClip(
        selectedClipId: String?,
        decoder: AudioChunkDecoder,
    ): Pair<FloatArray, String> {
        if (selectedClipId != null) {
            val clip = transcriptDao.getById(selectedClipId)
            val vaultFile = clip?.audioVaultPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
            if (clip != null && vaultFile != null) {
                val decoded = runCatching { decoder.decodeFile(vaultFile) }.getOrNull()
                if (decoded != null && decoded.isNotEmpty()) {
                    val stamp = Instant.ofEpochMilli(clip.createdAtEpochMs)
                        .atZone(ZoneId.systemDefault())
                        .format(CLIP_CLOCK_FORMATTER)
                    return decoded to "VAULT $stamp"
                }
            }
        }
        val calibrationPcm = modelManager.loadCalibrationSamplePcm16k(decoder)
        return calibrationPcm to "CALIBRATION 5.0S EN"
    }

    override fun onCleared() {
        downloadJobs.values.forEach { it.cancel() }
        downloadJobs.clear()
        audioPlayerController.release()
    }

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val RECENT_STREAM_LIMIT = 5
        private val CLIP_CLOCK_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }
}
