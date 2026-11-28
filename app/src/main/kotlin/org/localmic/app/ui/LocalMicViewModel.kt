package org.localmic.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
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
import org.localmic.app.audio.AudioChunkDecoder
import org.localmic.app.audio.CaptureForegroundService
import org.localmic.app.audio.CaptureTelemetrySnapshot
import org.localmic.app.audio.MicSourcePolicy
import org.localmic.app.billing.EntitlementState
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.BenchmarkRunEntity
import org.localmic.app.data.BlueprintThemeMode
import org.localmic.app.data.EcoDrainWorker
import org.localmic.app.data.TranscriptDao
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.data.UuidV7

enum class MainNavTab {
    CAPTURE,
    FEED,
    MODEL_LAB,
}

class LocalMicViewModel(application: Application) : AndroidViewModel(application) {

    private val app: LocalMicApplication = application as LocalMicApplication
    private val preferencesRepository = app.preferencesRepository
    private val entitlementRepository = app.entitlementRepository
    private val transcriptDao = app.database.transcriptDao()
    private val pendingChunkDao = app.database.pendingChunkDao()
    private val benchmarkRunDao = app.database.benchmarkRunDao()
    private val modelManager = app.modelManager
    private val asrEngineActor = app.asrEngineActor
    val transcriptExporter = app.transcriptExporter

    private val audioPlayerController = VaultAudioPlayerController(app)
    private val downloadJobs = LinkedHashMap<String, Job>()

    val preferences: StateFlow<AppPreferences> = preferencesRepository.state
    val telemetry: StateFlow<CaptureTelemetrySnapshot> = CaptureForegroundService.telemetry
    val entitlement: StateFlow<EntitlementState> = entitlementRepository.entitlementState
    val playbackState: StateFlow<AudioPlaybackUiState> = audioPlayerController.state
    val downloadProgress: StateFlow<Map<String, Float>> = modelManager.downloadProgress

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
