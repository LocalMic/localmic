package org.localmic.app.billing

import android.app.Activity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ProFeature {
    RAW_AUDIO_VAULT,
    MARKDOWN_SAF_APPEND,
    OUTBOX_WEBHOOKS,
    PREFIX_COMMAND_ROUTER,
    SMART_AUTOMATION,
}

enum class ProPlanSku(
    val skuId: String,
    val defaultPriceLabel: String,
    val isSubscription: Boolean,
) {
    MONTHLY(
        skuId = "localmic_pro_monthly",
        defaultPriceLabel = "$4.99/MO",
        isSubscription = true,
    ),
    ANNUAL(
        skuId = "localmic_pro_annual",
        defaultPriceLabel = "$39/YR",
        isSubscription = true,
    ),
    LIFETIME(
        skuId = "localmic_pro_lifetime",
        defaultPriceLabel = "$59 LIFETIME",
        isSubscription = false,
    ),
    ;

    companion object {
        fun fromSkuId(skuId: String): ProPlanSku? = entries.firstOrNull { it.skuId == skuId }
    }
}

data class ProPlanOffer(
    val plan: ProPlanSku,
    val skuId: String,
    val formattedPrice: String,
    val isStoreProductLoaded: Boolean = false,
)

enum class BillingActionStatus {
    IDLE,
    CONNECTING,
    PURCHASING,
    RESTORING,
    SUCCESS,
    CANCELED,
    UNAVAILABLE,
    ERROR,
}

data class EntitlementState(
    val isProUnlocked: Boolean,
    val distributionChannel: String,
    val activeSku: String? = null,
    val availablePlans: List<ProPlanOffer> = ProPlanSku.entries.map {
        ProPlanOffer(
            plan = it,
            skuId = it.skuId,
            formattedPrice = it.defaultPriceLabel,
            isStoreProductLoaded = false,
        )
    },
    val billingStatus: BillingActionStatus = BillingActionStatus.IDLE,
    val statusMessage: String? = null,
)

interface EntitlementRepository {
    val entitlementState: StateFlow<EntitlementState>

    fun hasFeature(feature: ProFeature): Boolean

    suspend fun refreshEntitlements()

    suspend fun purchasePlan(
        activity: Activity,
        plan: ProPlanSku,
    ): Boolean = entitlementState.value.isProUnlocked

    suspend fun restorePurchases(): Boolean {
        refreshEntitlements()
        return entitlementState.value.isProUnlocked
    }

    fun close() {}
}

/**
 * Deterministic, flavor-neutral in-memory [EntitlementRepository] with zero SDK or network
 * dependencies, used for unit/instrumentation tests across both `oss` and `play` source sets.
 */
class StaticEntitlementRepository(
    isProUnlocked: Boolean,
    distributionChannel: String = "TEST",
) : EntitlementRepository {

    private val _entitlementState = MutableStateFlow(
        EntitlementState(
            isProUnlocked = isProUnlocked,
            distributionChannel = distributionChannel,
            activeSku = if (isProUnlocked) "static_pro_unlocked" else null,
            billingStatus = BillingActionStatus.IDLE,
        )
    )
    override val entitlementState: StateFlow<EntitlementState> = _entitlementState.asStateFlow()

    override fun hasFeature(feature: ProFeature): Boolean = _entitlementState.value.isProUnlocked

    override suspend fun refreshEntitlements() = Unit
}
