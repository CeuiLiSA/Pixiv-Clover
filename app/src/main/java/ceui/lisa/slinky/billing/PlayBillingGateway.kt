package ceui.lisa.slinky.billing

import android.app.Activity
import android.content.Context
import ceui.lisa.slinky.network.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

internal interface PlayBillingGateway {
    val isSupported: Boolean
    val offers: StateFlow<Map<CloverProduct, StoreProductOffer>>
    val connectionState: StateFlow<BillingConnectionState>
    val statusMessage: StateFlow<String?>

    fun initialize(context: Context, onPurchaseReady: (PendingPlayPurchase) -> Unit)
    fun refreshCatalog()
    fun launchPurchase(activity: Activity, product: CloverProduct, uid: Long): String?
    suspend fun queryPendingPurchases(): List<PendingPlayPurchase>
    suspend fun consumePurchase(purchaseToken: String): Boolean
}

internal data class PendingPlayPurchase(
    val packageName: String,
    val productId: String,
    val purchaseToken: String,
    val orderId: String?,
    val isPurchased: Boolean,
    val isPending: Boolean,
    val obfuscatedAccountId: String?,
)

/**
 * Coordinates Google Play Billing (only active in the `lite` flavor) with `pixshaft-api`
 * server-side verification and `MembershipStore`.
 */
object PlayBillingManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val verifyMutex = Mutex()
    private val inFlightProducts = LinkedHashMap<String, CloverProduct>()

    private val gateway: PlayBillingGateway = createPlayBillingGateway()

    private val _verifyingProduct = MutableStateFlow<CloverProduct?>(null)
    val verifyingProduct: StateFlow<CloverProduct?> = _verifyingProduct.asStateFlow()

    private val _events = MutableSharedFlow<PurchaseEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PurchaseEvent> = _events.asSharedFlow()

    val isBillingSupported: Boolean
        get() = gateway.isSupported

    val offers: StateFlow<Map<CloverProduct, StoreProductOffer>>
        get() = gateway.offers

    val connectionState: StateFlow<BillingConnectionState>
        get() = gateway.connectionState

    val statusMessage: StateFlow<String?>
        get() = gateway.statusMessage

    @Volatile
    private var initialized = false

    fun initialize(context: Context) {
        if (initialized || !gateway.isSupported) return
        initialized = true
        gateway.initialize(context.applicationContext ?: context) { purchase ->
            scope.launch {
                handleIncomingPurchase(purchase, emitErrors = true)
            }
        }
    }

    fun refreshCatalog() {
        if (!gateway.isSupported) return
        gateway.refreshCatalog()
    }

    fun launchPurchase(activity: Activity, product: CloverProduct) {
        if (!gateway.isSupported) {
            _events.tryEmit(PurchaseEvent.Error("当前版本不支持 Google Play 内购，请使用 Google Play 版"))
            return
        }
        val uid = Settings.loggedInAccount.user?.id ?: -1L
        if (uid <= 0L) {
            _events.tryEmit(PurchaseEvent.Error("请先登录 Pixiv 账号后再购买"))
            return
        }
        val activeTier = MembershipStore.currentTier()
        if (!canPurchaseProduct(activeTier, product)) {
            _events.tryEmit(
                PurchaseEvent.DowngradeBlocked("当前已是 MAX 会员，不支持降级购买 PRO；如需续费请直接购买 MAX")
            )
            return
        }
        val launchError = gateway.launchPurchase(activity, product, uid)
        if (launchError != null) {
            _events.tryEmit(PurchaseEvent.Error(launchError))
        }
    }

    fun syncPendingPurchasesAsync(userInitiated: Boolean = false) {
        if (!gateway.isSupported) return
        scope.launch {
            syncPendingPurchases(userInitiated)
        }
    }

    suspend fun syncPendingPurchases(userInitiated: Boolean = false): Int {
        if (!gateway.isSupported) return 0
        val uid = Settings.loggedInAccount.user?.id ?: -1L
        if (uid <= 0L) return 0
        val pending = try {
            gateway.queryPendingPurchases()
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Exception) {
            Timber.w(err, "Failed to query pending Google Play purchases")
            if (userInitiated) {
                _events.tryEmit(PurchaseEvent.Error("无法查询 Google Play 未完成订单，请稍后重试"))
            }
            return 0
        }
        if (pending.isEmpty()) {
            if (userInitiated) {
                MembershipStore.refresh(force = true)
            }
            return 0
        }
        var handled = 0
        for (purchase in pending) {
            if (handleIncomingPurchase(purchase, emitErrors = userInitiated)) {
                handled++
            }
        }
        return handled
    }

    internal fun emitUserCanceled() {
        _events.tryEmit(PurchaseEvent.Canceled)
    }

    internal fun emitGatewayError(message: String) {
        _events.tryEmit(PurchaseEvent.Error(message))
    }

    private suspend fun handleIncomingPurchase(
        purchase: PendingPlayPurchase,
        emitErrors: Boolean,
    ): Boolean {
        val uid = Settings.loggedInAccount.user?.id ?: -1L
        if (uid <= 0L) return false
        val product = CloverProduct.fromProductId(purchase.productId) ?: return false

        if (purchase.isPending && !purchase.isPurchased) {
            if (emitErrors) {
                _events.tryEmit(PurchaseEvent.Pending(product))
            }
            return false
        }
        if (!purchase.isPurchased) return false

        val acquired = verifyMutex.withLock {
            if (inFlightProducts.containsKey(purchase.purchaseToken)) {
                false
            } else {
                inFlightProducts[purchase.purchaseToken] = product
                _verifyingProduct.value = product
                true
            }
        }
        if (!acquired) return false

        return try {
            val event = verifyAndFulfillPurchase(
                uid = uid,
                purchase = purchase,
                api = BillingApiClient.instance,
                consume = gateway::consumePurchase,
                applyPlan = MembershipStore::applyVerifiedPurchase,
            )
            when (event) {
                is PurchaseEvent.Success -> {
                    _events.tryEmit(event)
                    true
                }
                is PurchaseEvent.Pending,
                is PurchaseEvent.DowngradeBlocked,
                is PurchaseEvent.AccountMismatch,
                is PurchaseEvent.Error -> {
                    if (emitErrors) _events.tryEmit(event)
                    false
                }
                PurchaseEvent.Canceled -> false
            }
        } finally {
            verifyMutex.withLock {
                inFlightProducts.remove(purchase.purchaseToken)
                _verifyingProduct.value = inFlightProducts.values.firstOrNull()
            }
        }
    }
}

/**
 * Pure verification + consumption workflow, decoupled from Play Billing SDK for unit testing.
 */
internal suspend fun verifyAndFulfillPurchase(
    uid: Long,
    purchase: PendingPlayPurchase,
    api: BillingApi,
    consume: suspend (String) -> Boolean,
    applyPlan: (uid: Long, plan: PlanSnapshot?, quotas: List<QuotaWindow>, serverTime: Long?) -> Unit,
): PurchaseEvent {
    val product = CloverProduct.fromProductId(purchase.productId)
        ?: return PurchaseEvent.Error("未知商品：${purchase.productId}")

    val expectedAccountHash = obfuscatedAccountIdForUid(uid)
    val purchaseAccountHash = purchase.obfuscatedAccountId?.trim().orEmpty()
    if (purchaseAccountHash.isNotEmpty() &&
        !purchaseAccountHash.equals(expectedAccountHash, ignoreCase = true) &&
        purchaseAccountHash != uid.toString()
    ) {
        return PurchaseEvent.AccountMismatch("检测到属于其他 Pixiv 账号的未完成 Google Play 订单，请切换回原账号后再恢复")
    }

    return when (
        val result = api.verifyGooglePlayPurchase(
            uid = uid,
            packageName = purchase.packageName,
            productId = purchase.productId,
            purchaseToken = purchase.purchaseToken,
        )
    ) {
        is VerifyPurchaseOutcome.Fulfilled -> {
            applyPlan(uid, result.plan, result.quotas, result.serverTime)
            if (result.shouldConsume) {
                val consumed = try {
                    consume(purchase.purchaseToken)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
                    Timber.w(err, "Failed to consume verified purchase; will retry idempotently on next resume")
                    false
                }
                if (!consumed) {
                    Timber.w("Purchase verified on server but consume returned false; safe to retry later")
                }
            }
            PurchaseEvent.Success(
                product = product,
                orderId = result.orderId ?: purchase.orderId,
                alreadyGranted = result.alreadyGranted,
                expiresAt = result.plan?.ownedExpiresAt,
            )
        }
        is VerifyPurchaseOutcome.Pending -> PurchaseEvent.Pending(product)
        is VerifyPurchaseOutcome.Refused -> when (result.error) {
            "downgrade_not_allowed" ->
                PurchaseEvent.DowngradeBlocked("当前已持有生效中的 MAX 会员，服务端已暂存该笔 PRO 订单并阻止降级，请联系支持处理")
            "account_mismatch", "already_claimed" ->
                PurchaseEvent.AccountMismatch("该 Google Play 订单已绑定其他 Pixiv 账号，无法重复领取")
            "test_purchase_not_allowed" ->
                PurchaseEvent.Error("服务端暂未放行测试订单，请在服务端配置测试 UID 后重试")
            "purchase_canceled" ->
                PurchaseEvent.Error("该笔 Google Play 订单已取消")
            "already_consumed" ->
                PurchaseEvent.Error("该笔订单已被核销，请点「刷新权益」查看当前会员状态")
            else ->
                PurchaseEvent.Error("订单核验未通过（${result.error}）")
        }
        is VerifyPurchaseOutcome.RetryableError -> {
            val hint = when (result.error) {
                "google_play_iap_disabled" -> "服务端尚未开启 Google Play 验单服务，订单已安全保留，稍后可点「恢复未完成订单」重试"
                "client_not_configured" -> "当前构建未配置服务端签名密钥，无法完成验单"
                else -> "核验服务暂时不可用，订单已保留，请稍后点「恢复未完成订单」重试"
            }
            PurchaseEvent.Error(hint)
        }
    }
}
