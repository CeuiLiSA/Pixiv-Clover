package ceui.lisa.slinky.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun createPlayBillingGateway(): PlayBillingGateway = GooglePlayBillingGateway()

private class GooglePlayBillingGateway : PlayBillingGateway, PurchasesUpdatedListener {
    override val isSupported: Boolean = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _offers = MutableStateFlow<Map<CloverProduct, StoreProductOffer>>(emptyMap())
    override val offers: StateFlow<Map<CloverProduct, StoreProductOffer>> = _offers.asStateFlow()

    private val _connectionState = MutableStateFlow(BillingConnectionState.IDLE)
    override val connectionState: StateFlow<BillingConnectionState> = _connectionState.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    override val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    @Volatile
    private var detailsMap: Map<CloverProduct, SelectedOffer> = emptyMap()

    private val connectionLock = Any()
    private var connecting = false
    private val connectionWaiters = mutableListOf<(Boolean, String?) -> Unit>()

    private data class SelectedOffer(
        val details: ProductDetails,
        val offerToken: String?,
    )
    @Volatile
    private var appPackageName: String = ""
    @Volatile
    private var billingClient: BillingClient? = null
    @Volatile
    private var onPurchaseReady: ((PendingPlayPurchase) -> Unit)? = null

    override fun initialize(context: Context, onPurchaseReady: (PendingPlayPurchase) -> Unit) {
        this.appPackageName = context.packageName
        this.onPurchaseReady = onPurchaseReady
        val client = BillingClient.newBuilder(context)
            .setListener(this)
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .build()
            )
            .enableAutoServiceReconnection()
            .build()
        billingClient = client
        refreshCatalog()
    }

    override fun refreshCatalog() {
        val client = billingClient ?: return
        _connectionState.value = BillingConnectionState.LOADING
        _statusMessage.value = null
        ensureConnected(client) { connected, message ->
            if (!connected) {
                _connectionState.value = BillingConnectionState.UNAVAILABLE
                _statusMessage.value = message ?: "当前设备无法连接 Google Play 结算服务"
                return@ensureConnected
            }
            queryProductsInternal(client)
        }
    }

    override fun launchPurchase(activity: Activity, product: CloverProduct, uid: Long): String? {
        val client = billingClient ?: return "Google Play 结算客户端尚未初始化"
        val selected = detailsMap[product]
            ?: return "尚未加载到 Google Play 商品信息（${product.productId}），请先刷新重试"
        val itemBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(selected.details)
        selected.offerToken?.takeIf { it.isNotBlank() }?.let { token ->
            itemBuilder.setOfferToken(token)
        }
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(itemBuilder.build()))
            .setObfuscatedAccountId(obfuscatedAccountIdForUid(uid))
            .build()
        val result = client.launchBillingFlow(activity, params)
        return when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> null
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                PlayBillingManager.emitUserCanceled()
                null
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                PlayBillingManager.syncPendingPurchasesAsync(userInitiated = true)
                "检测到您有一笔尚未核销的订单，正在自动为您同步发放权益"
            }
            else -> "无法拉起 Google Play 支付（code=${result.responseCode}）"
        }
    }

    override suspend fun queryPendingPurchases(): List<PendingPlayPurchase> {
        val client = billingClient ?: return emptyList()
        if (!awaitConnected(client)) {
            throw IOException("Google Play billing service unavailable")
        }
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        return suspendCancellableCoroutine { cont ->
            client.queryPurchasesAsync(params) { billingResult, purchases ->
                if (!cont.isActive) return@queryPurchasesAsync
                if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                    Timber.w("queryPurchasesAsync failed: code=%d msg=%s", billingResult.responseCode, billingResult.debugMessage)
                    cont.resumeWithException(IOException("queryPurchasesAsync failed (code=${billingResult.responseCode})"))
                } else {
                    cont.resume(purchases.mapNotNull(::toPendingPurchase))
                }
            }
        }
    }

    override suspend fun consumePurchase(purchaseToken: String): Boolean {
        val client = billingClient ?: return false
        if (!awaitConnected(client)) return false
        val params = ConsumeParams.newBuilder()
            .setPurchaseToken(purchaseToken)
            .build()
        return suspendCancellableCoroutine { cont ->
            client.consumeAsync(params) { billingResult, _ ->
                if (!cont.isActive) return@consumeAsync
                val ok = billingResult.responseCode == BillingClient.BillingResponseCode.OK ||
                    billingResult.responseCode == BillingClient.BillingResponseCode.ITEM_NOT_OWNED
                if (!ok) {
                    Timber.w("consumeAsync failed: code=%d msg=%s", billingResult.responseCode, billingResult.debugMessage)
                }
                cont.resume(ok)
            }
        }
    }

    override fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val callback = onPurchaseReady ?: return
                purchases.orEmpty().mapNotNull(::toPendingPurchase).forEach(callback)
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                PlayBillingManager.emitUserCanceled()
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                PlayBillingManager.syncPendingPurchasesAsync(userInitiated = true)
            }
            else -> {
                Timber.w("onPurchasesUpdated error: code=%d msg=%s", billingResult.responseCode, billingResult.debugMessage)
                PlayBillingManager.emitGatewayError("Google Play 支付未完成（code=${billingResult.responseCode}）")
            }
        }
    }

    private fun queryProductsInternal(client: BillingClient) {
        val productList = CloverProduct.allProductIds.map { id ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id)
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        client.queryProductDetailsAsync(params) { billingResult, queryResult ->
            if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                Timber.w("queryProductDetailsAsync failed: code=%d msg=%s", billingResult.responseCode, billingResult.debugMessage)
                _connectionState.value = BillingConnectionState.ERROR
                _statusMessage.value = "拉取 Google Play 商品价格失败（code=${billingResult.responseCode}）"
                return@queryProductDetailsAsync
            }
            val found = mutableMapOf<CloverProduct, StoreProductOffer>()
            val nextDetails = mutableMapOf<CloverProduct, SelectedOffer>()
            for (details in queryResult.productDetailsList) {
                val cloverProduct = CloverProduct.fromProductId(details.productId) ?: continue
                // PBL 8 one-time products with Purchase Options return offers in
                // `oneTimePurchaseOfferDetailsList` (with `offerToken`); fall back to
                // legacy `oneTimePurchaseOfferDetails` if the list is null/empty.
                val offer = details.oneTimePurchaseOfferDetailsList?.firstOrNull()
                    ?: details.oneTimePurchaseOfferDetails
                    ?: continue
                nextDetails[cloverProduct] = SelectedOffer(
                    details = details,
                    offerToken = offer.offerToken,
                )
                found[cloverProduct] = StoreProductOffer(
                    product = cloverProduct,
                    formattedPrice = offer.formattedPrice,
                    title = details.name,
                    description = details.description,
                    priceAmountMicros = offer.priceAmountMicros,
                    priceCurrencyCode = offer.priceCurrencyCode,
                )
            }
            detailsMap = nextDetails
            _offers.value = found
            if (found.isEmpty()) {
                _connectionState.value = BillingConnectionState.UNAVAILABLE
                _statusMessage.value = "暂未在 Google Play 查到可用套餐商品，请确认 Play 后台已激活 ${CloverProduct.PRODUCT_ID_PRO} 与 ${CloverProduct.PRODUCT_ID_MAX}"
            } else {
                _connectionState.value = BillingConnectionState.READY
                _statusMessage.value = null
                scope.launch {
                    PlayBillingManager.syncPendingPurchases(userInitiated = false)
                }
            }
        }
    }

    private fun ensureConnected(
        client: BillingClient,
        onReady: (connected: Boolean, message: String?) -> Unit,
    ) {
        if (client.isReady) {
            onReady(true, null)
            return
        }
        val shouldStart = synchronized(connectionLock) {
            if (client.isReady) {
                return@synchronized null
            }
            connectionWaiters.add(onReady)
            if (connecting) {
                false
            } else {
                connecting = true
                true
            }
        }
        if (shouldStart == null) {
            onReady(true, null)
            return
        }
        if (!shouldStart) return

        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                val connected = result.responseCode == BillingClient.BillingResponseCode.OK
                val msg = if (connected) {
                    null
                } else {
                    Timber.w("BillingClient setup failed: code=%d msg=%s", result.responseCode, result.debugMessage)
                    when (result.responseCode) {
                        BillingClient.BillingResponseCode.BILLING_UNAVAILABLE ->
                            "当前设备未登录或未启用 Google Play 商店服务"
                        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                        BillingClient.BillingResponseCode.NETWORK_ERROR ->
                            "无法连接 Google Play 服务，请检查网络后重试"
                        else -> "Google Play 结算服务初始化失败（code=${result.responseCode}）"
                    }
                }
                val waiters = synchronized(connectionLock) {
                    connecting = false
                    val snapshot = connectionWaiters.toList()
                    connectionWaiters.clear()
                    snapshot
                }
                for (waiter in waiters) {
                    waiter(connected, msg)
                }
            }

            override fun onBillingServiceDisconnected() {
                Timber.d("BillingClient service disconnected; auto-reconnection enabled")
            }
        })
    }

    private suspend fun awaitConnected(client: BillingClient): Boolean {
        if (client.isReady) return true
        return suspendCancellableCoroutine { cont ->
            ensureConnected(client) { connected, _ ->
                if (cont.isActive) cont.resume(connected)
            }
        }
    }

    private fun toPendingPurchase(purchase: Purchase): PendingPlayPurchase? {
        val productId = purchase.products.firstOrNull { CloverProduct.fromProductId(it) != null }
            ?: return null
        val pkg = purchase.packageName.takeIf { it.isNotBlank() } ?: appPackageName
        return PendingPlayPurchase(
            packageName = pkg,
            productId = productId,
            purchaseToken = purchase.purchaseToken,
            orderId = purchase.orderId,
            isPurchased = purchase.purchaseState == Purchase.PurchaseState.PURCHASED,
            isPending = purchase.purchaseState == Purchase.PurchaseState.PENDING,
            obfuscatedAccountId = purchase.accountIdentifiers?.obfuscatedAccountId,
        )
    }
}
