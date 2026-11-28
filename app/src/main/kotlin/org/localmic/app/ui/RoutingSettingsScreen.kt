package org.localmic.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionTtl
import org.localmic.app.billing.BillingActionStatus
import org.localmic.app.billing.EntitlementState
import org.localmic.app.billing.ProPlanSku
import org.localmic.app.data.AppPreferences
import org.localmic.app.data.OutboxJobEntity
import org.localmic.app.data.UuidV7
import org.localmic.app.routing.MarkdownFolderDestination
import org.localmic.app.routing.PrefixRouteRule
import org.localmic.app.routing.PrefixTargetAction
import org.localmic.app.ui.theme.BlueprintButton
import org.localmic.app.ui.theme.BlueprintHairlineDivider
import org.localmic.app.ui.theme.BlueprintMetricCell
import org.localmic.app.ui.theme.BlueprintPanel
import org.localmic.app.ui.theme.BlueprintStatusBadge
import org.localmic.app.ui.theme.BlueprintTheme

enum class DiagnosticRunStatus {
    IDLE,
    RUNNING,
    PASS,
    FAIL,
}

data class RoutingDiagnosticReceipt(
    val status: DiagnosticRunStatus = DiagnosticRunStatus.IDLE,
    val latencyMs: Long = 0L,
    val summary: String = "READY",
)

data class RoutingDiagnosticsUiState(
    val webhook: RoutingDiagnosticReceipt = RoutingDiagnosticReceipt(),
    val remoteAsr: RoutingDiagnosticReceipt = RoutingDiagnosticReceipt(),
    val markdownSaf: RoutingDiagnosticReceipt = RoutingDiagnosticReceipt(),
    val broadcast: RoutingDiagnosticReceipt = RoutingDiagnosticReceipt(),
)

@Composable
fun RoutingSettingsScreen(
    preferences: AppPreferences,
    entitlement: EntitlementState,
    pendingOutboxCount: Int,
    queuedOutboxJobs: List<OutboxJobEntity>,
    isNetworkOnline: Boolean,
    vaultUsageBytes: Long,
    diagnostics: RoutingDiagnosticsUiState,
    onSelectMarkdownTreeUri: (Uri) -> Unit,
    onUpdateMarkdownSettings: (enabled: Boolean, includeAudioLink: Boolean) -> Unit,
    onUpdateWebhookSettings: (enabled: Boolean, url: String, authToken: String, includeAudio: Boolean) -> Unit,
    onUpdateRemoteAsrSettings: (enabled: Boolean, url: String, model: String, apiKey: String) -> Unit,
    onUpdatePrefixSettings: (enabled: Boolean, rules: List<PrefixRouteRule>?) -> Unit,
    onUpdateBroadcastSettings: (enabled: Boolean, targetPackage: String) -> Unit,
    onUpdateVaultSettings: (enabled: Boolean, ttl: VaultRetentionTtl, maxGb: Int, format: VaultAudioFormat) -> Unit,
    onFlushOutboxNow: () -> Unit,
    onSendTestMarkdown: () -> Unit,
    onSendTestWebhook: () -> Unit,
    onSendTestRemoteAsr: () -> Unit,
    onSendTestBroadcast: () -> Unit,
    onPurchasePlan: (ProPlanSku) -> Unit = {},
    onRestorePurchases: () -> Unit = {},
) {
    val context = LocalContext.current
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val proUnlocked = entitlement.isProUnlocked

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { pickedUri: Uri? ->
        if (pickedUri != null) {
            runCatching {
                MarkdownFolderDestination.takePersistableTreePermission(context, pickedUri)
            }
            onSelectMarkdownTreeUri(pickedUri)
        }
    }

    val folderDisplay = remember(preferences.markdownTreeUri) {
        MarkdownFolderDestination.resolveDisplayLabel(context, preferences.markdownTreeUri)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("routing_settings_list"),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Durable Outbox & Network Telemetry Header
        item(key = "outbox_telemetry") {
            BlueprintPanel {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "DURABLE OUTBOX // ROUTING MATRIX",
                            style = typography.monoTitle,
                        )
                        BlueprintStatusBadge(
                            label = if (isNetworkOnline) "NET ONLINE" else "AIRPLANE / OFFLINE",
                            accentColor = if (isNetworkOnline) colors.okGreen else colors.pausedAmber,
                        )
                    }

                    BlueprintHairlineDivider()

                    Row(modifier = Modifier.fillMaxWidth()) {
                        BlueprintMetricCell(
                            label = "QUEUED JOBS",
                            value = String.format(Locale.US, "%d", pendingOutboxCount),
                            valueColor = if (pendingOutboxCount > 0) colors.pausedAmber else colors.inkPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        BlueprintMetricCell(
                            label = "VAULT DISK",
                            value = String.format(
                                Locale.US,
                                "%.1f MB",
                                vaultUsageBytes.toDouble() / (1024.0 * 1024.0),
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        BlueprintMetricCell(
                            label = "TIER",
                            value = if (proUnlocked) "PRO UNLOCKED" else "FREE TIER",
                            valueColor = if (proUnlocked) colors.signalBlue else colors.pausedAmber,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    if (queuedOutboxJobs.isNotEmpty()) {
                        BlueprintHairlineDivider()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "CHRONOLOGICAL FIFO QUEUE (${queuedOutboxJobs.size})",
                                style = typography.monoSmall.copy(color = colors.pausedAmber),
                            )
                            queuedOutboxJobs.take(4).forEachIndexed { idx, job ->
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "%02d // %s // ID:%s // TRY:%d%s",
                                        idx + 1,
                                        job.destinationType,
                                        job.utteranceId.takeLast(8),
                                        job.attemptCount,
                                        job.lastError?.let { " // $it" }.orEmpty(),
                                    ),
                                    style = typography.monoSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    BlueprintHairlineDivider()

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BlueprintButton(
                            label = "[FLUSH OUTBOX NOW]",
                            onClick = onFlushOutboxNow,
                            enabled = pendingOutboxCount > 0,
                            accentColor = colors.signalBlue,
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "btn_flush_outbox",
                        )
                    }
                }
            }
        }

        // Pro Paywall Notice (only shown on Play Free Tier / locked state)
        if (!proUnlocked) {
            item(key = "pro_paywall_banner") {
                val monthlyOffer = entitlement.availablePlans.firstOrNull { it.plan == ProPlanSku.MONTHLY }
                val annualOffer = entitlement.availablePlans.firstOrNull { it.plan == ProPlanSku.ANNUAL }
                val lifetimeOffer = entitlement.availablePlans.firstOrNull { it.plan == ProPlanSku.LIFETIME }
                val isBillingBusy = entitlement.billingStatus == BillingActionStatus.CONNECTING ||
                    entitlement.billingStatus == BillingActionStatus.PURCHASING ||
                    entitlement.billingStatus == BillingActionStatus.RESTORING

                BlueprintPanel(borderColor = colors.pausedAmber) {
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
                                text = "PRO WORKFLOW & VAULT UNLOCK",
                                style = typography.monoTitle.copy(color = colors.pausedAmber),
                            )
                            BlueprintStatusBadge(
                                label = when (entitlement.billingStatus) {
                                    BillingActionStatus.PURCHASING -> "PENDING"
                                    BillingActionStatus.RESTORING -> "RESTORING"
                                    BillingActionStatus.CANCELED -> "CANCELED"
                                    BillingActionStatus.UNAVAILABLE -> "OFFLINE"
                                    BillingActionStatus.ERROR -> "ERROR"
                                    else -> "LOCKED"
                                },
                                accentColor = colors.pausedAmber,
                            )
                        }
                        Text(
                            text = "Unlock Raw Audio Vault, SAF Markdown auto-append, localmic.capture.v1 Outbox Webhooks, Remote Whisper LAN offload, and Prefix Command Routing ($4.99/mo · $39/yr · $59 Lifetime - zero cloud lock-in).",
                            style = typography.transcriptSmall,
                        )

                        BlueprintHairlineDivider()

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            BlueprintButton(
                                label = "[${monthlyOffer?.formattedPrice ?: ProPlanSku.MONTHLY.defaultPriceLabel}]",
                                onClick = { onPurchasePlan(ProPlanSku.MONTHLY) },
                                enabled = !isBillingBusy,
                                accentColor = colors.signalBlue,
                                modifier = Modifier.weight(1f),
                                testTag = "btn_buy_pro_monthly",
                            )
                            BlueprintButton(
                                label = "[${annualOffer?.formattedPrice ?: ProPlanSku.ANNUAL.defaultPriceLabel}]",
                                onClick = { onPurchasePlan(ProPlanSku.ANNUAL) },
                                enabled = !isBillingBusy,
                                accentColor = colors.signalBlue,
                                modifier = Modifier.weight(1f),
                                testTag = "btn_buy_pro_annual",
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            BlueprintButton(
                                label = "[${lifetimeOffer?.formattedPrice ?: ProPlanSku.LIFETIME.defaultPriceLabel}]",
                                onClick = { onPurchasePlan(ProPlanSku.LIFETIME) },
                                enabled = !isBillingBusy,
                                accentColor = colors.pausedAmber,
                                modifier = Modifier.weight(1f),
                                testTag = "btn_buy_pro_lifetime",
                            )
                            BlueprintButton(
                                label = "[RESTORE PURCHASES]",
                                onClick = onRestorePurchases,
                                enabled = !isBillingBusy,
                                accentColor = colors.inkSecondary,
                                modifier = Modifier.weight(1f),
                                testTag = "btn_restore_pro_purchases",
                            )
                        }

                        if (!entitlement.statusMessage.isNullOrBlank()) {
                            Text(
                                text = "BILLING // ${entitlement.statusMessage}",
                                style = typography.monoSmall.copy(color = colors.pausedAmber),
                                modifier = Modifier.testTag("txt_billing_status_message"),
                            )
                        }
                    }
                }
            }
        }

        // 2. Markdown Vault Sync (SAF ACTION_OPEN_DOCUMENT_TREE)
        item(key = "markdown_saf_section") {
            BlueprintPanel {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = "01 // MARKDOWN VAULT SYNC (YYYY-MM-DD.MD)",
                        enabled = preferences.markdownSyncEnabled,
                        proUnlocked = proUnlocked,
                        toggleTag = "btn_toggle_markdown_sync",
                        onToggle = {
                            onUpdateMarkdownSettings(
                                !preferences.markdownSyncEnabled,
                                preferences.markdownIncludeAudioLink,
                            )
                        },
                    )

                    Text(
                        text = "FOLDER: $folderDisplay",
                        style = typography.monoSmall.copy(
                            color = if (preferences.markdownTreeUri.isNotBlank()) {
                                colors.inkPrimary
                            } else {
                                colors.inkSecondary
                            },
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BlueprintButton(
                            label = "[SELECT SAF FOLDER]",
                            onClick = { folderPickerLauncher.launch(null) },
                            enabled = proUnlocked,
                            accentColor = colors.signalBlue,
                            modifier = Modifier.weight(1f),
                            testTag = "btn_pick_markdown_folder",
                        )
                        BlueprintButton(
                            label = if (preferences.markdownIncludeAudioLink) {
                                "[AUDIO LINK: ON]"
                            } else {
                                "[AUDIO LINK: OFF]"
                            },
                            onClick = {
                                onUpdateMarkdownSettings(
                                    preferences.markdownSyncEnabled,
                                    !preferences.markdownIncludeAudioLink,
                                )
                            },
                            enabled = proUnlocked,
                            selected = preferences.markdownIncludeAudioLink,
                            accentColor = colors.signalBlue,
                            modifier = Modifier.weight(1f),
                            testTag = "btn_toggle_markdown_audio_link",
                        )
                    }

                    DiagnosticActionStrip(
                        buttonLabel = "[SEND TEST UTTERANCE]",
                        buttonTag = "btn_test_markdown",
                        receiptTag = "diag_receipt_markdown",
                        enabled = proUnlocked &&
                            preferences.markdownTreeUri.isNotBlank() &&
                            diagnostics.markdownSaf.status != DiagnosticRunStatus.RUNNING,
                        receipt = diagnostics.markdownSaf,
                        onRunTest = onSendTestMarkdown,
                    )
                }
            }
        }

        // 3. Universal Outbox Webhooks (localmic.capture.v1)
        item(key = "webhook_section") {
            BlueprintPanel {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = "02 // UNIVERSAL WEBHOOKS (LOCALMIC.CAPTURE.V1)",
                        enabled = preferences.webhookEnabled,
                        proUnlocked = proUnlocked,
                        toggleTag = "btn_toggle_webhook",
                        onToggle = {
                            onUpdateWebhookSettings(
                                !preferences.webhookEnabled,
                                preferences.webhookUrl,
                                preferences.webhookAuthToken,
                                preferences.webhookIncludeAudio,
                            )
                        },
                    )

                    BlueprintMonospaceInput(
                        value = preferences.webhookUrl,
                        onValueChange = { updatedUrl ->
                            onUpdateWebhookSettings(
                                preferences.webhookEnabled,
                                updatedUrl,
                                preferences.webhookAuthToken,
                                preferences.webhookIncludeAudio,
                            )
                        },
                        placeholder = "https://hooks.example.com/capture or http://192.168.1.50:8080/hook",
                        label = "TARGET WEBHOOK URL",
                        enabled = proUnlocked,
                        testTag = "input_webhook_url",
                    )

                    BlueprintMonospaceInput(
                        value = preferences.webhookAuthToken,
                        onValueChange = { updatedToken ->
                            onUpdateWebhookSettings(
                                preferences.webhookEnabled,
                                preferences.webhookUrl,
                                updatedToken,
                                preferences.webhookIncludeAudio,
                            )
                        },
                        placeholder = "Optional Bearer token / webhook secret",
                        label = "AUTHORIZATION HEADER (OPTIONAL)",
                        enabled = proUnlocked,
                        testTag = "input_webhook_token",
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BlueprintButton(
                            label = "[JSON ENVELOPE]",
                            onClick = {
                                onUpdateWebhookSettings(
                                    preferences.webhookEnabled,
                                    preferences.webhookUrl,
                                    preferences.webhookAuthToken,
                                    false,
                                )
                            },
                            enabled = proUnlocked,
                            selected = !preferences.webhookIncludeAudio,
                            accentColor = colors.signalBlue,
                            modifier = Modifier.weight(1f),
                            testTag = "btn_webhook_mode_json",
                        )
                        BlueprintButton(
                            label = "[MULTIPART + AUDIO]",
                            onClick = {
                                onUpdateWebhookSettings(
                                    preferences.webhookEnabled,
                                    preferences.webhookUrl,
                                    preferences.webhookAuthToken,
                                    true,
                                )
                            },
                            enabled = proUnlocked,
                            selected = preferences.webhookIncludeAudio,
                            accentColor = colors.signalBlue,
                            modifier = Modifier.weight(1f),
                            testTag = "btn_webhook_mode_multipart",
                        )
                    }

                    DiagnosticActionStrip(
                        buttonLabel = "[SEND TEST UTTERANCE]",
                        buttonTag = "btn_test_webhook",
                        receiptTag = "diag_receipt_webhook",
                        enabled = proUnlocked &&
                            preferences.webhookUrl.isNotBlank() &&
                            diagnostics.webhook.status != DiagnosticRunStatus.RUNNING,
                        receipt = diagnostics.webhook,
                        onRunTest = onSendTestWebhook,
                    )
                }
            }
        }

        // 4. Remote Whisper / OpenAI ASR Offload (/v1/audio/transcriptions)
        item(key = "remote_asr_section") {
            BlueprintPanel {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = "03 // REMOTE WHISPER ASR (/V1/AUDIO/TRANSCRIPTIONS)",
                        enabled = preferences.remoteAsrEnabled,
                        proUnlocked = proUnlocked,
                        toggleTag = "btn_toggle_remote_asr",
                        onToggle = {
                            onUpdateRemoteAsrSettings(
                                !preferences.remoteAsrEnabled,
                                preferences.remoteAsrUrl,
                                preferences.remoteAsrModel,
                                preferences.remoteAsrApiKey,
                            )
                        },
                    )

                    Text(
                        text = "GUARDRAIL: 3000ms timeout -> automatic fallback to local Sherpa-ONNX.",
                        style = typography.monoSmall,
                    )

                    BlueprintMonospaceInput(
                        value = preferences.remoteAsrUrl,
                        onValueChange = { url ->
                            onUpdateRemoteAsrSettings(
                                preferences.remoteAsrEnabled,
                                url,
                                preferences.remoteAsrModel,
                                preferences.remoteAsrApiKey,
                            )
                        },
                        placeholder = "http://100.64.0.10:8000/v1/audio/transcriptions",
                        label = "ENDPOINT URL (LAN / TAILSCALE / OPENAI)",
                        enabled = proUnlocked,
                        testTag = "input_remote_asr_url",
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BlueprintMonospaceInput(
                            value = preferences.remoteAsrModel,
                            onValueChange = { model ->
                                onUpdateRemoteAsrSettings(
                                    preferences.remoteAsrEnabled,
                                    preferences.remoteAsrUrl,
                                    model,
                                    preferences.remoteAsrApiKey,
                                )
                            },
                            placeholder = "whisper-1",
                            label = "REMOTE MODEL ID",
                            enabled = proUnlocked,
                            modifier = Modifier.weight(1f),
                            testTag = "input_remote_asr_model",
                        )
                        BlueprintMonospaceInput(
                            value = preferences.remoteAsrApiKey,
                            onValueChange = { key ->
                                onUpdateRemoteAsrSettings(
                                    preferences.remoteAsrEnabled,
                                    preferences.remoteAsrUrl,
                                    preferences.remoteAsrModel,
                                    key,
                                )
                            },
                            placeholder = "Optional API key",
                            label = "BEARER KEY",
                            enabled = proUnlocked,
                            modifier = Modifier.weight(1f),
                            testTag = "input_remote_asr_key",
                        )
                    }

                    DiagnosticActionStrip(
                        buttonLabel = "[SEND TEST UTTERANCE]",
                        buttonTag = "btn_test_remote_asr",
                        receiptTag = "diag_receipt_remote_asr",
                        enabled = proUnlocked &&
                            preferences.remoteAsrUrl.isNotBlank() &&
                            diagnostics.remoteAsr.status != DiagnosticRunStatus.RUNNING,
                        receipt = diagnostics.remoteAsr,
                        onRunTest = onSendTestRemoteAsr,
                    )
                }
            }
        }

        // 5. Voice-Prefix Command Router & TRANSCRIPT_READY Broadcast
        item(key = "prefix_and_broadcast_section") {
            val rules = preferences.resolvedPrefixRules()
            var draftTrigger by remember { mutableStateOf("") }
            var draftTag by remember { mutableStateOf("") }
            var draftWebhookOrPkg by remember { mutableStateOf("") }
            var draftAction by remember { mutableStateOf(PrefixTargetAction.DEFAULT_ROUTES) }

            BlueprintPanel {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = "04 // VOICE-PREFIX COMMAND ROUTER",
                        enabled = preferences.prefixRoutingEnabled,
                        proUnlocked = proUnlocked,
                        toggleTag = "btn_toggle_prefix_router",
                        onToggle = {
                            onUpdatePrefixSettings(!preferences.prefixRoutingEnabled, null)
                        },
                    )

                    rules.forEach { rule ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.surfaceMuted, BlueprintTheme.shape)
                                .border(1.dp, colors.hairline, BlueprintTheme.shape)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "\"${rule.triggerPhrase}:\" -> #${rule.tag} [${rule.actionType.name}]",
                                    style = typography.monoLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val subTarget = rule.targetWebhookUrl.ifBlank { rule.targetPackageName }
                                if (subTarget.isNotBlank()) {
                                    Text(
                                        text = subTarget,
                                        style = typography.monoSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            BlueprintButton(
                                label = if (rule.enabled) "[ON]" else "[OFF]",
                                onClick = {
                                    val updated = rules.map {
                                        if (it.id == rule.id) it.copy(enabled = !it.enabled) else it
                                    }
                                    onUpdatePrefixSettings(preferences.prefixRoutingEnabled, updated)
                                },
                                enabled = proUnlocked,
                                selected = rule.enabled,
                                accentColor = colors.signalBlue,
                            )
                        }
                    }

                    // Quick custom prefix rule creator
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BlueprintMonospaceInput(
                            value = draftTrigger,
                            onValueChange = { draftTrigger = it },
                            placeholder = "Trigger (e.g. Idea)",
                            label = "NEW TRIGGER",
                            enabled = proUnlocked,
                            modifier = Modifier.weight(1f),
                            testTag = "input_new_prefix_trigger",
                        )
                        BlueprintMonospaceInput(
                            value = draftTag,
                            onValueChange = { draftTag = it },
                            placeholder = "Tag (e.g. idea)",
                            label = "TAG",
                            enabled = proUnlocked,
                            modifier = Modifier.weight(0.8f),
                            testTag = "input_new_prefix_tag",
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PrefixTargetAction.entries.forEach { action ->
                            val shortName = when (action) {
                                PrefixTargetAction.DEFAULT_ROUTES -> "DEFAULT"
                                PrefixTargetAction.CUSTOM_WEBHOOK -> "WEBHOOK"
                                PrefixTargetAction.ANDROID_INTENT -> "INTENT"
                                PrefixTargetAction.MARKDOWN_SAF_ONLY -> "MD ONLY"
                            }
                            BlueprintButton(
                                label = shortName,
                                onClick = { draftAction = action },
                                enabled = proUnlocked,
                                selected = draftAction == action,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    if (draftAction == PrefixTargetAction.CUSTOM_WEBHOOK ||
                        draftAction == PrefixTargetAction.ANDROID_INTENT
                    ) {
                        BlueprintMonospaceInput(
                            value = draftWebhookOrPkg,
                            onValueChange = { draftWebhookOrPkg = it },
                            placeholder = if (draftAction == PrefixTargetAction.CUSTOM_WEBHOOK) {
                                "https://custom-webhook.example/endpoint"
                            } else {
                                "Target package (e.g. md.obsidian)"
                            },
                            label = if (draftAction == PrefixTargetAction.CUSTOM_WEBHOOK) {
                                "RULE WEBHOOK URL"
                            } else {
                                "TARGET PACKAGE NAME"
                            },
                            enabled = proUnlocked,
                        )
                    }

                    BlueprintButton(
                        label = "[+ ADD PREFIX RULE]",
                        onClick = {
                            val cleanTrigger = draftTrigger.trim()
                            val cleanTag = draftTag.trim().ifEmpty {
                                cleanTrigger.lowercase(Locale.US).replace(" ", "_")
                            }
                            if (cleanTrigger.isNotEmpty()) {
                                val added = PrefixRouteRule(
                                    id = "rule_${UuidV7.generate().takeLast(8)}",
                                    tag = cleanTag,
                                    triggerPhrase = cleanTrigger,
                                    actionType = draftAction,
                                    targetWebhookUrl = if (draftAction == PrefixTargetAction.CUSTOM_WEBHOOK) {
                                        draftWebhookOrPkg.trim()
                                    } else {
                                        ""
                                    },
                                    targetPackageName = if (draftAction == PrefixTargetAction.ANDROID_INTENT) {
                                        draftWebhookOrPkg.trim()
                                    } else {
                                        ""
                                    },
                                )
                                onUpdatePrefixSettings(preferences.prefixRoutingEnabled, rules + added)
                                draftTrigger = ""
                                draftTag = ""
                                draftWebhookOrPkg = ""
                            }
                        },
                        enabled = proUnlocked && draftTrigger.isNotBlank(),
                        accentColor = colors.signalBlue,
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "btn_add_prefix_rule",
                    )

                    BlueprintHairlineDivider()

                    SectionHeaderRow(
                        title = "05 // TASKER / MACRODROID BROADCAST",
                        enabled = preferences.broadcastTranscriptReadyEnabled,
                        proUnlocked = proUnlocked,
                        toggleTag = "btn_toggle_broadcast",
                        onToggle = {
                            onUpdateBroadcastSettings(
                                !preferences.broadcastTranscriptReadyEnabled,
                                preferences.broadcastTargetPackage,
                            )
                        },
                    )

                    Text(
                        text = "ACTION: org.localmic.TRANSCRIPT_READY",
                        style = typography.monoSmall,
                    )

                    BlueprintMonospaceInput(
                        value = preferences.broadcastTargetPackage,
                        onValueChange = { pkg ->
                            onUpdateBroadcastSettings(
                                preferences.broadcastTranscriptReadyEnabled,
                                pkg,
                            )
                        },
                        placeholder = "Optional receiver package (e.g. net.dinglisch.android.taskerm)",
                        label = "TARGET RECEIVER PACKAGE (OPTIONAL)",
                        enabled = proUnlocked,
                        testTag = "input_broadcast_package",
                    )

                    DiagnosticActionStrip(
                        buttonLabel = "[SEND TEST BROADCAST]",
                        buttonTag = "btn_test_broadcast",
                        receiptTag = "diag_receipt_broadcast",
                        enabled = proUnlocked && diagnostics.broadcast.status != DiagnosticRunStatus.RUNNING,
                        receipt = diagnostics.broadcast,
                        onRunTest = onSendTestBroadcast,
                    )
                }
            }
        }

        // 6. Pro Raw Audio Vault Retention Policy
        item(key = "vault_policy_section") {
            BlueprintPanel {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = "06 // RAW AUDIO VAULT RETENTION POLICY",
                        enabled = preferences.vaultEnabled,
                        proUnlocked = proUnlocked,
                        toggleTag = "btn_toggle_vault",
                        onToggle = {
                            onUpdateVaultSettings(
                                !preferences.vaultEnabled,
                                preferences.vaultRetentionTtl,
                                preferences.vaultMaxStorageGb,
                                preferences.vaultAudioFormat,
                            )
                        },
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BlueprintButton(
                            label = "[OGG OPUS 24K]",
                            onClick = {
                                onUpdateVaultSettings(
                                    preferences.vaultEnabled,
                                    preferences.vaultRetentionTtl,
                                    preferences.vaultMaxStorageGb,
                                    VaultAudioFormat.OGG_OPUS,
                                )
                            },
                            enabled = proUnlocked,
                            selected = preferences.vaultAudioFormat == VaultAudioFormat.OGG_OPUS,
                            modifier = Modifier.weight(1f),
                        )
                        BlueprintButton(
                            label = "[WAV 16KHZ]",
                            onClick = {
                                onUpdateVaultSettings(
                                    preferences.vaultEnabled,
                                    preferences.vaultRetentionTtl,
                                    preferences.vaultMaxStorageGb,
                                    VaultAudioFormat.WAV_PCM16,
                                )
                            },
                            enabled = proUnlocked,
                            selected = preferences.vaultAudioFormat == VaultAudioFormat.WAV_PCM16,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        VaultRetentionTtl.entries.forEach { ttl ->
                            val label = ttl.days?.let { "${it}D" } ?: "UNLIM"
                            BlueprintButton(
                                label = label,
                                onClick = {
                                    onUpdateVaultSettings(
                                        preferences.vaultEnabled,
                                        ttl,
                                        preferences.vaultMaxStorageGb,
                                        preferences.vaultAudioFormat,
                                    )
                                },
                                enabled = proUnlocked,
                                selected = preferences.vaultRetentionTtl == ttl,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(1, 2, 8, 16).forEach { gbCap ->
                            BlueprintButton(
                                label = "${gbCap}GB CAP",
                                onClick = {
                                    onUpdateVaultSettings(
                                        preferences.vaultEnabled,
                                        preferences.vaultRetentionTtl,
                                        gbCap,
                                        preferences.vaultAudioFormat,
                                    )
                                },
                                enabled = proUnlocked,
                                selected = preferences.vaultMaxStorageGb == gbCap,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SectionHeaderRow(
    title: String,
    enabled: Boolean,
    proUnlocked: Boolean,
    toggleTag: String,
    onToggle: () -> Unit,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = typography.monoTitle,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.width(8.dp))
        BlueprintButton(
            label = if (enabled && proUnlocked) "[ACTIVE]" else "[OFF]",
            onClick = onToggle,
            enabled = proUnlocked,
            selected = enabled && proUnlocked,
            accentColor = if (enabled && proUnlocked) colors.okGreen else colors.signalBlue,
            testTag = toggleTag,
        )
    }
}

@Composable
private fun BlueprintMonospaceInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography
    val inputModifier = if (testTag != null) {
        Modifier.fillMaxWidth().testTag(testTag)
    } else {
        Modifier.fillMaxWidth()
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label.uppercase(Locale.US),
            style = typography.monoSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = typography.monoLabel.copy(
                color = if (enabled) colors.inkPrimary else colors.inkSecondary,
            ),
            cursorBrush = SolidColor(colors.signalBlue),
            modifier = inputModifier,
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surfaceMuted, BlueprintTheme.shape)
                        .border(
                            width = 1.dp,
                            color = if (value.isNotEmpty() && enabled) colors.signalBlue else colors.hairline,
                            shape = BlueprintTheme.shape,
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = typography.monoSmall.copy(color = colors.inkSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
        )
    }
}

@Composable
private fun DiagnosticActionStrip(
    buttonLabel: String,
    buttonTag: String,
    receiptTag: String,
    enabled: Boolean,
    receipt: RoutingDiagnosticReceipt,
    onRunTest: () -> Unit,
) {
    val colors = BlueprintTheme.colors
    val typography = BlueprintTheme.typography

    val badgeColor = when (receipt.status) {
        DiagnosticRunStatus.IDLE -> colors.inkSecondary
        DiagnosticRunStatus.RUNNING -> colors.signalBlue
        DiagnosticRunStatus.PASS -> colors.okGreen
        DiagnosticRunStatus.FAIL -> colors.activeSpeech
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BlueprintButton(
            label = if (receipt.status == DiagnosticRunStatus.RUNNING) "[TESTING...]" else buttonLabel,
            onClick = onRunTest,
            enabled = enabled,
            accentColor = colors.signalBlue,
            modifier = Modifier.fillMaxWidth(),
            testTag = buttonTag,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surfaceMuted, BlueprintTheme.shape)
                .border(1.dp, colors.hairline, BlueprintTheme.shape)
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .testTag(receiptTag),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BlueprintStatusBadge(
                label = receipt.status.name,
                accentColor = badgeColor,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (receipt.latencyMs > 0L) {
                    "${receipt.latencyMs}ms // ${receipt.summary}"
                } else {
                    receipt.summary
                },
                style = typography.monoSmall.copy(
                    fontWeight = FontWeight.Medium,
                    color = if (receipt.status == DiagnosticRunStatus.IDLE) {
                        colors.inkSecondary
                    } else {
                        colors.inkPrimary
                    },
                ),
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
