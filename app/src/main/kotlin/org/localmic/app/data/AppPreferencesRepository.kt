package org.localmic.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.localmic.app.asr.CaptureMode
import org.localmic.app.asr.ModelManager
import org.localmic.app.asr.RemoteWhisperTranscriber
import org.localmic.app.audio.MicSourcePolicy
import org.localmic.app.audio.SileroVadProcessor
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionPolicy
import org.localmic.app.audio.VaultRetentionTtl
import org.localmic.app.routing.PrefixCommandParser
import org.localmic.app.routing.PrefixRouteRule

enum class BlueprintThemeMode {
    DARK,
    LIGHT,
    SYSTEM,
}

data class AppPreferences(
    val onboardingCompleted: Boolean = false,
    val recordingConsentAccepted: Boolean = false,
    val captureMode: CaptureMode = CaptureMode.PERFORMANCE,
    val activeModelId: String = ModelManager.MODEL_MOONSHINE_TINY_EN,
    val vadThreshold: Float = SileroVadProcessor.DEFAULT_SPEECH_THRESHOLD,
    val micSourcePolicy: MicSourcePolicy = MicSourcePolicy.SMART_AUTO,
    val themeMode: BlueprintThemeMode = BlueprintThemeMode.DARK,
    val vaultEnabled: Boolean = true,
    val vaultRetentionTtl: VaultRetentionTtl = VaultRetentionTtl.DAYS_30,
    val vaultMaxStorageGb: Int = 2,
    val vaultAudioFormat: VaultAudioFormat = VaultAudioFormat.OGG_OPUS,
    val autoEcoBelow25Percent: Boolean = true,
    val bluetoothConnectPromptEnabled: Boolean = true,
    // Phase 4: Markdown SAF Sync, Outbox Webhooks, Remote Whisper ASR & Prefix Router
    val markdownSyncEnabled: Boolean = false,
    val markdownTreeUri: String = "",
    val markdownIncludeAudioLink: Boolean = false,
    val webhookEnabled: Boolean = false,
    val webhookUrl: String = "",
    val webhookAuthToken: String = "",
    val webhookIncludeAudio: Boolean = false,
    val remoteAsrEnabled: Boolean = false,
    val remoteAsrUrl: String = "",
    val remoteAsrModel: String = RemoteWhisperTranscriber.DEFAULT_REMOTE_MODEL,
    val remoteAsrApiKey: String = "",
    val prefixRoutingEnabled: Boolean = true,
    val prefixRulesJson: String = "",
    val broadcastTranscriptReadyEnabled: Boolean = false,
    val broadcastTargetPackage: String = "",
) {
    fun toVaultRetentionPolicy(): VaultRetentionPolicy {
        return VaultRetentionPolicy(
            ttl = vaultRetentionTtl,
            maxStorageBytes = vaultMaxStorageGb.coerceAtLeast(1).toLong() * VaultRetentionPolicy.BYTES_PER_GB,
            preferredFormat = vaultAudioFormat,
        )
    }

    fun resolvedPrefixRules(): List<PrefixRouteRule> {
        return PrefixCommandParser.decodeRulesOrDefault(prefixRulesJson)
    }
}

class AppPreferencesRepository(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val storeFile: File = File(context.applicationContext.filesDir, DATASTORE_RELATIVE_PATH),
) {
    private val ioScope = CoroutineScope(scope.coroutineContext + Dispatchers.IO)

    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        scope = ioScope,
        produceFile = {
            storeFile.parentFile?.mkdirs()
            storeFile
        },
    )

    private val _state = MutableStateFlow(AppPreferences())
    val state: StateFlow<AppPreferences> = _state.asStateFlow()

    val preferences: Flow<AppPreferences> = dataStore.data
        .catch { err ->
            if (err is IOException) {
                emit(emptyPreferences())
            } else {
                throw err
            }
        }
        .map { prefs -> prefs.toAppPreferences() }

    init {
        scope.launch {
            preferences.collect { latest ->
                _state.value = latest
            }
        }
    }

    fun currentPreferences(): AppPreferences = _state.value

    suspend fun completeOnboarding(consentAccepted: Boolean = true) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_ONBOARDING_COMPLETED] = true
            prefs[KEY_RECORDING_CONSENT_ACCEPTED] = consentAccepted
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setRecordingConsentAccepted(accepted: Boolean) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_RECORDING_CONSENT_ACCEPTED] = accepted
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setCaptureMode(mode: CaptureMode) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_CAPTURE_MODE] = mode.name
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setActiveModelId(modelId: String) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_ACTIVE_MODEL_ID] = modelId
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setVadThreshold(threshold: Float) {
        val clamped = threshold.coerceIn(MIN_VAD_THRESHOLD, MAX_VAD_THRESHOLD)
        val updated = dataStore.edit { prefs ->
            prefs[KEY_VAD_THRESHOLD] = clamped
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setMicSourcePolicy(policy: MicSourcePolicy) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_MIC_SOURCE_POLICY] = policy.name
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setThemeMode(themeMode: BlueprintThemeMode) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = themeMode.name
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setAutoEcoBelow25Percent(enabled: Boolean) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_AUTO_ECO_BELOW_25] = enabled
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setBluetoothConnectPromptEnabled(enabled: Boolean) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_BLUETOOTH_PROMPT_ENABLED] = enabled
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setVaultSettings(
        vaultEnabled: Boolean = _state.value.vaultEnabled,
        retentionTtl: VaultRetentionTtl = _state.value.vaultRetentionTtl,
        maxStorageGb: Int = _state.value.vaultMaxStorageGb,
        audioFormat: VaultAudioFormat = _state.value.vaultAudioFormat,
    ) {
        val clampedGb = maxStorageGb.coerceIn(1, MAX_VAULT_GB_CAP)
        val updated = dataStore.edit { prefs ->
            prefs[KEY_VAULT_ENABLED] = vaultEnabled
            prefs[KEY_VAULT_RETENTION_TTL] = retentionTtl.name
            prefs[KEY_VAULT_MAX_STORAGE_GB] = clampedGb
            prefs[KEY_VAULT_AUDIO_FORMAT] = audioFormat.name
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setMarkdownSettings(
        enabled: Boolean = _state.value.markdownSyncEnabled,
        treeUri: String = _state.value.markdownTreeUri,
        includeAudioLink: Boolean = _state.value.markdownIncludeAudioLink,
    ) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_MARKDOWN_SYNC_ENABLED] = enabled
            prefs[KEY_MARKDOWN_TREE_URI] = treeUri.trim()
            prefs[KEY_MARKDOWN_INCLUDE_AUDIO_LINK] = includeAudioLink
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setWebhookSettings(
        enabled: Boolean = _state.value.webhookEnabled,
        url: String = _state.value.webhookUrl,
        authToken: String = _state.value.webhookAuthToken,
        includeAudio: Boolean = _state.value.webhookIncludeAudio,
    ) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_WEBHOOK_ENABLED] = enabled
            prefs[KEY_WEBHOOK_URL] = url.trim()
            prefs[KEY_WEBHOOK_AUTH_TOKEN] = authToken.trim()
            prefs[KEY_WEBHOOK_INCLUDE_AUDIO] = includeAudio
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setRemoteAsrSettings(
        enabled: Boolean = _state.value.remoteAsrEnabled,
        url: String = _state.value.remoteAsrUrl,
        model: String = _state.value.remoteAsrModel,
        apiKey: String = _state.value.remoteAsrApiKey,
    ) {
        val cleanModel = model.trim().ifEmpty { RemoteWhisperTranscriber.DEFAULT_REMOTE_MODEL }
        val updated = dataStore.edit { prefs ->
            prefs[KEY_REMOTE_ASR_ENABLED] = enabled
            prefs[KEY_REMOTE_ASR_URL] = url.trim()
            prefs[KEY_REMOTE_ASR_MODEL] = cleanModel
            prefs[KEY_REMOTE_ASR_API_KEY] = apiKey.trim()
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setPrefixRoutingSettings(
        enabled: Boolean = _state.value.prefixRoutingEnabled,
        rules: List<PrefixRouteRule>? = null,
    ) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_PREFIX_ROUTING_ENABLED] = enabled
            if (rules != null) {
                prefs[KEY_PREFIX_RULES_JSON] = PrefixCommandParser.encodeRules(rules)
            }
        }
        _state.value = updated.toAppPreferences()
    }

    suspend fun setBroadcastSettings(
        enabled: Boolean = _state.value.broadcastTranscriptReadyEnabled,
        targetPackage: String = _state.value.broadcastTargetPackage,
    ) {
        val updated = dataStore.edit { prefs ->
            prefs[KEY_BROADCAST_TRANSCRIPT_READY_ENABLED] = enabled
            prefs[KEY_BROADCAST_TARGET_PACKAGE] = targetPackage.trim()
        }
        _state.value = updated.toAppPreferences()
    }

    private fun Preferences.toAppPreferences(): AppPreferences {
        val mode = this[KEY_CAPTURE_MODE]
            ?.let { raw -> CaptureMode.entries.firstOrNull { it.name == raw } }
            ?: CaptureMode.PERFORMANCE

        val micPolicy = this[KEY_MIC_SOURCE_POLICY]
            ?.let { raw -> MicSourcePolicy.entries.firstOrNull { it.name == raw } }
            ?: MicSourcePolicy.SMART_AUTO

        val theme = this[KEY_THEME_MODE]
            ?.let { raw -> BlueprintThemeMode.entries.firstOrNull { it.name == raw } }
            ?: BlueprintThemeMode.DARK

        val ttl = this[KEY_VAULT_RETENTION_TTL]
            ?.let { raw -> VaultRetentionTtl.entries.firstOrNull { it.name == raw } }
            ?: VaultRetentionTtl.DAYS_30

        val format = this[KEY_VAULT_AUDIO_FORMAT]
            ?.let { raw -> VaultAudioFormat.entries.firstOrNull { it.name == raw } }
            ?: VaultAudioFormat.OGG_OPUS

        return AppPreferences(
            onboardingCompleted = this[KEY_ONBOARDING_COMPLETED] ?: false,
            recordingConsentAccepted = this[KEY_RECORDING_CONSENT_ACCEPTED] ?: false,
            captureMode = mode,
            activeModelId = this[KEY_ACTIVE_MODEL_ID] ?: ModelManager.MODEL_MOONSHINE_TINY_EN,
            vadThreshold = (this[KEY_VAD_THRESHOLD] ?: SileroVadProcessor.DEFAULT_SPEECH_THRESHOLD)
                .coerceIn(MIN_VAD_THRESHOLD, MAX_VAD_THRESHOLD),
            micSourcePolicy = micPolicy,
            themeMode = theme,
            vaultEnabled = this[KEY_VAULT_ENABLED] ?: true,
            vaultRetentionTtl = ttl,
            vaultMaxStorageGb = (this[KEY_VAULT_MAX_STORAGE_GB] ?: 2).coerceIn(1, MAX_VAULT_GB_CAP),
            vaultAudioFormat = format,
            autoEcoBelow25Percent = this[KEY_AUTO_ECO_BELOW_25] ?: true,
            bluetoothConnectPromptEnabled = this[KEY_BLUETOOTH_PROMPT_ENABLED] ?: true,
            markdownSyncEnabled = this[KEY_MARKDOWN_SYNC_ENABLED] ?: false,
            markdownTreeUri = this[KEY_MARKDOWN_TREE_URI] ?: "",
            markdownIncludeAudioLink = this[KEY_MARKDOWN_INCLUDE_AUDIO_LINK] ?: false,
            webhookEnabled = this[KEY_WEBHOOK_ENABLED] ?: false,
            webhookUrl = this[KEY_WEBHOOK_URL] ?: "",
            webhookAuthToken = this[KEY_WEBHOOK_AUTH_TOKEN] ?: "",
            webhookIncludeAudio = this[KEY_WEBHOOK_INCLUDE_AUDIO] ?: false,
            remoteAsrEnabled = this[KEY_REMOTE_ASR_ENABLED] ?: false,
            remoteAsrUrl = this[KEY_REMOTE_ASR_URL] ?: "",
            remoteAsrModel = this[KEY_REMOTE_ASR_MODEL] ?: RemoteWhisperTranscriber.DEFAULT_REMOTE_MODEL,
            remoteAsrApiKey = this[KEY_REMOTE_ASR_API_KEY] ?: "",
            prefixRoutingEnabled = this[KEY_PREFIX_ROUTING_ENABLED] ?: true,
            prefixRulesJson = this[KEY_PREFIX_RULES_JSON] ?: "",
            broadcastTranscriptReadyEnabled = this[KEY_BROADCAST_TRANSCRIPT_READY_ENABLED] ?: false,
            broadcastTargetPackage = this[KEY_BROADCAST_TARGET_PACKAGE] ?: "",
        )
    }

    companion object {
        const val DATASTORE_RELATIVE_PATH = "datastore/localmic_prefs.preferences_pb"
        const val MIN_VAD_THRESHOLD = 0.10f
        const val MAX_VAD_THRESHOLD = 0.95f
        const val MAX_VAULT_GB_CAP = 64

        private val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        private val KEY_RECORDING_CONSENT_ACCEPTED = booleanPreferencesKey("recording_consent_accepted")
        private val KEY_CAPTURE_MODE = stringPreferencesKey("capture_mode")
        private val KEY_ACTIVE_MODEL_ID = stringPreferencesKey("active_model_id")
        private val KEY_VAD_THRESHOLD = floatPreferencesKey("vad_threshold")
        private val KEY_MIC_SOURCE_POLICY = stringPreferencesKey("mic_source_policy")
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_VAULT_ENABLED = booleanPreferencesKey("vault_enabled")
        private val KEY_VAULT_RETENTION_TTL = stringPreferencesKey("vault_retention_ttl")
        private val KEY_VAULT_MAX_STORAGE_GB = intPreferencesKey("vault_max_storage_gb")
        private val KEY_VAULT_AUDIO_FORMAT = stringPreferencesKey("vault_audio_format")
        private val KEY_AUTO_ECO_BELOW_25 = booleanPreferencesKey("auto_eco_below_25_percent")
        private val KEY_BLUETOOTH_PROMPT_ENABLED = booleanPreferencesKey("bluetooth_connect_prompt_enabled")

        private val KEY_MARKDOWN_SYNC_ENABLED = booleanPreferencesKey("markdown_sync_enabled")
        private val KEY_MARKDOWN_TREE_URI = stringPreferencesKey("markdown_tree_uri")
        private val KEY_MARKDOWN_INCLUDE_AUDIO_LINK = booleanPreferencesKey("markdown_include_audio_link")
        private val KEY_WEBHOOK_ENABLED = booleanPreferencesKey("webhook_enabled")
        private val KEY_WEBHOOK_URL = stringPreferencesKey("webhook_url")
        private val KEY_WEBHOOK_AUTH_TOKEN = stringPreferencesKey("webhook_auth_token")
        private val KEY_WEBHOOK_INCLUDE_AUDIO = booleanPreferencesKey("webhook_include_audio")
        private val KEY_REMOTE_ASR_ENABLED = booleanPreferencesKey("remote_asr_enabled")
        private val KEY_REMOTE_ASR_URL = stringPreferencesKey("remote_asr_url")
        private val KEY_REMOTE_ASR_MODEL = stringPreferencesKey("remote_asr_model")
        private val KEY_REMOTE_ASR_API_KEY = stringPreferencesKey("remote_asr_api_key")
        private val KEY_PREFIX_ROUTING_ENABLED = booleanPreferencesKey("prefix_routing_enabled")
        private val KEY_PREFIX_RULES_JSON = stringPreferencesKey("prefix_rules_json")
        private val KEY_BROADCAST_TRANSCRIPT_READY_ENABLED = booleanPreferencesKey("broadcast_transcript_ready_enabled")
        private val KEY_BROADCAST_TARGET_PACKAGE = stringPreferencesKey("broadcast_target_package")
    }
}
