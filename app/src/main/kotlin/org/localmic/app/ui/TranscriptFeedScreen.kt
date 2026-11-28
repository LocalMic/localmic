package org.localmic.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.localmic.app.asr.ModelInstallStatus
import org.localmic.app.asr.ModelManager
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.ui.theme.BlueprintButton
import org.localmic.app.ui.theme.BlueprintColors
import org.localmic.app.ui.theme.BlueprintHairlineDivider
import org.localmic.app.ui.theme.BlueprintPanel
import org.localmic.app.ui.theme.BlueprintStatusBadge
import org.localmic.app.ui.theme.BlueprintTheme

private val FeedClockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
private val FeedDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

@Composable
fun TranscriptFeedScreen(
    transcripts: List<TranscriptEntity>,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    installedModels: List<ModelInstallStatus>,
    playbackState: AudioPlaybackUiState,
    retranscribingIds: Set<String>,
    onTogglePlayAudio: (TranscriptEntity) -> Unit,
    onSeekAudio: (Float) -> Unit,
    onShareText: (TranscriptEntity) -> Unit,
    onShareMarkdown: (TranscriptEntity) -> Unit,
    onShareAudio: (TranscriptEntity) -> Unit,
    onExportAllMarkdown: () -> Unit,
    onExportAllText: () -> Unit,
    onRetranscribeWithModel: (TranscriptEntity, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val availableInstalledModels = installedModels.filter { it.isInstalled }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .testTag("transcript_feed_screen")
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. FTS4 Instant Search & Batch Export Panel
        BlueprintPanel {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        singleLine = true,
                        textStyle = typography.monoLabel.copy(color = colors.inkPrimary),
                        cursorBrush = SolidColor(colors.signalBlue),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("feed_search_input"),
                        decorationBox = { innerTextField ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceMuted, BlueprintTheme.shape)
                                    .border(
                                        width = 1.dp,
                                        color = if (searchQuery.isNotEmpty()) colors.signalBlue else colors.hairline,
                                        shape = BlueprintTheme.shape,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = "SEARCH TRANSCRIPTS (FTS4)...",
                                        style = typography.monoLabel.copy(color = colors.inkSecondary),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                innerTextField()
                            }
                        },
                    )

                    if (searchQuery.isNotEmpty()) {
                        BlueprintButton(
                            label = "[CLEAR]",
                            onClick = { onSearchQueryChange("") },
                            accentColor = colors.pausedAmber,
                            testTag = "btn_clear_search",
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BlueprintStatusBadge(
                        label = "${transcripts.size} ITEMS",
                        accentColor = if (transcripts.isNotEmpty()) colors.signalBlue else colors.inkSecondary,
                    )

                    if (transcripts.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BlueprintButton(
                                label = "[EXPORT .MD]",
                                onClick = onExportAllMarkdown,
                                accentColor = colors.signalBlue,
                                testTag = "btn_export_all_md",
                            )
                            BlueprintButton(
                                label = "[EXPORT .TXT]",
                                onClick = onExportAllText,
                                accentColor = colors.signalBlue,
                                testTag = "btn_export_all_txt",
                            )
                        }
                    }
                }
            }
        }

        // 2. Transcript Cards Feed
        if (transcripts.isEmpty()) {
            BlueprintPanel {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp, horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (searchQuery.isNotBlank()) {
                            "NO MATCHING TRANSCRIPTS FOR QUERY"
                        } else {
                            "TRANSCRIPT FEED EMPTY // SPEAK TO RECORD"
                        },
                        style = typography.monoSmall,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(
                    items = transcripts,
                    key = { it.id },
                ) { item ->
                    TranscriptFeedCard(
                        item = item,
                        installedModels = availableInstalledModels,
                        playbackState = playbackState,
                        isRetranscribing = item.id in retranscribingIds,
                        onTogglePlayAudio = { onTogglePlayAudio(item) },
                        onSeekAudio = onSeekAudio,
                        onShareText = { onShareText(item) },
                        onShareMarkdown = { onShareMarkdown(item) },
                        onShareAudio = { onShareAudio(item) },
                        onRetranscribeWithModel = { modelId ->
                            onRetranscribeWithModel(item, modelId)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptFeedCard(
    item: TranscriptEntity,
    installedModels: List<ModelInstallStatus>,
    playbackState: AudioPlaybackUiState,
    isRetranscribing: Boolean,
    onTogglePlayAudio: () -> Unit,
    onSeekAudio: (Float) -> Unit,
    onShareText: () -> Unit,
    onShareMarkdown: () -> Unit,
    onShareAudio: () -> Unit,
    onRetranscribeWithModel: (String) -> Unit,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    var retranscribeExpanded by rememberSaveable(item.id) { mutableStateOf(false) }

    val zdt = Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault())
    val clockStamp = FeedClockFormatter.format(zdt)
    val dateStamp = FeedDateFormatter.format(zdt)
    val durationFormatted = String.format(Locale.US, "%.1fs", item.durationMs / 1000f)
    val rtfFormatted = String.format(Locale.US, "%.2fx", item.rtf)
    val shortModel = shortFeedModelBadge(item.modelId)

    val vaultFile = item.audioVaultPath?.let(::File)?.takeIf { it.isFile }
    val audioExtUpper = (item.audioFormat ?: vaultFile?.extension?.ifBlank { "ogg" } ?: "ogg")
        .uppercase(Locale.US)

    BlueprintPanel(
        modifier = Modifier.testTag("transcript_card_${item.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header Row 1: Timestamp + Date + Routing Status Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "[$clockStamp]",
                        style = typography.monoLabel.copy(
                            fontWeight = FontWeight.Bold,
                            color = colors.signalBlue,
                        ),
                    )
                    Text(
                        text = dateStamp,
                        style = typography.monoSmall,
                        maxLines = 1,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                BlueprintStatusBadge(
                    label = item.routingStatus,
                    accentColor = routingStatusColor(item.routingStatus, colors),
                )
            }

            // Header Row 2: Tabular Monospace Telemetry Strip
            Text(
                text = "$durationFormatted // ${item.captureMode} // $shortModel // RTF $rtfFormatted",
                style = typography.monoSmall.copy(color = colors.inkSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            BlueprintHairlineDivider()

            // Clean Sans-Serif Transcript Copy
            Text(
                text = item.text,
                style = typography.transcriptBody,
            )

            // Inline Audio Vault Playback Scrubber OR Ephemeral Badge
            if (vaultFile != null) {
                val isActiveTrack = playbackState.activeTranscriptId == item.id
                val isPlayingTrack = isActiveTrack && playbackState.isPlaying
                val effectiveDurationMs = (
                    if (isActiveTrack && playbackState.durationMs > 0L) {
                        playbackState.durationMs
                    } else {
                        item.durationMs
                    }
                    ).coerceAtLeast(1L)
                val currentPositionMs = if (isActiveTrack) {
                    playbackState.positionMs.coerceIn(0L, effectiveDurationMs)
                } else {
                    0L
                }
                val fraction = (currentPositionMs.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
                val sizeKb = (((item.audioBytes ?: vaultFile.length()) + 512L) / 1024L).coerceAtLeast(1L)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("audio_scrubber_${item.id}")
                        .background(colors.surfaceMuted, BlueprintTheme.shape)
                        .border(1.dp, colors.hairline, BlueprintTheme.shape)
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BlueprintButton(
                            label = if (isPlayingTrack) "[PAUSE]" else "[PLAY]",
                            onClick = onTogglePlayAudio,
                            selected = isPlayingTrack,
                            accentColor = if (isPlayingTrack) colors.activeSpeech else colors.signalBlue,
                            testTag = "btn_play_${item.id}",
                        )

                        BlueprintScrubberCanvas(
                            itemId = item.id,
                            progressFraction = fraction,
                            isPlaying = isPlayingTrack,
                            onSeekFraction = onSeekAudio,
                            modifier = Modifier
                                .weight(1f)
                                .height(24.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "[${formatTenthsTimer(currentPositionMs)} / ${formatTenthsTimer(effectiveDurationMs)}]",
                            style = typography.monoSmall.copy(color = colors.inkPrimary),
                        )
                        Text(
                            text = "$audioExtUpper $sizeKb KB",
                            style = typography.monoSmall,
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .background(colors.surfaceMuted, BlueprintTheme.shape)
                        .border(1.dp, colors.hairline, BlueprintTheme.shape)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "EPHEMERAL // AUDIO PURGED",
                        style = typography.monoSmall,
                    )
                }
            }

            BlueprintHairlineDivider()

            // Action Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BlueprintButton(
                    label = "[SHARE .TXT]",
                    onClick = onShareText,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.weight(1f),
                    testTag = "btn_share_txt_${item.id}",
                )
                BlueprintButton(
                    label = "[SHARE .MD]",
                    onClick = onShareMarkdown,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.weight(1f),
                    testTag = "btn_share_md_${item.id}",
                )
                if (vaultFile != null) {
                    BlueprintButton(
                        label = "[SHARE .$audioExtUpper]",
                        onClick = onShareAudio,
                        accentColor = colors.signalBlue,
                        modifier = Modifier.weight(1f),
                        testTag = "btn_share_audio_${item.id}",
                    )
                }
            }

            if (vaultFile != null) {
                BlueprintButton(
                    label = if (isRetranscribing) "DECODING..." else "[RE-TRANSCRIBE \u25BE]",
                    onClick = { retranscribeExpanded = !retranscribeExpanded },
                    enabled = !isRetranscribing && installedModels.isNotEmpty(),
                    selected = retranscribeExpanded || isRetranscribing,
                    accentColor = colors.pausedAmber,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "btn_retranscribe_${item.id}",
                )

                if (retranscribeExpanded && !isRetranscribing && installedModels.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (model in installedModels) {
                            BlueprintButton(
                                label = retranscribeOptionLabel(model.descriptor.id, model.descriptor.displayName),
                                onClick = {
                                    retranscribeExpanded = false
                                    onRetranscribeWithModel(model.descriptor.id)
                                },
                                selected = model.descriptor.id == item.modelId,
                                accentColor = colors.signalBlue,
                                modifier = Modifier.weight(1f),
                                testTag = "retranscribe_opt_${item.id}_${model.descriptor.id}",
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BlueprintScrubberCanvas(
    itemId: String,
    progressFraction: Float,
    isPlaying: Boolean,
    onSeekFraction: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BlueprintTheme.colors
    val latestOnSeek by rememberUpdatedState(onSeekFraction)
    val clampedProgress = progressFraction.coerceIn(0f, 1f)

    Canvas(
        modifier = modifier
            .background(colors.canvas, BlueprintTheme.shape)
            .border(1.dp, colors.hairline, BlueprintTheme.shape)
            .pointerInput(itemId, "scrubber_tap") {
                detectTapGestures { offset ->
                    if (size.width > 0) {
                        val fraction = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        latestOnSeek(fraction)
                    }
                }
            }
            .pointerInput(itemId, "scrubber_drag") {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    if (size.width > 0) {
                        val fraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        latestOnSeek(fraction)
                    }
                }
            },
    ) {
        val widthPx = size.width
        val heightPx = size.height
        if (widthPx <= 0f || heightPx <= 0f) return@Canvas

        val hairlineStroke = 1.dp.toPx()
        val playheadWidth = 2.dp.toPx()

        // Quarter grid ticks
        for (tick in 1..3) {
            val tickX = (widthPx / 4f) * tick
            drawLine(
                color = colors.hairline,
                start = Offset(tickX, 0f),
                end = Offset(tickX, heightPx),
                strokeWidth = hairlineStroke,
            )
        }

        // Progress fill in signalBlue
        val fillWidth = widthPx * clampedProgress
        if (fillWidth > 0f) {
            drawRect(
                color = colors.signalBlue.copy(alpha = if (colors.isDark) 0.32f else 0.22f),
                topLeft = Offset(0f, 0f),
                size = Size(fillWidth, heightPx),
            )
        }

        // 2.dp vertical playhead marker
        val markerX = (fillWidth - playheadWidth * 0.5f).coerceIn(0f, (widthPx - playheadWidth).coerceAtLeast(0f))
        drawRect(
            color = if (isPlaying) colors.activeSpeech else colors.signalBlue,
            topLeft = Offset(markerX, 0f),
            size = Size(playheadWidth, heightPx),
        )
    }
}

private fun formatTenthsTimer(ms: Long): String {
    val safeMs = ms.coerceAtLeast(0L)
    val totalTenths = safeMs / 100L
    val tenths = totalTenths % 10L
    val totalSeconds = totalTenths / 10L
    val seconds = totalSeconds % 60L
    val minutes = totalSeconds / 60L
    return String.format(Locale.US, "%02d:%02d.%d", minutes, seconds, tenths)
}

private fun shortFeedModelBadge(modelId: String): String {
    return when (modelId) {
        ModelManager.MODEL_MOONSHINE_TINY_EN -> "MOONSHINE-TINY"
        ModelManager.MODEL_MOONSHINE_BASE_EN -> "MOONSHINE-BASE"
        ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8 -> "PARAKEET-0.6B"
        else -> modelId.removePrefix("sherpa-onnx-").uppercase(Locale.US)
    }
}

private fun retranscribeOptionLabel(modelId: String, fallbackName: String): String {
    return when (modelId) {
        ModelManager.MODEL_MOONSHINE_TINY_EN -> "Moonshine Tiny EN"
        ModelManager.MODEL_MOONSHINE_BASE_EN -> "Moonshine Base EN"
        ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8 -> "Parakeet TDT 0.6B"
        else -> fallbackName
    }
}

private fun routingStatusColor(routingStatus: String, colors: BlueprintColors): Color {
    return when (routingStatus) {
        TranscriptEntity.ROUTING_DELIVERED -> colors.okGreen
        TranscriptEntity.ROUTING_QUEUED -> colors.pausedAmber
        TranscriptEntity.ROUTING_FAILED -> colors.activeSpeech
        else -> colors.inkSecondary
    }
}
