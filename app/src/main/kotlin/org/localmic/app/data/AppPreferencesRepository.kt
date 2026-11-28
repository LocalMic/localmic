package org.localmic.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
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
import org.localmic.app.audio.MicSourcePolicy
import org.localmic.app.audio.SileroVadProcessor
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionPolicy
import org.localmic.app.audio.VaultRetentionTtl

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
) {
    fun toVaultRetentionPolicy(): VaultRetentionPolicy {
        return VaultRetentionPolicy(
            ttl = vaultRetentionTtl,
            maxStorageBytes = vaultMaxStorageGb.coerceAtLeast(1).toLong() * VaultRetentionPolicy.BYTES_PER_GB,
            preferredFormat = vaultAudioFormat,
        )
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
    }
}
