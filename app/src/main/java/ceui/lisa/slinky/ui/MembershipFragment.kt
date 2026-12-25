package ceui.lisa.slinky.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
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
import ceui.lisa.slinky.billing.QuotaWindow
import ceui.lisa.slinky.billing.StoreProductOffer
import ceui.lisa.slinky.billing.canPurchaseProduct
import ceui.lisa.slinky.databinding.FragmentMembershipBinding
import ceui.lisa.slinky.dipToPx
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.showPush
import ceui.lisa.slinky.ui.dialog.alertNotice
import ceui.lisa.slinky.utils.binding_loadUserHead
import ceui.lisa.slinky.utils.openWebPageWithSystemBrowser
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout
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

    private var programmaticTabSelect: Boolean = false
    private var suppressScrollTabSyncUntilMs: Long = 0L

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
        binding.accountAvatar.binding_loadUserHead(user)
        binding.accountName.text = user?.name ?: "Pixiv"
        binding.accountUid.text = if ((user?.id ?: -1L) > 0L) "UID ${user?.id}" else ""

        setupCollapsingHeaderAndTabs()
        populatePlanFeatures()

        val usePlayBilling = PlayBillingManager.isBillingSupported

        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(0xFF181920.toInt())
        binding.swipeRefresh.setColorSchemeColors(0xFFFFFFFF.toInt(), 0xFFF5CE75.toInt())
        binding.swipeRefresh.setOnRefreshListener {
            MembershipStore.refreshAsync(force = true)
            if (usePlayBilling && PlayBillingManager.offers.value.isEmpty()) {
                PlayBillingManager.refreshCatalog()
            }
        }

        val onProClick = {
            if (usePlayBilling) {
                PlayBillingManager.launchPurchase(requireActivity(), CloverProduct.PRO)
            } else {
                launchAfdianCheckout(CloverProduct.PRO)
            }
        }
        val onMaxClick = {
            if (usePlayBilling) {
                PlayBillingManager.launchPurchase(requireActivity(), CloverProduct.MAX)
            } else {
                launchAfdianCheckout(CloverProduct.MAX)
            }
        }

        binding.buyProButton.setOnClick { onProClick() }
        binding.proPlanCard.setOnClick {
            if (binding.buyProButton.isEnabled) onProClick()
        }
        binding.buyMaxButton.setOnClick { onMaxClick() }
        binding.maxPlanCard.setOnClick {
            if (binding.buyMaxButton.isEnabled) onMaxClick()
        }

        binding.retryCatalogBtn.setOnClick {
            PlayBillingManager.refreshCatalog()
        }
        binding.restoreButton.setOnClick {
            if (usePlayBilling) {
                PlayBillingManager.syncPendingPurchasesAsync(userInitiated = true)
                MembershipStore.refreshAsync(force = true)
                showPush(body = getString(R.string.membership_restore_link))
            } else {
                MembershipStore.refreshAsync(force = true)
                showPush(body = getString(R.string.membership_refresh_link))
            }
        }
        binding.claimAfdianButton.setOnClick {
            showAfdianClaimDialog()
        }

        if (!usePlayBilling) {
            binding.restoreButton.text = getString(R.string.membership_refresh_link)
            binding.footerLinkDivider.isVisible = true
            binding.claimAfdianButton.isVisible = true
            binding.footerDisclaimer.text = getString(R.string.membership_afdian_footer_disclaimer)
            binding.retryCatalogBtn.isVisible = false
        } else {
            binding.restoreButton.text = getString(R.string.membership_restore_link)
            binding.footerLinkDivider.isVisible = false
            binding.claimAfdianButton.isVisible = false
            binding.footerDisclaimer.text = getString(R.string.membership_footer_disclaimer)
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

    private fun setupCollapsingHeaderAndTabs() {
        val actionBarHeight = requireContext().resolveActionBarHeightPx()
        val statusTopGap = dipToPx(6f)
        val baseStatusH = binding.accountStatusSection.paddingLeft
        val baseScrollH = binding.scrollContent.paddingLeft
        val baseBottomPad = dipToPx(40f)
        binding.membershipCoordinator.doOnApplyWindowInsets { _, insets, _ ->
            val safe = insets.safeDrawingInsets()
            applyToolbarInsets(safe)
            val pinnedToolbarHeight = safe.top + actionBarHeight
            if (binding.collapsingToolbar.minimumHeight != pinnedToolbarHeight) {
                binding.collapsingToolbar.minimumHeight = pinnedToolbarHeight
            }
            binding.accountStatusSection.updatePadding(
                left = baseStatusH + safe.left,
                top = pinnedToolbarHeight + statusTopGap,
                right = baseStatusH + safe.right,
            )
            binding.pinnedTabsContainer.updatePadding(
                left = safe.left,
                right = safe.right,
            )
            binding.scrollContent.updatePadding(
                left = baseScrollH + safe.left,
                right = baseScrollH + safe.right,
                bottom = baseBottomPad + safe.bottom,
            )
            insets
        }

        binding.appBar.addOnOffsetChangedListener(
            AppBarLayout.OnOffsetChangedListener { appBar, verticalOffset ->
                val range = appBar.totalScrollRange
                val fraction = if (range > 0) (-verticalOffset).toFloat() / range else 0f
                binding.swipeRefresh.isEnabled = verticalOffset == 0
                binding.accountStatusSection.alpha = (1f - fraction * 1.35f).coerceIn(0f, 1f)
                val scrimAlpha = ((fraction - 0.55f) / 0.45f).coerceIn(0f, 1f)
                binding.toolbarContainer.setBackgroundColor(
                    ColorUtils.setAlphaComponent(0xFF09090B.toInt(), (scrimAlpha * 250f).toInt()),
                )
            },
        )

        binding.planTabs.apply {
            removeAllTabs()
            addTab(newTab().setText(R.string.membership_tab_pro), true)
            addTab(newTab().setText(R.string.membership_tab_max), false)
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    if (programmaticTabSelect) return
                    scrollToSection(tab.position)
                }

                override fun onTabUnselected(tab: TabLayout.Tab) = Unit
                override fun onTabReselected(tab: TabLayout.Tab) {
                    scrollToSection(tab.position)
                }
            })
        }

        binding.contentScroll.setOnScrollChangeListener(
            NestedScrollView.OnScrollChangeListener { v, _, scrollY, _, _ ->
                if (SystemClock.elapsedRealtime() < suppressScrollTabSyncUntilMs) return@OnScrollChangeListener
                val maxAnchor = (binding.maxPlanCard.top - dipToPx(120f)).coerceAtLeast(1)
                val atBottom = !v.canScrollVertically(1) && scrollY > 0
                val targetIndex = if (scrollY >= maxAnchor || atBottom) 1 else 0
                if (binding.planTabs.selectedTabPosition != targetIndex) {
                    programmaticTabSelect = true
                    binding.planTabs.getTabAt(targetIndex)?.select()
                    programmaticTabSelect = false
                }
            },
        )
    }

    private fun scrollToSection(index: Int) {
        suppressScrollTabSyncUntilMs = SystemClock.elapsedRealtime() + 500L
        val gap = dipToPx(12f)
        if (index == 0) {
            binding.contentScroll.smoothScrollTo(0, 0)
        } else {
            binding.appBar.setExpanded(false, true)
            binding.contentScroll.smoothScrollTo(0, (binding.maxPlanCard.top - gap).coerceAtLeast(0))
        }
    }

    private fun populatePlanFeatures() {
        populateFeatureList(binding.proFeaturesContainer, isMax = false)
        populateFeatureList(binding.maxFeaturesContainer, isMax = true)
    }

    private fun populateFeatureList(host: LinearLayout, isMax: Boolean) {
        host.removeAllViews()
        val inflater = LayoutInflater.from(requireContext())
        val specs = if (isMax) MAX_FEATURES else PRO_FEATURES
        val iconBg = if (isMax) R.drawable.bg_membership_icon_max else R.drawable.bg_membership_icon_pro
        val iconTint = if (isMax) COLOR_GOLD_ACCENT else 0xFFD8E8FF.toInt()
        specs.forEach { spec ->
            val row = inflater.inflate(R.layout.item_membership_feature_row, host, false)
            row.findViewById<View>(R.id.feature_icon_box).setBackgroundResource(iconBg)
            row.findViewById<ImageView>(R.id.feature_icon).apply {
                setImageResource(spec.iconRes)
                imageTintList = ColorStateList.valueOf(iconTint)
            }
            row.findViewById<TextView>(R.id.feature_title).setText(spec.titleRes)
            row.findViewById<TextView>(R.id.feature_subtitle).setText(spec.subRes)
            host.addView(row)
        }
    }

    private fun render(state: MembershipRenderState) {
        val snapshot = state.snapshot
        if (!snapshot.loading && binding.swipeRefresh.isRefreshing) {
            binding.swipeRefresh.isRefreshing = false
        }

        val nowMs = snapshot.effectiveNowMs()
        val activeTier = snapshot.activeTier()
        val expiresAt = snapshot.plan?.ownedExpiresAt
        val remainingDays = snapshot.plan?.remainingDays(nowMs)
        val formattedDate = expiresAt?.let {
            SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(it))
        }

        // Flat user identity strip (no outer card)
        binding.accountAvatar.borderColor = when (activeTier) {
            CloverTier.MAX -> COLOR_GOLD_ACCENT
            CloverTier.PRO -> COLOR_BLUE_ACCENT
            CloverTier.FREE -> 0x26FFFFFF
        }

        val tierLabel = activeTier.badgeLabel
        binding.membershipExpiryText.text = when {
            activeTier != CloverTier.FREE && tierLabel != null && remainingDays != null ->
                getString(R.string.membership_status_expires_compact, tierLabel, remainingDays)
            snapshot.loading -> "正在同步会员状态…"
            else -> getString(R.string.membership_status_free_compact)
        }
        binding.membershipExpiryText.setTextColor(
            when (activeTier) {
                CloverTier.MAX -> COLOR_GOLD_ACCENT
                CloverTier.PRO -> COLOR_BLUE_ACCENT
                CloverTier.FREE -> 0x7AFFFFFF
            },
        )

        renderQuotaTiles(snapshot, nowMs)

        // Plan blocks active state highlight
        val isProOwned = activeTier == CloverTier.PRO
        val isMaxOwned = activeTier == CloverTier.MAX

        binding.proPlanCard.setBackgroundResource(
            if (isProOwned) R.drawable.bg_membership_surface_pro_active else R.drawable.bg_membership_surface_pro,
        )
        binding.proBadgePill.isVisible = isProOwned
        binding.proSubtitleText.text = when {
            isProOwned && formattedDate != null && remainingDays != null ->
                getString(R.string.membership_plan_current_expiry, formattedDate, remainingDays)
            isMaxOwned -> getString(R.string.membership_pro_lower_desc)
            else -> getString(R.string.membership_pro_tagline)
        }
        binding.proSubtitleText.setTextColor(
            when {
                isProOwned -> COLOR_BLUE_ACCENT
                isMaxOwned -> 0x66FFFFFF
                else -> 0x8CFFFFFF.toInt()
            },
        )

        binding.maxPlanCard.setBackgroundResource(
            if (isMaxOwned) R.drawable.bg_membership_surface_max_active else R.drawable.bg_membership_surface_max,
        )
        binding.maxBadgePill.text = getString(
            if (isMaxOwned) R.string.membership_plan_current_badge else R.string.membership_max_recommended,
        )
        binding.maxSubtitleText.text = when {
            isMaxOwned && formattedDate != null && remainingDays != null ->
                getString(R.string.membership_plan_current_expiry, formattedDate, remainingDays)
            else -> getString(R.string.membership_max_tagline)
        }
        binding.maxSubtitleText.setTextColor(if (isMaxOwned) COLOR_GOLD_ACCENT else 0x8CFFFFFF.toInt())

        val initialPlanPending = snapshot.loading && snapshot.plan == null
        val proAllowed = canPurchaseProduct(activeTier, CloverProduct.PRO)

        if (!PlayBillingManager.isBillingSupported) {
            renderAfdianPlans(state, activeTier, initialPlanPending, proAllowed)
            return
        }

        val notice = when {
            state.verifying != null -> getString(R.string.membership_verifying)
            state.connectionState == BillingConnectionState.LOADING && state.offers.isEmpty() ->
                "正在加载 Google Play 价格…"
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
        binding.buyProButton.alpha = if (proReady) 1f else 0.38f
        binding.buyProButton.text = when {
            state.verifying == CloverProduct.PRO -> getString(R.string.membership_verifying)
            !proAllowed -> getString(R.string.membership_pro_disabled_on_max)
            isProOwned -> getString(R.string.membership_renew_pro, proPrice)
            else -> getString(R.string.membership_buy_pro, proPrice)
        }

        val maxReady = maxOffer != null && !isVerifying
        binding.buyMaxButton.isEnabled = maxReady
        binding.buyMaxButton.alpha = if (maxReady) 1f else 0.38f
        binding.buyMaxButton.text = when {
            state.verifying == CloverProduct.MAX -> getString(R.string.membership_verifying)
            isMaxOwned -> getString(R.string.membership_renew_max, maxPrice)
            else -> getString(R.string.membership_buy_max, maxPrice)
        }
    }

    private fun renderAfdianPlans(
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
        binding.buyProButton.alpha = if (proReady) 1f else 0.38f
        binding.buyProButton.text = when {
            state.afdianOpening == CloverProduct.PRO -> getString(R.string.membership_afdian_opening)
            !proAllowed -> getString(R.string.membership_pro_disabled_on_max)
            activeTier == CloverTier.PRO -> getString(R.string.membership_renew_pro, proPrice)
            else -> getString(R.string.membership_buy_pro, proPrice)
        }

        val maxReady = !busy
        binding.buyMaxButton.isEnabled = maxReady
        binding.buyMaxButton.alpha = if (maxReady) 1f else 0.38f
        binding.buyMaxButton.text = when {
            state.afdianOpening == CloverProduct.MAX -> getString(R.string.membership_afdian_opening)
            activeTier == CloverTier.MAX -> getString(R.string.membership_renew_max, maxPrice)
            else -> getString(R.string.membership_buy_max, maxPrice)
        }
    }

    private fun renderQuotaTiles(snapshot: MembershipSnapshot, nowMs: Long) {
        val isPixivPremium = Settings.loggedInAccount.user?.isPremium() == true
        val quotas = snapshot.quotas
        val showRow = quotas.isNotEmpty() || isPixivPremium
        binding.quotaTilesRow.isVisible = showRow
        if (!showRow) return

        val host = binding.quotaTilesRow
        host.removeAllViews()
        val inflater = LayoutInflater.from(requireContext())
        val gapPx = dipToPx(10f)

        if (isPixivPremium && quotas.isEmpty()) {
            val tile = inflater.inflate(R.layout.item_membership_quota_tile, host, false)
            tile.findViewById<TextView>(R.id.quota_title).apply {
                text = getString(R.string.membership_quota_premium_title)
                setTextColor(COLOR_GOLD_ACCENT)
            }
            tile.findViewById<TextView>(R.id.quota_percent).apply {
                text = getString(R.string.membership_quota_unlimited)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0xD9FFFFFF.toInt())
            }
            tile.findViewById<View>(R.id.quota_progress).isVisible = false
            tile.findViewById<TextView>(R.id.quota_reset).text =
                getString(R.string.membership_quota_premium_desc)
            host.addView(tile)
            return
        }

        quotas.take(2).forEachIndexed { index, window ->
            val tile = inflater.inflate(R.layout.item_membership_quota_tile, host, false)
            if (index > 0) {
                (tile.layoutParams as? LinearLayout.LayoutParams)?.marginStart = gapPx
            }
            bindQuotaTile(tile, window, nowMs)
            host.addView(tile)
        }
    }

    private fun bindQuotaTile(tile: View, window: QuotaWindow, nowMs: Long) {
        val titleView = tile.findViewById<TextView>(R.id.quota_title)
        val percentView = tile.findViewById<TextView>(R.id.quota_percent)
        val bar = tile.findViewById<ProgressBar>(R.id.quota_progress)
        val resetView = tile.findViewById<TextView>(R.id.quota_reset)

        titleView.text = when {
            window.key.equals("session", ignoreCase = true) -> getString(R.string.membership_quota_window_session)
            window.key.contains("week", ignoreCase = true) || window.windowHours >= 100.0 ->
                getString(R.string.membership_quota_window_weekly)
            window.windowHours > 0.0 -> getString(R.string.membership_quota_window_generic, window.windowHours.toInt())
            else -> window.key
        }
        resetView.text = formatQuotaReset(window.resetsAt, nowMs)

        val unlimited = window.remaining == null || window.max <= 0.0
        if (unlimited) {
            percentView.text = getString(R.string.membership_quota_unlimited)
            percentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            percentView.setTextColor(0xCCFFFFFF.toInt())
            bar.isVisible = false
        } else {
            val rawPercent = (window.used * 100.0 / window.max).toInt().coerceIn(0, 100)
            val accent = quotaAccentColor(rawPercent)
            percentView.text = if (window.used > 0.0 && rawPercent == 0) "<1%" else "$rawPercent%"
            percentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            percentView.setTextColor(if (rawPercent < QUOTA_WARN_PERCENT) 0xFFFFFFFF.toInt() else accent)
            bar.isVisible = true
            bar.progress = rawPercent
            bar.progressTintList = ColorStateList.valueOf(accent)
            bar.progressBackgroundTintList = ColorStateList.valueOf(0x1CFFFFFF)
        }
    }

    @ColorInt
    private fun quotaAccentColor(percent: Int): Int {
        if (percent < QUOTA_WARN_PERCENT) return COLOR_QUOTA_NORMAL
        val fraction = ((percent - QUOTA_WARN_PERCENT).toFloat() / (100 - QUOTA_WARN_PERCENT)).coerceIn(0f, 1f)
        return ColorUtils.blendARGB(COLOR_QUOTA_WARN, COLOR_QUOTA_DANGER, fraction)
    }

    private fun formatQuotaReset(resetsAt: Long?, nowMs: Long): String {
        if (resetsAt == null) return getString(R.string.membership_quota_not_started)
        val remainMs = resetsAt - nowMs
        if (remainMs <= 0L) return getString(R.string.membership_quota_resetting)
        val totalMin = ((remainMs + 59_999L) / 60_000L).coerceAtLeast(1L)
        val days = totalMin / (24 * 60)
        val hours = (totalMin % (24 * 60)) / 60
        val mins = totalMin % 60
        val dur = when {
            days > 0L -> if (hours > 0L) "${days} 天 ${hours} 小时" else "${days} 天"
            hours > 0L -> if (mins > 0L) "${hours} 小时 ${mins} 分" else "${hours} 小时"
            else -> "${mins} 分"
        }
        return getString(R.string.membership_quota_resets_in, dur)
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

    private data class FeatureSpec(
        @DrawableRes val iconRes: Int,
        @StringRes val titleRes: Int,
        @StringRes val subRes: Int,
    )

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

        private const val COLOR_GOLD_ACCENT = 0xFFF5CE75.toInt()
        private const val COLOR_BLUE_ACCENT = 0xFF7AC1FF.toInt()
        private const val COLOR_QUOTA_NORMAL = 0xFF4AA8FF.toInt()
        private const val COLOR_QUOTA_WARN = 0xFFFBBF24.toInt()
        private const val COLOR_QUOTA_DANGER = 0xFFF43F5E.toInt()
        private const val QUOTA_WARN_PERCENT = 60

        private const val STATE_AFDIAN_PENDING_SINCE = "afdian_pending_since"
        private const val STATE_AFDIAN_BASELINE_OWNED = "afdian_baseline_owned"
        private const val STATE_AFDIAN_BASELINE_EXPIRES = "afdian_baseline_expires"

        private const val AFDIAN_POLL_FAST_MS = 5_000L
        private const val AFDIAN_POLL_SLOW_MS = 20_000L
        private const val AFDIAN_WATCH_FAST_WINDOW_MS = 30_000L
        private const val AFDIAN_WATCH_WINDOW_MS = 5 * 60_000L + 30_000L
        private val AFDIAN_ORDER_NO_PATTERN = Regex("^[0-9]{6,40}$")

        private val PRO_FEATURES = listOf(
            FeatureSpec(R.drawable.ic_membership_bolt, R.string.membership_pro_feat_1_title, R.string.membership_pro_feat_1_sub),
            FeatureSpec(R.drawable.ic_membership_star, R.string.membership_pro_feat_2_title, R.string.membership_pro_feat_2_sub),
            FeatureSpec(R.drawable.ic_membership_sync, R.string.membership_pro_feat_3_title, R.string.membership_pro_feat_3_sub),
            FeatureSpec(R.drawable.ic_membership_shield, R.string.membership_pro_feat_4_title, R.string.membership_pro_feat_4_sub),
        )

        private val MAX_FEATURES = listOf(
            FeatureSpec(R.drawable.ic_membership_bolt, R.string.membership_max_feat_1_title, R.string.membership_max_feat_1_sub),
            FeatureSpec(R.drawable.ic_membership_crown, R.string.membership_max_feat_2_title, R.string.membership_max_feat_2_sub),
            FeatureSpec(R.drawable.ic_membership_sync, R.string.membership_max_feat_3_title, R.string.membership_max_feat_3_sub),
            FeatureSpec(R.drawable.ic_membership_shield, R.string.membership_max_feat_4_title, R.string.membership_max_feat_4_sub),
        )

        fun args(entry: String): Bundle = bundleOf(ARG_ENTRY to entry)
    }
}

internal fun applyTierPill(badge: TextView, tier: CloverTier, freeLabel: String = "FREE") {
    when (tier) {
        CloverTier.MAX -> {
            badge.text = "MAX"
            badge.setBackgroundResource(R.drawable.bg_membership_pill_max)
            badge.setTextColor(0xFF140F05.toInt())
        }
        CloverTier.PRO -> {
            badge.text = "PRO"
            badge.setBackgroundResource(R.drawable.bg_membership_pill_pro)
            badge.setTextColor(0xFFFFFFFF.toInt())
        }
        CloverTier.FREE -> {
            badge.text = freeLabel
            badge.setBackgroundResource(R.drawable.bg_membership_pill_free)
            badge.setTextColor(0xD9FFFFFF.toInt())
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
