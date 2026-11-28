package org.localmic.app.audio

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.localmic.app.LocalMicApplication
import org.localmic.app.MainActivity
import org.localmic.app.R
import org.localmic.app.billing.ProFeature

/**
 * Lock-screen / Notification Shade Quick Settings tile for 1-tap voice capture toggle.
 */
class CaptureQuickSettingsTileService : TileService() {

    private var listeningScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        listeningScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listeningScope = scope
        syncTileWithSnapshot(CaptureForegroundService.telemetry.value)
        scope.launch {
            CaptureForegroundService.telemetry.collect { snapshot ->
                syncTileWithSnapshot(snapshot)
            }
        }
    }

    override fun onStopListening() {
        listeningScope?.cancel()
        listeningScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            handleUnlockedClick()
        }
    }

    private fun handleUnlockedClick() {
        val currentState = CaptureForegroundService.telemetry.value.captureState
        if (currentState != CaptureState.IDLE) {
            CaptureForegroundService.stopCaptureFromUi(applicationContext)
            return
        }

        val app = application as? LocalMicApplication
        val smartAutomationUnlocked =
            app?.entitlementRepository?.hasFeature(ProFeature.SMART_AUTOMATION) == true
        val micPermitted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val prefs = app?.preferencesRepository?.state?.value
        val onboardingCompleted = prefs?.onboardingCompleted == true

        if (smartAutomationUnlocked && micPermitted && onboardingCompleted) {
            CaptureForegroundService.startCaptureFromUi(
                context = applicationContext,
                policy = prefs.micSourcePolicy,
            )
        } else {
            launchMainActivityAndCollapse()
        }
    }

    private fun launchMainActivityAndCollapse() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_TILE_OPEN_UI,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivity(launchIntent)
        }
    }

    private fun syncTileWithSnapshot(snapshot: CaptureTelemetrySnapshot) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.app_name)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_mic)
        val state = snapshot.captureState
        tile.state = if (state != CaptureState.IDLE) {
            Tile.STATE_ACTIVE
        } else {
            Tile.STATE_INACTIVE
        }
        tile.subtitle = when (state) {
            CaptureState.IDLE -> SUBTITLE_IDLE
            CaptureState.LISTENING -> SUBTITLE_LISTENING
            CaptureState.RECORDING_SPEECH -> SUBTITLE_SPEECH
            CaptureState.PAUSED_CALL,
            CaptureState.PAUSED_MIC_CONFLICT,
            CaptureState.PAUSED_HW_MUTE,
            -> SUBTITLE_PAUSED
        }
        tile.updateTile()
    }

    companion object {
        private const val REQUEST_CODE_TILE_OPEN_UI = 301
        const val SUBTITLE_IDLE = "IDLE"
        const val SUBTITLE_LISTENING = "LISTENING"
        const val SUBTITLE_SPEECH = "SPEECH"
        const val SUBTITLE_PAUSED = "PAUSED"
    }
}
