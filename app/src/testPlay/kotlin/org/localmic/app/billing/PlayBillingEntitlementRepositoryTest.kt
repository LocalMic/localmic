package org.localmic.app.billing

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.android.billingclient.api.BillingClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayBillingEntitlementRepositoryTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var activity: Activity

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("test_play_entitlement_cache", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        activity = Robolectric.buildActivity(Activity::class.java).get()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    @Test
    fun refreshEntitlements_hydratesStoreCatalogPrices_andUnlocksAndAcknowledgesPurchasedPlan() = runBlocking {
        val fakeGateway = FakePlayBillingGateway().apply {
            catalogOffers = listOf(
                StoreCatalogOffer("localmic_pro_monthly", "$4.99", isSubscription = true),
                StoreCatalogOffer("localmic_pro_annual", "$39.00", isSubscription = true),
                StoreCatalogOffer("localmic_pro_lifetime", "$59.00", isSubscription = false),
            )
            activePurchases = listOf(
                StorePurchaseRecord(
                    products = listOf("localmic_pro_annual"),
                    purchaseToken = "tok_annual_001",
                    isPurchased = true,
                    isPending = false,
                    isAcknowledged = false,
                )
            )
        }

        val repo = PlayBillingEntitlementRepository(
            prefs = prefs,
            gateway = fakeGateway,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        repo.refreshEntitlements()

        val state = repo.entitlementState.value
        assertTrue(state.isProUnlocked)
        assertEquals("PLAY", state.distributionChannel)
        assertEquals("localmic_pro_annual", state.activeSku)
        assertEquals(listOf("tok_annual_001"), fakeGateway.acknowledgedTokens)

        val monthly = state.availablePlans.first { it.plan == ProPlanSku.MONTHLY }
        val annual = state.availablePlans.first { it.plan == ProPlanSku.ANNUAL }
        val lifetime = state.availablePlans.first { it.plan == ProPlanSku.LIFETIME }
        assertEquals("$4.99/MO", monthly.formattedPrice)
        assertEquals("$39.00/YR", annual.formattedPrice)
        assertEquals("$59.00 LIFETIME", lifetime.formattedPrice)
        assertTrue(monthly.isStoreProductLoaded)
        assertTrue(annual.isStoreProductLoaded)
        assertTrue(lifetime.isStoreProductLoaded)

        for (feature in ProFeature.entries) {
            assertTrue(repo.hasFeature(feature))
        }
        repo.close()
    }

    @Test
    fun pendingPurchase_doesNotUnlockPro_andSurfacesPendingStatusMessage() = runBlocking {
        val fakeGateway = FakePlayBillingGateway().apply {
            activePurchases = listOf(
                StorePurchaseRecord(
                    products = listOf("localmic_pro_lifetime"),
                    purchaseToken = "tok_pending_cash",
                    isPurchased = false,
                    isPending = true,
                    isAcknowledged = false,
                )
            )
        }

        val repo = PlayBillingEntitlementRepository(
            prefs = prefs,
            gateway = fakeGateway,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        repo.refreshEntitlements()

        val state = repo.entitlementState.value
        assertFalse("PENDING purchase must NOT unlock Pro features", state.isProUnlocked)
        assertNull(state.activeSku)
        assertEquals(BillingActionStatus.PURCHASING, state.billingStatus)
        assertNotNull(state.statusMessage)
        assertTrue(state.statusMessage!!.contains("PENDING", ignoreCase = true))
        assertTrue(fakeGateway.acknowledgedTokens.isEmpty())
        repo.close()
    }

    @Test
    fun airplaneModeOfflineStartup_preservesCachedProUnlock_whileOnlineEmptyQueryRevokesExpiredSub() = runBlocking {
        // Session 1: Online with active monthly subscription -> caches unlock
        val onlineGateway = FakePlayBillingGateway().apply {
            activePurchases = listOf(
                StorePurchaseRecord(
                    products = listOf("localmic_pro_monthly"),
                    purchaseToken = "tok_sub_active",
                    isPurchased = true,
                    isPending = false,
                    isAcknowledged = true,
                )
            )
        }
        val session1 = PlayBillingEntitlementRepository(
            prefs = prefs,
            gateway = onlineGateway,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        session1.refreshEntitlements()
        assertTrue(session1.entitlementState.value.isProUnlocked)
        session1.close()

        // Session 2: Cold start in Airplane Mode (`connect() == false`) -> preserves cached Pro unlock
        val offlineGateway = FakePlayBillingGateway().apply {
            canConnect = false
        }
        val session2 = PlayBillingEntitlementRepository(
            prefs = prefs,
            gateway = offlineGateway,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        assertTrue("Cold-start state must immediately load cached Pro unlock", session2.entitlementState.value.isProUnlocked)
        session2.refreshEntitlements()
        assertTrue("Offline connect failure must preserve cached Pro unlock", session2.entitlementState.value.isProUnlocked)
        assertEquals("localmic_pro_monthly", session2.entitlementState.value.activeSku)
        session2.close()

        // Session 3: Back online after subscription expired (`activePurchases = emptyList()`) -> revokes Pro
        val expiredOnlineGateway = FakePlayBillingGateway().apply {
            canConnect = true
            activePurchases = emptyList()
        }
        val session3 = PlayBillingEntitlementRepository(
            prefs = prefs,
            gateway = expiredOnlineGateway,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        session3.refreshEntitlements()
        assertFalse("Authoritative empty purchase list must revoke expired subscription", session3.entitlementState.value.isProUnlocked)
        assertNull(session3.entitlementState.value.activeSku)
        assertFalse(prefs.getBoolean(PlayBillingEntitlementRepository.KEY_CACHED_PRO_UNLOCKED, true))
        session3.close()
    }

    @Test
    fun purchasePlan_handlesMonthlyAnnualLifetime_andUserCanceledCleanly() = runBlocking {
        var eventCallback: ((PurchaseUpdateEvent) -> Unit)? = null
        val fakeGateway = FakePlayBillingGateway()

        val repo = PlayBillingEntitlementRepository(
            prefs = prefs,
            gatewayFactory = { listener ->
                eventCallback = listener
                fakeGateway
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        // 1. User cancels MONTHLY billing sheet
        fakeGateway.launchOutcome = LaunchBillingOutcome.USER_CANCELED
        val canceledResult = repo.purchasePlan(activity, ProPlanSku.MONTHLY)
        assertFalse(canceledResult)
        assertEquals(BillingActionStatus.CANCELED, repo.entitlementState.value.billingStatus)
        assertEquals(listOf(ProPlanSku.MONTHLY), fakeGateway.launchedPlans)

        // 2. User launches ANNUAL and Play Billing delivers PURCHASED callback
        fakeGateway.launchOutcome = LaunchBillingOutcome.LAUNCHED
        repo.purchasePlan(activity, ProPlanSku.ANNUAL)
        eventCallback?.invoke(
            PurchaseUpdateEvent(
                responseCode = BillingClient.BillingResponseCode.OK,
                debugMessage = "",
                records = listOf(
                    StorePurchaseRecord(
                        products = listOf("localmic_pro_annual"),
                        purchaseToken = "tok_annual_live",
                        isPurchased = true,
                        isPending = false,
                        isAcknowledged = false,
                    )
                ),
            )
        )
        assertTrue(repo.entitlementState.value.isProUnlocked)
        assertEquals("localmic_pro_annual", repo.entitlementState.value.activeSku)
        assertTrue("tok_annual_live" in fakeGateway.acknowledgedTokens)

        // 3. User upgrades/purchases LIFETIME -> preferred SKU becomes localmic_pro_lifetime
        repo.purchasePlan(activity, ProPlanSku.LIFETIME)
        eventCallback?.invoke(
            PurchaseUpdateEvent(
                responseCode = BillingClient.BillingResponseCode.OK,
                debugMessage = "",
                records = listOf(
                    StorePurchaseRecord(
                        products = listOf("localmic_pro_lifetime"),
                        purchaseToken = "tok_lifetime_live",
                        isPurchased = true,
                        isPending = false,
                        isAcknowledged = false,
                    )
                ),
            )
        )
        assertTrue(repo.entitlementState.value.isProUnlocked)
        assertEquals("localmic_pro_lifetime", repo.entitlementState.value.activeSku)
        assertEquals(
            listOf(ProPlanSku.MONTHLY, ProPlanSku.ANNUAL, ProPlanSku.LIFETIME),
            fakeGateway.launchedPlans,
        )
        repo.close()
    }

    private class FakePlayBillingGateway : PlayBillingGateway {
        var canConnect: Boolean = true
        var responseOk: Boolean = true
        var catalogOffers: List<StoreCatalogOffer> = emptyList()
        var activePurchases: List<StorePurchaseRecord> = emptyList()
        var launchOutcome: LaunchBillingOutcome = LaunchBillingOutcome.LAUNCHED
        val acknowledgedTokens = mutableListOf<String>()
        val launchedPlans = mutableListOf<ProPlanSku>()

        override suspend fun connect(): Boolean = canConnect

        override suspend fun queryCatalogOffers(): List<StoreCatalogOffer> = catalogOffers

        override suspend fun queryActivePurchases(): StorePurchasesSnapshot {
            return StorePurchasesSnapshot(
                responseOk = canConnect && responseOk,
                records = activePurchases,
            )
        }

        override suspend fun acknowledgePurchase(purchaseToken: String): Boolean {
            acknowledgedTokens += purchaseToken
            return true
        }

        override suspend fun launchPurchaseFlow(
            activity: Activity,
            plan: ProPlanSku,
        ): LaunchBillingOutcome {
            launchedPlans += plan
            return launchOutcome
        }

        override fun close() = Unit
    }
}
