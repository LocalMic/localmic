package org.localmic.app.audio

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CaptureWakeLockAndServiceTest {

    @Test
    fun wakeLockHeldOnlyInListeningAndRecordingSpeech_andReleasedImmediatelyOnEveryPauseAndStop() {
        val app: Application = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
        )

        val startIntent = Intent(app, CaptureForegroundService::class.java).apply {
            action = CaptureForegroundService.ACTION_START_CAPTURE
        }
        val controller = Robolectric.buildService(CaptureForegroundService::class.java, startIntent)
            .create()
            .startCommand(0, 1)
        val service = controller.get()

        val latestWakeLock: PowerManager.WakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("Expected localmic:AudioCaptureLock WakeLock to be created", latestWakeLock)

        // 1. LISTENING -> WakeLock MUST be held
        assertEquals(CaptureState.LISTENING, service.stateMachine.state.value)
        assertTrue(service.wakeLockController.isHeld)
        assertTrue(latestWakeLock.isHeld)

        // 2. RECORDING_SPEECH -> WakeLock MUST remain held
        service.stateMachine.onSpeechDetected()
        assertEquals(CaptureState.RECORDING_SPEECH, service.stateMachine.state.value)
        assertTrue(service.wakeLockController.isHeld)
        assertTrue(latestWakeLock.isHeld)

        // 3. PAUSED_CALL -> WakeLock MUST release immediately
        service.stateMachine.onAudioModeChanged(AudioManager.MODE_IN_CALL)
        assertEquals(CaptureState.PAUSED_CALL, service.stateMachine.state.value)
        assertFalse(service.wakeLockController.isHeld)
        assertFalse(latestWakeLock.isHeld)

        // Re-acquire via clean restart for PAUSED_MIC_CONFLICT check
        service.stateMachine.stopCapture()
        service.stateMachine.onAudioModeChanged(AudioManager.MODE_NORMAL)
        service.stateMachine.startCapture()
        assertEquals(CaptureState.LISTENING, service.stateMachine.state.value)
        assertTrue(latestWakeLock.isHeld)

        // 4. PAUSED_MIC_CONFLICT -> WakeLock MUST release immediately
        service.stateMachine.onClientSilencedChanged(true)
        assertEquals(CaptureState.PAUSED_MIC_CONFLICT, service.stateMachine.state.value)
        assertFalse(service.wakeLockController.isHeld)
        assertFalse(latestWakeLock.isHeld)

        // Re-acquire for PAUSED_HW_MUTE check
        service.stateMachine.stopCapture()
        service.stateMachine.onClientSilencedChanged(false)
        service.stateMachine.startCapture()
        assertEquals(CaptureState.LISTENING, service.stateMachine.state.value)
        assertTrue(latestWakeLock.isHeld)

        // 5. PAUSED_HW_MUTE -> WakeLock MUST release immediately
        service.stateMachine.onMicrophoneMuteChanged(true)
        assertEquals(CaptureState.PAUSED_HW_MUTE, service.stateMachine.state.value)
        assertFalse(service.wakeLockController.isHeld)
        assertFalse(latestWakeLock.isHeld)

        // Re-acquire and verify ACTION_STOP_CAPTURE + onDestroy release WakeLock & return to IDLE
        service.stateMachine.stopCapture()
        service.stateMachine.onMicrophoneMuteChanged(false)
        service.stateMachine.startCapture()
        assertTrue(latestWakeLock.isHeld)

        val stopIntent = Intent(app, CaptureForegroundService::class.java).apply {
            action = CaptureForegroundService.ACTION_STOP_CAPTURE
        }
        service.onStartCommand(stopIntent, 0, 2)
        assertEquals(CaptureState.IDLE, service.stateMachine.state.value)
        assertFalse(service.wakeLockController.isHeld)
        assertFalse(latestWakeLock.isHeld)

        controller.destroy()
        assertFalse(latestWakeLock.isHeld)
    }

    @Test
    fun manifestDoesNotRequestReadPhoneState_andDeclaresCaptureForegroundService() {
        val app: Application = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val pkgInfo = pm.getPackageInfo(
            app.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES,
        )

        val requestedPermissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(
            "READ_PHONE_STATE is strictly banned in LocalMic",
            Manifest.permission.READ_PHONE_STATE in requestedPermissions,
        )
        assertFalse(
            "SYSTEM_ALERT_WINDOW is banned in LocalMic",
            Manifest.permission.SYSTEM_ALERT_WINDOW in requestedPermissions,
        )
        assertTrue(Manifest.permission.RECORD_AUDIO in requestedPermissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in requestedPermissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in requestedPermissions)

        val serviceComponent = ComponentName(app, CaptureForegroundService::class.java)
        val serviceInfo = pm.getServiceInfo(serviceComponent, 0)
        assertNotNull(serviceInfo)
        assertFalse(serviceInfo.exported)
    }
}
