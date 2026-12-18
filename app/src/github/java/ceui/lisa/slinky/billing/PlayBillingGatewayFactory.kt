package ceui.lisa.slinky.billing

import android.app.Activity
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun createPlayBillingGateway(): PlayBillingGateway = NoOpPlayBillingGateway()

private class NoOpPlayBillingGateway : PlayBillingGateway {
    override val isSupported: Boolean = false
    override val offers: StateFlow<Map<CloverProduct, StoreProductOffer>> =
        MutableStateFlow<Map<CloverProduct, StoreProductOffer>>(emptyMap()).asStateFlow()
    override val connectionState: StateFlow<BillingConnectionState> =
        MutableStateFlow(BillingConnectionState.UNAVAILABLE).asStateFlow()
    override val statusMessage: StateFlow<String?> =
        MutableStateFlow<String?>("GitHub 发行版不包含 Google Play 内购服务").asStateFlow()

    override fun initialize(context: Context, onPurchaseReady: (PendingPlayPurchase) -> Unit) = Unit
    override fun refreshCatalog() = Unit
    override fun launchPurchase(activity: Activity, product: CloverProduct, uid: Long): String =
        "GitHub 发行版不支持 Google Play 内购"
    override suspend fun queryPendingPurchases(): List<PendingPlayPurchase> = emptyList()
    override suspend fun consumePurchase(purchaseToken: String): Boolean = false
}
