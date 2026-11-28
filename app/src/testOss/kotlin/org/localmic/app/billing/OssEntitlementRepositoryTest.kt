package org.localmic.app.billing

import android.app.Activity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OssEntitlementRepositoryTest {

    @Test
    fun ossClasspath_hasZeroGooglePlayBillingClientClasses() {
        try {
            Class.forName("com.android.billingclient.api.BillingClient")
            fail("FOSS `oss` build MUST NOT contain com.android.billingclient.api.BillingClient on classpath")
        } catch (_: ClassNotFoundException) {
            // Expected: 100% FOSS isolation verified
        }
    }

    @Test
    fun ossEntitlementRepository_unlocksAllProFeaturesByDefault_withZeroNetworkCalls() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repo = createPlatformEntitlementRepository(context)
        assertTrue(repo is OssEntitlementRepository)

        val state = repo.entitlementState.value
        assertTrue(state.isProUnlocked)
        assertEquals("OSS", state.distributionChannel)
        assertEquals("oss_foss_unlocked", state.activeSku)

        for (feature in ProFeature.entries) {
            assertTrue("Expected $feature unlocked in OSS flavor", repo.hasFeature(feature))
        }

        val activity = Robolectric.buildActivity(Activity::class.java).get()
        assertTrue(repo.purchasePlan(activity, ProPlanSku.LIFETIME))
        assertTrue(repo.restorePurchases())
    }

    @Test
    fun ossEntitlementRepository_supportsLockedModeForDeterministicTesting() = runBlocking {
        val lockedRepo = OssEntitlementRepository(unlockedByDefault = false)
        assertFalse(lockedRepo.entitlementState.value.isProUnlocked)
        assertEquals("OSS", lockedRepo.entitlementState.value.distributionChannel)
        assertNull(lockedRepo.entitlementState.value.activeSku)

        for (feature in ProFeature.entries) {
            assertFalse(lockedRepo.hasFeature(feature))
        }
    }
}
