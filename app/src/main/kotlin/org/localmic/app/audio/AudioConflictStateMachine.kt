package org.localmic.app.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class CaptureState {
    IDLE,
    LISTENING,
    RECORDING_SPEECH,
    PAUSED_CALL,
    PAUSED_MIC_CONFLICT,
    PAUSED_HW_MUTE;

    val requiresWakeLock: Boolean
        get() = this == LISTENING || this == RECORDING_SPEECH

    val isPausedConflict: Boolean
        get() = this == PAUSED_CALL || this == PAUSED_MIC_CONFLICT || this == PAUSED_HW_MUTE
}

enum class MicSourcePolicy {
    PHONE_MIC_ONLY,
    PREFER_BLUETOOTH,
    SMART_AUTO,
}

data class AudioInputDeviceDescriptor(
    val id: Int,
    val type: Int,
    val productName: String = "",
) {
    val isBleHeadset: Boolean
        get() = type == AudioDeviceInfo.TYPE_BLE_HEADSET

    val isBluetoothSco: Boolean
        get() = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    val isBluetoothVoiceDevice: Boolean
        get() = isBleHeadset || isBluetoothSco

    val isBuiltInMic: Boolean
        get() = type == AudioDeviceInfo.TYPE_BUILTIN_MIC

    companion object {
        fun fromAudioDeviceInfo(info: AudioDeviceInfo): AudioInputDeviceDescriptor {
            return AudioInputDeviceDescriptor(
                id = info.id,
                type = info.type,
                productName = info.productName?.toString().orEmpty(),
            )
        }
    }
}

interface ConflictActionListener {
    fun onWakeLockRequiredChanged(required: Boolean) {}
    fun onStartAudioRecord() {}
    fun onStopAudioRecord() {}
    fun onFlushPartialSpeech(durationMs: Long) {}
    fun onNotificationStateChanged(state: CaptureState) {}
    fun onPreferredInputDeviceChanged(device: AudioInputDeviceDescriptor?) {}
}

class AudioConflictStateMachine(
    private val scope: CoroutineScope,
    private val listener: ConflictActionListener = object : ConflictActionListener {},
    initialPolicy: MicSourcePolicy = MicSourcePolicy.SMART_AUTO,
    private val resumeDebounceMs: Long = DEFAULT_RESUME_DEBOUNCE_MS,
    private val partialSpeechFlushThresholdMs: Long = DEFAULT_PARTIAL_SPEECH_FLUSH_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()

    private val _state = MutableStateFlow(CaptureState.IDLE)
    val state: StateFlow<CaptureState> = _state.asStateFlow()

    private val _micSourcePolicy = MutableStateFlow(initialPolicy)
    val micSourcePolicy: StateFlow<MicSourcePolicy> = _micSourcePolicy.asStateFlow()

    private val _preferredInputDevice = MutableStateFlow<AudioInputDeviceDescriptor?>(null)
    val preferredInputDevice: StateFlow<AudioInputDeviceDescriptor?> = _preferredInputDevice.asStateFlow()

    private var isSessionActive: Boolean = false
    private var currentAudioMode: Int = AudioManager.MODE_NORMAL
    private var isClientSilenced: Boolean = false
    private var isHardwareMicMuted: Boolean = false
    private var isMusicActive: Boolean = false
    private var connectedInputDevices: List<AudioInputDeviceDescriptor> = emptyList()

    private var speechStartedAtMs: Long = 0L
    private var accumulatedSpeechMs: Long = 0L
    private var resumeDebounceJob: Job? = null

    fun startCapture() {
        var actions: PendingActions? = null
        synchronized(lock) {
            if (isSessionActive && _state.value != CaptureState.IDLE) return
            isSessionActive = true
            cancelResumeDebounceLocked()
            val activeConflict = computeActiveConflictStateLocked()
            val targetState = activeConflict ?: CaptureState.LISTENING
            actions = transitionToLocked(targetState, forceStartAudio = targetState == CaptureState.LISTENING)
        }
        actions?.dispatch()
    }

    fun stopCapture() {
        var actions: PendingActions? = null
        synchronized(lock) {
            if (!isSessionActive && _state.value == CaptureState.IDLE) return
            isSessionActive = false
            cancelResumeDebounceLocked()
            actions = transitionToLocked(CaptureState.IDLE, forceStopAudio = true)
        }
        actions?.dispatch()
    }

    fun onSpeechDetected(initialPreRollMs: Long = 0L) {
        var actions: PendingActions? = null
        synchronized(lock) {
            if (!isSessionActive || _state.value != CaptureState.LISTENING) return
            speechStartedAtMs = clockMs()
            accumulatedSpeechMs = initialPreRollMs.coerceAtLeast(0L)
            actions = transitionToLocked(CaptureState.RECORDING_SPEECH)
        }
        actions?.dispatch()
    }

    fun onSpeechDurationAdded(deltaMs: Long) {
        if (deltaMs <= 0L) return
        synchronized(lock) {
            if (_state.value == CaptureState.RECORDING_SPEECH) {
                accumulatedSpeechMs += deltaMs
            }
        }
    }

    fun onSpeechSamplesRecorded(sampleCount: Int, sampleRateHz: Int = SAMPLE_RATE_HZ) {
        if (sampleCount <= 0 || sampleRateHz <= 0) return
        val deltaMs = (sampleCount * 1000L) / sampleRateHz
        onSpeechDurationAdded(deltaMs)
    }

    fun onSpeechEnded() {
        var actions: PendingActions? = null
        synchronized(lock) {
            if (!isSessionActive || _state.value != CaptureState.RECORDING_SPEECH) return
            accumulatedSpeechMs = 0L
            speechStartedAtMs = 0L
            actions = transitionToLocked(CaptureState.LISTENING)
        }
        actions?.dispatch()
    }

    fun onAudioModeChanged(mode: Int) {
        var actions: PendingActions? = null
        synchronized(lock) {
            currentAudioMode = mode
            actions = evaluateConflictStateLocked()
        }
        actions?.dispatch()
    }

    fun onClientSilencedChanged(silenced: Boolean) {
        var actions: PendingActions? = null
        synchronized(lock) {
            isClientSilenced = silenced
            actions = evaluateConflictStateLocked()
        }
        actions?.dispatch()
    }

    fun onMicrophoneMuteChanged(muted: Boolean) {
        var actions: PendingActions? = null
        synchronized(lock) {
            isHardwareMicMuted = muted
            actions = evaluateConflictStateLocked()
        }
        actions?.dispatch()
    }

    fun setMicSourcePolicy(policy: MicSourcePolicy) {
        var preferredChanged: Pair<Boolean, AudioInputDeviceDescriptor?>? = null
        synchronized(lock) {
            _micSourcePolicy.value = policy
            preferredChanged = recalculatePreferredDeviceLocked()
        }
        if (preferredChanged?.first == true) {
            listener.onPreferredInputDeviceChanged(preferredChanged.second)
        }
    }

    fun onInputDevicesChanged(devices: List<AudioInputDeviceDescriptor>) {
        var preferredChanged: Pair<Boolean, AudioInputDeviceDescriptor?>? = null
        synchronized(lock) {
            connectedInputDevices = devices
            preferredChanged = recalculatePreferredDeviceLocked()
        }
        if (preferredChanged?.first == true) {
            listener.onPreferredInputDeviceChanged(preferredChanged.second)
        }
    }

    fun onMusicActiveChanged(active: Boolean) {
        var preferredChanged: Pair<Boolean, AudioInputDeviceDescriptor?>? = null
        synchronized(lock) {
            if (isMusicActive == active) return
            isMusicActive = active
            preferredChanged = recalculatePreferredDeviceLocked()
        }
        if (preferredChanged?.first == true) {
            listener.onPreferredInputDeviceChanged(preferredChanged.second)
        }
    }

    private fun evaluateConflictStateLocked(): PendingActions? {
        if (!isSessionActive) return null
        val conflictTarget = computeActiveConflictStateLocked()
        if (conflictTarget != null) {
            cancelResumeDebounceLocked()
            val shouldStopAudio = conflictTarget == CaptureState.PAUSED_CALL ||
                conflictTarget == CaptureState.PAUSED_HW_MUTE
            return transitionToLocked(conflictTarget, forceStopAudio = shouldStopAudio)
        }

        // All conflict signals cleared (MODE_NORMAL && !isClientSilenced && !isHardwareMicMuted).
        val current = _state.value
        if (current.isPausedConflict && resumeDebounceJob?.isActive != true) {
            resumeDebounceJob = scope.launch {
                delay(resumeDebounceMs)
                onResumeDebounceElapsed()
            }
        }
        return null
    }

    private fun onResumeDebounceElapsed() {
        var actions: PendingActions? = null
        synchronized(lock) {
            resumeDebounceJob = null
            if (!isSessionActive) return
            if (computeActiveConflictStateLocked() != null) return
            if (_state.value.isPausedConflict) {
                actions = transitionToLocked(CaptureState.LISTENING, forceStartAudio = true)
            }
        }
        actions?.dispatch()
    }

    private fun computeActiveConflictStateLocked(): CaptureState? {
        if (isCallMode(currentAudioMode)) {
            return CaptureState.PAUSED_CALL
        }
        if (isHardwareMicMuted) {
            return CaptureState.PAUSED_HW_MUTE
        }
        if (currentAudioMode == AudioManager.MODE_NORMAL && isClientSilenced) {
            return CaptureState.PAUSED_MIC_CONFLICT
        }
        return null
    }

    private fun isCallMode(mode: Int): Boolean {
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
    }

    private fun cancelResumeDebounceLocked() {
        resumeDebounceJob?.cancel()
        resumeDebounceJob = null
    }

    private fun transitionToLocked(
        targetState: CaptureState,
        forceStartAudio: Boolean = false,
        forceStopAudio: Boolean = false,
    ): PendingActions? {
        val previousState = _state.value
        var flushDurationMs: Long? = null

        if (previousState == CaptureState.RECORDING_SPEECH && targetState != CaptureState.RECORDING_SPEECH) {
            val elapsedMs = (clockMs() - speechStartedAtMs).coerceAtLeast(0L)
            val effectiveDurationMs = maxOf(accumulatedSpeechMs, elapsedMs)
            accumulatedSpeechMs = 0L
            speechStartedAtMs = 0L
            if (effectiveDurationMs > partialSpeechFlushThresholdMs && targetState != CaptureState.LISTENING) {
                flushDurationMs = effectiveDurationMs
            }
        }

        if (previousState == targetState && !forceStartAudio && !forceStopAudio && flushDurationMs == null) {
            return null
        }

        _state.value = targetState
        val wakeLockChanged = if (previousState.requiresWakeLock != targetState.requiresWakeLock) {
            targetState.requiresWakeLock
        } else {
            null
        }
        val stateChanged = previousState != targetState

        return PendingActions(
            listener = listener,
            flushDurationMs = flushDurationMs,
            stopAudioRecord = forceStopAudio,
            startAudioRecord = forceStartAudio,
            wakeLockRequired = wakeLockChanged,
            notificationState = if (stateChanged) targetState else null,
        )
    }

    private fun recalculatePreferredDeviceLocked(): Pair<Boolean, AudioInputDeviceDescriptor?> {
        val builtInMic = connectedInputDevices.firstOrNull { it.isBuiltInMic }
        val bluetoothMic = connectedInputDevices.firstOrNull { it.isBleHeadset }
            ?: connectedInputDevices.firstOrNull { it.isBluetoothSco }

        val selected = when (_micSourcePolicy.value) {
            MicSourcePolicy.PHONE_MIC_ONLY -> builtInMic
            MicSourcePolicy.PREFER_BLUETOOTH -> bluetoothMic ?: builtInMic
            MicSourcePolicy.SMART_AUTO -> {
                if (!isMusicActive && bluetoothMic != null) {
                    bluetoothMic
                } else {
                    builtInMic
                }
            }
        }

        val previous = _preferredInputDevice.value
        _preferredInputDevice.value = selected
        return (previous != selected) to selected
    }

    private class PendingActions(
        private val listener: ConflictActionListener,
        private val flushDurationMs: Long?,
        private val stopAudioRecord: Boolean,
        private val startAudioRecord: Boolean,
        private val wakeLockRequired: Boolean?,
        private val notificationState: CaptureState?,
    ) {
        fun dispatch() {
            if (flushDurationMs != null) {
                listener.onFlushPartialSpeech(flushDurationMs)
            }
            if (stopAudioRecord) {
                listener.onStopAudioRecord()
            }
            if (wakeLockRequired != null) {
                listener.onWakeLockRequiredChanged(wakeLockRequired)
            }
            if (startAudioRecord) {
                listener.onStartAudioRecord()
            }
            if (notificationState != null) {
                listener.onNotificationStateChanged(notificationState)
            }
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val DEFAULT_RESUME_DEBOUNCE_MS = 500L
        const val DEFAULT_PARTIAL_SPEECH_FLUSH_MS = 500L
    }
}

/**
 * Registers zero-READ_PHONE_STATE OS audio mode, recording silence, hardware mic mute,
 * input device topology, and media playback callbacks cleanly onto [AudioConflictStateMachine].
 */
class AndroidAudioEnvironmentMonitor(
    context: Context,
    private val stateMachine: AudioConflictStateMachine,
    private val activeAudioSessionIdProvider: () -> Int? = { null },
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)

    @Volatile
    private var isRegistered = false

    private val modeChangedListener = AudioManager.OnModeChangedListener { mode ->
        stateMachine.onAudioModeChanged(mode)
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val sessionId = activeAudioSessionIdProvider()
            val matchingConfig = if (sessionId != null) {
                configs.firstOrNull { it.clientAudioSessionId == sessionId }
            } else {
                null
            }
            val silenced = matchingConfig?.isClientSilenced ?: false
            stateMachine.onClientSilencedChanged(silenced)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            syncConnectedInputDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            syncConnectedInputDevices()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            stateMachine.onMusicActiveChanged(audioManager.isMusicActive)
        }
    }

    private val micMuteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_MICROPHONE_MUTE_CHANGED) {
                stateMachine.onMicrophoneMuteChanged(audioManager.isMicrophoneMute)
            }
        }
    }

    fun register() {
        if (isRegistered) return
        isRegistered = true

        // Prime initial snapshot before live callbacks arrive
        stateMachine.onAudioModeChanged(audioManager.mode)
        stateMachine.onMicrophoneMuteChanged(audioManager.isMicrophoneMute)
        stateMachine.onMusicActiveChanged(audioManager.isMusicActive)
        syncConnectedInputDevices()

        audioManager.addOnModeChangedListener(mainExecutor, modeChangedListener)
        audioManager.registerAudioRecordingCallback(recordingCallback, null)
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
        audioManager.registerAudioPlaybackCallback(playbackCallback, null)
        ContextCompat.registerReceiver(
            appContext,
            micMuteReceiver,
            IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun unregister() {
        if (!isRegistered) return
        isRegistered = false

        audioManager.removeOnModeChangedListener(modeChangedListener)
        audioManager.unregisterAudioRecordingCallback(recordingCallback)
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        runCatching { appContext.unregisterReceiver(micMuteReceiver) }
    }

    fun resolveAudioDeviceInfo(descriptor: AudioInputDeviceDescriptor?): AudioDeviceInfo? {
        if (descriptor == null) return null
        return audioManager
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.id == descriptor.id }
    }

    fun applyPreferredDevice(audioRecord: AudioRecord, descriptor: AudioInputDeviceDescriptor?) {
        val targetDevice = resolveAudioDeviceInfo(descriptor)
        audioRecord.setPreferredDevice(targetDevice)
    }

    private fun syncConnectedInputDevices() {
        val descriptors = audioManager
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .map(AudioInputDeviceDescriptor::fromAudioDeviceInfo)
        stateMachine.onInputDevicesChanged(descriptors)
    }
}
