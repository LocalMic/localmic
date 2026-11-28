package org.localmic.app.billing

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class OssEntitlementRepository(
    unlockedByDefault: Boolean = true,
) : EntitlementRepository {

    private val _entitlementState = MutableStateFlow(
        EntitlementState(
            isProUnlocked = unlockedByDefault,
            distributionChannel = "OSS",
            activeSku = if (unlockedByDefault) "oss_foss_unlocked" else null,
        )
    )
    override val entitlementState: StateFlow<EntitlementState> = _entitlementState.asStateFlow()

    override fun hasFeature(feature: ProFeature): Boolean {
        return _entitlementState.value.isProUnlocked
    }

    override suspend fun refreshEntitlements() {
        // Pure FOSS build has zero network or Play Store billing checks.
    }
}

fun createPlatformEntitlementRepository(
    @Suppress("UNUSED_PARAMETER") context: Context,
): EntitlementRepository = OssEntitlementRepository()
