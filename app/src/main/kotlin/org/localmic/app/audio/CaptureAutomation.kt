package org.localmic.app.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import androidx.core.app.NotificationCompat
import org.localmic.app.MainActivity
import org.localmic.app.R
import org.localmic.app.asr.CaptureMode
import org.localmic.app.billing.EntitlementRepository
import org.localmic.app.billing.ProFeature
import org.localmic.app.data.AppPreferences

/**
 * Pure battery `<25%` auto-Eco policy evaluator.
 */
object BatteryEcoPolicyEvaluator {

    fun shouldTriggerAutoEco(
        batteryPercent: Int,
        isCharging: Boolean,
        autoEcoEnabled: Boolean,
        smartAutomationUnlocked: Boolean,
        activeMode: CaptureMode,
    ): Boolean {
        return autoEcoEnabled &&
            smartAutomationUnlocked &&
            !isCharging &&
            batteryPercent in 0..24 &&
            activeMode != CaptureMode.ECO
    }

    fun extractBatteryStatus(intent: Intent): Pair<Int, Boolean> {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val percent = if (level >= 0 && scale > 0) {
            ((level * 100) / scale).coerceIn(0, 100)
        } else {
            100
        }

        val status = intent.getIntExtra(
            BatteryManager.EXTRA_STATUS,
            BatteryManager.BATTERY_STATUS_UNKNOWN,
        )
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0

        return percent to isCharging
    }
}

/**
 * Android 16-compliant Bluetooth connect automation monitor.
 *
 * Monitors `AudioDeviceCallback` on `AudioManager`. Whenever a new `TYPE_BLE_HEADSET` or
 * `TYPE_BLUETOOTH_SCO` input device connects while capture is `IDLE` (ignoring devices already
 * connected at initial registration), posts a high-priority heads-up notification with an
 * explicit `[START LOCALMIC]` `PendingIntent.getForegroundService(...)` action.
 *
 * NEVER starts `CaptureForegroundService` directly in the background.
 */
class BluetoothConnectPromptMonitor(
    context: Context,
    private val entitlementRepository: EntitlementRepository,
    private val preferencesProvider: () -> AppPreferences,
    private val captureStateProvider: () -> CaptureState = {
        CaptureForegroundService.telemetry.value.captureState
    },
) {
    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val lock = Any()

    private var isRegistered: Boolean = false
    private val knownInputDeviceIds = HashSet<Int>()

    internal val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (addedDevices.isNullOrEmpty()) return
            val descriptors = addedDevices
                .filter { it.isSource }
                .map { AudioInputDeviceDescriptor.fromAudioDeviceInfo(it) }
            onInputDevicesAdded(descriptors)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (removedDevices.isNullOrEmpty()) return
            val removedIds = removedDevices
                .filter { it.isSource }
                .map { it.id }
            onInputDevicesRemoved(removedIds)
        }
    }

    fun register() {
        val manager = audioManager ?: return
        synchronized(lock) {
            if (isRegistered) return
            knownInputDeviceIds.clear()
            // Snapshot already-connected input devices so Android's immediate registration
            // callback never triggers a false prompt on app startup.
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { existing ->
                knownInputDeviceIds.add(existing.id)
            }
            isRegistered = true
        }
        ensureNotificationChannel(appContext)
        manager.registerAudioDeviceCallback(audioDeviceCallback, null)
    }

    fun unregister() {
        val manager = audioManager ?: return
        val shouldUnregister = synchronized(lock) {
            if (!isRegistered) {
                false
            } else {
                isRegistered = false
                knownInputDeviceIds.clear()
                true
            }
        }
        if (shouldUnregister) {
            runCatching { manager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        }
    }

    fun onInputDevicesAdded(devices: List<AudioInputDeviceDescriptor>) {
        if (devices.isEmpty()) return
        val newlyConnectedBluetooth: AudioInputDeviceDescriptor? = synchronized(lock) {
            var candidate: AudioInputDeviceDescriptor? = null
            for (device in devices) {
                val isNew = knownInputDeviceIds.add(device.id)
                if (isNew && device.isBluetoothVoiceDevice && candidate == null) {
                    candidate = device
                }
            }
            candidate
        }

        if (newlyConnectedBluetooth == null) return

        val isIdle = captureStateProvider() == CaptureState.IDLE
        val promptEnabled = preferencesProvider().bluetoothConnectPromptEnabled
        val proUnlocked = entitlementRepository.hasFeature(ProFeature.SMART_AUTOMATION)

        if (isIdle && promptEnabled && proUnlocked) {
            postHeadsetPromptNotification(newlyConnectedBluetooth.productName)
        }
    }

    fun onInputDevicesRemoved(deviceIds: Collection<Int>) {
        if (deviceIds.isEmpty()) return
        synchronized(lock) {
            knownInputDeviceIds.removeAll(deviceIds.toSet())
        }
    }

    fun postHeadsetPromptNotification(deviceName: String = "") {
        ensureNotificationChannel(appContext)
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return

        val openUiIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_BT_OPEN_UI,
            openUiIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val startCaptureIntent = Intent(appContext, CaptureForegroundService::class.java).apply {
            action = CaptureForegroundService.ACTION_START_CAPTURE
        }
        val startPendingIntent = PendingIntent.getForegroundService(
            appContext,
            REQUEST_CODE_BT_START_CAPTURE,
            startCaptureIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val trimmedName = deviceName.trim()
        val bodyText = if (trimmedName.isNotEmpty()) {
            appContext.getString(R.string.notif_bt_prompt_body_device, trimmedName)
        } else {
            appContext.getString(R.string.notif_bt_prompt_body_default)
        }

        val notification = NotificationCompat.Builder(appContext, CHANNEL_BT_PROMPT_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(appContext.getString(R.string.notif_bt_prompt_title))
            .setContentText(bodyText)
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .addAction(
                R.drawable.ic_stat_mic,
                appContext.getString(R.string.notif_action_start_localmic),
                startPendingIntent,
            )
            .build()

        manager.notify(NOTIFICATION_ID_BT_PROMPT, notification)
    }

    fun dismissPromptNotification() {
        dismissPromptNotification(appContext)
    }

    companion object {
        const val CHANNEL_BT_PROMPT_ID = "localmic_bt_prompt_channel"
        const val NOTIFICATION_ID_BT_PROMPT = 1002

        private const val REQUEST_CODE_BT_START_CAPTURE = 201
        private const val REQUEST_CODE_BT_OPEN_UI = 202

        fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_BT_PROMPT_ID) != null) return

            val channel = NotificationChannel(
                CHANNEL_BT_PROMPT_ID,
                context.getString(R.string.notif_channel_bt_prompt_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.notif_channel_bt_prompt_desc)
            }
            manager.createNotificationChannel(channel)
        }

        fun dismissPromptNotification(context: Context) {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_ID_BT_PROMPT)
        }
    }
}
