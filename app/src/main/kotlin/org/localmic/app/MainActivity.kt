package org.localmic.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import org.localmic.app.audio.CaptureForegroundService
import org.localmic.app.ui.CaptureDashboardScreen
import org.localmic.app.ui.LocalMicViewModel
import org.localmic.app.ui.MainNavTab
import org.localmic.app.ui.ModelLabScreen
import org.localmic.app.ui.OnboardingScreen
import org.localmic.app.ui.RoutingSettingsScreen
import org.localmic.app.ui.TranscriptFeedScreen
import org.localmic.app.ui.theme.BlueprintButton
import org.localmic.app.ui.theme.BlueprintPanel
import org.localmic.app.ui.theme.BlueprintStatusBadge
import org.localmic.app.ui.theme.BlueprintTheme
import org.localmic.app.ui.theme.captureStateColor

class MainActivity : ComponentActivity() {

    private val viewModel: LocalMicViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val preferences by viewModel.preferences.collectAsStateWithLifecycle()

            BlueprintTheme(themeMode = preferences.themeMode) {
                if (!preferences.onboardingCompleted) {
                    OnboardingScreen(
                        onCompleteOnboarding = { viewModel.completeOnboarding() },
                    )
                } else {
                    LocalMicWorkspaceShell(viewModel = viewModel)
                }
            }
        }
    }
}

@Composable
private fun LocalMicWorkspaceShell(viewModel: LocalMicViewModel) {
    val context = LocalContext.current
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography

    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val entitlement by viewModel.entitlement.collectAsStateWithLifecycle()
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val recentTranscripts by viewModel.recentTranscripts.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val feedTranscripts by viewModel.feedTranscripts.collectAsStateWithLifecycle()
    val vaultClips by viewModel.vaultClips.collectAsStateWithLifecycle()
    val benchmarkRuns by viewModel.benchmarkRuns.collectAsStateWithLifecycle()
    val modelsStatus by viewModel.modelsStatus.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val downloadingModelIds by viewModel.downloadingModelIds.collectAsStateWithLifecycle()
    val downloadErrorByModel by viewModel.downloadErrorByModel.collectAsStateWithLifecycle()
    val retranscribingIds by viewModel.retranscribingIds.collectAsStateWithLifecycle()
    val selectedVaultClipId by viewModel.selectedVaultClipId.collectAsStateWithLifecycle()
    val isBenchmarkRunning by viewModel.isBenchmarkRunning.collectAsStateWithLifecycle()
    val pendingOutboxCount by viewModel.pendingOutboxCount.collectAsStateWithLifecycle()
    val queuedOutboxJobs by viewModel.queuedOutboxJobs.collectAsStateWithLifecycle()
    val isNetworkOnline by viewModel.isNetworkOnline.collectAsStateWithLifecycle()
    val routingDiagnostics by viewModel.routingDiagnostics.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val recordGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (recordGranted) {
            CaptureForegroundService.startCaptureFromUi(context, preferences.micSourcePolicy)
        }
    }

    val handleStartCapture = {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            CaptureForegroundService.startCaptureFromUi(context, preferences.micSourcePolicy)
        } else {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ),
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .systemBarsPadding(),
    ) {
        // Top Architectural Blueprint Header + Theme Switcher + 2x2 Nav Matrix
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BlueprintPanel {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.app_name).uppercase(Locale.US),
                            style = typography.monoTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "ON-DEVICE ASR // ${entitlement.distributionChannel.uppercase(Locale.US)}",
                            style = typography.monoSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (pendingOutboxCount > 0) {
                            BlueprintStatusBadge(
                                label = "OUTBOX $pendingOutboxCount",
                                accentColor = colors.pausedAmber,
                            )
                        }
                        BlueprintStatusBadge(
                            label = telemetry.captureState.name,
                            accentColor = captureStateColor(telemetry.captureState, colors),
                        )
                        BlueprintButton(
                            label = if (colors.isDark) "[DARK]" else "[LIGHT]",
                            onClick = { viewModel.toggleThemeMode(currentlyDark = colors.isDark) },
                            selected = !colors.isDark,
                            accentColor = colors.signalBlue,
                            testTag = "btn_theme_toggle",
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BlueprintButton(
                    label = "[01 CAPTURE]",
                    onClick = { viewModel.selectTab(MainNavTab.CAPTURE) },
                    selected = selectedTab == MainNavTab.CAPTURE,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.weight(1f),
                    testTag = "nav_tab_capture",
                )
                BlueprintButton(
                    label = "[02 FEED]",
                    onClick = { viewModel.selectTab(MainNavTab.FEED) },
                    selected = selectedTab == MainNavTab.FEED,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.weight(1f),
                    testTag = "nav_tab_feed",
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BlueprintButton(
                    label = "[03 MODEL LAB]",
                    onClick = { viewModel.selectTab(MainNavTab.MODEL_LAB) },
                    selected = selectedTab == MainNavTab.MODEL_LAB,
                    accentColor = colors.signalBlue,
                    modifier = Modifier.weight(1f),
                    testTag = "nav_tab_lab",
                )
                BlueprintButton(
                    label = if (pendingOutboxCount > 0) {
                        "[04 ROUTING ($pendingOutboxCount)]"
                    } else {
                        "[04 ROUTING]"
                    },
                    onClick = { viewModel.selectTab(MainNavTab.ROUTING) },
                    selected = selectedTab == MainNavTab.ROUTING,
                    accentColor = if (pendingOutboxCount > 0) colors.pausedAmber else colors.signalBlue,
                    modifier = Modifier.weight(1f),
                    testTag = "nav_tab_routing",
                )
            }
        }

        // Active Tab Viewport
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when (selectedTab) {
                MainNavTab.CAPTURE -> {
                    CaptureDashboardScreen(
                        telemetry = telemetry,
                        preferences = preferences,
                        entitlement = entitlement,
                        recentTranscripts = recentTranscripts,
                        onStartCapture = handleStartCapture,
                        onStopCapture = { CaptureForegroundService.stopCaptureFromUi(context) },
                        onSelectMode = { mode -> viewModel.setCaptureMode(mode) },
                        onSelectMicPolicy = { policy -> viewModel.setMicSourcePolicy(policy) },
                        onVadThresholdChange = { threshold -> viewModel.setVadThreshold(threshold) },
                        onDrainEcoNow = { viewModel.drainEcoNow() },
                        onToggleAutoEco = { enabled -> viewModel.setAutoEcoBelow25(enabled) },
                        onToggleBtPrompt = { enabled -> viewModel.setBluetoothConnectPrompt(enabled) },
                        onOpenTranscriptFeed = { viewModel.selectTab(MainNavTab.FEED) },
                        onOpenModelLab = { viewModel.selectTab(MainNavTab.MODEL_LAB) },
                    )
                }

                MainNavTab.FEED -> {
                    TranscriptFeedScreen(
                        transcripts = feedTranscripts,
                        searchQuery = searchQuery,
                        onSearchQueryChange = { q -> viewModel.onSearchQueryChange(q) },
                        installedModels = modelsStatus,
                        playbackState = playbackState,
                        retranscribingIds = retranscribingIds,
                        onTogglePlayAudio = { item -> viewModel.togglePlayAudio(item) },
                        onSeekAudio = { fraction -> viewModel.seekAudio(fraction) },
                        onShareText = { item ->
                            runCatching {
                                context.startActivity(viewModel.transcriptExporter.createShareTextIntent(item))
                            }
                        },
                        onShareMarkdown = { item ->
                            runCatching {
                                context.startActivity(
                                    viewModel.transcriptExporter.createShareFileIntent(
                                        items = listOf(item),
                                        asMarkdown = true,
                                    ),
                                )
                            }
                        },
                        onShareAudio = { item ->
                            viewModel.transcriptExporter.createShareAudioVaultIntent(item)?.let { intent ->
                                runCatching { context.startActivity(intent) }
                            }
                        },
                        onExportAllMarkdown = {
                            if (feedTranscripts.isNotEmpty()) {
                                runCatching {
                                    context.startActivity(
                                        viewModel.transcriptExporter.createShareFileIntent(
                                            items = feedTranscripts,
                                            asMarkdown = true,
                                        ),
                                    )
                                }
                            }
                        },
                        onExportAllText = {
                            if (feedTranscripts.isNotEmpty()) {
                                runCatching {
                                    context.startActivity(
                                        viewModel.transcriptExporter.createShareFileIntent(
                                            items = feedTranscripts,
                                            asMarkdown = false,
                                        ),
                                    )
                                }
                            }
                        },
                        onRetranscribeWithModel = { item, modelId ->
                            viewModel.retranscribeVaultItem(item, modelId)
                        },
                    )
                }

                MainNavTab.MODEL_LAB -> {
                    ModelLabScreen(
                        modelsStatus = modelsStatus,
                        activeModelId = preferences.activeModelId,
                        downloadProgress = downloadProgress,
                        downloadingModelIds = downloadingModelIds,
                        downloadErrorByModel = downloadErrorByModel,
                        vaultClips = vaultClips,
                        selectedVaultClipId = selectedVaultClipId,
                        isBenchmarkRunning = isBenchmarkRunning,
                        benchmarkRuns = benchmarkRuns,
                        onSetActiveModel = { modelId -> viewModel.setActiveModel(modelId) },
                        onDownloadModel = { modelId -> viewModel.startModelDownload(modelId) },
                        onCancelDownload = { modelId -> viewModel.cancelModelDownload(modelId) },
                        onSelectClipSource = { clipId -> viewModel.selectBenchmarkClipSource(clipId) },
                        onRunBenchmark = { viewModel.runBenchmark() },
                    )
                }

                MainNavTab.ROUTING -> {
                    RoutingSettingsScreen(
                        preferences = preferences,
                        entitlement = entitlement,
                        pendingOutboxCount = pendingOutboxCount,
                        queuedOutboxJobs = queuedOutboxJobs,
                        isNetworkOnline = isNetworkOnline,
                        vaultUsageBytes = telemetry.vaultUsageBytes,
                        diagnostics = routingDiagnostics,
                        onSelectMarkdownTreeUri = { uri -> viewModel.selectMarkdownTreeUri(uri) },
                        onUpdateMarkdownSettings = { enabled, includeLink ->
                            viewModel.updateMarkdownSettings(enabled, includeLink)
                        },
                        onUpdateWebhookSettings = { enabled, url, token, includeAudio ->
                            viewModel.updateWebhookSettings(enabled, url, token, includeAudio)
                        },
                        onUpdateRemoteAsrSettings = { enabled, url, model, key ->
                            viewModel.updateRemoteAsrSettings(enabled, url, model, key)
                        },
                        onUpdatePrefixSettings = { enabled, rules ->
                            viewModel.updatePrefixSettings(enabled, rules)
                        },
                        onUpdateBroadcastSettings = { enabled, pkg ->
                            viewModel.updateBroadcastSettings(enabled, pkg)
                        },
                        onUpdateVaultSettings = { enabled, ttl, maxGb, format ->
                            viewModel.updateVaultSettings(enabled, ttl, maxGb, format)
                        },
                        onFlushOutboxNow = { viewModel.flushOutboxNow() },
                        onSendTestMarkdown = { viewModel.sendTestMarkdownUtterance() },
                        onSendTestWebhook = { viewModel.sendTestWebhookUtterance() },
                        onSendTestRemoteAsr = { viewModel.sendTestRemoteAsrUtterance() },
                        onSendTestBroadcast = { viewModel.sendTestBroadcastUtterance() },
                        onPurchasePlan = { plan ->
                            (context as? Activity)?.let { act ->
                                viewModel.purchaseProPlan(act, plan)
                            }
                        },
                        onRestorePurchases = { viewModel.restoreProPurchases() },
                    )
                }
            }
        }
    }
}
