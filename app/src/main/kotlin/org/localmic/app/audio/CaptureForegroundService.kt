package org.localmic.app.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.localmic.app.LocalMicApplication
import org.localmic.app.MainActivity
import org.localmic.app.R
import org.localmic.app.asr.AndroidNativeTranscriber
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelManager
import org.localmic.app.asr.RemoteWhisperTranscriber
import org.localmic.app.asr.SherpaOfflineTranscriber
import org.localmic.app.billing.ProFeature
import org.localmic.app.data.EcoDrainWorker
import org.localmic.app.data.PendingChunkEntity
import org.localmic.app.data.UuidV7

data class CaptureTelemetrySnapshot(
    val captureState: CaptureState = CaptureState.IDLE,
    val micSourcePolicy: MicSourcePolicy = MicSourcePolicy.SMART_AUTO,
    val sampleRateHz: Int = CaptureForegroundService.SAMPLE_RATE_HZ,
    val preferredDeviceName: String? = null,
    val wakeLockHeld: Boolean = false,
    val windowsProcessedCount: Long = 0L,
    val flushedPartialUtterancesCount: Int = 0,
    val captureMode: CaptureMode = CaptureMode.PERFORMANCE,
    val activeModelId: String = ModelManager.MODEL_MOONSHINE_TINY_EN,
    val liveVadProbability: Float = 0.0f,
    val vadThreshold: Float = SileroVadProcessor.DEFAULT_SPEECH_THRESHOLD,
    val waveformHistory: List<Float> = emptyList(),
    val vadProbabilityHistory: List<Float> = emptyList(),
    val lastInferenceMs: Long = 0L,
    val lastRtf: Float = 0.0f,
    val vaultUsageBytes: Long = 0L,
    val pendingEcoChunksCount: Int = 0,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val autoEcoTriggered: Boolean = false,
)

fun interface VadWindowConsumer {
    fun onPcmWindow(window512: FloatArray, state: CaptureState)
}

private sealed interface VadPipelineSignal {
    data class PcmWindow(val samples512: FloatArray) : VadPipelineSignal
    data class FlushActive(
        val minFlushMs: Long,
        val ack: CompletableDeferred<Unit>? = null,
    ) : VadPipelineSignal
}

private sealed interface UtteranceCommitSignal {
    data class Segment(val utterance: VadUtteranceSegment) : UtteranceCommitSignal
    data class Barrier(val ack: CompletableDeferred<Unit>) : UtteranceCommitSignal
}

/**
 * Strict WakeLock controller for `localmic:AudioCaptureLock`.
 * Acquires bounded `PARTIAL_WAKE_LOCK` ONLY in `LISTENING` and `RECORDING_SPEECH`,
 * renewing periodically while active and releasing immediately on every pause or idle state.
 */
class CaptureWakeLockController(
    powerManager: PowerManager,
    private val scope: CoroutineScope,
    private val timeoutMs: Long = DEFAULT_WAKE_LOCK_TIMEOUT_MS,
    private val renewalIntervalMs: Long = DEFAULT_WAKE_LOCK_RENEWAL_MS,
) {
    private val lock = Any()
    private val wakeLock: PowerManager.WakeLock = powerManager
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        .apply { setReferenceCounted(false) }

    private var renewalJob: Job? = null

    val isHeld: Boolean
        get() = synchronized(lock) { wakeLock.isHeld }

    fun syncWithState(state: CaptureState) {
        if (state.requiresWakeLock) {
            acquireBounded()
        } else {
            releaseImmediate()
        }
    }

    fun acquireBounded() {
        synchronized(lock) {
            wakeLock.acquire(timeoutMs)
            if (renewalJob?.isActive != true) {
                renewalJob = scope.launch {
                    while (isActive) {
                        delay(renewalIntervalMs)
                        synchronized(lock) {
                            if (wakeLock.isHeld) {
                                wakeLock.acquire(timeoutMs)
                            }
                        }
                    }
                }
            }
        }
    }

    fun releaseImmediate() {
        synchronized(lock) {
            renewalJob?.cancel()
            renewalJob = null
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        }
    }

    companion object {
        const val WAKE_LOCK_TAG = "localmic:AudioCaptureLock"
        const val DEFAULT_WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1_000L
        const val DEFAULT_WAKE_LOCK_RENEWAL_MS = 5 * 60 * 1_000L
    }
}

class CaptureForegroundService : Service() {

    inner class LocalBinder : Binder() {
        val service: CaptureForegroundService
            get() = this@CaptureForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val audioLock = Any()
    private val opusEncoder = OpusChunkEncoder()

    lateinit var wakeLockController: CaptureWakeLockController
        private set

    lateinit var stateMachine: AudioConflictStateMachine
        private set

    lateinit var environmentMonitor: AndroidAudioEnvironmentMonitor
        private set

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    private var audioReadJob: Job? = null
    private var vadLoopJob: Job? = null
    private var utteranceCommitJob: Job? = null
    private var isBatteryReceiverRegistered: Boolean = false

    private val vadChannel = Channel<VadPipelineSignal>(capacity = VAD_CHANNEL_CAPACITY)
    private val utteranceCommitChannel = Channel<UtteranceCommitSignal>(capacity = Channel.UNLIMITED)

    private var activeSpeechBuffer = ShortArray(INITIAL_SPEECH_BUFFER_SAMPLES)
    private var activeSpeechSampleCount: Int = 0

    var vadWindowConsumer: VadWindowConsumer? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                handleBatteryChangedIntent(intent)
            }
        }
    }

    private val conflictListener = object : ConflictActionListener {
        override fun onWakeLockRequiredChanged(required: Boolean) {
            if (required) {
                wakeLockController.acquireBounded()
            } else {
                wakeLockController.releaseImmediate()
            }
            publishTelemetry()
        }

        override fun onStartAudioRecord() {
            startAudioRecordLoopIfPermitted()
            publishTelemetry()
        }

        override fun onStopAudioRecord() {
            stopAndReleaseAudioRecord()
            publishTelemetry()
        }

        override fun onFlushPartialSpeech(durationMs: Long) {
            flushBufferedSpeechChunk()
            vadChannel.trySend(VadPipelineSignal.FlushActive(minFlushMs = PARTIAL_SPEECH_FLUSH_MS))
            _telemetry.update { snapshot ->
                snapshot.copy(flushedPartialUtterancesCount = snapshot.flushedPartialUtterancesCount + 1)
            }
        }

        override fun onNotificationStateChanged(state: CaptureState) {
            if (state != CaptureState.IDLE) {
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(NOTIFICATION_ID, buildNotification(state))
            }
            publishTelemetry()
        }

        override fun onPreferredInputDeviceChanged(device: AudioInputDeviceDescriptor?) {
            synchronized(audioLock) {
                val record = activeAudioRecord
                if (record != null) {
                    environmentMonitor.applyPreferredDevice(record, device)
                }
            }
            publishTelemetry()
        }
    }

    override fun onCreate() {
        super.onCreate()
        LocalMicApplication.ensureCaptureNotificationChannel(this)
        val app = application as? LocalMicApplication
        val initialPrefs = app?.preferencesRepository?.state?.value

        val powerManager = getSystemService(PowerManager::class.java)
        wakeLockController = CaptureWakeLockController(
            powerManager = powerManager,
            scope = serviceScope,
        )
        stateMachine = AudioConflictStateMachine(
            scope = serviceScope,
            listener = conflictListener,
            initialPolicy = initialPrefs?.micSourcePolicy ?: _telemetry.value.micSourcePolicy,
        )
        environmentMonitor = AndroidAudioEnvironmentMonitor(
            context = this,
            stateMachine = stateMachine,
            activeAudioSessionIdProvider = { activeAudioRecord?.audioSessionId },
        )

        if (initialPrefs != null) {
            _telemetry.update { current ->
                current.copy(
                    captureMode = initialPrefs.captureMode,
                    activeModelId = initialPrefs.activeModelId,
                    vadThreshold = initialPrefs.vadThreshold,
                    micSourcePolicy = initialPrefs.micSourcePolicy,
                    vaultUsageBytes = app.audioVaultManager.computeVaultUsageBytesBlocking(),
                )
            }
            serviceScope.launch {
                app.preferencesRepository.state.collect { prefs ->
                    _telemetry.update { current ->
                        current.copy(
                            captureMode = prefs.captureMode,
                            activeModelId = prefs.activeModelId,
                            vadThreshold = prefs.vadThreshold,
                            micSourcePolicy = prefs.micSourcePolicy,
                        )
                    }
                    if (stateMachine.micSourcePolicy.value != prefs.micSourcePolicy) {
                        stateMachine.setMicSourcePolicy(prefs.micSourcePolicy)
                    }
                }
            }
            val ecoDir = File(filesDir, ECO_QUEUE_DIR_NAME)
            if (ecoDir.isDirectory && !ecoDir.list().isNullOrEmpty()) {
                serviceScope.launch(Dispatchers.IO) {
                    val count = app.database.pendingChunkDao().listOldestFirst().size
                    _telemetry.update { it.copy(pendingEcoChunksCount = count) }
                }
            }
        }

        registerBatteryMonitor()
        startPipelineWorkers()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LocalMicApplication.ensureCaptureNotificationChannel(this)

        val requestedPolicyName = intent?.getStringExtra(EXTRA_MIC_SOURCE_POLICY)
        if (requestedPolicyName != null) {
            MicSourcePolicy.entries
                .firstOrNull { it.name == requestedPolicyName }
                ?.let { policy ->
                    stateMachine.setMicSourcePolicy(policy)
                    publishTelemetry()
                }
        }

        when (intent?.action) {
            ACTION_STOP_CAPTURE -> {
                shutdownCaptureAndStopSelf()
                return START_NOT_STICKY
            }

            ACTION_SET_MIC_POLICY -> {
                if (stateMachine.state.value == CaptureState.IDLE) {
                    stopSelfResult(startId)
                }
                return START_NOT_STICKY
            }

            else -> {
                BluetoothConnectPromptMonitor.dismissPromptNotification(this)

                // Must call ServiceCompat.startForeground within 5s of onStartCommand on Android 16.
                val initialNotification = buildNotification(
                    stateMachine.state.value.takeIf { it != CaptureState.IDLE } ?: CaptureState.LISTENING
                )
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    initialNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                environmentMonitor.register()
                stateMachine.startCapture()
                // Ensure notification reflects exact post-start state (e.g. if started during a call).
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, buildNotification(stateMachine.state.value))
                publishTelemetry()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        unregisterBatteryMonitor()
        environmentMonitor.unregister()
        stateMachine.stopCapture()
        stopAndReleaseAudioRecord()
        wakeLockController.releaseImmediate()
        publishTelemetry()
        vadChannel.close()
        utteranceCommitChannel.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Test / instrumentation entry point feeding normalized `16kHz` mono PCM (`[-1.0f, 1.0f]`)
     * directly through the live `vadLoopJob` and `utteranceCommitChannel` pipeline.
     */
    suspend fun ingestSyntheticPcmForTesting(
        pcm16k: FloatArray,
        flushAtEnd: Boolean = true,
    ) {
        var offset = 0
        var windowsSent = 0L
        while (offset + VAD_WINDOW_SAMPLES <= pcm16k.size) {
            val window = pcm16k.copyOfRange(offset, offset + VAD_WINDOW_SAMPLES)
            vadWindowConsumer?.onPcmWindow(window, stateMachine.state.value)
            vadChannel.send(VadPipelineSignal.PcmWindow(window))
            offset += VAD_WINDOW_SAMPLES
            windowsSent++
        }
        if (windowsSent > 0L) {
            _telemetry.update { snapshot ->
                snapshot.copy(windowsProcessedCount = snapshot.windowsProcessedCount + windowsSent)
            }
        }
        if (flushAtEnd) {
            val vadAck = CompletableDeferred<Unit>()
            vadChannel.send(
                VadPipelineSignal.FlushActive(
                    minFlushMs = SileroVadProcessor.DEFAULT_MIN_SPEECH_MS,
                    ack = vadAck,
                )
            )
            vadAck.await()

            val commitAck = CompletableDeferred<Unit>()
            utteranceCommitChannel.send(UtteranceCommitSignal.Barrier(commitAck))
            commitAck.await()
        }
    }

    private fun shutdownCaptureAndStopSelf() {
        vadChannel.trySend(VadPipelineSignal.FlushActive(minFlushMs = PARTIAL_SPEECH_FLUSH_MS))
        environmentMonitor.unregister()
        stateMachine.stopCapture()
        stopAndReleaseAudioRecord()
        wakeLockController.releaseImmediate()
        publishTelemetry()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun registerBatteryMonitor() {
        if (isBatteryReceiverRegistered) return
        val stickyIntent = runCatching {
            ContextCompat.registerReceiver(
                this,
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.getOrNull()
        isBatteryReceiverRegistered = true
        if (stickyIntent != null) {
            handleBatteryChangedIntent(stickyIntent)
        }
    }

    private fun unregisterBatteryMonitor() {
        if (!isBatteryReceiverRegistered) return
        isBatteryReceiverRegistered = false
        runCatching { unregisterReceiver(batteryReceiver) }
    }

    private fun handleBatteryChangedIntent(intent: Intent) {
        val (percent, charging) = BatteryEcoPolicyEvaluator.extractBatteryStatus(intent)
        val app = application as? LocalMicApplication
        val prefs = app?.preferencesRepository?.state?.value
        val activeMode = prefs?.captureMode ?: _telemetry.value.captureMode
        val autoEcoEnabled = prefs?.autoEcoBelow25Percent ?: true
        val smartAutomationUnlocked =
            app?.entitlementRepository?.hasFeature(ProFeature.SMART_AUTOMATION) == true

        val triggerEco = BatteryEcoPolicyEvaluator.shouldTriggerAutoEco(
            batteryPercent = percent,
            isCharging = charging,
            autoEcoEnabled = autoEcoEnabled,
            smartAutomationUnlocked = smartAutomationUnlocked,
            activeMode = activeMode,
        )

        if (triggerEco) {
            _telemetry.update { snapshot ->
                snapshot.copy(
                    batteryPercent = percent,
                    isCharging = charging,
                    captureMode = CaptureMode.ECO,
                    autoEcoTriggered = true,
                )
            }
            if (app != null) {
                app.applicationScope.launch {
                    app.preferencesRepository.setCaptureMode(CaptureMode.ECO)
                }
            }
        } else {
            _telemetry.update { snapshot ->
                snapshot.copy(
                    batteryPercent = percent,
                    isCharging = charging,
                )
            }
        }
    }

    private fun startPipelineWorkers() {
        val commitHostScope = (application as? LocalMicApplication)?.applicationScope ?: serviceScope

        utteranceCommitJob = commitHostScope.launch {
            for (signal in utteranceCommitChannel) {
                when (signal) {
                    is UtteranceCommitSignal.Segment -> {
                        runCatching {
                            commitUtteranceSegment(signal.utterance)
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                        }
                    }

                    is UtteranceCommitSignal.Barrier -> {
                        signal.ack.complete(Unit)
                    }
                }
            }
        }

        vadLoopJob = serviceScope.launch {
            var vadInitialized = false
            var nativeVadSupported = false
            var currentWindowAmplitude = 0.0f
            val waveformDeque = ArrayDeque<Float>(HISTORY_SAMPLES_CAPACITY)
            val vadProbDeque = ArrayDeque<Float>(HISTORY_SAMPLES_CAPACITY)

            suspend fun ensureLazyVadReady(threshold: Float) {
                if (vadInitialized) return
                vadInitialized = true
                val app = application as? LocalMicApplication ?: return
                try {
                    val extracted = app.modelManager.ensureBundledModelsExtracted()
                    app.asrEngineActor.initializeVad(
                        sileroModelPath = extracted.sileroVadFile.absolutePath,
                        threshold = threshold,
                    )
                    nativeVadSupported = true
                } catch (ce: CancellationException) {
                    vadInitialized = false
                    throw ce
                } catch (_: LinkageError) {
                    // Host JVM Robolectric lacks Android arm64/x86_64 libsherpa-onnx-jni.so
                    nativeVadSupported = false
                } catch (_: Throwable) {
                    nativeVadSupported = false
                }
            }

            val probabilityScorer = VadProbabilityScorer { window512 ->
                val app = application as? LocalMicApplication
                if (nativeVadSupported && app != null) {
                    try {
                        app.asrEngineActor.computeVadProbability(window512)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: LinkageError) {
                        nativeVadSupported = false
                        computeRmsFallbackProbability(window512)
                    }
                } else {
                    computeRmsFallbackProbability(window512)
                }
            }

            fun buildVadProcessor(threshold: Float): SileroVadProcessor {
                return SileroVadProcessor(
                    probabilityScorer = probabilityScorer,
                    speechThreshold = threshold,
                    onSpeechTriggered = {
                        stateMachine.onSpeechDetected(VAD_PRE_ROLL_MS)
                    },
                    onSpeechResetToListening = {
                        stateMachine.onSpeechEnded()
                    },
                    onFrameTelemetry = { frame ->
                        if (frame.isInSpeech) {
                            stateMachine.onSpeechDurationAdded(SileroVadProcessor.FRAME_DURATION_MS)
                        }
                        if (waveformDeque.size >= HISTORY_SAMPLES_CAPACITY) {
                            waveformDeque.removeFirst()
                        }
                        waveformDeque.addLast(currentWindowAmplitude)

                        if (vadProbDeque.size >= HISTORY_SAMPLES_CAPACITY) {
                            vadProbDeque.removeFirst()
                        }
                        vadProbDeque.addLast(frame.probability)

                        val waveCopy = waveformDeque.toList()
                        val probCopy = vadProbDeque.toList()
                        _telemetry.update { snapshot ->
                            snapshot.copy(
                                liveVadProbability = frame.probability,
                                waveformHistory = waveCopy,
                                vadProbabilityHistory = probCopy,
                            )
                        }
                    },
                )
            }

            var activeThreshold = _telemetry.value.vadThreshold
            var vadProcessor: SileroVadProcessor? = null

            for (signal in vadChannel) {
                when (signal) {
                    is VadPipelineSignal.PcmWindow -> {
                        val desiredThreshold = _telemetry.value.vadThreshold
                        ensureLazyVadReady(desiredThreshold)

                        val currentProcessor = vadProcessor
                        val processor = if (currentProcessor == null) {
                            activeThreshold = desiredThreshold
                            buildVadProcessor(activeThreshold).also { vadProcessor = it }
                        } else if (desiredThreshold != activeThreshold && !currentProcessor.isInSpeech) {
                            activeThreshold = desiredThreshold
                            buildVadProcessor(activeThreshold).also { vadProcessor = it }
                        } else {
                            currentProcessor
                        }

                        currentWindowAmplitude = computeWindowAmplitude(signal.samples512)
                        val emittedSegment = processor.processWindow(signal.samples512)
                        if (emittedSegment != null) {
                            utteranceCommitChannel.trySend(UtteranceCommitSignal.Segment(emittedSegment))
                        }
                    }

                    is VadPipelineSignal.FlushActive -> {
                        val flushed = vadProcessor?.flushActiveUtterance(signal.minFlushMs)
                        if (flushed != null) {
                            utteranceCommitChannel.trySend(UtteranceCommitSignal.Segment(flushed))
                        }
                        signal.ack?.complete(Unit)
                    }
                }
            }
        }
    }

    private suspend fun commitUtteranceSegment(segment: VadUtteranceSegment) {
        val app = application as? LocalMicApplication ?: return
        if (segment.samples.isEmpty()) return

        val utteranceId = UuidV7.generate()
        val createdAtMs = System.currentTimeMillis()
        val prefs = app.preferencesRepository.state.value

        if (prefs.captureMode == CaptureMode.ECO) {
            val ecoDir = File(filesDir, ECO_QUEUE_DIR_NAME).apply { mkdirs() }
            val oggFile = File(ecoDir, "$utteranceId.ogg")
            opusEncoder.encodePcmFloatToOgg(segment.samples, oggFile)

            val pendingDao = app.database.pendingChunkDao()
            pendingDao.upsert(
                PendingChunkEntity(
                    id = utteranceId,
                    createdAtEpochMs = createdAtMs,
                    oggFilePath = oggFile.absolutePath,
                    durationMs = segment.durationMs,
                    retryCount = 0,
                )
            )
            EcoDrainWorker.enqueueWhenCharging(this)
            val updatedCount = pendingDao.listOldestFirst().size
            _telemetry.update { it.copy(pendingEcoChunksCount = updatedCount) }
            return
        }

        val stagedFile = runCatching {
            app.audioVaultManager.stageEphemeralUtterance(
                utteranceId = utteranceId,
                pcm16k = segment.samples,
                format = prefs.vaultAudioFormat,
            )
        }.getOrNull()

        val moonshineFallback = SherpaOfflineTranscriber(
            engineActor = app.asrEngineActor,
            modelManager = app.modelManager,
            modelId = ModelManager.MODEL_MOONSHINE_TINY_EN,
        )

        val result = when (prefs.captureMode) {
            CaptureMode.BALANCED -> {
                val primary = AndroidNativeTranscriber(
                    context = this,
                    fallbackTranscriber = moonshineFallback,
                ).transcribe(segment.samples)
                if (primary.text.isBlank() &&
                    segment.peakProbability >= BALANCED_EMPTY_FALLBACK_PROB &&
                    !primary.usedFallback
                ) {
                    moonshineFallback.transcribeAsFallback(segment.samples)
                } else {
                    primary
                }
            }

            CaptureMode.PERFORMANCE -> {
                val modelId = prefs.activeModelId.takeIf { candidate ->
                    candidate == ModelManager.MODEL_MOONSHINE_TINY_EN ||
                        app.modelManager.isModelInstalled(candidate)
                } ?: ModelManager.MODEL_MOONSHINE_TINY_EN

                val localSherpa = SherpaOfflineTranscriber(
                    engineActor = app.asrEngineActor,
                    modelManager = app.modelManager,
                    modelId = modelId,
                )
                if (prefs.remoteAsrEnabled &&
                    prefs.remoteAsrUrl.isNotBlank() &&
                    app.entitlementRepository.hasFeature(ProFeature.OUTBOX_WEBHOOKS)
                ) {
                    RemoteWhisperTranscriber(
                        endpointUrl = prefs.remoteAsrUrl,
                        apiKey = prefs.remoteAsrApiKey,
                        remoteModelName = prefs.remoteAsrModel,
                        fallbackTranscriber = localSherpa,
                    ).transcribe(segment.samples)
                } else {
                    localSherpa.transcribe(segment.samples)
                }
            }

            CaptureMode.ECO -> return
        }

        val trimmedText = result.text.trim()
        if (trimmedText.isEmpty()) {
            app.audioVaultManager.finalizeUtteranceAudio(
                utteranceId = utteranceId,
                stagedCacheFile = stagedFile,
                vaultEnabledByUser = false,
            )
            return
        }

        val willPersistVault = prefs.vaultEnabled &&
            app.entitlementRepository.hasFeature(ProFeature.RAW_AUDIO_VAULT)
        val stagedOutboxAudio = app.routingEngine.stageOutboxAudioIfNeeded(
            utteranceId = utteranceId,
            sourceAudioFile = stagedFile,
            willPersistInVault = willPersistVault,
            prefs = prefs,
        )

        val committedAudio = app.audioVaultManager.finalizeUtteranceAudio(
            utteranceId = utteranceId,
            pcm16k = segment.samples,
            stagedCacheFile = stagedFile,
            vaultEnabledByUser = prefs.vaultEnabled,
            policy = prefs.toVaultRetentionPolicy(),
            capturedAtEpochMs = createdAtMs,
        )
        val persistedVault = committedAudio as? CommittedUtteranceAudio.PersistedInVault

        app.routingEngine.commitAndRouteUtterance(
            utteranceId = utteranceId,
            createdAtEpochMs = createdAtMs,
            durationMs = segment.durationMs.takeIf { it > 0L } ?: result.audioDurationMs,
            rawText = trimmedText,
            captureMode = prefs.captureMode.name,
            modelId = result.modelId,
            inferenceMs = result.inferenceMs,
            rtf = result.rtf,
            persistedVaultFile = persistedVault?.file,
            persistedAudioFormat = persistedVault?.format?.extension,
            persistedAudioBytes = persistedVault?.sizeBytes,
            stagedOutboxAudioFile = stagedOutboxAudio,
            prefs = prefs,
        )

        val vaultBytes = app.audioVaultManager.computeVaultUsageBytesBlocking()
        _telemetry.update { snapshot ->
            snapshot.copy(
                lastInferenceMs = result.inferenceMs,
                lastRtf = result.rtf,
                vaultUsageBytes = vaultBytes,
            )
        }
    }

    private fun startAudioRecordLoopIfPermitted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        synchronized(audioLock) {
            val existing = activeAudioRecord
            if (existing != null && audioReadJob?.isActive == true) {
                environmentMonitor.applyPreferredDevice(
                    existing,
                    stateMachine.preferredInputDevice.value,
                )
                return
            }
            stopAndReleaseAudioRecordLocked()

            val minBufferBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSizeBytes = maxOf(minBufferBytes, READ_BLOCK_SAMPLES * BYTES_PER_SAMPLE * 4)

            val record = runCatching {
                val format = AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()

                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSizeBytes)
                    .setPrivacySensitive(false)
                    .build()
            }.getOrNull() ?: return

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return
            }

            environmentMonitor.applyPreferredDevice(
                record,
                stateMachine.preferredInputDevice.value,
            )

            val started = runCatching {
                record.startRecording()
                record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)

            if (!started) {
                runCatching { record.release() }
                return
            }

            activeAudioRecord = record
            resetSpeechBufferLocked()
            audioReadJob = serviceScope.launch(Dispatchers.IO) {
                runAudioCaptureLoop(record)
            }
        }
    }

    private fun runAudioCaptureLoop(record: AudioRecord) {
        val readBlock = ShortArray(READ_BLOCK_SAMPLES)

        while (serviceScope.isActive && activeAudioRecord === record) {
            val samplesRead = runCatching {
                record.read(readBlock, 0, READ_BLOCK_SAMPLES)
            }.getOrDefault(-1)

            if (samplesRead <= 0) {
                if (samplesRead < 0) break
                continue
            }

            val currentState = stateMachine.state.value
            if (currentState == CaptureState.RECORDING_SPEECH) {
                appendSpeechSamples(readBlock, samplesRead)
                stateMachine.onSpeechSamplesRecorded(samplesRead, SAMPLE_RATE_HZ)
            }

            if (currentState.requiresWakeLock) {
                var offset = 0
                var windowsInBlock = 0L
                while (offset + VAD_WINDOW_SAMPLES <= samplesRead) {
                    val vadWindow = FloatArray(VAD_WINDOW_SAMPLES)
                    for (i in 0 until VAD_WINDOW_SAMPLES) {
                        vadWindow[i] = (readBlock[offset + i] / PCM16_NORMALIZATION_DIVISOR)
                            .coerceIn(-1.0f, 1.0f)
                    }
                    vadWindowConsumer?.onPcmWindow(vadWindow, currentState)
                    vadChannel.trySend(VadPipelineSignal.PcmWindow(vadWindow))
                    offset += VAD_WINDOW_SAMPLES
                    windowsInBlock++
                }
                if (windowsInBlock > 0L) {
                    _telemetry.update { snapshot ->
                        snapshot.copy(
                            windowsProcessedCount = snapshot.windowsProcessedCount + windowsInBlock
                        )
                    }
                }
            }
        }
    }

    private fun appendSpeechSamples(source: ShortArray, count: Int) {
        synchronized(audioLock) {
            val requiredCapacity = activeSpeechSampleCount + count
            if (requiredCapacity > activeSpeechBuffer.size) {
                val expandedSize = maxOf(activeSpeechBuffer.size * 2, requiredCapacity)
                activeSpeechBuffer = activeSpeechBuffer.copyOf(expandedSize)
            }
            source.copyInto(
                destination = activeSpeechBuffer,
                destinationOffset = activeSpeechSampleCount,
                startIndex = 0,
                endIndex = count,
            )
            activeSpeechSampleCount += count
        }
    }

    private fun flushBufferedSpeechChunk(): ShortArray? {
        synchronized(audioLock) {
            val count = activeSpeechSampleCount
            activeSpeechSampleCount = 0
            if (count <= PARTIAL_SPEECH_MIN_SAMPLES) {
                return null
            }
            return activeSpeechBuffer.copyOf(count)
        }
    }

    private fun resetSpeechBufferLocked() {
        activeSpeechSampleCount = 0
    }

    private fun stopAndReleaseAudioRecord() {
        val jobToCancel: Job?
        val recordToRelease: AudioRecord?
        synchronized(audioLock) {
            jobToCancel = audioReadJob
            audioReadJob = null
            recordToRelease = activeAudioRecord
            activeAudioRecord = null
            resetSpeechBufferLocked()
        }
        jobToCancel?.cancel()
        if (recordToRelease != null) {
            runCatching {
                if (recordToRelease.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recordToRelease.stop()
                }
            }
            runCatching { recordToRelease.release() }
        }
    }

    private fun stopAndReleaseAudioRecordLocked() {
        audioReadJob?.cancel()
        audioReadJob = null
        val record = activeAudioRecord
        activeAudioRecord = null
        resetSpeechBufferLocked()
        if (record != null) {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
            runCatching { record.release() }
        }
    }

    private fun buildNotification(state: CaptureState): Notification {
        val (titleRes, bodyRes) = when (state) {
            CaptureState.IDLE -> R.string.notif_title_idle to R.string.notif_body_idle
            CaptureState.LISTENING -> R.string.notif_title_listening to R.string.notif_body_listening
            CaptureState.RECORDING_SPEECH -> R.string.notif_title_recording to R.string.notif_body_recording
            CaptureState.PAUSED_CALL -> R.string.notif_title_paused_call to R.string.notif_body_paused_call
            CaptureState.PAUSED_MIC_CONFLICT -> R.string.notif_title_paused_conflict to R.string.notif_body_paused_conflict
            CaptureState.PAUSED_HW_MUTE -> R.string.notif_title_paused_hw_mute to R.string.notif_body_paused_hw_mute
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_UI,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, CaptureForegroundService::class.java).apply {
            action = ACTION_STOP_CAPTURE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP_CAPTURE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(titleRes))
            .setContentText(getString(bodyRes))
            .setContentIntent(contentPendingIntent)
            .setOngoing(state != CaptureState.IDLE)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                R.drawable.ic_stat_mic,
                getString(R.string.notif_action_stop),
                stopPendingIntent,
            )
            .build()
    }

    private fun publishTelemetry() {
        val preferred = stateMachine.preferredInputDevice.value
        _telemetry.update { current ->
            current.copy(
                captureState = stateMachine.state.value,
                micSourcePolicy = stateMachine.micSourcePolicy.value,
                sampleRateHz = SAMPLE_RATE_HZ,
                preferredDeviceName = preferred?.productName?.ifBlank { "ID:${preferred.id}" },
                wakeLockHeld = wakeLockController.isHeld,
            )
        }
    }

    private fun computeWindowAmplitude(window512: FloatArray): Float {
        if (window512.isEmpty()) return 0.0f
        var peak = 0.0f
        for (v in window512) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        return peak.coerceIn(0.0f, 1.0f)
    }

    private fun computeRmsFallbackProbability(window512: FloatArray): Float {
        if (window512.isEmpty()) return 0.0f
        var sumSq = 0.0
        for (v in window512) {
            sumSq += (v * v).toDouble()
        }
        val rms = sqrt(sumSq / window512.size.toDouble()).toFloat()
        return (rms * 6.0f).coerceIn(0.0f, 1.0f)
    }

    companion object {
        const val ACTION_START_CAPTURE = "org.localmic.app.action.START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "org.localmic.app.action.STOP_CAPTURE"
        const val ACTION_SET_MIC_POLICY = "org.localmic.app.action.SET_MIC_POLICY"
        const val EXTRA_MIC_SOURCE_POLICY = "org.localmic.app.extra.MIC_SOURCE_POLICY"

        const val NOTIFICATION_CHANNEL_ID = "localmic_capture_channel"
        const val NOTIFICATION_ID = 1001
        const val ECO_QUEUE_DIR_NAME = "eco_queue"

        const val SAMPLE_RATE_HZ = 16_000
        const val READ_BLOCK_SAMPLES = 2_048 // 128ms @ 16kHz
        const val VAD_WINDOW_SAMPLES = 512 // 32ms @ 16kHz
        const val PARTIAL_SPEECH_MIN_SAMPLES = 8_000 // 500ms @ 16kHz
        const val HISTORY_SAMPLES_CAPACITY = 96

        private const val VAD_CHANNEL_CAPACITY = 512
        private const val VAD_PRE_ROLL_MS = 416L
        private const val PARTIAL_SPEECH_FLUSH_MS = 500L
        private const val BALANCED_EMPTY_FALLBACK_PROB = 0.60f

        private const val BYTES_PER_SAMPLE = 2
        private const val PCM16_NORMALIZATION_DIVISOR = 32768.0f
        private const val INITIAL_SPEECH_BUFFER_SAMPLES = SAMPLE_RATE_HZ * 5

        private const val REQUEST_CODE_OPEN_UI = 101
        private const val REQUEST_CODE_STOP_CAPTURE = 102

        private val _telemetry = MutableStateFlow(CaptureTelemetrySnapshot())
        val telemetry: StateFlow<CaptureTelemetrySnapshot> = _telemetry.asStateFlow()

        fun startCaptureFromUi(context: Context, policy: MicSourcePolicy? = null) {
            val intent = Intent(context, CaptureForegroundService::class.java).apply {
                action = ACTION_START_CAPTURE
                if (policy != null) {
                    putExtra(EXTRA_MIC_SOURCE_POLICY, policy.name)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopCaptureFromUi(context: Context) {
            val intent = Intent(context, CaptureForegroundService::class.java).apply {
                action = ACTION_STOP_CAPTURE
            }
            context.startService(intent)
        }

        fun updateMicSourcePolicy(context: Context, policy: MicSourcePolicy) {
            _telemetry.update { it.copy(micSourcePolicy = policy) }
            (context.applicationContext as? LocalMicApplication)?.let { app ->
                app.applicationScope.launch {
                    app.preferencesRepository.setMicSourcePolicy(policy)
                }
            }
            if (_telemetry.value.captureState != CaptureState.IDLE) {
                val intent = Intent(context, CaptureForegroundService::class.java).apply {
                    action = ACTION_SET_MIC_POLICY
                    putExtra(EXTRA_MIC_SOURCE_POLICY, policy.name)
                }
                context.startService(intent)
            }
        }

        fun updateCaptureMode(context: Context, mode: CaptureMode) {
            _telemetry.update { current ->
                current.copy(
                    captureMode = mode,
                    autoEcoTriggered = if (mode != CaptureMode.ECO) false else current.autoEcoTriggered,
                )
            }
            (context.applicationContext as? LocalMicApplication)?.let { app ->
                app.applicationScope.launch {
                    app.preferencesRepository.setCaptureMode(mode)
                }
            }
        }

        fun updateActiveModel(context: Context, modelId: String) {
            _telemetry.update { it.copy(activeModelId = modelId) }
            (context.applicationContext as? LocalMicApplication)?.let { app ->
                app.applicationScope.launch {
                    app.preferencesRepository.setActiveModelId(modelId)
                }
            }
        }

        fun updateVadThreshold(context: Context, threshold: Float) {
            val clamped = threshold.coerceIn(0.10f, 0.95f)
            _telemetry.update { it.copy(vadThreshold = clamped) }
            (context.applicationContext as? LocalMicApplication)?.let { app ->
                app.applicationScope.launch {
                    app.preferencesRepository.setVadThreshold(clamped)
                }
            }
        }

        internal fun syncStorageAndEcoQueueTelemetry(pendingCount: Int, vaultBytes: Long) {
            _telemetry.update { current ->
                current.copy(
                    pendingEcoChunksCount = pendingCount.coerceAtLeast(0),
                    vaultUsageBytes = vaultBytes.coerceAtLeast(0L),
                )
            }
        }

        internal fun syncVaultBytesTelemetry(vaultBytes: Long) {
            _telemetry.update { current ->
                current.copy(vaultUsageBytes = vaultBytes.coerceAtLeast(0L))
            }
        }
    }
}
