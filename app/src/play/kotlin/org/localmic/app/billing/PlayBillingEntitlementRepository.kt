package org.localmic.app.billing

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class StoreCatalogOffer(
    val skuId: String,
    val formattedPrice: String,
    val isSubscription: Boolean,
)

internal data class StorePurchaseRecord(
    val products: List<String>,
    val purchaseToken: String,
    val isPurchased: Boolean,
    val isPending: Boolean,
    val isAcknowledged: Boolean,
)

internal data class StorePurchasesSnapshot(
    val responseOk: Boolean,
    val records: List<StorePurchaseRecord>,
)

internal enum class LaunchBillingOutcome {
    LAUNCHED,
    USER_CANCELED,
    ITEM_ALREADY_OWNED,
    PRODUCT_UNAVAILABLE,
    BILLING_UNAVAILABLE,
    ERROR,
}

internal data class PurchaseUpdateEvent(
    val responseCode: Int,
    val debugMessage: String,
    val records: List<StorePurchaseRecord>,
)

internal interface PlayBillingGateway {
    suspend fun connect(): Boolean

    suspend fun queryCatalogOffers(): List<StoreCatalogOffer>

    suspend fun queryActivePurchases(): StorePurchasesSnapshot

    suspend fun acknowledgePurchase(purchaseToken: String): Boolean

    suspend fun launchPurchaseFlow(activity: Activity, plan: ProPlanSku): LaunchBillingOutcome

    fun close()
}

internal class GooglePlayBillingGateway(
    context: Context,
    private val onPurchaseUpdateEvent: (PurchaseUpdateEvent) -> Unit,
) : PlayBillingGateway {

    private val connectionMutex = Mutex()
    private val cachedProductDetails = ConcurrentHashMap<String, ProductDetails>()

    private val purchasesUpdatedListener = PurchasesUpdatedListener { billingResult, purchases ->
        val mapped = purchases.orEmpty().map { it.toStorePurchaseRecord() }
        onPurchaseUpdateEvent(
            PurchaseUpdateEvent(
                responseCode = billingResult.responseCode,
                debugMessage = billingResult.debugMessage.orEmpty(),
                records = mapped,
            )
        )
    }

    private val billingClient: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener(purchasesUpdatedListener)
        .enableAutoServiceReconnection()
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build()
        )
        .build()

    override suspend fun connect(): Boolean = connectionMutex.withLock {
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

    override suspend fun queryCatalogOffers(): List<StoreCatalogOffer> {
        if (!connect()) return emptyList()

        val subsProducts = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PlayBillingEntitlementRepository.SKU_PRO_MONTHLY)
                .setProductType(BillingClient.ProductType.SUBS)
                .build(),
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PlayBillingEntitlementRepository.SKU_PRO_ANNUAL)
                .setProductType(BillingClient.ProductType.SUBS)
                .build(),
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PlayBillingEntitlementRepository.SKU_PRO_SUB)
                .setProductType(BillingClient.ProductType.SUBS)
                .build(),
        )
        val subsParams = QueryProductDetailsParams.newBuilder()
            .setProductList(subsProducts)
            .build()

        val inAppProducts = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PlayBillingEntitlementRepository.SKU_PRO_LIFETIME)
                .setProductType(BillingClient.ProductType.INAPP)
                .build(),
        )
        val inAppParams = QueryProductDetailsParams.newBuilder()
            .setProductList(inAppProducts)
            .build()

        val subsResult = billingClient.queryProductDetails(subsParams)
        val inAppResult = billingClient.queryProductDetails(inAppParams)

        val offers = ArrayList<StoreCatalogOffer>(4)
        if (subsResult.billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
            for (details in subsResult.productDetailsList.orEmpty()) {
                cachedProductDetails[details.productId] = details
                if (details.productId == PlayBillingEntitlementRepository.SKU_PRO_SUB) {
                    details.extractBasePlanPrice(PlayBillingEntitlementRepository.BASE_PLAN_MONTHLY)?.let { price ->
                        offers += StoreCatalogOffer(
                            skuId = PlayBillingEntitlementRepository.SKU_PRO_MONTHLY,
                            formattedPrice = price,
                            isSubscription = true,
                        )
                    }
                    details.extractBasePlanPrice(PlayBillingEntitlementRepository.BASE_PLAN_ANNUAL)?.let { price ->
                        offers += StoreCatalogOffer(
                            skuId = PlayBillingEntitlementRepository.SKU_PRO_ANNUAL,
                            formattedPrice = price,
                            isSubscription = true,
                        )
                    }
                } else {
                    val price = details.extractFormattedPrice(isSubscription = true) ?: continue
                    offers += StoreCatalogOffer(
                        skuId = details.productId,
                        formattedPrice = price,
                        isSubscription = true,
                    )
                }
            }
        }
        if (inAppResult.billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
            for (details in inAppResult.productDetailsList.orEmpty()) {
                cachedProductDetails[details.productId] = details
                val price = details.extractFormattedPrice(isSubscription = false) ?: continue
                offers += StoreCatalogOffer(
                    skuId = details.productId,
                    formattedPrice = price,
                    isSubscription = false,
                )
            }
        }
        return offers
    }

    override suspend fun queryActivePurchases(): StorePurchasesSnapshot {
        if (!connect()) {
            return StorePurchasesSnapshot(responseOk = false, records = emptyList())
        }
        val subsParams = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        val inAppParams = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()

        val subsResult = billingClient.queryPurchasesAsync(subsParams)
        val inAppResult = billingClient.queryPurchasesAsync(inAppParams)

        val subsOk = subsResult.billingResult.responseCode == BillingClient.BillingResponseCode.OK
        val inAppOk = inAppResult.billingResult.responseCode == BillingClient.BillingResponseCode.OK
        if (!subsOk && !inAppOk) {
            return StorePurchasesSnapshot(responseOk = false, records = emptyList())
        }

        val combined = buildList {
            if (subsOk) {
                addAll(subsResult.purchasesList.map { it.toStorePurchaseRecord() })
            }
            if (inAppOk) {
                addAll(inAppResult.purchasesList.map { it.toStorePurchaseRecord() })
            }
        }
        return StorePurchasesSnapshot(responseOk = true, records = combined)
    }

    override suspend fun acknowledgePurchase(purchaseToken: String): Boolean {
        if (!connect()) return false
        val ackParams = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchaseToken)
            .build()
        val result = billingClient.acknowledgePurchase(ackParams)
        return result.responseCode == BillingClient.BillingResponseCode.OK
    }

    override suspend fun launchPurchaseFlow(
        activity: Activity,
        plan: ProPlanSku,
    ): LaunchBillingOutcome {
        if (!connect()) return LaunchBillingOutcome.BILLING_UNAVAILABLE

        var details = cachedProductDetails[plan.skuId]
            ?: if (plan.isSubscription) cachedProductDetails[PlayBillingEntitlementRepository.SKU_PRO_SUB] else null
        if (details == null) {
            queryCatalogOffers()
            details = cachedProductDetails[plan.skuId]
                ?: if (plan.isSubscription) cachedProductDetails[PlayBillingEntitlementRepository.SKU_PRO_SUB] else null
        }
        if (details == null) {
            return LaunchBillingOutcome.PRODUCT_UNAVAILABLE
        }

        val productDetailsParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)

        if (plan.isSubscription) {
            val preferredBasePlanId = when (plan) {
                ProPlanSku.MONTHLY -> PlayBillingEntitlementRepository.BASE_PLAN_MONTHLY
                ProPlanSku.ANNUAL -> PlayBillingEntitlementRepository.BASE_PLAN_ANNUAL
                ProPlanSku.LIFETIME -> null
            }
            val selectedOffer = details.subscriptionOfferDetails
                ?.firstOrNull { preferredBasePlanId != null && it.basePlanId == preferredBasePlanId && it.offerId == null }
                ?: details.subscriptionOfferDetails
                    ?.firstOrNull { preferredBasePlanId != null && it.basePlanId == preferredBasePlanId }
                ?: details.subscriptionOfferDetails
                    ?.firstOrNull { it.offerId == null }
                ?: details.subscriptionOfferDetails?.firstOrNull()
                ?: return LaunchBillingOutcome.PRODUCT_UNAVAILABLE
            productDetailsParamsBuilder.setOfferToken(selectedOffer.offerToken)
        } else {
            val oneTimeOffer = details.oneTimePurchaseOfferDetails
            val token = oneTimeOffer?.offerToken
            if (!token.isNullOrEmpty()) {
                productDetailsParamsBuilder.setOfferToken(token)
            }
        }

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productDetailsParamsBuilder.build()))
            .build()

        val launchResult = billingClient.launchBillingFlow(activity, flowParams)
        return when (launchResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> LaunchBillingOutcome.LAUNCHED
            BillingClient.BillingResponseCode.USER_CANCELED -> LaunchBillingOutcome.USER_CANCELED
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> LaunchBillingOutcome.ITEM_ALREADY_OWNED
            BillingClient.BillingResponseCode.ITEM_UNAVAILABLE -> LaunchBillingOutcome.PRODUCT_UNAVAILABLE
            BillingClient.BillingResponseCode.BILLING_UNAVAILABLE,
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
            -> LaunchBillingOutcome.BILLING_UNAVAILABLE
            else -> LaunchBillingOutcome.ERROR
        }
    }

    override fun close() {
        cachedProductDetails.clear()
        if (billingClient.isReady) {
            billingClient.endConnection()
        }
    }

    private fun Purchase.toStorePurchaseRecord(): StorePurchaseRecord {
        return StorePurchaseRecord(
            products = products.orEmpty(),
            purchaseToken = purchaseToken,
            isPurchased = purchaseState == Purchase.PurchaseState.PURCHASED,
            isPending = purchaseState == Purchase.PurchaseState.PENDING,
            isAcknowledged = isAcknowledged,
        )
    }

    private fun ProductDetails.extractFormattedPrice(isSubscription: Boolean): String? {
        return if (isSubscription) {
            val baseOffer = subscriptionOfferDetails
                ?.firstOrNull { it.offerId == null }
                ?: subscriptionOfferDetails?.firstOrNull()
            baseOffer?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice
        } else {
            oneTimePurchaseOfferDetails?.formattedPrice
        }
    }

    private fun ProductDetails.extractBasePlanPrice(basePlanId: String): String? {
        val baseOffer = subscriptionOfferDetails
            ?.firstOrNull { it.basePlanId == basePlanId && it.offerId == null }
            ?: subscriptionOfferDetails?.firstOrNull { it.basePlanId == basePlanId }
        return baseOffer?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice
    }
}

class PlayBillingEntitlementRepository internal constructor(
    private val prefs: SharedPreferences,
    gatewayFactory: ((PurchaseUpdateEvent) -> Unit) -> PlayBillingGateway,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : EntitlementRepository {

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE,
        ),
        gatewayFactory = { listener ->
            GooglePlayBillingGateway(
                context = context.applicationContext,
                onPurchaseUpdateEvent = listener,
            )
        },
    )

    internal constructor(
        prefs: SharedPreferences,
        gateway: PlayBillingGateway,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        prefs = prefs,
        gatewayFactory = { gateway },
        scope = scope,
    )

    private val gateway: PlayBillingGateway = gatewayFactory { event ->
        handlePurchaseUpdateEvent(event)
    }

    private val _entitlementState = MutableStateFlow(loadInitialCachedState())
    override val entitlementState: StateFlow<EntitlementState> = _entitlementState.asStateFlow()

    override fun hasFeature(feature: ProFeature): Boolean {
        return _entitlementState.value.isProUnlocked
    }

    override suspend fun refreshEntitlements() {
        _entitlementState.update { it.copy(billingStatus = BillingActionStatus.CONNECTING) }
        val connected = gateway.connect()
        if (!connected) {
            // Preserve previously cached offline entitlement (Airplane Mode resilience)
            _entitlementState.update { current ->
                current.copy(
                    billingStatus = BillingActionStatus.UNAVAILABLE,
                    statusMessage = if (current.isProUnlocked) {
                        "OFFLINE CACHE // PRO ACTIVE"
                    } else {
                        "PLAY STORE OFFLINE"
                    },
                )
            }
            return
        }

        val catalogOffers = runCatching { gateway.queryCatalogOffers() }.getOrDefault(emptyList())
        if (catalogOffers.isNotEmpty()) {
            val mergedPlans = mergeCatalogPlans(catalogOffers)
            _entitlementState.update { it.copy(availablePlans = mergedPlans) }
        }

        val snapshot = gateway.queryActivePurchases()
        if (!snapshot.responseOk) {
            _entitlementState.update { current ->
                current.copy(
                    billingStatus = BillingActionStatus.UNAVAILABLE,
                    statusMessage = if (current.isProUnlocked) {
                        "OFFLINE CACHE // PRO ACTIVE"
                    } else {
                        "PURCHASE QUERY UNAVAILABLE"
                    },
                )
            }
            return
        }

        reconcileAuthoritativePurchases(snapshot.records, isRestoreFlow = false)
    }

    override suspend fun purchasePlan(
        activity: Activity,
        plan: ProPlanSku,
    ): Boolean {
        _entitlementState.update {
            it.copy(
                billingStatus = BillingActionStatus.PURCHASING,
                statusMessage = "LAUNCHING GOOGLE PLAY // ${plan.skuId}",
            )
        }
        val outcome = gateway.launchPurchaseFlow(activity, plan)
        return when (outcome) {
            LaunchBillingOutcome.LAUNCHED -> {
                // Google Play sheet is displayed (or synchronous fake listener already completed)
                _entitlementState.value.isProUnlocked
            }

            LaunchBillingOutcome.ITEM_ALREADY_OWNED -> {
                refreshEntitlements()
                _entitlementState.value.isProUnlocked
            }

            LaunchBillingOutcome.USER_CANCELED -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.CANCELED,
                        statusMessage = "PURCHASE CANCELED",
                    )
                }
                _entitlementState.value.isProUnlocked
            }

            LaunchBillingOutcome.PRODUCT_UNAVAILABLE -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.UNAVAILABLE,
                        statusMessage = "SKU UNAVAILABLE // ${plan.skuId}",
                    )
                }
                false
            }

            LaunchBillingOutcome.BILLING_UNAVAILABLE -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.UNAVAILABLE,
                        statusMessage = "GOOGLE PLAY BILLING UNAVAILABLE",
                    )
                }
                false
            }

            LaunchBillingOutcome.ERROR -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.ERROR,
                        statusMessage = "BILLING LAUNCH FAILED",
                    )
                }
                false
            }
        }
    }

    override suspend fun restorePurchases(): Boolean {
        _entitlementState.update {
            it.copy(
                billingStatus = BillingActionStatus.RESTORING,
                statusMessage = "QUERYING GOOGLE PLAY PURCHASES...",
            )
        }
        val connected = gateway.connect()
        if (!connected) {
            _entitlementState.update { current ->
                current.copy(
                    billingStatus = BillingActionStatus.UNAVAILABLE,
                    statusMessage = if (current.isProUnlocked) {
                        "OFFLINE CACHE // PRO ACTIVE"
                    } else {
                        "PLAY STORE OFFLINE"
                    },
                )
            }
            return _entitlementState.value.isProUnlocked
        }

        val catalogOffers = runCatching { gateway.queryCatalogOffers() }.getOrDefault(emptyList())
        if (catalogOffers.isNotEmpty()) {
            _entitlementState.update { it.copy(availablePlans = mergeCatalogPlans(catalogOffers)) }
        }

        val snapshot = gateway.queryActivePurchases()
        if (!snapshot.responseOk) {
            _entitlementState.update {
                it.copy(
                    billingStatus = BillingActionStatus.ERROR,
                    statusMessage = "RESTORE FAILED // PLAY STORE ERROR",
                )
            }
            return _entitlementState.value.isProUnlocked
        }

        reconcileAuthoritativePurchases(snapshot.records, isRestoreFlow = true)
        return _entitlementState.value.isProUnlocked
    }

    internal fun handlePurchaseUpdateEvent(event: PurchaseUpdateEvent) {
        when (event.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                scope.launch {
                    reconcileAuthoritativePurchases(event.records, isRestoreFlow = false)
                }
            }

            BillingClient.BillingResponseCode.USER_CANCELED -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.CANCELED,
                        statusMessage = "PURCHASE CANCELED",
                    )
                }
            }

            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                scope.launch { refreshEntitlements() }
            }

            BillingClient.BillingResponseCode.BILLING_UNAVAILABLE,
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.UNAVAILABLE,
                        statusMessage = "GOOGLE PLAY BILLING UNAVAILABLE",
                    )
                }
            }

            else -> {
                _entitlementState.update {
                    it.copy(
                        billingStatus = BillingActionStatus.ERROR,
                        statusMessage = event.debugMessage.ifBlank { "PURCHASE ERROR (${event.responseCode})" },
                    )
                }
            }
        }
    }

    private suspend fun reconcileAuthoritativePurchases(
        records: List<StorePurchaseRecord>,
        isRestoreFlow: Boolean,
    ) {
        val validPurchases = records.filter { record ->
            record.isPurchased && record.products.any { it in SUPPORTED_PRO_SKUS }
        }

        for (purchase in validPurchases) {
            if (!purchase.isAcknowledged && purchase.purchaseToken.isNotBlank()) {
                runCatching { gateway.acknowledgePurchase(purchase.purchaseToken) }
            }
        }

        val activePurchase = validPurchases.firstOrNull()
        val pendingPurchase = records.firstOrNull { record ->
            record.isPending && record.products.any { it in SUPPORTED_PRO_SKUS }
        }

        if (activePurchase != null) {
            val activeSku = selectPreferredSku(activePurchase.products)
            persistCachedEntitlement(unlocked = true, activeSku = activeSku)
            _entitlementState.update { current ->
                current.copy(
                    isProUnlocked = true,
                    activeSku = activeSku,
                    billingStatus = BillingActionStatus.SUCCESS,
                    statusMessage = "PRO UNLOCKED // ${activeSku ?: "VERIFIED"}",
                )
            }
            return
        }

        // Authoritative OK query with zero purchased entitlements revokes expired subscriptions
        persistCachedEntitlement(unlocked = false, activeSku = null)

        if (pendingPurchase != null) {
            val pendingSku = selectPreferredSku(pendingPurchase.products)
            _entitlementState.update { current ->
                current.copy(
                    isProUnlocked = false,
                    activeSku = null,
                    billingStatus = BillingActionStatus.PURCHASING,
                    statusMessage = "PURCHASE PENDING // ${pendingSku ?: "AWAITING CONFIRMATION"}",
                )
            }
        } else {
            _entitlementState.update { current ->
                current.copy(
                    isProUnlocked = false,
                    activeSku = null,
                    billingStatus = BillingActionStatus.IDLE,
                    statusMessage = if (isRestoreFlow) "NO ACTIVE PRO PURCHASES FOUND" else null,
                )
            }
        }
    }

    private fun mergeCatalogPlans(offers: List<StoreCatalogOffer>): List<ProPlanOffer> {
        val bySku = offers.associateBy { it.skuId }
        return ProPlanSku.entries.map { plan ->
            val storeOffer = bySku[plan.skuId]
            if (storeOffer != null) {
                val formatted = when (plan) {
                    ProPlanSku.MONTHLY -> "${storeOffer.formattedPrice}/MO"
                    ProPlanSku.ANNUAL -> "${storeOffer.formattedPrice}/YR"
                    ProPlanSku.LIFETIME -> "${storeOffer.formattedPrice} LIFETIME"
                }
                ProPlanOffer(
                    plan = plan,
                    skuId = plan.skuId,
                    formattedPrice = formatted,
                    isStoreProductLoaded = true,
                )
            } else {
                ProPlanOffer(
                    plan = plan,
                    skuId = plan.skuId,
                    formattedPrice = plan.defaultPriceLabel,
                    isStoreProductLoaded = false,
                )
            }
        }
    }

    private fun selectPreferredSku(products: List<String>): String? {
        return when {
            SKU_PRO_LIFETIME in products -> SKU_PRO_LIFETIME
            SKU_PRO_ANNUAL in products -> SKU_PRO_ANNUAL
            SKU_PRO_MONTHLY in products -> SKU_PRO_MONTHLY
            else -> products.firstOrNull { it in SUPPORTED_PRO_SKUS }
        }
    }

    private fun loadInitialCachedState(): EntitlementState {
        val cachedUnlocked = prefs.getBoolean(KEY_CACHED_PRO_UNLOCKED, false)
        val cachedSku = prefs.getString(KEY_CACHED_ACTIVE_SKU, null)?.takeIf { it in SUPPORTED_PRO_SKUS }
        return EntitlementState(
            isProUnlocked = cachedUnlocked,
            distributionChannel = "PLAY",
            activeSku = if (cachedUnlocked) cachedSku else null,
        )
    }

    private fun persistCachedEntitlement(unlocked: Boolean, activeSku: String?) {
        prefs.edit()
            .putBoolean(KEY_CACHED_PRO_UNLOCKED, unlocked)
            .apply {
                if (unlocked && activeSku != null) {
                    putString(KEY_CACHED_ACTIVE_SKU, activeSku)
                } else {
                    remove(KEY_CACHED_ACTIVE_SKU)
                }
            }
            .apply()
    }

    override fun close() {
        scope.cancel()
        gateway.close()
    }

    companion object {
        const val PREFS_NAME = "localmic_play_entitlement_cache"
        const val KEY_CACHED_PRO_UNLOCKED = "cached_pro_unlocked"
        const val KEY_CACHED_ACTIVE_SKU = "cached_active_sku"

        const val SKU_PRO_SUB = "localmic_pro_sub"
        const val BASE_PLAN_MONTHLY = "monthly-499"
        const val BASE_PLAN_ANNUAL = "annual-3900"
        const val SKU_PRO_MONTHLY = "localmic_pro_monthly"
        const val SKU_PRO_ANNUAL = "localmic_pro_annual"
        const val SKU_PRO_LIFETIME = "localmic_pro_lifetime"

        val SUPPORTED_PRO_SKUS = setOf(
            SKU_PRO_SUB,
            SKU_PRO_MONTHLY,
            SKU_PRO_ANNUAL,
            SKU_PRO_LIFETIME,
        )
    }
}

fun createPlatformEntitlementRepository(context: Context): EntitlementRepository =
    PlayBillingEntitlementRepository(context)
