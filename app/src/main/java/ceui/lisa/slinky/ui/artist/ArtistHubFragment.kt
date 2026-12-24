package ceui.lisa.slinky.ui.artist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.slinky.R
import ceui.lisa.slinky.databinding.FragmentArtistHubBinding
import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.ObjectPool
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.artist.ArtistHubArchiveLens
import ceui.lisa.slinky.network.artist.ArtistHubClient
import ceui.lisa.slinky.network.artist.ArtistHubQuery
import ceui.lisa.slinky.network.artist.ArtistHubSort
import ceui.lisa.slinky.network.artist.ArtistHubStatsResponse
import ceui.lisa.slinky.network.artist.ArtistHubStatsState
import ceui.lisa.slinky.network.artist.ArtistHubTab
import ceui.lisa.slinky.network.artist.ArtistHubViewerKey
import ceui.lisa.slinky.network.artist.shouldResetTagsOnRatingChange
import ceui.lisa.slinky.styles.ProgressTextButton
import ceui.lisa.slinky.ui.MembershipFragment
import ceui.lisa.slinky.ui.NavFragment
import ceui.lisa.slinky.ui.didClickFollowUser
import ceui.lisa.slinky.ui.didLongClickFollowUser
import ceui.lisa.slinky.ui.formatRankCount
import ceui.lisa.slinky.ui.performBack
import ceui.lisa.slinky.utils.toGlideUrl
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.MultiTransformation
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import jp.wasabeef.glide.transformations.BlurTransformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.abs

private const val HERO_SHEET_OVERLAP_DP = 22

internal class ArtistHubViewModel : ViewModel() {

    private val client = ArtistHubClient.instance

    private val _viewerKey = MutableStateFlow(currentViewerKey())
    val viewerKey: StateFlow<ArtistHubViewerKey> = _viewerKey.asStateFlow()

    private val _activeTab = MutableStateFlow(ArtistHubTab.EXPLORE)
    val activeTab: StateFlow<ArtistHubTab> = _activeTab.asStateFlow()

    private val _exploreQuery = MutableStateFlow(ArtistHubQuery())
    val exploreQuery: StateFlow<ArtistHubQuery> = _exploreQuery.asStateFlow()

    private val _requestTag = MutableStateFlow<String?>(null)
    val requestTag: StateFlow<String?> = _requestTag.asStateFlow()

    private val _requestSort = MutableStateFlow(ArtistHubSort.POPULAR)
    val requestSort: StateFlow<ArtistHubSort> = _requestSort.asStateFlow()

    private val _selectedTag = MutableStateFlow<String?>(null)
    val selectedTag: StateFlow<String?> = _selectedTag.asStateFlow()

    private val _tagRequestOnly = MutableStateFlow(false)
    val tagRequestOnly: StateFlow<Boolean> = _tagRequestOnly.asStateFlow()

    private val _archiveLens = MutableStateFlow(ArtistHubArchiveLens.PROLIFIC)
    val archiveLens: StateFlow<ArtistHubArchiveLens> = _archiveLens.asStateFlow()

    private val _selectedTool = MutableStateFlow<String?>(null)
    val selectedTool: StateFlow<String?> = _selectedTool.asStateFlow()

    private val _heroCoverUrl = MutableStateFlow<String?>(null)
    val heroCoverUrl: StateFlow<String?> = _heroCoverUrl.asStateFlow()

    private val _statsState = MutableStateFlow<ArtistHubStatsState>(ArtistHubStatsState.Loading)
    val statsState: StateFlow<ArtistHubStatsState> = _statsState.asStateFlow()

    private var statsJob: Job? = null
    private var loadedStatsR18: Int? = null
    private var initialApplied = false

    fun applyInitialArgsIfUnset(tab: ArtistHubTab, initialTag: String?, initialTool: String?) {
        if (initialApplied) return
        initialApplied = true
        _activeTab.value = tab
        if (!initialTag.isNullOrBlank()) {
            _selectedTag.value = initialTag.trim()
        }
        if (!initialTool.isNullOrBlank()) {
            _archiveLens.value = ArtistHubArchiveLens.TOOL
            _selectedTool.value = initialTool.trim()
        }
    }

    fun selectTab(tab: ArtistHubTab) {
        _activeTab.value = tab
    }

    fun updateExploreQuery(transform: (ArtistHubQuery) -> ArtistHubQuery) {
        _exploreQuery.value = transform(_exploreQuery.value)
    }

    fun resetExploreFilters() {
        _exploreQuery.value = ArtistHubQuery()
    }

    fun selectRequestTag(tag: String?) {
        _requestTag.value = tag
    }

    fun selectRequestSort(sort: ArtistHubSort) {
        _requestSort.value = sort
    }

    fun selectTag(tag: String?) {
        _selectedTag.value = tag
    }

    fun toggleTagRequestOnly() {
        _tagRequestOnly.value = !_tagRequestOnly.value
    }

    fun selectArchiveLens(lens: ArtistHubArchiveLens) {
        _archiveLens.value = lens
    }

    fun selectArchiveTool(toolKey: String) {
        _archiveLens.value = ArtistHubArchiveLens.TOOL
        _selectedTool.value = toolKey
    }

    fun offerHeroCover(url: String?) {
        val clean = url?.trim()?.takeIf { it.startsWith("https://") } ?: return
        if (_heroCoverUrl.value == null) {
            _heroCoverUrl.value = clean
        }
    }

    fun syncViewer() {
        val next = currentViewerKey()
        val prev = _viewerKey.value
        if (prev != next) {
            if (shouldResetTagsOnRatingChange(prev.r18, next.r18)) {
                _selectedTag.value = null
                _requestTag.value = null
                _heroCoverUrl.value = null
            } else if (prev.uid != next.uid) {
                _heroCoverUrl.value = null
            }
            _viewerKey.value = next
        }
        ensureStatsLoaded(next.r18)
    }

    fun ensureStatsLoaded(r18: Int = _viewerKey.value.r18, force: Boolean = false) {
        if (!force && loadedStatsR18 == r18 &&
            (_statsState.value is ArtistHubStatsState.Ready || statsJob?.isActive == true)
        ) {
            return
        }
        statsJob?.cancel()
        loadedStatsR18 = r18
        _statsState.value = ArtistHubStatsState.Loading
        statsJob = viewModelScope.launch {
            try {
                val stats = client.stats(r18 = r18)
                _statsState.value = ArtistHubStatsState.Ready(stats)
                stats.safeHeroBanners().firstOrNull { it.startsWith("https://") }?.let { banner ->
                    _heroCoverUrl.value = banner
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "artistHubStats failed")
                loadedStatsR18 = null
                _statsState.value = ArtistHubStatsState.Error(
                    t.message?.takeIf { it.isNotBlank() } ?: "画师专区快照正在准备中，请稍后再试",
                )
            }
        }
    }

    private fun currentViewerKey(): ArtistHubViewerKey {
        val user = Settings.loggedInAccount.user
        return ArtistHubViewerKey(
            uid = user?.id ?: -1L,
            r18 = user?.x_restrict?.coerceIn(0, 2) ?: 0,
        )
    }
}

/**
 * Flagship «画师专区» (Artist Hub) destination in Pixiv-Clover.
 * Calls the exact same first-party Pixshaft endpoints as Pixiv-Shaft:
 * - `GET /v1/artists/stats`
 * - `GET /v1/artists/directory`
 * - `GET /v1/artists/search`
 */
class ArtistHubFragment :
    NavFragment(R.layout.fragment_artist_hub),
    ArtistHubHostActions,
    ArtistHubSearchOverlayFragment.DismissHost {

    internal val hubModel: ArtistHubViewModel by viewModels()
    private val glide: RequestManager by lazy { Glide.with(this) }

    private var binding: FragmentArtistHubBinding? = null
    private var heroView: ArtistHubHeroView? = null
    private var stickyTabBar: ArtistHubStickyTabBarView? = null
    private var tabMediator: TabLayoutMediator? = null
    private var pageCallback: ViewPager2.OnPageChangeCallback? = null
    private var tabSelectedListener: TabLayout.OnTabSelectedListener? = null
    private var searchBackCallback: OnBackPressedCallback? = null

    private var statusBarInset = 0
    private var navBarInset = 0
    private var appliedToolbarHeightPx = -1
    private var lastAppBarOffset = 0
    private var topChromeOverHero: Boolean? = null
    private var previousLightStatusBar: Boolean = false

    override fun showFakeStatusBar(): Boolean = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = FragmentArtistHubBinding.bind(view)
        binding = b

        val initialTab = ArtistHubTab.fromArg(arguments?.getString(ARG_INITIAL_TAB))
        val initialTag = arguments?.getString(ARG_INITIAL_TAG)
        val initialTool = arguments?.getString(ARG_INITIAL_TOOL)
        hubModel.applyInitialArgsIfUnset(initialTab, initialTag, initialTool)
        hubModel.syncViewer()

        setupChrome(b)
        setupAppBar(b)
        setupViewPager(b)
        setupSearchOverlayBackHandling(b)

        b.topBarContainer.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 0 && h != appliedToolbarHeightPx) {
                v.post { syncToolbarMetrics() }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            statusBarInset = bars.top
            navBarInset = bars.bottom
            b.topBarContainer.updatePadding(top = bars.top)
            syncToolbarMetrics()
            dispatchTabBottomPaddings()
            insets
        }
        ViewCompat.requestApplyInsets(view)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    hubModel.heroCoverUrl.collect { url ->
                        heroView?.bindBackdropUrl(url)
                    }
                }
                launch {
                    hubModel.statsState.collect { state ->
                        heroView?.bindStats(state)
                        updateCollapsedSubtitle(state)
                    }
                }
                launch {
                    hubModel.activeTab.collect { tab ->
                        stickyTabBar?.setActiveTab(tab.ordinal)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val bars = WindowCompat.getInsetsController(requireActivity().window, requireView())
        previousLightStatusBar = bars.isAppearanceLightStatusBars
        bars.isAppearanceLightStatusBars = false
        hubModel.syncViewer()
        syncAppBarCollapse(lastAppBarOffset)
    }

    override fun onPause() {
        view?.let {
            WindowCompat.getInsetsController(requireActivity().window, it)
                .isAppearanceLightStatusBars = previousLightStatusBar
        }
        super.onPause()
    }

    override fun onDestroyView() {
        searchBackCallback?.remove()
        searchBackCallback = null
        tabMediator?.detach()
        tabMediator = null
        pageCallback?.let { binding?.artistHubViewPager?.unregisterOnPageChangeCallback(it) }
        pageCallback = null
        tabSelectedListener?.let { stickyTabBar?.tabLayout?.removeOnTabSelectedListener(it) }
        tabSelectedListener = null
        binding?.artistHubViewPager?.adapter = null
        heroView?.recycleBackdrop()
        heroView = null
        stickyTabBar = null
        binding = null
        topChromeOverHero = null
        appliedToolbarHeightPx = -1
        lastAppBarOffset = 0
        super.onDestroyView()
    }

    // ── ArtistHubHostActions ──────────────────────────────────────────────────

    override fun onHeroCoverCandidate(url: String) {
        hubModel.offerHeroCover(url)
    }

    override fun onSelectTag(tag: String) {
        hubModel.selectTag(tag)
        selectTab(ArtistHubTab.TAGS)
    }

    override fun onSelectTool(toolGroup: String) {
        hubModel.selectArchiveTool(toolGroup)
        selectTab(ArtistHubTab.ARCHIVE)
    }

    override fun openUser(user: User) {
        if (ObjectPool.get<User>(user.id).value == null) {
            ObjectPool.update(user)
        }
        onClickUserImpl(user)
    }

    override fun openIllust(illust: Illust) {
        if (ObjectPool.get<Illust>(illust.id).value == null) {
            ObjectPool.update(illust)
        }
        illust.user?.let { author ->
            if (author.id > 0L && ObjectPool.get<User>(author.id).value == null) {
                ObjectPool.update(author)
            }
        }
        onClickIllustImpl(illust)
    }

    override fun openNovel(novel: Novel) {
        if (ObjectPool.get<Novel>(novel.id).value == null) {
            ObjectPool.update(novel)
        }
        onClickNovelImpl(novel)
    }

    override fun followUser(liveUser: LiveData<User>, button: ProgressTextButton) {
        didClickFollowUser(liveUser, button)
    }

    override fun privateFollowUser(liveUser: LiveData<User>, button: ProgressTextButton) {
        didLongClickFollowUser(liveUser, button)
    }

    override fun openMembership(entry: String) {
        pushFragment(R.id.membershipFragment, MembershipFragment.args(entry))
    }

    override fun dismissArtistSearchOverlay() {
        val host = binding?.artistHubSearchOverlayHost ?: return
        val existing = childFragmentManager.findFragmentById(host.id)
        if (existing != null && isAdded && !childFragmentManager.isStateSaved) {
            childFragmentManager.beginTransaction().remove(existing).commit()
        }
        host.isVisible = false
        searchBackCallback?.isEnabled = false
    }

    private fun openSearchOverlay() {
        val host = binding?.artistHubSearchOverlayHost ?: return
        if (!isAdded || childFragmentManager.isStateSaved) return
        if (childFragmentManager.findFragmentById(host.id) == null) {
            childFragmentManager.beginTransaction()
                .replace(host.id, ArtistHubSearchOverlayFragment(), ArtistHubSearchOverlayFragment.TAG)
                .commit()
        }
        host.isVisible = true
        searchBackCallback?.isEnabled = true
    }

    private fun setupSearchOverlayBackHandling(b: FragmentArtistHubBinding) {
        val hasOverlay = childFragmentManager.findFragmentById(b.artistHubSearchOverlayHost.id) != null
        b.artistHubSearchOverlayHost.isVisible = hasOverlay
        val cb = object : OnBackPressedCallback(hasOverlay) {
            override fun handleOnBackPressed() {
                val overlay = childFragmentManager.findFragmentById(R.id.artist_hub_search_overlay_host)
                    as? ArtistHubSearchOverlayFragment
                if (overlay != null) {
                    overlay.closeOverlay()
                } else {
                    isEnabled = false
                }
            }
        }
        searchBackCallback = cb
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, cb)
    }

    // ── Setup ────────────────────────────────────────────────────────────────

    private fun setupChrome(b: FragmentArtistHubBinding) {
        b.navBackContainer.setOnClickListener { v ->
            v.ahTickHaptic()
            performBack()
        }
        b.navActionContainer.setOnClickListener { v ->
            v.ahTickHaptic()
            openSearchOverlay()
        }
        styleTopChromeButtons(b, overHero = true)
    }

    private fun setupAppBar(b: FragmentArtistHubBinding) {
        val ctx = requireContext()
        val hero = ArtistHubHeroView(
            context = ctx,
            glide = glide,
            onSearchClick = { openSearchOverlay() },
            onPulseClick = { selectTab(ArtistHubTab.REQUEST) },
        )
        val tabBar = ArtistHubStickyTabBarView(
            context = ctx,
            labels = listOf(
                ctx.getString(R.string.artist_hub_tab_explore),
                ctx.getString(R.string.artist_hub_tab_request),
                ctx.getString(R.string.artist_hub_tab_tags),
                ctx.getString(R.string.artist_hub_tab_archive),
            ),
        )
        heroView = hero
        stickyTabBar = tabBar

        b.artistHubAppBar.removeAllViews()
        b.artistHubAppBar.addView(
            hero,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        b.artistHubAppBar.addView(
            tabBar,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = 0
                topMargin = -ctx.ahDp(HERO_SHEET_OVERLAP_DP)
            },
        )
        syncToolbarMetrics()

        b.artistHubAppBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
    }

    private fun setupViewPager(b: FragmentArtistHubBinding) {
        val tabBar = stickyTabBar ?: return
        val pager = b.artistHubViewPager
        pager.isUserInputEnabled = true
        pager.offscreenPageLimit = 1
        pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = ArtistHubTab.entries.size
            override fun createFragment(position: Int): Fragment = when (ArtistHubTab.entries[position]) {
                ArtistHubTab.EXPLORE -> ArtistHubExploreTabFragment()
                ArtistHubTab.REQUEST -> ArtistHubRequestTabFragment()
                ArtistHubTab.TAGS -> ArtistHubTagsTabFragment()
                ArtistHubTab.ARCHIVE -> ArtistHubArchiveTabFragment()
            }
        }
        val mediator = TabLayoutMediator(tabBar.tabLayout, pager) { tab, position ->
            tabBar.configureTab(tab, position)
        }
        mediator.attach()
        tabMediator = mediator

        val startTab = hubModel.activeTab.value
        pager.setCurrentItem(startTab.ordinal, false)
        tabBar.tabLayout.getTabAt(startTab.ordinal)?.select()
        tabBar.setActiveTab(startTab.ordinal)

        val cb = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val tab = ArtistHubTab.entries.getOrElse(position) { ArtistHubTab.EXPLORE }
                hubModel.selectTab(tab)
            }
        }
        pageCallback = cb
        pager.registerOnPageChangeCallback(cb)

        val listener = object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = Unit
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                b.artistHubAppBar.setExpanded(true, true)
                activeTabScrollable()?.scrollPageToTop()
            }
        }
        tabSelectedListener = listener
        tabBar.tabLayout.addOnTabSelectedListener(listener)
    }

    internal fun selectTab(tab: ArtistHubTab) {
        val pager = binding?.artistHubViewPager
        if (pager != null && pager.currentItem != tab.ordinal) {
            pager.setCurrentItem(tab.ordinal, true)
        } else {
            hubModel.selectTab(tab)
        }
    }

    private fun effectiveToolbarHeightPx(): Int {
        val measured = binding?.topBarContainer?.height ?: 0
        return if (measured > 0) measured else statusBarInset + requireContext().ahDp(52)
    }

    private fun syncToolbarMetrics() {
        val b = binding ?: return
        val toolbarH = effectiveToolbarHeightPx()
        heroView?.applyTopToolbarHeight(toolbarH)
        if (b.topBarScrim.layoutParams.height != toolbarH) {
            b.topBarScrim.updateLayoutParams { height = toolbarH }
        }
        if (toolbarH != appliedToolbarHeightPx) {
            appliedToolbarHeightPx = toolbarH
            syncAppBarCollapse(lastAppBarOffset)
        }
    }

    private fun syncAppBarCollapse(verticalOffset: Int) {
        lastAppBarOffset = verticalOffset
        val b = binding ?: return
        val total = b.artistHubAppBar.totalScrollRange
        val fraction = if (total > 0) (abs(verticalOffset).toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f

        dispatchPullToRefreshEnabled(verticalOffset == 0)
        stickyTabBar?.updateCollapseFraction(fraction)
        val chromeAlpha = ((fraction - 0.52f) / 0.48f).coerceIn(0f, 1f)
        b.topBarScrim.alpha = chromeAlpha
        b.topTitleGroup.alpha = chromeAlpha

        val overHero = fraction < 0.72f
        if (topChromeOverHero != overHero) {
            topChromeOverHero = overHero
            styleTopChromeButtons(b, overHero)
        }
    }

    private fun styleTopChromeButtons(b: FragmentArtistHubBinding, overHero: Boolean) {
        val ctx = requireContext()
        val fill = if (overHero) 0x52000000 else 0x1AFFFFFF
        val stroke = if (overHero) 0x33FFFFFF else 0x1FFFFFFF
        val bg = ahShape(ctx.ahDpF(999f), fill, stroke, ctx.ahHairlinePx())
        b.navBackPill.background = bg
        b.navActionPill.background = bg.constantState?.newDrawable()?.mutate() ?: ahShape(
            ctx.ahDpF(999f),
            fill,
            stroke,
            ctx.ahHairlinePx(),
        )
    }

    private fun updateCollapsedSubtitle(state: ArtistHubStatsState) {
        val b = binding ?: return
        val stats = (state as? ArtistHubStatsState.Ready)?.stats
        if (stats != null && stats.total_artists > 0) {
            b.topBarSubtitle.text = getString(
                R.string.artist_hub_hero_pulse_simple,
                formatRankCount(stats.total_artists.toLong()),
                formatRankCount(stats.accept_request_artists.toLong()),
            )
            b.topBarSubtitle.isVisible = true
        } else {
            b.topBarSubtitle.isVisible = false
        }
    }

    internal fun isPullToRefreshEnabled(): Boolean = lastAppBarOffset == 0

    private fun dispatchPullToRefreshEnabled(enabled: Boolean) {
        childFragmentManager.fragments.forEach { fragment ->
            if (fragment is ArtistHubScrollablePage) {
                fragment.setPullToRefreshEnabled(enabled)
            }
        }
    }

    internal fun currentBottomPaddingPx(): Int {
        val ctx = context ?: return navBarInset
        return navBarInset + ctx.ahDp(18)
    }

    private fun dispatchTabBottomPaddings() {
        val bottomPx = currentBottomPaddingPx()
        childFragmentManager.fragments.forEach { fragment ->
            if (fragment is ArtistHubScrollablePage) {
                fragment.applyBottomPadding(bottomPx)
            }
        }
    }

    private fun activeTabScrollable(): ArtistHubScrollablePage? {
        val pos = hubModel.activeTab.value.ordinal
        return childFragmentManager.findFragmentByTag("f$pos") as? ArtistHubScrollablePage
    }

    companion object {
        const val ARG_INITIAL_TAB = "initial_tab"
        const val ARG_INITIAL_TAG = "initial_tag"
        const val ARG_INITIAL_TOOL = "initial_tool"

        fun args(
            initialTab: String? = null,
            initialTag: String? = null,
            initialTool: String? = null,
        ): Bundle = bundleOf(
            ARG_INITIAL_TAB to initialTab,
            ARG_INITIAL_TAG to initialTag,
            ARG_INITIAL_TOOL to initialTool,
        )
    }
}

private class ArtistHubHeroView(
    context: Context,
    private val glide: RequestManager,
    onSearchClick: () -> Unit,
    onPulseClick: () -> Unit,
) : FrameLayout(context) {

    private val backdropImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val heroContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(
            context.ahDp(20),
            context.ahDp(84),
            context.ahDp(20),
            context.ahDp(HERO_SHEET_OVERLAP_DP + 20),
        )
    }

    private val pulseText = context.ahLabel("", 11.5f, bold = true, color = 0xF0FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val pulsePill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.ahDp(11), context.ahDp(6), context.ahDp(10), context.ahDp(6))
        background = ahRipple(
            ahShape(context.ahDpF(999f), 0x26FFFFFF, 0x38FFFFFF, context.ahHairlinePx()),
            context.ahDpF(999f),
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { v ->
            v.ahTickHaptic()
            onPulseClick()
        }
        val dot = View(context).apply {
            background = ahShape(context.ahDpF(99f), 0xFF34D399.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(dot, LinearLayout.LayoutParams(context.ahDp(6), context.ahDp(6)).apply { marginEnd = context.ahDp(7) })
        addView(pulseText, LinearLayout.LayoutParams(-2, -2))
        addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_rank_chevron)
                imageTintList = ColorStateList.valueOf(0xCCFFFFFF.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.ahDp(14), context.ahDp(14)).apply { marginStart = context.ahDp(3) },
        )
        isVisible = false
    }

    private var boundBackdropUrl: String? = null

    init {
        val ambientFallback = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF1A2842.toInt(), 0xFF15192B.toInt(), ArtistHubPalette.BG),
        )
        background = ambientFallback

        addView(backdropImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val scrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x8809090B.toInt(), 0x6609090B, 0xE609090B.toInt()),
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val title = context.ahLabel(context.getString(R.string.artist_hub_title), 26f, bold = true, color = Color.WHITE).apply {
            letterSpacing = -0.02f
            setShadowLayer(context.ahDpF(5f), 0f, context.ahDpF(1.5f), 0x55000000)
        }
        val eyebrow = context.ahLabel(
            context.getString(R.string.artist_hub_eyebrow),
            10.5f,
            bold = true,
            color = 0xE6FFFFFF.toInt(),
        ).apply {
            letterSpacing = 0.10f
            setPadding(context.ahDp(9), context.ahDp(3), context.ahDp(9), context.ahDp(3))
            background = ahShape(context.ahDpF(999f), 0x26FFFFFF, 0x33FFFFFF, context.ahHairlinePx())
        }
        val titleRow = FlexboxLayout(context).apply {
            flexWrap = FlexWrap.WRAP
            alignItems = AlignItems.CENTER
            addView(title, FlexboxLayout.LayoutParams(-2, -2).apply { marginEnd = context.ahDp(10) })
            addView(eyebrow, FlexboxLayout.LayoutParams(-2, -2).apply { topMargin = context.ahDp(2) })
        }
        heroContent.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

        val subtitle = context.ahLabel(
            context.getString(R.string.artist_hub_subtitle),
            13f,
            bold = false,
            color = 0xD9FFFFFF.toInt(),
        ).apply {
            setLineSpacing(0f, 1.32f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroContent.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.ahDp(6) })

        val searchCapsule = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.ahDp(46)
            setPadding(context.ahDp(15), context.ahDp(10), context.ahDp(15), context.ahDp(10))
            background = ahRipple(
                ahShape(context.ahDpF(999f), 0x30FFFFFF, 0x48FFFFFF, context.ahHairlinePx()),
                context.ahDpF(999f),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                v.ahTickHaptic()
                onSearchClick()
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_search_white)
                    imageTintList = ColorStateList.valueOf(0xEBFFFFFF.toInt())
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(context.ahDp(17), context.ahDp(17)).apply { marginEnd = context.ahDp(10) },
            )
            addView(
                context.ahLabel(
                    context.getString(R.string.artist_hub_search_placeholder),
                    13.5f,
                    bold = false,
                    color = 0xEBFFFFFF.toInt(),
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        heroContent.addView(searchCapsule, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.ahDp(16) })
        heroContent.addView(pulsePill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.ahDp(12) })

        addView(heroContent, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun applyTopToolbarHeight(toolbarHeightPx: Int) {
        minimumHeight = toolbarHeightPx
        heroContent.updatePadding(top = toolbarHeightPx + context.ahDp(10))
    }

    fun bindBackdropUrl(url: String?) {
        val clean = url?.trim()?.takeIf { it.startsWith("https://") } ?: return
        if (clean == boundBackdropUrl) return
        boundBackdropUrl = clean
        glide.load(clean.toGlideUrl())
            .transform(HERO_TRANSFORM)
            .transition(DrawableTransitionOptions.withCrossFade(280))
            .into(backdropImage)
    }

    fun bindStats(state: ArtistHubStatsState) {
        val stats: ArtistHubStatsResponse? = (state as? ArtistHubStatsState.Ready)?.stats
        if (stats != null && stats.total_artists > 0) {
            pulseText.text = context.getString(
                R.string.artist_hub_hero_pulse_line,
                formatRankCount(stats.total_artists.toLong()),
                formatRankCount(stats.profiled_artists.toLong()),
                formatRankCount(stats.accept_request_artists.toLong()),
            )
            pulsePill.isVisible = true
        } else {
            pulsePill.isVisible = false
        }
    }

    fun recycleBackdrop() {
        boundBackdropUrl = null
        glide.clear(backdropImage)
    }

    private companion object {
        val HERO_TRANSFORM = MultiTransformation(
            CenterCrop(),
            BlurTransformation(20, 3),
        )
    }
}

private class ArtistHubStickyTabBarView(
    context: Context,
    private val labels: List<String>,
) : LinearLayout(context) {

    private val maxCornerRadiusPx = context.ahDpF(HERO_SHEET_OVERLAP_DP.toFloat())
    private val surfaceBg = ahTopRoundedShape(maxCornerRadiusPx, ArtistHubPalette.BG)
    private var lastAppliedRadiusPx = maxCornerRadiusPx

    val tabLayout: TabLayout = TabLayout(context).apply {
        tabMode = TabLayout.MODE_FIXED
        tabGravity = TabLayout.GRAVITY_FILL
        setBackgroundColor(Color.TRANSPARENT)
        setSelectedTabIndicator(R.drawable.rank_indicator)
        setSelectedTabIndicatorColor(ArtistHubPalette.ACCENT_BLUE)
        isTabIndicatorFullWidth = false
        tabRippleColor = ColorStateList.valueOf(0x1AFFFFFF)
        setTabTextColors(0x8CFFFFFF.toInt(), Color.WHITE)
    }

    init {
        orientation = VERTICAL
        background = surfaceBg
        clipToOutline = true
        setPadding(0, context.ahDp(6), 0, 0)
        addView(tabLayout, LayoutParams(LayoutParams.MATCH_PARENT, context.ahDp(44)))
        addView(
            View(context).apply {
                setBackgroundColor(ArtistHubPalette.HAIRLINE)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(LayoutParams.MATCH_PARENT, context.ahHairlinePx()),
        )
    }

    fun configureTab(tab: TabLayout.Tab, position: Int) {
        val title = labels.getOrElse(position) { "" }
        tab.text = title
        val custom = context.ahLabel(title, 14f, bold = false, color = 0x8CFFFFFF.toInt()).apply {
            gravity = Gravity.CENTER
            maxLines = 1
        }
        tab.customView = custom
    }

    fun setActiveTab(activePosition: Int) {
        for (i in 0 until tabLayout.tabCount) {
            val tv = tabLayout.getTabAt(i)?.customView as? android.widget.TextView ?: continue
            val selected = i == activePosition
            tv.setTextColor(if (selected) Color.WHITE else 0x8CFFFFFF.toInt())
            tv.setTypeface(Typeface.SANS_SERIF, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    fun updateCollapseFraction(fraction: Float) {
        val targetRadius = (maxCornerRadiusPx * (1f - fraction.coerceIn(0f, 1f)))
        if (abs(targetRadius - lastAppliedRadiusPx) < 0.5f) return
        lastAppliedRadiusPx = targetRadius
        surfaceBg.cornerRadii = floatArrayOf(
            targetRadius, targetRadius,
            targetRadius, targetRadius,
            0f, 0f, 0f, 0f,
        )
    }
}
