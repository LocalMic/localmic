package org.localmic.app.billing

import android.app.Activity
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 100% FOSS entitlement implementation strictly isolated to `src/oss`.
 * Zero Google Play Billing or proprietary network dependencies.
 */
class OssEntitlementRepository(
    unlockedByDefault: Boolean = true,
) : EntitlementRepository {

    private val _entitlementState = MutableStateFlow(
        EntitlementState(
            isProUnlocked = unlockedByDefault,
            distributionChannel = "OSS",
            activeSku = if (unlockedByDefault) ACTIVE_SKU_OSS else null,
            billingStatus = BillingActionStatus.IDLE,
            statusMessage = if (unlockedByDefault) "FOSS BUILD // ALL PRO FEATURES UNLOCKED" else null,
        )
    )
    override val entitlementState: StateFlow<EntitlementState> = _entitlementState.asStateFlow()

    override fun hasFeature(feature: ProFeature): Boolean {
        return _entitlementState.value.isProUnlocked
    }

    override suspend fun refreshEntitlements() {
        // Pure FOSS build has zero network or Play Store billing checks.
    }

    override suspend fun purchasePlan(
        activity: Activity,
        plan: ProPlanSku,
    ): Boolean {
        // Pure FOSS build: zero billing client or network calls.
        return _entitlementState.value.isProUnlocked
    }

    override suspend fun restorePurchases(): Boolean {
        // Pure FOSS build: zero billing client or network calls.
        return _entitlementState.value.isProUnlocked
    }

    companion object {
        const val ACTIVE_SKU_OSS = "oss_foss_unlocked"
    }
}

fun createPlatformEntitlementRepository(
    @Suppress("UNUSED_PARAMETER") context: Context,
): EntitlementRepository = OssEntitlementRepository(unlockedByDefault = true)
