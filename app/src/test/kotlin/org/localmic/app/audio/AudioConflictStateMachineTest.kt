package org.localmic.app.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioConflictStateMachineTest {

    private class RecordingConflictListener : ConflictActionListener {
        val wakeLockTransitions = mutableListOf<Boolean>()
        val flushedDurationsMs = mutableListOf<Long>()
        val notificationStates = mutableListOf<CaptureState>()
        val preferredDevices = mutableListOf<AudioInputDeviceDescriptor?>()
        var startAudioCount = 0
        var stopAudioCount = 0

        override fun onWakeLockRequiredChanged(required: Boolean) {
            wakeLockTransitions += required
        }

        override fun onStartAudioRecord() {
            startAudioCount++
        }

        override fun onStopAudioRecord() {
            stopAudioCount++
        }

        override fun onFlushPartialSpeech(durationMs: Long) {
            flushedDurationsMs += durationMs
        }

        override fun onNotificationStateChanged(state: CaptureState) {
            notificationStates += state
        }

        override fun onPreferredInputDeviceChanged(device: AudioInputDeviceDescriptor?) {
            preferredDevices += device
        }
    }

    private fun TestScope.createMachine(
        listener: RecordingConflictListener = RecordingConflictListener(),
        initialPolicy: MicSourcePolicy = MicSourcePolicy.SMART_AUTO,
    ): Pair<AudioConflictStateMachine, RecordingConflictListener> {
        val machine = AudioConflictStateMachine(
            scope = backgroundScope,
            listener = listener,
            initialPolicy = initialPolicy,
            clockMs = { testScheduler.currentTime },
        )
        return machine to listener
    }

    @Test
    fun lifecycleTransitions_idleToListeningToRecordingSpeechAndBackToIdle() = runTest(StandardTestDispatcher()) {
        val (machine, listener) = createMachine()

        assertEquals(CaptureState.IDLE, machine.state.value)
        assertFalse(machine.state.value.requiresWakeLock)

        machine.startCapture()
        assertEquals(CaptureState.LISTENING, machine.state.value)
        assertTrue(machine.state.value.requiresWakeLock)
        assertEquals(listOf(true), listener.wakeLockTransitions)
        assertEquals(1, listener.startAudioCount)

        machine.onSpeechDetected()
        assertEquals(CaptureState.RECORDING_SPEECH, machine.state.value)
        assertTrue(machine.state.value.requiresWakeLock)

        machine.onSpeechEnded()
        assertEquals(CaptureState.LISTENING, machine.state.value)
        assertTrue(machine.state.value.requiresWakeLock)

        machine.stopCapture()
        assertEquals(CaptureState.IDLE, machine.state.value)
        assertFalse(machine.state.value.requiresWakeLock)
        assertEquals(listOf(true, false), listener.wakeLockTransitions)
        assertEquals(1, listener.stopAudioCount)
    }

    @Test
    fun callModes_pauseImmediatelyAndDebounce500msBeforeResuming_cancellingOnReentry() = runTest(StandardTestDispatcher()) {
        val callModes = listOf(
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE,
        )

        for (callMode in callModes) {
            val (machine, listener) = createMachine()
            machine.startCapture()
            assertEquals(CaptureState.LISTENING, machine.state.value)

            // Enter call mode -> immediate PAUSED_CALL & WakeLock release
            machine.onAudioModeChanged(callMode)
            assertEquals(CaptureState.PAUSED_CALL, machine.state.value)
            assertFalse(machine.state.value.requiresWakeLock)
            assertEquals(false, listener.wakeLockTransitions.last())

            // Return to MODE_NORMAL -> must NOT resume before 500ms
            machine.onAudioModeChanged(AudioManager.MODE_NORMAL)
            runCurrent()
            assertEquals(CaptureState.PAUSED_CALL, machine.state.value)

            advanceTimeBy(499)
            runCurrent()
            assertEquals(CaptureState.PAUSED_CALL, machine.state.value)

            // Re-entering conflict mid-debounce cancels pending resume
            machine.onAudioModeChanged(callMode)
            runCurrent()
            advanceTimeBy(600)
            runCurrent()
            assertEquals(CaptureState.PAUSED_CALL, machine.state.value)

            // Clear conflict again and let full 500ms elapse -> resumes LISTENING
            machine.onAudioModeChanged(AudioManager.MODE_NORMAL)
            advanceTimeBy(499)
            runCurrent()
            assertEquals(CaptureState.PAUSED_CALL, machine.state.value)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(CaptureState.LISTENING, machine.state.value)
            assertEquals(true, listener.wakeLockTransitions.last())
        }
    }

    @Test
    fun recordingSpeechPreemptedByCall_flushesPartialSpeechOver500msAndReleasesWakeLock() = runTest(StandardTestDispatcher()) {
        val (machine, listener) = createMachine()
        machine.startCapture()
        machine.onSpeechDetected()
        // Record 10,240 samples @ 16kHz = 640ms (> 500ms threshold)
        machine.onSpeechSamplesRecorded(10_240, 16_000)

        machine.onAudioModeChanged(AudioManager.MODE_IN_CALL)

        assertEquals(CaptureState.PAUSED_CALL, machine.state.value)
        assertEquals(listOf(640L), listener.flushedDurationsMs)
        assertEquals(listOf(true, false), listener.wakeLockTransitions)
        assertEquals(1, listener.stopAudioCount)

        // Verify short noise/speech <= 500ms is NOT flushed on preemption
        machine.onAudioModeChanged(AudioManager.MODE_NORMAL)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(CaptureState.LISTENING, machine.state.value)

        machine.onSpeechDetected()
        machine.onSpeechSamplesRecorded(3_200, 16_000) // 200ms <= 500ms
        machine.onAudioModeChanged(AudioManager.MODE_IN_COMMUNICATION)
        assertEquals(CaptureState.PAUSED_CALL, machine.state.value)
        assertEquals(1, listener.flushedDurationsMs.size)
    }

    @Test
    fun clientSilencedWhileModeNormal_entersPausedMicConflictAndResumesAfter500ms() = runTest(StandardTestDispatcher()) {
        val (machine, listener) = createMachine()
        machine.startCapture()
        assertEquals(CaptureState.LISTENING, machine.state.value)

        machine.onClientSilencedChanged(true)
        assertEquals(CaptureState.PAUSED_MIC_CONFLICT, machine.state.value)
        assertFalse(machine.state.value.requiresWakeLock)
        assertEquals(listOf(true, false), listener.wakeLockTransitions)

        machine.onClientSilencedChanged(false)
        advanceTimeBy(499)
        runCurrent()
        assertEquals(CaptureState.PAUSED_MIC_CONFLICT, machine.state.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(CaptureState.LISTENING, machine.state.value)
        assertEquals(listOf(true, false, true), listener.wakeLockTransitions)
    }

    @Test
    fun hardwareMicMuteToggle_entersPausedHwMuteAndResumesAfter500ms() = runTest(StandardTestDispatcher()) {
        val (machine, listener) = createMachine()
        machine.startCapture()

        machine.onMicrophoneMuteChanged(true)
        assertEquals(CaptureState.PAUSED_HW_MUTE, machine.state.value)
        assertFalse(machine.state.value.requiresWakeLock)
        assertEquals(listOf(true, false), listener.wakeLockTransitions)

        machine.onMicrophoneMuteChanged(false)
        advanceTimeBy(499)
        runCurrent()
        assertEquals(CaptureState.PAUSED_HW_MUTE, machine.state.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(CaptureState.LISTENING, machine.state.value)
        assertEquals(listOf(true, false, true), listener.wakeLockTransitions)
    }

    @Test
    fun overlappingConflicts_stayPausedUntilAllConflictsClearPlus500ms() = runTest(StandardTestDispatcher()) {
        val (machine, listener) = createMachine()
        machine.startCapture()

        // Both call mode and hardware mute engage
        machine.onAudioModeChanged(AudioManager.MODE_IN_CALL)
        assertEquals(CaptureState.PAUSED_CALL, machine.state.value)

        machine.onMicrophoneMuteChanged(true)
        assertEquals(CaptureState.PAUSED_CALL, machine.state.value)

        // Call ends, but hardware mic mute is still active -> transitions to PAUSED_HW_MUTE, does NOT resume
        machine.onAudioModeChanged(AudioManager.MODE_NORMAL)
        runCurrent()
        assertEquals(CaptureState.PAUSED_HW_MUTE, machine.state.value)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(CaptureState.PAUSED_HW_MUTE, machine.state.value)
        assertEquals(listOf(true, false), listener.wakeLockTransitions)

        // Now hardware mute clears -> 500ms debounce starts -> resumes LISTENING
        machine.onMicrophoneMuteChanged(false)
        advanceTimeBy(499)
        runCurrent()
        assertEquals(CaptureState.PAUSED_HW_MUTE, machine.state.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(CaptureState.LISTENING, machine.state.value)
        assertEquals(listOf(true, false, true), listener.wakeLockTransitions)
    }

    @Test
    fun micSourcePolicy_smartAutoRoutesBleOrScoUntilMusicPlays_andRespectsExplicitPolicies() = runTest(StandardTestDispatcher()) {
        val builtIn = AudioInputDeviceDescriptor(
            id = 10,
            type = AudioDeviceInfo.TYPE_BUILTIN_MIC,
            productName = "Pixel Built-in Mic",
        )
        val bleEarbud = AudioInputDeviceDescriptor(
            id = 20,
            type = AudioDeviceInfo.TYPE_BLE_HEADSET,
            productName = "Pixel Buds Pro 2 LE",
        )
        val scoHeadset = AudioInputDeviceDescriptor(
            id = 30,
            type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            productName = "Classic BT Headset",
        )

        val (machine, _) = createMachine(initialPolicy = MicSourcePolicy.SMART_AUTO)
        assertNull(machine.preferredInputDevice.value)

        // SMART_AUTO with BLE connected and no music -> selects BLE headset
        machine.onInputDevicesChanged(listOf(builtIn, bleEarbud))
        assertEquals(bleEarbud, machine.preferredInputDevice.value)

        // Media playback starts -> immediately switches back to internal built-in mic
        machine.onMusicActiveChanged(true)
        assertEquals(builtIn, machine.preferredInputDevice.value)

        // Media playback stops -> switches back to BLE headset
        machine.onMusicActiveChanged(false)
        assertEquals(bleEarbud, machine.preferredInputDevice.value)

        // SCO fallback when BLE disconnects and music is inactive
        machine.onInputDevicesChanged(listOf(builtIn, scoHeadset))
        assertEquals(scoHeadset, machine.preferredInputDevice.value)

        // PHONE_MIC_ONLY always picks built-in mic even when BT is connected and no music plays
        machine.setMicSourcePolicy(MicSourcePolicy.PHONE_MIC_ONLY)
        assertEquals(builtIn, machine.preferredInputDevice.value)

        // PREFER_BLUETOOTH keeps BT mic even while music is active
        machine.setMicSourcePolicy(MicSourcePolicy.PREFER_BLUETOOTH)
        machine.onMusicActiveChanged(true)
        assertEquals(scoHeadset, machine.preferredInputDevice.value)

        // If connected device list has no built-in entry and music starts in SMART_AUTO -> null (system internal default)
        machine.setMicSourcePolicy(MicSourcePolicy.SMART_AUTO)
        machine.onInputDevicesChanged(listOf(bleEarbud))
        assertNull(machine.preferredInputDevice.value)
    }
}
