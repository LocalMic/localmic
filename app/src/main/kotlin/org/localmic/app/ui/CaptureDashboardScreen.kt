package org.localmic.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.localmic.app.asr.CaptureMode
import org.localmic.app.audio.CaptureState
import org.localmic.app.audio.CaptureTelemetrySnapshot
import org.localmic.app.audio.MicSourcePolicy
import org.localmic.app.billing.EntitlementState
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.ui.theme.BlueprintButton
import org.localmic.app.ui.theme.BlueprintHairlineDivider
import org.localmic.app.ui.theme.BlueprintMetricCell
import org.localmic.app.ui.theme.BlueprintPanel
import org.localmic.app.ui.theme.BlueprintStatusBadge
import org.localmic.app.ui.theme.BlueprintTheme
import org.localmic.app.ui.theme.captureStateColor

private const val OSCILLOSCOPE_SLOT_COUNT = 96
private const val MIN_UI_VAD_THRESHOLD = 0.15f
private const val MAX_UI_VAD_THRESHOLD = 0.90f
private const val VAD_STEP_DELTA = 0.05f

private val UtteranceClockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

@Composable
fun CaptureDashboardScreen(
    telemetry: CaptureTelemetrySnapshot,
    preferences: AppPreferences,
    entitlement: EntitlementState,
    recentTranscripts: List<TranscriptEntity>,
    onStartCapture: () -> Unit,
    onStopCapture: () -> Unit,
    onSelectMode: (CaptureMode) -> Unit,
    onSelectMicPolicy: (MicSourcePolicy) -> Unit,
    onVadThresholdChange: (Float) -> Unit,
    onDrainEcoNow: () -> Unit,
    onToggleAutoEco: (Boolean) -> Unit,
    onToggleBtPrompt: (Boolean) -> Unit,
    onOpenTranscriptFeed: () -> Unit,
    onOpenModelLab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val stateAccent = captureStateColor(telemetry.captureState, colors)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .testTag("capture_dashboard_screen")
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Telemetry Status Grid Panel
        BlueprintPanel(
            modifier = Modifier.testTag("dashboard_telemetry_grid"),
            borderColor = stateAccent.copy(alpha = 0.75f),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "TELEMETRY // ${entitlement.distributionChannel.uppercase(Locale.US)}",
                            style = typography.monoSection,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val routeDevice = telemetry.preferredDeviceName ?: "DEFAULT_ROUTE"
                        Text(
                            text = "ROUTE: $routeDevice",
                            style = typography.monoSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintStatusBadge(
                        label = telemetry.captureState.name,
                        accentColor = stateAccent,
                    )
                }

                BlueprintHairlineDivider()

                val freqValue = String.format(Locale.US, "%.1f kHz", telemetry.sampleRateHz / 1000f)
                val vadValue = String.format(Locale.US, "%.2f", telemetry.liveVadProbability)
                val vadColor = if (telemetry.liveVadProbability >= telemetry.vadThreshold) {
                    colors.activeSpeech
                } else {
                    colors.signalBlue
                }
                val latValue = "${telemetry.lastInferenceMs} ms"
                val rtfValue = String.format(Locale.US, "%.2fx", telemetry.lastRtf)
                val vaultValue = String.format(
                    Locale.US,
                    "%.2f MB",
                    telemetry.vaultUsageBytes / (1024f * 1024f),
                )
                val wakelockLabel = if (telemetry.wakeLockHeld) "HELD" else "IDLE"
                val wakelockColor = if (telemetry.wakeLockHeld) colors.signalBlue else colors.inkSecondary

                // Grid Row 1: FREQ | VAD | LAST_LAT | LAST_RTF
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    BlueprintMetricCell(
                        label = "FREQ",
                        value = freqValue,
                        modifier = Modifier.weight(1f),
                    )
                    VerticalGridHairline()
                    BlueprintMetricCell(
                        label = "VAD",
                        value = vadValue,
                        valueColor = vadColor,
                        modifier = Modifier.weight(1f),
                    )
                    VerticalGridHairline()
                    BlueprintMetricCell(
                        label = "LAST_LAT",
                        value = latValue,
                        modifier = Modifier.weight(1f),
                    )
                    VerticalGridHairline()
                    BlueprintMetricCell(
                        label = "LAST_RTF",
                        value = rtfValue,
                        modifier = Modifier.weight(1f),
                    )
                }

                BlueprintHairlineDivider()

                // Grid Row 2: VAULT | BATTERY (+ AUTO-ECO tag) | WAKELOCK
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    BlueprintMetricCell(
                        label = "VAULT",
                        value = vaultValue,
                        modifier = Modifier.weight(1f),
                    )
                    VerticalGridHairline()
                    Column(
                        modifier = Modifier
                            .weight(1.25f)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "BATTERY",
                            style = typography.monoSmall,
                            maxLines = 1,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "${telemetry.batteryPercent}%",
                                style = typography.monoMetric.copy(
                                    color = if (telemetry.autoEcoTriggered) {
                                        colors.pausedAmber
                                    } else {
                                        colors.inkPrimary
                                    },
                                ),
                            )
                            if (telemetry.autoEcoTriggered) {
                                Text(
                                    text = "AUTO-ECO",
                                    style = typography.monoSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = colors.pausedAmber,
                                    ),
                                    modifier = Modifier
                                        .border(1.dp, colors.pausedAmber, BlueprintTheme.shape)
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    VerticalGridHairline()
                    BlueprintMetricCell(
                        label = "WAKELOCK",
                        value = wakelockLabel,
                        valueColor = wakelockColor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 2. Real-Time Canvas VAD Oscilloscope Panel
        BlueprintPanel {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "SILERO VAD OSCILLOSCOPE // 32MS FRAMING",
                        style = typography.monoSection.copy(color = colors.inkPrimary),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintStatusBadge(
                        label = "400MS PRE-ROLL ARMED",
                        accentColor = colors.okGreen,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "THR ${String.format(Locale.US, "%.2f", telemetry.vadThreshold)}",
                        style = typography.monoMetric.copy(color = colors.pausedAmber),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BlueprintButton(
                            label = "-",
                            onClick = {
                                val next = (telemetry.vadThreshold - VAD_STEP_DELTA)
                                    .coerceIn(MIN_UI_VAD_THRESHOLD, MAX_UI_VAD_THRESHOLD)
                                onVadThresholdChange(next)
                            },
                            enabled = telemetry.vadThreshold > MIN_UI_VAD_THRESHOLD + 0.001f,
                            accentColor = colors.pausedAmber,
                            testTag = "vad_threshold_minus",
                        )
                        BlueprintButton(
                            label = "+",
                            onClick = {
                                val next = (telemetry.vadThreshold + VAD_STEP_DELTA)
                                    .coerceIn(MIN_UI_VAD_THRESHOLD, MAX_UI_VAD_THRESHOLD)
                                onVadThresholdChange(next)
                            },
                            enabled = telemetry.vadThreshold < MAX_UI_VAD_THRESHOLD - 0.001f,
                            accentColor = colors.pausedAmber,
                            testTag = "vad_threshold_plus",
                        )
                    }
                }

                VadOscilloscopeCanvas(
                    waveformHistory = telemetry.waveformHistory,
                    vadProbabilityHistory = telemetry.vadProbabilityHistory,
                    vadThreshold = telemetry.vadThreshold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(128.dp)
                        .testTag("vad_oscilloscope_canvas"),
                )
            }
        }

        // 3. Primary Capture Engine Controls + Power Mode Matrix
        BlueprintPanel {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "CAPTURE ENGINE CONTROLS",
                    style = typography.monoSection,
                )

                val isSessionIdle = telemetry.captureState == CaptureState.IDLE
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BlueprintButton(
                        label = "[START CAPTURE]",
                        onClick = onStartCapture,
                        enabled = isSessionIdle,
                        selected = !isSessionIdle,
                        accentColor = colors.signalBlue,
                        modifier = Modifier.weight(1f),
                        testTag = "btn_start_capture",
                    )
                    BlueprintButton(
                        label = "[STOP CAPTURE]",
                        onClick = onStopCapture,
                        enabled = !isSessionIdle,
                        accentColor = colors.activeSpeech,
                        modifier = Modifier.weight(1f),
                        testTag = "btn_stop_capture",
                    )
                }

                BlueprintHairlineDivider()

                // Power Mode Matrix (ECO | BALANCED | PERFORMANCE)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "POWER & ASR MATRIX",
                        style = typography.monoSection,
                    )
                    Box(
                        modifier = Modifier
                            .testTag("chip_active_model")
                            .background(colors.surfaceMuted, BlueprintTheme.shape)
                            .border(1.dp, colors.signalBlue, BlueprintTheme.shape)
                            .clickable(role = Role.Button, onClick = onOpenModelLab)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "MODEL: ${formatShortModelLabel(preferences.activeModelId)} ->",
                            style = typography.monoSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = colors.signalBlue,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                val activeMode = preferences.captureMode
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptureModeCell(
                        mode = CaptureMode.ECO,
                        subCaption = "OPUS QUEUE",
                        selected = activeMode == CaptureMode.ECO,
                        onSelect = { onSelectMode(CaptureMode.ECO) },
                        modifier = Modifier.weight(1f),
                        testTag = "mode_ECO",
                    )
                    CaptureModeCell(
                        mode = CaptureMode.BALANCED,
                        subCaption = "NATIVE PIPE",
                        selected = activeMode == CaptureMode.BALANCED,
                        onSelect = { onSelectMode(CaptureMode.BALANCED) },
                        modifier = Modifier.weight(1f),
                        testTag = "mode_BALANCED",
                    )
                    CaptureModeCell(
                        mode = CaptureMode.PERFORMANCE,
                        subCaption = "SHERPA ONNX",
                        selected = activeMode == CaptureMode.PERFORMANCE,
                        onSelect = { onSelectMode(CaptureMode.PERFORMANCE) },
                        modifier = Modifier.weight(1f),
                        testTag = "mode_PERFORMANCE",
                    )
                }

                if (telemetry.pendingEcoChunksCount > 0) {
                    BlueprintButton(
                        label = "[DRAIN ECO (${telemetry.pendingEcoChunksCount})]",
                        onClick = onDrainEcoNow,
                        selected = true,
                        accentColor = colors.pausedAmber,
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "btn_drain_eco",
                    )
                }

                BlueprintHairlineDivider()

                // MIC SOURCE Selector
                Text(
                    text = "MIC SOURCE",
                    style = typography.monoSection,
                )
                val activeMicPolicy = preferences.micSourcePolicy
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BlueprintButton(
                        label = "PHONE",
                        onClick = { onSelectMicPolicy(MicSourcePolicy.PHONE_MIC_ONLY) },
                        selected = activeMicPolicy == MicSourcePolicy.PHONE_MIC_ONLY,
                        modifier = Modifier.weight(1f),
                        testTag = "mic_policy_PHONE",
                    )
                    BlueprintButton(
                        label = "BT_PREF",
                        onClick = { onSelectMicPolicy(MicSourcePolicy.PREFER_BLUETOOTH) },
                        selected = activeMicPolicy == MicSourcePolicy.PREFER_BLUETOOTH,
                        modifier = Modifier.weight(1f),
                        testTag = "mic_policy_BT_PREF",
                    )
                    BlueprintButton(
                        label = "AUTO",
                        onClick = { onSelectMicPolicy(MicSourcePolicy.SMART_AUTO) },
                        selected = activeMicPolicy == MicSourcePolicy.SMART_AUTO,
                        modifier = Modifier.weight(1f),
                        testTag = "mic_policy_AUTO",
                    )
                }

                // Compact Hardware Automation Toggles
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BlueprintButton(
                        label = "AUTO-ECO <25%: ${if (preferences.autoEcoBelow25Percent) "ON" else "OFF"}",
                        onClick = { onToggleAutoEco(!preferences.autoEcoBelow25Percent) },
                        selected = preferences.autoEcoBelow25Percent,
                        accentColor = colors.okGreen,
                        modifier = Modifier.weight(1f),
                        testTag = "toggle_auto_eco",
                    )
                    BlueprintButton(
                        label = "BT CONNECT PROMPT: ${if (preferences.bluetoothConnectPromptEnabled) "ON" else "OFF"}",
                        onClick = { onToggleBtPrompt(!preferences.bluetoothConnectPromptEnabled) },
                        selected = preferences.bluetoothConnectPromptEnabled,
                        accentColor = colors.okGreen,
                        modifier = Modifier.weight(1f),
                        testTag = "toggle_bt_prompt",
                    )
                }
            }
        }

        // 4. Live Utterance Stream Panel
        BlueprintPanel(modifier = Modifier.testTag("live_utterance_stream_panel")) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "LIVE UTTERANCE STREAM (${recentTranscripts.size})",
                        style = typography.monoSection.copy(color = colors.inkPrimary),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintButton(
                        label = "[VIEW ALL / SEARCH ->]",
                        onClick = onOpenTranscriptFeed,
                        accentColor = colors.signalBlue,
                        testTag = "btn_open_transcript_feed",
                    )
                }

                BlueprintHairlineDivider()

                val latestFive = recentTranscripts.take(5)
                if (latestFive.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.surfaceMuted, BlueprintTheme.shape)
                            .border(1.dp, colors.hairline, BlueprintTheme.shape)
                            .padding(vertical = 18.dp, horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "AWAITING SPEECH INPUT // SPEAK TO RECORD",
                            style = typography.monoSmall,
                        )
                    }
                } else {
                    latestFive.forEachIndexed { index, item ->
                        if (index > 0) {
                            BlueprintHairlineDivider()
                        }
                        UtteranceStreamRow(item = item)
                    }
                }
            }
        }
    }
}

@Composable
private fun VerticalGridHairline() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(BlueprintTheme.colors.hairline),
    )
}

@Composable
private fun VadOscilloscopeCanvas(
    waveformHistory: List<Float>,
    vadProbabilityHistory: List<Float>,
    vadThreshold: Float,
    modifier: Modifier = Modifier,
) {
    val colors = BlueprintTheme.colors

    Canvas(
        modifier = modifier
            .background(colors.surfaceMuted, BlueprintTheme.shape)
            .border(1.dp, colors.hairline, BlueprintTheme.shape),
    ) {
        val widthPx = size.width
        val heightPx = size.height
        if (widthPx <= 0f || heightPx <= 0f) return@Canvas

        val hairlineStroke = 1.dp.toPx()
        val traceStroke = 1.5.dp.toPx()

        // 1. Architectural Blueprint Grid: 0.25, 0.50, 0.75 horizontal hairlines + 8 vertical divisions
        val horizontalFractions = floatArrayOf(0.25f, 0.50f, 0.75f)
        for (fraction in horizontalFractions) {
            val y = heightPx * (1f - fraction)
            drawLine(
                color = colors.hairline,
                start = Offset(0f, y),
                end = Offset(widthPx, y),
                strokeWidth = hairlineStroke,
            )
        }

        val verticalDivisions = 8
        for (i in 1 until verticalDivisions) {
            val x = (widthPx / verticalDivisions) * i
            drawLine(
                color = colors.hairline,
                start = Offset(x, 0f),
                end = Offset(x, heightPx),
                strokeWidth = hairlineStroke,
            )
        }

        // 2. PCM Waveform Bars (96 slots across canvas width, centered around vertical midpoint)
        val slotWidth = widthPx / OSCILLOSCOPE_SLOT_COUNT.toFloat()
        val barWidth = (slotWidth * 0.62f).coerceAtLeast(1f)
        val centerY = heightPx * 0.5f
        val waveSamples = waveformHistory.takeLast(OSCILLOSCOPE_SLOT_COUNT)
        val waveOffset = OSCILLOSCOPE_SLOT_COUNT - waveSamples.size

        for (index in waveSamples.indices) {
            val slotIndex = waveOffset + index
            val amp = waveSamples[index].coerceIn(0f, 1f)
            val halfBarHeight = (amp * heightPx * 0.46f).coerceAtLeast(0.5f)
            val left = slotIndex * slotWidth + (slotWidth - barWidth) * 0.5f
            drawRect(
                color = colors.inkSecondary.copy(alpha = 0.38f),
                topLeft = Offset(left, centerY - halfBarHeight),
                size = Size(barWidth, halfBarHeight * 2f),
            )
        }

        // 3. Continuous 1.5.dp Polyline of Silero VAD Probability (0.0..1.0 bottom-to-top)
        val vadSamples = vadProbabilityHistory.takeLast(OSCILLOSCOPE_SLOT_COUNT)
        val vadOffset = OSCILLOSCOPE_SLOT_COUNT - vadSamples.size
        if (vadSamples.size >= 2) {
            for (i in 0 until vadSamples.size - 1) {
                val p0 = vadSamples[i].coerceIn(0f, 1f)
                val p1 = vadSamples[i + 1].coerceIn(0f, 1f)
                val x0 = (vadOffset + i + 0.5f) * slotWidth
                val x1 = (vadOffset + i + 1 + 0.5f) * slotWidth
                val y0 = heightPx * (1f - p0)
                val y1 = heightPx * (1f - p1)
                val isSpeechSegment = p0 >= vadThreshold || p1 >= vadThreshold
                drawLine(
                    color = if (isSpeechSegment) colors.activeSpeech else colors.signalBlue,
                    start = Offset(x0, y0),
                    end = Offset(x1, y1),
                    strokeWidth = traceStroke,
                    cap = StrokeCap.Square,
                )
            }
        } else if (vadSamples.size == 1) {
            val p0 = vadSamples[0].coerceIn(0f, 1f)
            val x0 = (vadOffset + 0.5f) * slotWidth
            val y0 = heightPx * (1f - p0)
            drawLine(
                color = if (p0 >= vadThreshold) colors.activeSpeech else colors.signalBlue,
                start = Offset(x0 - slotWidth * 0.5f, y0),
                end = Offset(x0 + slotWidth * 0.5f, y0),
                strokeWidth = traceStroke,
            )
        }

        // 4. Dashed Horizontal VAD Threshold Line in pausedAmber
        val clampedThreshold = vadThreshold.coerceIn(0f, 1f)
        val thresholdY = heightPx * (1f - clampedThreshold)
        drawLine(
            color = colors.pausedAmber,
            start = Offset(0f, thresholdY),
            end = Offset(widthPx, thresholdY),
            strokeWidth = hairlineStroke,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f), 0f),
        )
    }
}

@Composable
private fun CaptureModeCell(
    mode: CaptureMode,
    subCaption: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val accent = colors.signalBlue
    val borderColor = if (selected) accent else colors.hairline
    val bgColor = if (selected) {
        accent.copy(alpha = if (colors.isDark) 0.18f else 0.12f)
    } else {
        colors.surface
    }

    Column(
        modifier = modifier
            .testTag(testTag)
            .background(bgColor, BlueprintTheme.shape)
            .border(1.dp, borderColor, BlueprintTheme.shape)
            .clickable(role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = mode.name,
            style = typography.monoLabel.copy(
                fontWeight = FontWeight.Bold,
                color = if (selected) accent else colors.inkPrimary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subCaption,
            style = typography.monoSmall.copy(
                color = if (selected) accent else colors.inkSecondary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun UtteranceStreamRow(item: TranscriptEntity) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val formattedClock = rememberFormattedClock(item.createdAtEpochMs)
    val durationSec = String.format(Locale.US, "%.1fs", item.durationMs / 1000f)
    val rtfFormatted = String.format(Locale.US, "%.2fx", item.rtf)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "[$formattedClock]",
                style = typography.monoSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = colors.signalBlue,
                ),
            )
            Text(
                text = "DUR $durationSec // RTF $rtfFormatted",
                style = typography.monoSmall,
            )
        }
        Text(
            text = item.text,
            style = typography.transcriptBody,
        )
    }
}

private fun rememberFormattedClock(epochMs: Long): String {
    return Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .format(UtteranceClockFormatter)
}

private fun formatShortModelLabel(modelId: String): String {
    return modelId
        .removePrefix("sherpa-onnx-")
        .uppercase(Locale.US)
}
