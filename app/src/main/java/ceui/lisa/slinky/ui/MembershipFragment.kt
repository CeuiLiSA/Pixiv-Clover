package ceui.lisa.slinky.ui

import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.slinky.R
import ceui.lisa.slinky.billing.AfdianCheckoutOutcome
import ceui.lisa.slinky.billing.AfdianClaimOutcome
import ceui.lisa.slinky.billing.BillingApiClient
import ceui.lisa.slinky.billing.BillingConnectionState
import ceui.lisa.slinky.billing.CloverProduct
import ceui.lisa.slinky.billing.CloverTier
import ceui.lisa.slinky.billing.MembershipSnapshot
import ceui.lisa.slinky.billing.MembershipStore
import ceui.lisa.slinky.billing.PlayBillingManager
import ceui.lisa.slinky.billing.PurchaseEvent
import ceui.lisa.slinky.billing.StoreProductOffer
import ceui.lisa.slinky.billing.canPurchaseProduct
import ceui.lisa.slinky.databinding.FragmentMembershipBinding
import ceui.lisa.slinky.dipToPx
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.showPush
import ceui.lisa.slinky.ui.dialog.alertNotice
import ceui.lisa.slinky.utils.openWebPageWithSystemBrowser
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MembershipFragment : NavFragment(R.layout.fragment_membership) {

    private val binding by viewBinding(FragmentMembershipBinding::bind)

    /** GitHub channel (Afdian) in-flight checkout & post-payment fulfilment watcher state. */
    private val afdianCheckoutProduct = MutableStateFlow<CloverProduct?>(null)
    private val afdianWaitingNotice = MutableStateFlow(false)
    private var pendingAfdianSinceElapsedMs: Long = 0L
    private var pendingAfdianBaselineOwned: String? = null
    private var pendingAfdianBaselineExpiresAt: Long = -1L
    private var afdianWatchJob: Job? = null
    private var afdianClaimInFlight: Boolean = false

    private val checkoutEntry: String
        get() = arguments?.getString(ARG_ENTRY)?.takeIf { it.isNotBlank() } ?: "clover_membership"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pendingAfdianSinceElapsedMs = savedInstanceState.getLong(STATE_AFDIAN_PENDING_SINCE, 0L)
            pendingAfdianBaselineOwned = savedInstanceState.getString(STATE_AFDIAN_BASELINE_OWNED)
            pendingAfdianBaselineExpiresAt = savedInstanceState.getLong(STATE_AFDIAN_BASELINE_EXPIRES, -1L)
            afdianWaitingNotice.value = pendingAfdianSinceElapsedMs > 0L
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_AFDIAN_PENDING_SINCE, pendingAfdianSinceElapsedMs)
        outState.putString(STATE_AFDIAN_BASELINE_OWNED, pendingAfdianBaselineOwned)
        outState.putLong(STATE_AFDIAN_BASELINE_EXPIRES, pendingAfdianBaselineExpiresAt)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        actionbarContent.title.value = getString(R.string.membership_title)

        val user = Settings.loggedInAccount.user
        binding.accountName.text = user?.name ?: "Pixiv"
        binding.accountUid.text = if ((user?.id ?: -1L) > 0L) "UID ${user?.id}" else ""

        val usePlayBilling = PlayBillingManager.isBillingSupported

        binding.buyProButton.setOnClick {
            if (usePlayBilling) {
                PlayBillingManager.launchPurchase(requireActivity(), CloverProduct.PRO)
            } else {
                launchAfdianCheckout(CloverProduct.PRO)
            }
        }
        binding.buyMaxButton.setOnClick {
            if (usePlayBilling) {
                PlayBillingManager.launchPurchase(requireActivity(), CloverProduct.MAX)
            } else {
                launchAfdianCheckout(CloverProduct.MAX)
            }
        }
        binding.retryCatalogBtn.setOnClick {
            PlayBillingManager.refreshCatalog()
        }
        binding.restoreButton.setOnClick {
            if (usePlayBilling) {
                PlayBillingManager.syncPendingPurchasesAsync(userInitiated = true)
                MembershipStore.refreshAsync(force = true)
                showPush(body = getString(R.string.membership_restore_button))
            } else {
                MembershipStore.refreshAsync(force = true)
                showPush(body = getString(R.string.membership_refresh_button))
            }
        }
        binding.claimAfdianButton.setOnClick {
            showAfdianClaimDialog()
        }

        if (!usePlayBilling) {
            binding.proPlanCard.isVisible = true
            binding.maxPlanCard.isVisible = true
            binding.maxOneTimeBadge.text = getString(R.string.membership_afdian_one_time_badge)
            binding.proOneTimeBadge.text = getString(R.string.membership_afdian_one_time_badge)
            binding.restoreButton.text = getString(R.string.membership_refresh_button)
            binding.claimAfdianButton.isVisible = true
            binding.footerDisclaimer.text = getString(R.string.membership_afdian_footer_disclaimer)
            binding.footerDisclaimer.isVisible = true
            binding.retryCatalogBtn.isVisible = false
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        combine(
                            MembershipStore.state,
                            PlayBillingManager.offers,
                            PlayBillingManager.connectionState,
                            PlayBillingManager.statusMessage,
                            PlayBillingManager.verifyingProduct,
                        ) { snapshot, offers, conn, status, verifying ->
                            PlayRenderInputs(snapshot, offers, conn, status, verifying)
                        },
                        afdianCheckoutProduct,
                        afdianWaitingNotice,
                    ) { play, afdianOpening, afdianWaiting ->
                        MembershipRenderState(
                            snapshot = play.snapshot,
                            offers = play.offers,
                            connectionState = play.connectionState,
                            statusMessage = play.statusMessage,
                            verifying = play.verifying,
                            afdianOpening = afdianOpening,
                            afdianWaiting = afdianWaiting,
                        )
                    }.collect(::render)
                }
                if (usePlayBilling) {
                    launch {
                        PlayBillingManager.events.collect(::handlePurchaseEvent)
                    }
                }
            }
        }

        MembershipStore.refreshAsync(force = true)
        if (usePlayBilling) {
            if (PlayBillingManager.offers.value.isEmpty()) {
                PlayBillingManager.refreshCatalog()
            }
            PlayBillingManager.syncPendingPurchasesAsync(userInitiated = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!PlayBillingManager.isBillingSupported && pendingAfdianSinceElapsedMs > 0L) {
            watchAfdianFulfilment()
        }
    }

    override fun onPause() {
        afdianWatchJob?.cancel()
        afdianWatchJob = null
        super.onPause()
    }

    private fun render(state: MembershipRenderState) {
        val snapshot = state.snapshot
        val nowMs = snapshot.effectiveNowMs()
        val activeTier = snapshot.activeTier()

        applyTierPill(binding.currentTierPill, activeTier)

        val expiresAt = snapshot.plan?.ownedExpiresAt
        val remainingDays = snapshot.plan?.remainingDays(nowMs)
        binding.membershipExpiryText.text = when {
            activeTier != CloverTier.FREE && expiresAt != null && remainingDays != null -> {
                val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(expiresAt))
                getString(R.string.membership_status_expires, formatted, remainingDays)
            }
            snapshot.loading -> "正在同步会员状态…"
            else -> getString(R.string.membership_status_free)
        }

        val quotas = snapshot.quotas
        if (quotas.isNotEmpty()) {
            val parts = quotas.map { q ->
                val label = when {
                    q.key.contains("week", ignoreCase = true) || q.windowHours >= 100.0 -> "每周配额"
                    q.windowHours > 0.0 -> "${q.windowHours.toInt()} 小时配额"
                    else -> q.key
                }
                "$label：${formatQuotaNumber(q.used)} / ${formatQuotaNumber(q.max)}"
            }
            binding.quotaSummaryText.text = parts.joinToString("   ·   ")
            binding.quotaSummaryText.isVisible = true
        } else {
            binding.quotaSummaryText.isVisible = false
        }

        val initialPlanPending = snapshot.loading && snapshot.plan == null
        val proAllowed = canPurchaseProduct(activeTier, CloverProduct.PRO)

        if (!PlayBillingManager.isBillingSupported) {
            renderAfdianCards(state, activeTier, initialPlanPending, proAllowed)
            return
        }

        val notice = when {
            state.verifying != null -> getString(R.string.membership_verifying)
            state.connectionState == BillingConnectionState.LOADING && state.offers.isEmpty() ->
                "正在从 Google Play 加载商品价格…"
            !state.statusMessage.isNullOrBlank() -> state.statusMessage
            else -> null
        }
        binding.billingNoticeBox.isVisible = !notice.isNullOrBlank()
        binding.billingNoticeText.text = notice.orEmpty()
        binding.retryCatalogBtn.isVisible = state.verifying == null &&
            (state.connectionState == BillingConnectionState.ERROR ||
                state.connectionState == BillingConnectionState.UNAVAILABLE)

        val proOffer = state.offers[CloverProduct.PRO]
        val maxOffer = state.offers[CloverProduct.MAX]
        val proPrice = proOffer?.formattedPrice ?: CloverProduct.PRO.fallbackPrice
        val maxPrice = maxOffer?.formattedPrice ?: CloverProduct.MAX.fallbackPrice

        binding.proPriceText.text = proPrice
        binding.maxPriceText.text = maxPrice

        val isVerifying = state.verifying != null
        val proReady = proOffer != null && proAllowed && !isVerifying && !initialPlanPending
        binding.buyProButton.isEnabled = proReady
        binding.buyProButton.alpha = if (proReady) 1f else 0.45f
        binding.buyProButton.text = when {
            state.verifying == CloverProduct.PRO -> getString(R.string.membership_verifying)
            !proAllowed -> getString(R.string.membership_pro_disabled_on_max)
            activeTier == CloverTier.PRO -> getString(R.string.membership_renew_pro, proPrice)
            else -> getString(R.string.membership_buy_pro, proPrice)
        }

        val maxReady = maxOffer != null && !isVerifying
        binding.buyMaxButton.isEnabled = maxReady
        binding.buyMaxButton.alpha = if (maxReady) 1f else 0.45f
        binding.buyMaxButton.text = when {
            state.verifying == CloverProduct.MAX -> getString(R.string.membership_verifying)
            activeTier == CloverTier.MAX -> getString(R.string.membership_renew_max, maxPrice)
            else -> getString(R.string.membership_buy_max, maxPrice)
        }
    }

    private fun renderAfdianCards(
        state: MembershipRenderState,
        activeTier: CloverTier,
        initialPlanPending: Boolean,
        proAllowed: Boolean,
    ) {
        val notice = when {
            state.afdianOpening != null -> getString(R.string.membership_afdian_opening)
            state.afdianWaiting -> getString(R.string.membership_afdian_waiting)
            else -> null
        }
        binding.billingNoticeBox.isVisible = !notice.isNullOrBlank()
        binding.billingNoticeText.text = notice.orEmpty()
        binding.retryCatalogBtn.isVisible = false

        val proPrice = CloverProduct.PRO.afdianPriceYuan
        val maxPrice = CloverProduct.MAX.afdianPriceYuan
        binding.proPriceText.text = proPrice
        binding.maxPriceText.text = maxPrice

        val busy = state.afdianOpening != null
        val proReady = proAllowed && !busy && !initialPlanPending
        binding.buyProButton.isEnabled = proReady
        binding.buyProButton.alpha = if (proReady) 1f else 0.45f
        binding.buyProButton.text = when {
            state.afdianOpening == CloverProduct.PRO -> getString(R.string.membership_afdian_opening)
            !proAllowed -> getString(R.string.membership_pro_disabled_on_max)
            activeTier == CloverTier.PRO -> getString(R.string.membership_renew_pro, proPrice)
            else -> getString(R.string.membership_buy_pro, proPrice)
        }

        val maxReady = !busy
        binding.buyMaxButton.isEnabled = maxReady
        binding.buyMaxButton.alpha = if (maxReady) 1f else 0.45f
        binding.buyMaxButton.text = when {
            state.afdianOpening == CloverProduct.MAX -> getString(R.string.membership_afdian_opening)
            activeTier == CloverTier.MAX -> getString(R.string.membership_renew_max, maxPrice)
            else -> getString(R.string.membership_buy_max, maxPrice)
        }
    }

    private fun launchAfdianCheckout(product: CloverProduct) {
        if (afdianCheckoutProduct.value != null) return
        val uid = Settings.loggedInAccount.user?.id ?: -1L
        if (uid <= 0L) {
            launchSuspend {
                alertNotice(title = getString(R.string.membership_title), message = "请先登录 Pixiv 账号后再购买")
            }
            return
        }
        val activeTier = MembershipStore.currentTier()
        if (!canPurchaseProduct(activeTier, product)) {
            launchSuspend {
                alertNotice(
                    title = getString(R.string.membership_title),
                    message = "当前已是 MAX 会员，不支持降级购买 PRO；如需续费请直接购买 MAX",
                )
            }
            return
        }
        afdianCheckoutProduct.value = product
        viewLifecycleOwner.lifecycleScope.launch {
            val outcome = BillingApiClient.instance.requestAfdianCheckout(
                uid = uid,
                plan = product.tier.planKey,
                months = product.months,
                entry = checkoutEntry,
            )
            afdianCheckoutProduct.value = null
            if (!isAdded) return@launch
            when (outcome) {
                is AfdianCheckoutOutcome.Success -> {
                    val baseline = MembershipStore.state.value.plan
                    pendingAfdianSinceElapsedMs = SystemClock.elapsedRealtime()
                    pendingAfdianBaselineOwned = baseline?.ownedKey
                    pendingAfdianBaselineExpiresAt = baseline?.ownedExpiresAt ?: -1L
                    afdianWaitingNotice.value = true
                    requireContext().openWebPageWithSystemBrowser(outcome.url)
                }
                AfdianCheckoutOutcome.Unavailable -> {
                    alertNotice(
                        title = getString(R.string.membership_title),
                        message = getString(R.string.membership_afdian_unavailable),
                    )
                }
                is AfdianCheckoutOutcome.Failure -> {
                    alertNotice(
                        title = getString(R.string.membership_title),
                        message = getString(R.string.membership_afdian_checkout_failed),
                    )
                }
            }
        }
    }

    private fun watchAfdianFulfilment() {
        if (afdianWatchJob?.isActive == true) return
        afdianWatchJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && pendingAfdianSinceElapsedMs > 0L) {
                val snapshot = MembershipStore.refresh(force = true)
                if (hasAfdianPlanAdvanced(snapshot)) {
                    clearAfdianPending()
                    val tierLabel = snapshot.activeTier().badgeLabel ?: "PRO / MAX"
                    showPush(
                        title = getString(R.string.membership_title),
                        body = getString(R.string.membership_afdian_arrived, tierLabel),
                    )
                    break
                }
                val waited = SystemClock.elapsedRealtime() - pendingAfdianSinceElapsedMs
                if (waited >= AFDIAN_WATCH_WINDOW_MS) {
                    clearAfdianPending()
                    showPush(
                        title = getString(R.string.membership_title),
                        body = getString(R.string.membership_afdian_still_pending),
                    )
                    break
                }
                delay(if (waited < AFDIAN_WATCH_FAST_WINDOW_MS) AFDIAN_POLL_FAST_MS else AFDIAN_POLL_SLOW_MS)
            }
        }
    }

    private fun hasAfdianPlanAdvanced(snapshot: MembershipSnapshot): Boolean {
        val plan = snapshot.plan ?: return false
        val newTier = snapshot.activeTier()
        if (newTier == CloverTier.FREE) return false
        val oldTier = CloverTier.fromPlanKey(pendingAfdianBaselineOwned)
        if (newTier.level > oldTier.level) return true
        val newExp = plan.ownedExpiresAt ?: return false
        return newExp > pendingAfdianBaselineExpiresAt
    }

    private fun clearAfdianPending() {
        pendingAfdianSinceElapsedMs = 0L
        pendingAfdianBaselineOwned = null
        pendingAfdianBaselineExpiresAt = -1L
        afdianWaitingNotice.value = false
    }

    private fun showAfdianClaimDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = getString(R.string.membership_afdian_claim_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val padH = dipToPx(20f)
        val padV = dipToPx(8f)
        val container = FrameLayout(ctx).apply {
            setPadding(padH, padV, padH, padV)
            addView(input)
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.membership_afdian_claim_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.membership_afdian_claim_confirm) { _, _ ->
                submitAfdianClaim(input.text?.toString().orEmpty())
            }
            .show()
    }

    private fun submitAfdianClaim(rawOrderNo: String) {
        if (afdianClaimInFlight) return
        val orderNo = rawOrderNo.filter(Char::isDigit)
        if (!AFDIAN_ORDER_NO_PATTERN.matches(orderNo)) {
            showPush(body = getString(R.string.membership_afdian_claim_bad))
            return
        }
        val uid = Settings.loggedInAccount.user?.id ?: -1L
        if (uid <= 0L) {
            showPush(body = "请先登录 Pixiv 账号后再认领")
            return
        }
        afdianClaimInFlight = true
        viewLifecycleOwner.lifecycleScope.launch {
            val outcome = BillingApiClient.instance.claimAfdianOrder(uid, orderNo)
            afdianClaimInFlight = false
            if (!isAdded) return@launch
            when (outcome) {
                is AfdianClaimOutcome.Success -> {
                    clearAfdianPending()
                    if (outcome.plan != null) {
                        MembershipStore.applyVerifiedPurchase(uid, outcome.plan, emptyList(), null)
                    }
                    MembershipStore.refreshAsync(force = true)
                    showPush(
                        title = getString(R.string.membership_title),
                        body = getString(R.string.membership_afdian_claim_ok),
                    )
                }
                AfdianClaimOutcome.NotFound ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_not_found))
                AfdianClaimOutcome.NotPaid ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_not_paid))
                AfdianClaimOutcome.NotAPlan ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_not_a_plan))
                AfdianClaimOutcome.Taken ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_taken))
                AfdianClaimOutcome.Refused ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_refused))
                AfdianClaimOutcome.BadNumber ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_bad))
                is AfdianClaimOutcome.Retry ->
                    alertNotice(title = getString(R.string.membership_title), message = getString(R.string.membership_afdian_claim_retry))
            }
        }
    }

    private fun handlePurchaseEvent(event: PurchaseEvent) {
        when (event) {
            is PurchaseEvent.Success -> {
                val tierLabel = event.product.tier.badgeLabel ?: event.product.name
                val msg = if (event.alreadyGranted) {
                    getString(R.string.membership_purchase_restored, tierLabel)
                } else {
                    getString(R.string.membership_purchase_success, tierLabel)
                }
                showPush(title = getString(R.string.membership_title), body = msg)
            }
            is PurchaseEvent.Pending -> {
                showPush(body = getString(R.string.membership_purchase_pending))
            }
            is PurchaseEvent.DowngradeBlocked -> {
                launchSuspend { alertNotice(title = getString(R.string.membership_title), message = event.message) }
            }
            is PurchaseEvent.AccountMismatch -> {
                launchSuspend { alertNotice(title = getString(R.string.membership_title), message = event.message) }
            }
            is PurchaseEvent.Error -> {
                launchSuspend { alertNotice(title = getString(R.string.membership_title), message = event.message) }
            }
            PurchaseEvent.Canceled -> Unit
        }
    }

    private data class PlayRenderInputs(
        val snapshot: MembershipSnapshot,
        val offers: Map<CloverProduct, StoreProductOffer>,
        val connectionState: BillingConnectionState,
        val statusMessage: String?,
        val verifying: CloverProduct?,
    )

    private data class MembershipRenderState(
        val snapshot: MembershipSnapshot,
        val offers: Map<CloverProduct, StoreProductOffer>,
        val connectionState: BillingConnectionState,
        val statusMessage: String?,
        val verifying: CloverProduct?,
        val afdianOpening: CloverProduct?,
        val afdianWaiting: Boolean,
    )

    companion object {
        const val ARG_ENTRY = "entry"

        private const val STATE_AFDIAN_PENDING_SINCE = "afdian_pending_since"
        private const val STATE_AFDIAN_BASELINE_OWNED = "afdian_baseline_owned"
        private const val STATE_AFDIAN_BASELINE_EXPIRES = "afdian_baseline_expires"

        private const val AFDIAN_POLL_FAST_MS = 5_000L
        private const val AFDIAN_POLL_SLOW_MS = 20_000L
        private const val AFDIAN_WATCH_FAST_WINDOW_MS = 30_000L
        private const val AFDIAN_WATCH_WINDOW_MS = 5 * 60_000L + 30_000L
        private val AFDIAN_ORDER_NO_PATTERN = Regex("^[0-9]{6,40}$")

        fun args(entry: String): Bundle = bundleOf(ARG_ENTRY to entry)
    }
}

internal fun applyTierPill(badge: TextView, tier: CloverTier, freeLabel: String = "FREE") {
    when (tier) {
        CloverTier.MAX -> {
            badge.text = "MAX"
            badge.setBackgroundResource(R.drawable.bg_membership_pill_max)
            badge.setTextColor(0xFFFFC85C.toInt())
        }
        CloverTier.PRO -> {
            badge.text = "PRO"
            badge.setBackgroundResource(R.drawable.bg_membership_pill_pro)
            badge.setTextColor(0xFF5BB0FF.toInt())
        }
        CloverTier.FREE -> {
            badge.text = freeLabel
            badge.setBackgroundResource(R.drawable.bg_membership_pill_free)
            badge.setTextColor(0xCCFFFFFF.toInt())
        }
    }
}

internal fun formatMembershipSummaryLabel(
    snapshot: MembershipSnapshot?,
    freeLabel: String,
    activeTemplate: (tier: String, days: Int) -> String,
): String {
    if (snapshot == null) return freeLabel
    val nowMs = snapshot.effectiveNowMs()
    val tier = snapshot.activeTier()
    if (tier == CloverTier.FREE) return freeLabel
    val label = tier.badgeLabel ?: return freeLabel
    val days = snapshot.plan?.remainingDays(nowMs)
    return if (days != null) activeTemplate(label, days) else label
}

private fun formatQuotaNumber(value: Double): String {
    val rounded = value.toLong()
    return if (value == rounded.toDouble()) rounded.toString() else String.format(Locale.ROOT, "%.1f", value)
}
