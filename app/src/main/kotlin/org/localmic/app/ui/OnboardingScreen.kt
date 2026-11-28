package org.localmic.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import org.localmic.app.ui.theme.BlueprintButton
import org.localmic.app.ui.theme.BlueprintHairlineDivider
import org.localmic.app.ui.theme.BlueprintPanel
import org.localmic.app.ui.theme.BlueprintStatusBadge
import org.localmic.app.ui.theme.BlueprintTheme

data class OnboardingSystemStatus(
    val micGranted: Boolean,
    val notificationsGranted: Boolean,
    val bluetoothConnectGranted: Boolean,
    val batteryUnrestricted: Boolean,
) {
    val fgsTelemetryGranted: Boolean
        get() = notificationsGranted && bluetoothConnectGranted
}

private fun readOnboardingSystemStatus(context: Context): OnboardingSystemStatus {
    val micGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    val notificationsGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED

    val bluetoothConnectGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.BLUETOOTH_CONNECT,
    ) == PackageManager.PERMISSION_GRANTED

    val powerManager = context.getSystemService(PowerManager::class.java)
    val batteryUnrestricted = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true

    return OnboardingSystemStatus(
        micGranted = micGranted,
        notificationsGranted = notificationsGranted,
        bluetoothConnectGranted = bluetoothConnectGranted,
        batteryUnrestricted = batteryUnrestricted,
    )
}

@SuppressLint("BatteryLife")
private fun launchBatteryExemptionSettings(context: Context) {
    val directIntent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        "package:${context.packageName}".toUri(),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    runCatching {
        context.startActivity(directIntent)
    }.onFailure {
        runCatching {
            val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallbackIntent)
        }
    }
}

@Composable
fun OnboardingScreen(
    onCompleteOnboarding: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var status by remember { mutableStateOf(readOnboardingSystemStatus(context)) }
    var consentChecked by rememberSaveable { mutableStateOf(false) }

    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        status = readOnboardingSystemStatus(context)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        status = readOnboardingSystemStatus(context)
    }

    val requestCorePermissions = {
        permissionsLauncher.launch(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.BLUETOOTH_CONNECT,
            ),
        )
    }

    val requestTelemetryPermissions = {
        permissionsLauncher.launch(
            arrayOf(
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.BLUETOOTH_CONNECT,
            ),
        )
    }

    OnboardingScreenContent(
        status = status,
        consentChecked = consentChecked,
        onRequestMicPermissions = requestCorePermissions,
        onRequestTelemetryPermissions = requestTelemetryPermissions,
        onRequestBatteryExemption = { launchBatteryExemptionSettings(context) },
        onToggleConsent = { consentChecked = !consentChecked },
        onCompleteOnboarding = onCompleteOnboarding,
        modifier = modifier,
    )
}

@Composable
fun OnboardingScreenContent(
    status: OnboardingSystemStatus,
    consentChecked: Boolean,
    onRequestMicPermissions: () -> Unit,
    onRequestTelemetryPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onToggleConsent: () -> Unit,
    onCompleteOnboarding: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val canComplete = status.micGranted && consentChecked

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .systemBarsPadding()
            .testTag("onboarding_screen")
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Architectural Blueprint Title Block
        BlueprintPanel {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "LOCALMIC // SYSTEM COMMISSIONING",
                        style = typography.monoTitle,
                    )
                    BlueprintStatusBadge(
                        label = if (canComplete) "READY" else "SETUP REQ",
                        accentColor = if (canComplete) colors.okGreen else colors.pausedAmber,
                    )
                }
                Text(
                    text = "STANDALONE ON-DEVICE VOICE CAPTURE & SILERO VAD INSTRUMENTATION",
                    style = typography.monoSmall,
                )
            }
        }

        // [01] Microphone Capture
        BlueprintPanel(
            borderColor = if (status.micGranted) colors.okGreen else colors.hairline,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "[01] MICROPHONE CAPTURE (RECORD_AUDIO)",
                        style = typography.monoLabel.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintStatusBadge(
                        label = if (status.micGranted) "[GRANTED]" else "[REQUIRED]",
                        accentColor = if (status.micGranted) colors.okGreen else colors.activeSpeech,
                    )
                }
                Text(
                    text = "Acquires 16.0 kHz PCM_16BIT VOICE_RECOGNITION audio with a 400ms pre-roll ring buffer. Zero audio leaves device RAM/flash unless explicitly routed by user.",
                    style = typography.transcriptSmall,
                )
                BlueprintButton(
                    label = if (status.micGranted) "[GRANTED]" else "[REQUIRED - GRANT MICROPHONE]",
                    onClick = onRequestMicPermissions,
                    enabled = !status.micGranted,
                    selected = status.micGranted,
                    accentColor = if (status.micGranted) colors.okGreen else colors.signalBlue,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "onboarding_grant_mic_btn",
                )
            }
        }

        // [02] Persistent FGS Telemetry
        BlueprintPanel(
            borderColor = if (status.fgsTelemetryGranted) colors.okGreen else colors.hairline,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "[02] PERSISTENT FGS TELEMETRY (POST_NOTIFICATIONS & BT_CONNECT)",
                        style = typography.monoLabel.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintStatusBadge(
                        label = if (status.fgsTelemetryGranted) "[GRANTED]" else "[OPTIONAL / REQUEST]",
                        accentColor = if (status.fgsTelemetryGranted) colors.okGreen else colors.signalBlue,
                    )
                }
                Text(
                    text = "Displays live foreground capture state (LISTENING / RECORDING / PAUSED_CALL) with 1-tap Stop action and smart Bluetooth headset routing.",
                    style = typography.transcriptSmall,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "NOTIF: ${if (status.notificationsGranted) "OK" else "PENDING"}",
                        style = typography.monoSmall.copy(
                            color = if (status.notificationsGranted) colors.okGreen else colors.inkSecondary,
                        ),
                    )
                    Text(
                        text = "//",
                        style = typography.monoSmall,
                    )
                    Text(
                        text = "BT_CONNECT: ${if (status.bluetoothConnectGranted) "OK" else "PENDING"}",
                        style = typography.monoSmall.copy(
                            color = if (status.bluetoothConnectGranted) colors.okGreen else colors.inkSecondary,
                        ),
                    )
                }
                BlueprintButton(
                    label = if (status.fgsTelemetryGranted) "[GRANTED]" else "[OPTIONAL / REQUEST]",
                    onClick = onRequestTelemetryPermissions,
                    enabled = !status.fgsTelemetryGranted,
                    selected = status.fgsTelemetryGranted,
                    accentColor = if (status.fgsTelemetryGranted) colors.okGreen else colors.signalBlue,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "onboarding_grant_notif_btn",
                )
            }
        }

        // [03] All-Day Battery Exemption
        BlueprintPanel(
            borderColor = if (status.batteryUnrestricted) colors.okGreen else colors.hairline,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "[03] ALL-DAY BATTERY EXEMPTION (UNRESTRICTED)",
                        style = typography.monoLabel.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintStatusBadge(
                        label = if (status.batteryUnrestricted) "[UNRESTRICTED]" else "[OPTIMIZED]",
                        accentColor = if (status.batteryUnrestricted) colors.okGreen else colors.pausedAmber,
                    )
                }
                Text(
                    text = "Prevents OEM Doze throttling from killing the foreground microphone session during screen-off capture. WakeLock releases automatically on pause or idle.",
                    style = typography.transcriptSmall,
                )
                BlueprintButton(
                    label = if (status.batteryUnrestricted) {
                        "[UNRESTRICTED]"
                    } else {
                        "[OPTIMIZED - TAP TO EXEMPT]"
                    },
                    onClick = onRequestBatteryExemption,
                    selected = status.batteryUnrestricted,
                    accentColor = if (status.batteryUnrestricted) colors.okGreen else colors.pausedAmber,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "onboarding_battery_btn",
                )
            }
        }

        // [04] Local Recording & Consent Acknowledgment
        BlueprintPanel(
            borderColor = if (consentChecked) colors.signalBlue else colors.hairline,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "[04] LOCAL RECORDING & CONSENT ACKNOWLEDGMENT",
                    style = typography.monoLabel.copy(fontWeight = FontWeight.Bold),
                )
                BlueprintHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("onboarding_consent_checkbox")
                        .background(
                            color = if (consentChecked) {
                                colors.signalBlue.copy(alpha = 0.10f)
                            } else {
                                colors.surfaceMuted
                            },
                            shape = BlueprintTheme.shape,
                        )
                        .border(
                            width = 1.dp,
                            color = if (consentChecked) colors.signalBlue else colors.hairline,
                            shape = BlueprintTheme.shape,
                        )
                        .clickable(
                            role = Role.Checkbox,
                            onClick = onToggleConsent,
                        )
                        .padding(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(18.dp)
                            .background(
                                color = if (consentChecked) colors.signalBlue else colors.surface,
                                shape = BlueprintTheme.shape,
                            )
                            .border(
                                width = 1.dp,
                                color = if (consentChecked) colors.signalBlue else colors.inkSecondary,
                                shape = BlueprintTheme.shape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (consentChecked) "X" else " ",
                            style = typography.monoSmall.copy(
                                fontWeight = FontWeight.Bold,
                                color = if (consentChecked) colors.canvas else colors.inkSecondary,
                            ),
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (consentChecked) {
                                "[ACKNOWLEDGED] 100% LOCAL ON-DEVICE PROCESSING"
                            } else {
                                "[REQUIRED] CONFIRM RECORDING CONSENT RESPONSIBILITY"
                            },
                            style = typography.monoSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = if (consentChecked) colors.signalBlue else colors.inkPrimary,
                            ),
                        )
                        Text(
                            text = "LocalMic processes speech 100% locally on this device with zero cloud middleman or telemetry. I understand that I am solely responsible for notifying participants and complying with all applicable local one-party or all-party recording consent laws.",
                            style = typography.transcriptSmall,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Primary Commissioning Footer Button
        BlueprintButton(
            label = "[INITIALIZE CAPTURE ENGINE]",
            onClick = onCompleteOnboarding,
            enabled = canComplete,
            selected = canComplete,
            accentColor = colors.signalBlue,
            modifier = Modifier.fillMaxWidth(),
            testTag = "onboarding_complete_btn",
        )
    }
}
