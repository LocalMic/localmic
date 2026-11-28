package org.localmic.app.billing

import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryPurchasesAsync
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PlayBillingEntitlementRepository(
    context: Context,
) : EntitlementRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionMutex = Mutex()

    private val _entitlementState = MutableStateFlow(
        EntitlementState(
            isProUnlocked = false,
            distributionChannel = "PLAY",
            activeSku = null,
        )
    )
    override val entitlementState: StateFlow<EntitlementState> = _entitlementState.asStateFlow()

    private val purchasesUpdatedListener = PurchasesUpdatedListener { billingResult, purchases ->
        if (billingResult.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            scope.launch {
                processPurchases(purchases)
            }
        }
    }

    private val billingClient: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener(purchasesUpdatedListener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build()
        )
        .build()

    override fun hasFeature(feature: ProFeature): Boolean {
        return _entitlementState.value.isProUnlocked
    }

    override suspend fun refreshEntitlements() {
        if (!ensureConnected()) return
        val subsParams = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        val inAppParams = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()

        val subsResult = billingClient.queryPurchasesAsync(subsParams)
        val inAppResult = billingClient.queryPurchasesAsync(inAppParams)

        val combined = buildList {
            if (subsResult.billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                addAll(subsResult.purchasesList)
            }
            if (inAppResult.billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                addAll(inAppResult.purchasesList)
            }
        }
        processPurchases(combined)
    }

    private suspend fun ensureConnected(): Boolean = connectionMutex.withLock {
        if (billingClient.isReady) return@withLock true
        suspendCancellableCoroutine { continuation ->
            billingClient.startConnection(
                object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) {
                        if (continuation.isActive) {
                            continuation.resume(
                                result.responseCode == BillingClient.BillingResponseCode.OK
                            )
                        }
                    }

                    override fun onBillingServiceDisconnected() {
                        if (continuation.isActive) {
                            continuation.resume(false)
                        }
                    }
                }
            )
        }
    }

    private suspend fun processPurchases(purchases: List<Purchase>) {
        val validPurchase = purchases.firstOrNull { purchase ->
            purchase.purchaseState == Purchase.PurchaseState.PURCHASED &&
                purchase.products.any { it in SUPPORTED_PRO_SKUS }
        }
        if (validPurchase != null && !validPurchase.isAcknowledged) {
            val ackParams = AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(validPurchase.purchaseToken)
                .build()
            billingClient.acknowledgePurchase(ackParams)
        }
        _entitlementState.value = EntitlementState(
            isProUnlocked = validPurchase != null,
            distributionChannel = "PLAY",
            activeSku = validPurchase?.products?.firstOrNull { it in SUPPORTED_PRO_SKUS },
        )
    }

    override fun close() {
        scope.cancel()
        if (billingClient.isReady) {
            billingClient.endConnection()
        }
    }

    companion object {
        const val SKU_PRO_MONTHLY = "localmic_pro_monthly"
        const val SKU_PRO_ANNUAL = "localmic_pro_annual"
        const val SKU_PRO_LIFETIME = "localmic_pro_lifetime"

        val SUPPORTED_PRO_SKUS = setOf(
            SKU_PRO_MONTHLY,
            SKU_PRO_ANNUAL,
            SKU_PRO_LIFETIME,
        )
    }
}

fun createPlatformEntitlementRepository(context: Context): EntitlementRepository =
    PlayBillingEntitlementRepository(context)
