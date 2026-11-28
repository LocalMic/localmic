package org.localmic.app.billing

import kotlinx.coroutines.flow.StateFlow

enum class ProFeature {
    RAW_AUDIO_VAULT,
    MARKDOWN_SAF_APPEND,
    OUTBOX_WEBHOOKS,
    PREFIX_COMMAND_ROUTER,
    SMART_AUTOMATION,
}

data class EntitlementState(
    val isProUnlocked: Boolean,
    val distributionChannel: String,
    val activeSku: String? = null,
)

interface EntitlementRepository {
    val entitlementState: StateFlow<EntitlementState>

    fun hasFeature(feature: ProFeature): Boolean

    suspend fun refreshEntitlements()

    fun close() {}
}
