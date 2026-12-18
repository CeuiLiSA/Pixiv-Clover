package ceui.lisa.slinky.billing

import ceui.lisa.slinky.network.rank.RankTier
import java.security.MessageDigest
import java.util.Locale

enum class CloverTier(
    val level: Int,
    val planKey: String,
    val badgeLabel: String?,
) {
    FREE(level = 0, planKey = "free", badgeLabel = null),
    PRO(level = 1, planKey = "pro", badgeLabel = "PRO"),
    MAX(level = 2, planKey = "max", badgeLabel = "MAX"),
    ;

    fun satisfies(required: CloverTier): Boolean = level >= required.level

    internal fun satisfies(rankTier: RankTier): Boolean = when (rankTier) {
        RankTier.FREE -> true
        RankTier.PRO -> level >= PRO.level
        RankTier.MAX -> level >= MAX.level
    }

    companion object {
        fun fromPlanKey(key: String?): CloverTier = when (key?.lowercase(Locale.ROOT)) {
            "max" -> MAX
            "pro" -> PRO
            else -> FREE
        }
    }
}

enum class CloverProduct(
    val productId: String,
    val tier: CloverTier,
    val fallbackPrice: String,
    val afdianPriceYuan: String,
    val months: Int,
) {
    PRO(
        productId = "clover_pro_monthly",
        tier = CloverTier.PRO,
        fallbackPrice = "$1.99",
        afdianPriceYuan = "¥9.9",
        months = 1,
    ),
    MAX(
        productId = "clover_max_monthly",
        tier = CloverTier.MAX,
        fallbackPrice = "$3.89",
        afdianPriceYuan = "¥19.9",
        months = 1,
    ),
    ;

    companion object {
        const val PRODUCT_ID_PRO = "clover_pro_monthly"
        const val PRODUCT_ID_MAX = "clover_max_monthly"

        val allProductIds: List<String> = entries.map { it.productId }

        fun fromProductId(productId: String?): CloverProduct? =
            entries.firstOrNull { it.productId == productId }
    }
}

/**
 * Matches `expectedObfuscatedAccountId(uid)` in `pixshaft-api/src/google-play-billing.js`
 * so the server can bind Google Play purchases to the exact Pixiv UID without passing PII.
 */
internal fun obfuscatedAccountIdForUid(uid: Long): String {
    require(uid > 0L) { "uid must be positive: $uid" }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("pixiv-uid:$uid".toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
}

/**
 * `grantNana7miPlan` refuses silent downgrades from a live higher tier (MAX -> PRO).
 * Block the downgrade path in UI before launching the Google Play purchase sheet.
 */
internal fun canPurchaseProduct(currentTier: CloverTier, product: CloverProduct): Boolean =
    !(currentTier == CloverTier.MAX && product == CloverProduct.PRO)

data class QuotaWindow(
    val key: String,
    val scope: String?,
    val windowHours: Double,
    val used: Double,
    val max: Double,
    val remaining: Double?,
    val resetsAt: Long?,
)

data class PlanSnapshot(
    val ownedKey: String,
    val ownedExpiresAt: Long?,
    val meteredKey: String,
    val multiplier: Int,
    val source: String?,
) {
    fun effectiveOwnedTier(nowMs: Long): CloverTier {
        if (ownedExpiresAt != null && ownedExpiresAt <= nowMs) return CloverTier.FREE
        return CloverTier.fromPlanKey(ownedKey)
    }

    fun remainingDays(nowMs: Long): Int? {
        val exp = ownedExpiresAt ?: return null
        val diff = exp - nowMs
        if (diff <= 0L) return 0
        return ((diff + DAY_MS - 1L) / DAY_MS).toInt()
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}

data class MembershipSnapshot(
    val uid: Long = -1L,
    val plan: PlanSnapshot? = null,
    val quotas: List<QuotaWindow> = emptyList(),
    val serverTimeOffsetMs: Long = 0L,
    val loading: Boolean = false,
    val error: String? = null,
    val lastUpdatedElapsedMs: Long = 0L,
) {
    fun effectiveNowMs(localNowMs: Long = System.currentTimeMillis()): Long =
        localNowMs + serverTimeOffsetMs

    fun activeTier(localNowMs: Long = System.currentTimeMillis()): CloverTier =
        plan?.effectiveOwnedTier(effectiveNowMs(localNowMs)) ?: CloverTier.FREE

    val activeTierNow: CloverTier
        get() = activeTier()
}

data class StoreProductOffer(
    val product: CloverProduct,
    val formattedPrice: String,
    val title: String,
    val description: String,
    val priceAmountMicros: Long,
    val priceCurrencyCode: String,
)

enum class BillingConnectionState {
    IDLE,
    LOADING,
    READY,
    UNAVAILABLE,
    ERROR,
}

sealed class PurchaseEvent {
    data class Success(
        val product: CloverProduct,
        val orderId: String?,
        val alreadyGranted: Boolean,
        val expiresAt: Long?,
    ) : PurchaseEvent()

    data class Pending(val product: CloverProduct?) : PurchaseEvent()
    data class DowngradeBlocked(val message: String) : PurchaseEvent()
    data class AccountMismatch(val message: String) : PurchaseEvent()
    object Canceled : PurchaseEvent()
    data class Error(val message: String) : PurchaseEvent()
}
