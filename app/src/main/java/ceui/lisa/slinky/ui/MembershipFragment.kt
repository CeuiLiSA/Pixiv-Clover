package ceui.lisa.slinky.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.slinky.R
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
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.showPush
import ceui.lisa.slinky.ui.dialog.alertNotice
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MembershipFragment : NavFragment(R.layout.fragment_membership) {

    private val binding by viewBinding(FragmentMembershipBinding::bind)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        actionbarContent.title.value = getString(R.string.membership_title)

        val user = Settings.loggedInAccount.user
        binding.accountName.text = user?.name ?: "Pixiv"
        binding.accountUid.text = if ((user?.id ?: -1L) > 0L) "UID ${user?.id}" else ""

        binding.buyProButton.setOnClick {
            PlayBillingManager.launchPurchase(requireActivity(), CloverProduct.PRO)
        }
        binding.buyMaxButton.setOnClick {
            PlayBillingManager.launchPurchase(requireActivity(), CloverProduct.MAX)
        }
        binding.retryCatalogBtn.setOnClick {
            PlayBillingManager.refreshCatalog()
        }
        binding.restoreButton.setOnClick {
            if (PlayBillingManager.isBillingSupported) {
                PlayBillingManager.syncPendingPurchasesAsync(userInitiated = true)
            }
            MembershipStore.refreshAsync(force = true)
            showPush(body = getString(R.string.membership_restore_button))
        }

        if (!PlayBillingManager.isBillingSupported) {
            binding.proPlanCard.isVisible = false
            binding.maxPlanCard.isVisible = false
            binding.billingNoticeBox.isVisible = true
            binding.billingNoticeText.text = getString(R.string.membership_github_notice)
            binding.retryCatalogBtn.isVisible = false
            binding.footerDisclaimer.isVisible = false
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        MembershipStore.state,
                        PlayBillingManager.offers,
                        PlayBillingManager.connectionState,
                        PlayBillingManager.statusMessage,
                        PlayBillingManager.verifyingProduct,
                    ) { snapshot, offers, conn, status, verifying ->
                        MembershipRenderState(snapshot, offers, conn, status, verifying)
                    }.collect(::render)
                }
                launch {
                    PlayBillingManager.events.collect(::handlePurchaseEvent)
                }
            }
        }

        MembershipStore.refreshAsync(force = true)
        if (PlayBillingManager.isBillingSupported) {
            if (PlayBillingManager.offers.value.isEmpty()) {
                PlayBillingManager.refreshCatalog()
            }
            PlayBillingManager.syncPendingPurchasesAsync(userInitiated = false)
        }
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

        if (!PlayBillingManager.isBillingSupported) return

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
        val initialPlanPending = snapshot.loading && snapshot.plan == null
        val proAllowed = canPurchaseProduct(activeTier, CloverProduct.PRO)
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

    private data class MembershipRenderState(
        val snapshot: MembershipSnapshot,
        val offers: Map<CloverProduct, StoreProductOffer>,
        val connectionState: BillingConnectionState,
        val statusMessage: String?,
        val verifying: CloverProduct?,
    )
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
