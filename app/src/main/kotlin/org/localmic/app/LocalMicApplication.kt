package org.localmic.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.localmic.app.asr.AsrEngineActor
import org.localmic.app.asr.ModelManager
import org.localmic.app.audio.AudioVaultManager
import org.localmic.app.audio.BluetoothConnectPromptMonitor
import org.localmic.app.audio.CaptureForegroundService
import org.localmic.app.billing.EntitlementRepository
import org.localmic.app.billing.createPlatformEntitlementRepository
import org.localmic.app.data.AppPreferencesRepository
import org.localmic.app.data.AudioRetentionWorker
import org.localmic.app.data.CaptureDatabase
import org.localmic.app.data.TranscriptExporter

class LocalMicApplication : Application() {

    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val entitlementRepository: EntitlementRepository by lazy {
        createPlatformEntitlementRepository(this)
    }

    val database: CaptureDatabase by lazy {
        CaptureDatabase.build(this)
    }

    val preferencesRepository: AppPreferencesRepository by lazy {
        AppPreferencesRepository(
            context = this,
            scope = applicationScope,
        )
    }

    val modelManager: ModelManager by lazy {
        ModelManager(this)
    }

    val asrEngineActor: AsrEngineActor by lazy {
        AsrEngineActor()
    }

    val audioVaultManager: AudioVaultManager by lazy {
        AudioVaultManager(
            context = this,
            entitlementRepository = entitlementRepository,
        )
    }

    val transcriptExporter: TranscriptExporter by lazy {
        TranscriptExporter(this)
    }

    val bluetoothConnectPromptMonitor: BluetoothConnectPromptMonitor by lazy {
        BluetoothConnectPromptMonitor(
            context = this,
            entitlementRepository = entitlementRepository,
            preferencesProvider = { preferencesRepository.currentPreferences() },
            captureStateProvider = { CaptureForegroundService.telemetry.value.captureState },
        )
    }

    override fun onCreate() {
        super.onCreate()
        ensureCaptureNotificationChannel(this)
        BluetoothConnectPromptMonitor.ensureNotificationChannel(this)
        bluetoothConnectPromptMonitor.register()
        runCatching {
            AudioRetentionWorker.schedulePeriodic(this)
        }
    }

    companion object {
        fun ensureCaptureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val existing = manager.getNotificationChannel(CaptureForegroundService.NOTIFICATION_CHANNEL_ID)
            if (existing != null) return

            val channel = NotificationChannel(
                CaptureForegroundService.NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.notif_channel_capture_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notif_channel_capture_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
