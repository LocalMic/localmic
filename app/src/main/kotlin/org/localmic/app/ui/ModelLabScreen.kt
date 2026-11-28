package org.localmic.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.localmic.app.asr.ModelInstallStatus
import org.localmic.app.asr.ModelManager
import org.localmic.app.data.BenchmarkRunEntity
import org.localmic.app.data.TranscriptEntity
import org.localmic.app.ui.theme.BlueprintButton
import org.localmic.app.ui.theme.BlueprintColors
import org.localmic.app.ui.theme.BlueprintHairlineDivider
import org.localmic.app.ui.theme.BlueprintPanel
import org.localmic.app.ui.theme.BlueprintStatusBadge
import org.localmic.app.ui.theme.BlueprintTheme

enum class DiffOp {
    EQUAL,
    REMOVED,
    ADDED,
}

data class WordDiffToken(
    val op: DiffOp,
    val word: String,
)

private val WHITESPACE_SPLIT_REGEX = Regex("\\s+")
private val LabClockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

/**
 * Dynamic-programming Longest Common Subsequence (LCS) word-level diff over whitespace-split tokens.
 */
fun computeTranscriptWordDiff(baseline: String, candidate: String): List<WordDiffToken> {
    val baseWords = baseline.trim()
        .takeIf { it.isNotEmpty() }
        ?.split(WHITESPACE_SPLIT_REGEX)
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

    val candWords = candidate.trim()
        .takeIf { it.isNotEmpty() }
        ?.split(WHITESPACE_SPLIT_REGEX)
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

    if (baseWords.isEmpty() && candWords.isEmpty()) return emptyList()
    if (baseWords.isEmpty()) return candWords.map { WordDiffToken(DiffOp.ADDED, it) }
    if (candWords.isEmpty()) return baseWords.map { WordDiffToken(DiffOp.REMOVED, it) }

    val m = baseWords.size
    val n = candWords.size
    val dp = Array(m + 1) { IntArray(n + 1) }

    for (i in m - 1 downTo 0) {
        for (j in n - 1 downTo 0) {
            dp[i][j] = if (baseWords[i] == candWords[j]) {
                1 + dp[i + 1][j + 1]
            } else {
                maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
    }

    val diff = ArrayList<WordDiffToken>(m + n)
    var i = 0
    var j = 0
    while (i < m && j < n) {
        if (baseWords[i] == candWords[j]) {
            diff += WordDiffToken(DiffOp.EQUAL, baseWords[i])
            i++
            j++
        } else if (dp[i + 1][j] >= dp[i][j + 1]) {
            diff += WordDiffToken(DiffOp.REMOVED, baseWords[i])
            i++
        } else {
            diff += WordDiffToken(DiffOp.ADDED, candWords[j])
            j++
        }
    }
    while (i < m) {
        diff += WordDiffToken(DiffOp.REMOVED, baseWords[i])
        i++
    }
    while (j < n) {
        diff += WordDiffToken(DiffOp.ADDED, candWords[j])
        j++
    }
    return diff
}

@Composable
fun ModelLabScreen(
    modelsStatus: List<ModelInstallStatus>,
    activeModelId: String,
    downloadProgress: Map<String, Float>,
    downloadingModelIds: Set<String>,
    downloadErrorByModel: Map<String, String>,
    vaultClips: List<TranscriptEntity>,
    selectedVaultClipId: String?,
    isBenchmarkRunning: Boolean,
    benchmarkRuns: List<BenchmarkRunEntity>,
    onSetActiveModel: (String) -> Unit,
    onDownloadModel: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onSelectClipSource: (String?) -> Unit,
    onRunBenchmark: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .testTag("model_lab_screen")
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Model Catalog & Resumable Downloader Panel
        BlueprintPanel {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "MODEL CATALOG // ON-DEVICE SHERPA-ONNX",
                        style = typography.monoSection.copy(color = colors.inkPrimary),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BlueprintStatusBadge(
                        label = "${modelsStatus.count { it.isInstalled }}/${modelsStatus.size} READY",
                        accentColor = colors.okGreen,
                    )
                }

                BlueprintHairlineDivider()

                modelsStatus.forEachIndexed { index, status ->
                    if (index > 0) {
                        BlueprintHairlineDivider()
                    }
                    ModelCatalogRow(
                        status = status,
                        isActive = status.descriptor.id == activeModelId,
                        isDownloading = status.descriptor.id in downloadingModelIds,
                        progressFraction = downloadProgress[status.descriptor.id],
                        errorMessage = downloadErrorByModel[status.descriptor.id],
                        onSetActive = { onSetActiveModel(status.descriptor.id) },
                        onDownload = { onDownloadModel(status.descriptor.id) },
                        onCancelDownload = { onCancelDownload(status.descriptor.id) },
                    )
                }
            }
        }

        // 2. Benchmark Clip Selector & Runner Panel
        BlueprintPanel {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "SILICON BENCHMARK // CLIP SOURCE",
                    style = typography.monoSection.copy(color = colors.inkPrimary),
                )

                BlueprintButton(
                    label = "[CALIBRATION 5.0S EN]",
                    onClick = { onSelectClipSource(null) },
                    selected = selectedVaultClipId == null,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "chip_calibration_clip",
                )

                val recentVault = vaultClips.take(5)
                if (recentVault.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (rowItems in recentVault.chunked(2)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for (clip in rowItems) {
                                    val stamp = Instant.ofEpochMilli(clip.createdAtEpochMs)
                                        .atZone(ZoneId.systemDefault())
                                        .format(LabClockFormatter)
                                    BlueprintButton(
                                        label = "[VAULT $stamp]",
                                        onClick = { onSelectClipSource(clip.id) },
                                        selected = selectedVaultClipId == clip.id,
                                        accentColor = colors.signalBlue,
                                        modifier = Modifier.weight(1f),
                                        testTag = "chip_vault_clip_${clip.id}",
                                    )
                                }
                                if (rowItems.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                BlueprintButton(
                    label = if (isBenchmarkRunning) {
                        "RUNNING BENCHMARK..."
                    } else {
                        "[RUN BENCHMARK ACROSS INSTALLED MODELS]"
                    },
                    onClick = onRunBenchmark,
                    enabled = !isBenchmarkRunning,
                    selected = !isBenchmarkRunning,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "btn_run_benchmark",
                )
            }
        }

        // 3. Persisted Benchmark Scorecard & Transcript Diff Panel
        val latestBatchId = benchmarkRuns.firstOrNull()?.batchId
        val latestBatchRuns = if (latestBatchId != null) {
            benchmarkRuns.filter { it.batchId == latestBatchId }
        } else {
            emptyList()
        }

        BlueprintPanel(
            modifier = Modifier.testTag("benchmark_results_panel"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "BENCHMARK SCORECARD & TRANSCRIPT DIFF",
                        style = typography.monoSection.copy(color = colors.inkPrimary),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (latestBatchRuns.isNotEmpty()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        BlueprintStatusBadge(
                            label = latestBatchRuns.first().clipLabel,
                            accentColor = colors.signalBlue,
                        )
                    }
                }

                BlueprintHairlineDivider()

                if (latestBatchRuns.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.surfaceMuted, BlueprintTheme.shape)
                            .border(1.dp, colors.hairline, BlueprintTheme.shape)
                            .padding(vertical = 20.dp, horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "NO BENCHMARK RUNS RECORDED // TAP RUN BENCHMARK ABOVE",
                            style = typography.monoSmall,
                        )
                    }
                } else {
                    BenchmarkMetricTable(runs = latestBatchRuns)

                    BlueprintHairlineDivider()

                    val baselineRun = latestBatchRuns.first()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.surfaceMuted, BlueprintTheme.shape)
                            .border(1.dp, colors.hairline, BlueprintTheme.shape)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "BASELINE // ${baselineRun.modelName.uppercase(Locale.US)}",
                            style = typography.monoSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = colors.okGreen,
                            ),
                        )
                        Text(
                            text = baselineRun.transcriptText,
                            style = typography.transcriptBody,
                        )
                    }

                    if (latestBatchRuns.size == 1) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.surfaceMuted, BlueprintTheme.shape)
                                .border(1.dp, colors.hairline, BlueprintTheme.shape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "INSTALL MOONSHINE BASE OR PARAKEET TDT ABOVE FOR SIDE-BY-SIDE DIFF",
                                style = typography.monoSmall,
                            )
                        }
                    } else {
                        for (candidateRun in latestBatchRuns.drop(1)) {
                            val diffTokens = computeTranscriptWordDiff(
                                baseline = baselineRun.transcriptText,
                                candidate = candidateRun.transcriptText,
                            )
                            val diffAnnotated = buildDiffAnnotatedString(diffTokens, colors)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceMuted, BlueprintTheme.shape)
                                    .border(1.dp, colors.hairline, BlueprintTheme.shape)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "DIFF VS BASELINE // ${candidateRun.modelName.uppercase(Locale.US)}",
                                    style = typography.monoSmall.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.signalBlue,
                                    ),
                                )
                                Text(
                                    text = diffAnnotated,
                                    style = typography.transcriptBody,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelCatalogRow(
    status: ModelInstallStatus,
    isActive: Boolean,
    isDownloading: Boolean,
    progressFraction: Float?,
    errorMessage: String?,
    onSetActive: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val descriptor = status.descriptor

    val sizeCaption = if (status.isInstalled) {
        val installedMb = (status.bytesOnDisk / (1024f * 1024f)).coerceAtLeast(0.1f)
        String.format(Locale.US, "INSTALLED %.1f MB", installedMb)
    } else {
        "DOWNLOAD ~${descriptor.approximateSizeMb} MB"
    }

    val partFileExists = status.directory.parentFile?.let { modelsRoot ->
        val part = File(modelsRoot, ".downloads/${descriptor.id}.tar.bz2.part")
        part.isFile && part.length() > 0L
    } == true
    val hasPartialProgress = ((progressFraction ?: 0f) > 0f && !status.isInstalled) || partFileExists

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = descriptor.displayName,
                style = typography.monoLabel.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(8.dp))
            BlueprintStatusBadge(
                label = if (status.isInstalled) "SHA-256 VERIFIED" else "SHA-256 PINNED",
                accentColor = if (status.isInstalled) colors.okGreen else colors.inkSecondary,
            )
        }

        Text(
            text = "${descriptor.architecture.name} // $sizeCaption",
            style = typography.monoSmall,
        )

        when {
            status.isInstalled -> {
                BlueprintButton(
                    label = if (isActive) "[ACTIVE]" else "[USE MODEL]",
                    onClick = onSetActive,
                    enabled = !isActive,
                    selected = isActive,
                    accentColor = if (isActive) colors.okGreen else colors.signalBlue,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "btn_use_model_${descriptor.id}",
                )
            }

            isDownloading -> {
                val pct = (progressFraction ?: 0f).coerceIn(0f, 1f)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(18.dp)
                                .background(colors.surfaceMuted, BlueprintTheme.shape)
                                .border(1.dp, colors.hairline, BlueprintTheme.shape),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(pct)
                                    .background(colors.signalBlue),
                            )
                        }
                        Text(
                            text = String.format(Locale.US, "%5.1f%%", pct * 100f),
                            style = typography.monoSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = colors.signalBlue,
                            ),
                        )
                    }
                    BlueprintButton(
                        label = "[PAUSE / CANCEL]",
                        onClick = onCancelDownload,
                        accentColor = colors.pausedAmber,
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "btn_cancel_download_${descriptor.id}",
                    )
                }
            }

            else -> {
                BlueprintButton(
                    label = if (hasPartialProgress) "[RESUME DOWNLOAD]" else "[DOWNLOAD]",
                    onClick = onDownload,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "btn_download_${descriptor.id}",
                )
            }
        }

        if (!errorMessage.isNullOrBlank()) {
            Text(
                text = "DOWNLOAD ERROR: $errorMessage",
                style = typography.monoSmall.copy(color = colors.activeSpeech),
            )
        }
    }
}

@Composable
private fun BenchmarkMetricTable(runs: List<BenchmarkRunEntity>) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, colors.hairline, BlueprintTheme.shape),
    ) {
        // Table Header Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .background(colors.surfaceMuted),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TableCell(text = "MODEL", weight = 1.45f, isHeader = true)
            TableVerticalDivider()
            TableCell(text = "AUDIO (s)", weight = 0.85f, isHeader = true)
            TableVerticalDivider()
            TableCell(text = "WALL (ms)", weight = 0.95f, isHeader = true)
            TableVerticalDivider()
            TableCell(text = "RTF", weight = 0.85f, isHeader = true)
            TableVerticalDivider()
            TableCell(text = "HEAP \u0394 (MB)", weight = 1.05f, isHeader = true)
        }

        runs.forEach { run ->
            BlueprintHairlineDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .testTag("benchmark_row_${run.modelId}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TableCell(
                    text = shortBenchmarkModelName(run.modelId, run.modelName),
                    weight = 1.45f,
                    isHeader = false,
                )
                TableVerticalDivider()
                TableCell(
                    text = String.format(Locale.US, "%.1fs", run.audioDurationSeconds),
                    weight = 0.85f,
                    isHeader = false,
                )
                TableVerticalDivider()
                TableCell(
                    text = "${run.decodeWallTimeMs} ms",
                    weight = 0.95f,
                    isHeader = false,
                )
                TableVerticalDivider()
                TableCell(
                    text = String.format(Locale.US, "%.3fx", run.rtf),
                    weight = 0.85f,
                    isHeader = false,
                    textColor = if (run.rtf < 1.0f) colors.okGreen else colors.pausedAmber,
                )
                TableVerticalDivider()
                TableCell(
                    text = String.format(Locale.US, "%+.1f MB", run.nativeHeapDeltaMb),
                    weight = 1.05f,
                    isHeader = false,
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TableCell(
    text: String,
    weight: Float,
    isHeader: Boolean,
    textColor: androidx.compose.ui.graphics.Color? = null,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val style = if (isHeader) {
        typography.monoSmall.copy(
            fontWeight = FontWeight.Bold,
            color = colors.inkSecondary,
        )
    } else {
        typography.monoSmall.copy(
            fontWeight = FontWeight.SemiBold,
            color = textColor ?: colors.inkPrimary,
        )
    }
    Text(
        text = text,
        style = style,
        modifier = Modifier
            .weight(weight)
            .padding(horizontal = 6.dp, vertical = 7.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun TableVerticalDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(BlueprintTheme.colors.hairline),
    )
}

private fun shortBenchmarkModelName(modelId: String, fallbackName: String): String {
    return when (modelId) {
        ModelManager.MODEL_MOONSHINE_TINY_EN -> "MOONSHINE TINY"
        ModelManager.MODEL_MOONSHINE_BASE_EN -> "MOONSHINE BASE"
        ModelManager.MODEL_PARAKEET_TDT_0_6B_INT8 -> "PARAKEET 0.6B"
        else -> fallbackName
    }
}

private fun buildDiffAnnotatedString(
    tokens: List<WordDiffToken>,
    colors: BlueprintColors,
): AnnotatedString {
    return buildAnnotatedString {
        tokens.forEachIndexed { index, token ->
            if (index > 0) {
                append(' ')
            }
            when (token.op) {
                DiffOp.EQUAL -> {
                    withStyle(SpanStyle(color = colors.inkPrimary)) {
                        append(token.word)
                    }
                }

                DiffOp.ADDED -> {
                    withStyle(SpanStyle(color = colors.signalBlue, fontWeight = FontWeight.SemiBold)) {
                        append("[+")
                        append(token.word)
                        append(']')
                    }
                }

                DiffOp.REMOVED -> {
                    withStyle(SpanStyle(color = colors.activeSpeech, fontWeight = FontWeight.SemiBold)) {
                        append("[-")
                        append(token.word)
                        append(']')
                    }
                }
            }
        }
    }
}
