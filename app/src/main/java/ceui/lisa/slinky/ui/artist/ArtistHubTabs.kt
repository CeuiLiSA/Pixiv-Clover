package ceui.lisa.slinky.ui.artist

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.slinky.R
import ceui.lisa.slinky.network.artist.ArtistHubArchiveLens
import ceui.lisa.slinky.network.artist.ArtistHubHotTag
import ceui.lisa.slinky.network.artist.ArtistHubKind
import ceui.lisa.slinky.network.artist.ArtistHubQuery
import ceui.lisa.slinky.network.artist.ArtistHubSort
import ceui.lisa.slinky.network.artist.ArtistHubStatsState
import ceui.lisa.slinky.network.artist.ArtistHubToolBucket
import ceui.lisa.slinky.network.artist.ArtistHubViewerKey
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

// ── Tab 0: Multi-dimensional Explore (发现) ───────────────────────────────────

internal class ArtistHubExploreTabFragment :
    Fragment(),
    ArtistHubScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var toolbar: ArtistExploreToolbarView? = null
    private var feedContainer: FrameLayout? = null
    private var mountedKey: String? = null
    private var bottomPaddingPx: Int = 0
    private var pullToRefreshEnabled: Boolean = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ArtistHubPalette.BG)
        }

        toolbar = ArtistExploreToolbarView(
            context = ctx,
            onSelectKind = { kind -> parentHub?.hubModel?.updateExploreQuery { it.copy(kind = kind) } },
            onSelectSort = { sort -> parentHub?.hubModel?.updateExploreQuery { it.copy(sort = sort) } },
            onToggleRequest = { enabled -> parentHub?.hubModel?.updateExploreQuery { it.copy(acceptRequest = enabled) } },
            onToggleProfile = { enabled -> parentHub?.hubModel?.updateExploreQuery { it.copy(hasProfile = enabled) } },
            onToggleExcludeAi = { enabled -> parentHub?.hubModel?.updateExploreQuery { it.copy(excludeAi = enabled) } },
            onReset = { parentHub?.hubModel?.resetExploreFilters() },
            readQuery = { parentHub?.hubModel?.exploreQuery?.value ?: ArtistHubQuery() },
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_explore_feed_host }
        root.addView(feedContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        pullToRefreshEnabled = parentHub?.isPullToRefreshEnabled() ?: true
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(hubModel.exploreQuery, hubModel.viewerKey) { q, viewer -> q to viewer }
                    .collect { (q, viewer) ->
                        toolbar?.bind(q)
                        syncFeedMount(q, viewer)
                    }
            }
        }
    }

    override fun onDestroyView() {
        toolbar?.dismissSheets()
        toolbar = null
        feedContainer = null
        mountedKey = null
        super.onDestroyView()
    }

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? ArtistHubScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun setPullToRefreshEnabled(enabled: Boolean) {
        pullToRefreshEnabled = enabled
        (currentChildFeed() as? ArtistHubScrollablePage)?.setPullToRefreshEnabled(enabled)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? ArtistHubScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val hub = parentHub?.hubModel
        if (hub?.statsState?.value is ArtistHubStatsState.Error) {
            hub.ensureStatsLoaded()
        }
        (currentChildFeed() as? ArtistHubScrollablePage)?.triggerRefresh()
    }

    private fun syncFeedMount(query: ArtistHubQuery, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }
}

private class ArtistExploreToolbarView(
    context: Context,
    private val onSelectKind: (ArtistHubKind) -> Unit,
    private val onSelectSort: (ArtistHubSort) -> Unit,
    private val onToggleRequest: (Boolean) -> Unit,
    private val onToggleProfile: (Boolean) -> Unit,
    private val onToggleExcludeAi: (Boolean) -> Unit,
    private val onReset: () -> Unit,
    private val readQuery: () -> ArtistHubQuery,
) : LinearLayout(context) {

    private var activeSheet: BottomSheetDialog? = null
    private var currentQuery = ArtistHubQuery()
    private var hasBoundOnce = false

    private val kindTrigger = ArtistHubDropdownTrigger(context).apply {
        setOnClickListener { openKindSheet() }
    }
    private val sortTrigger = ArtistHubDropdownTrigger(context).apply {
        setOnClickListener { openSortSheet() }
    }
    private val filterTrigger = ArtistHubDropdownTrigger(context).apply {
        setOnClickListener { openFilterSheet() }
    }

    private val activeChipsRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val activeScroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(activeChipsRow, LayoutParams(-2, -2))
    }
    private val resetBtn = context.ahLabel(
        context.getString(R.string.artist_hub_filter_reset),
        12f,
        bold = true,
        color = ArtistHubPalette.ACCENT_BLUE_TEXT,
    ).apply {
        gravity = Gravity.CENTER
        minHeight = context.ahDp(32)
        setPadding(context.ahDp(10), context.ahDp(4), context.ahDp(4), context.ahDp(4))
        background = ahRipple(null, context.ahDpF(10f))
        isClickable = true
        isFocusable = true
        setOnClickListener { v ->
            v.ahTickHaptic()
            onReset()
        }
    }
    private val activeStrip = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.ahDp(14), 0, context.ahDp(14), context.ahDp(8))
        isVisible = false
        addView(activeScroller, LayoutParams(0, -2, 1f))
        addView(resetBtn, LayoutParams(-2, -2))
    }

    init {
        orientation = VERTICAL
        val mainRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.ahDp(14), context.ahDp(8), context.ahDp(14), context.ahDp(8))
            addView(kindTrigger, LayoutParams(-2, -2))
            addView(View(context), LayoutParams(context.ahDp(8), 1, 1f))
            addView(sortTrigger, LayoutParams(-2, -2))
            addView(filterTrigger, LayoutParams(-2, -2).apply { marginStart = context.ahDp(6) })
        }
        val mainScroller = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(mainRow, FrameLayout.LayoutParams(-2, -2))
        }
        addView(mainScroller, LayoutParams(-1, -2))
        addView(activeStrip, LayoutParams(-1, -2))
        addView(
            View(context).apply {
                setBackgroundColor(ArtistHubPalette.HAIRLINE)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(-1, context.ahHairlinePx()),
        )
        bind(currentQuery)
    }

    fun dismissSheets() {
        activeSheet?.dismiss()
        activeSheet = null
    }

    fun bind(query: ArtistHubQuery) {
        if (hasBoundOnce && query == currentQuery) return
        hasBoundOnce = true
        currentQuery = query

        val kindLabel = when (query.kind) {
            ArtistHubKind.ALL -> context.getString(R.string.artist_hub_kind_all)
            ArtistHubKind.ILLUST -> context.getString(R.string.artist_hub_kind_illust)
            ArtistHubKind.MANGA -> context.getString(R.string.artist_hub_kind_manga)
            ArtistHubKind.NOVEL -> context.getString(R.string.artist_hub_kind_novel)
        }
        kindTrigger.render(label = kindLabel, accent = query.kind != ArtistHubKind.ALL)

        val sortLabel = when (query.sort) {
            ArtistHubSort.POPULAR -> context.getString(R.string.artist_hub_sort_short_popular)
            ArtistHubSort.P50 -> context.getString(R.string.artist_hub_sort_short_p50)
            ArtistHubSort.RECENT -> context.getString(R.string.artist_hub_sort_short_recent)
            ArtistHubSort.PROLIFIC -> context.getString(R.string.artist_hub_sort_short_prolific)
        }
        sortTrigger.render(
            label = sortLabel,
            accent = query.sort != ArtistHubSort.POPULAR,
            leadingIconRes = R.drawable.ic_artist_hub_sort,
        )

        val filterCount = (if (query.acceptRequest) 1 else 0) +
            (if (query.hasProfile) 1 else 0) +
            (if (query.excludeAi) 1 else 0)
        val filterLabel = if (filterCount == 0) {
            context.getString(R.string.artist_hub_filter_title)
        } else {
            context.getString(R.string.artist_hub_filter_count, filterCount)
        }
        filterTrigger.render(label = filterLabel, accent = filterCount > 0)

        activeChipsRow.removeAllViews()
        if (query.acceptRequest) {
            activeChipsRow.addView(removableChip(context.getString(R.string.artist_hub_filter_request_only)) { onToggleRequest(false) })
        }
        if (query.hasProfile) {
            activeChipsRow.addView(removableChip(context.getString(R.string.artist_hub_filter_profile_only)) { onToggleProfile(false) })
        }
        if (query.excludeAi) {
            activeChipsRow.addView(removableChip(context.getString(R.string.artist_hub_filter_exclude_ai)) { onToggleExcludeAi(false) })
        }
        activeStrip.isVisible = activeChipsRow.isNotEmpty()
    }

    private fun removableChip(text: CharSequence, onRemove: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.ahDp(10), context.ahDp(5), context.ahDp(8), context.ahDp(5))
            background = ahRipple(
                ahShape(
                    context.ahDpF(999f),
                    ArtistHubPalette.ACCENT_BLUE_FILL,
                    ArtistHubPalette.ACCENT_BLUE_STROKE,
                    context.ahHairlinePx(),
                ),
                context.ahDpF(999f),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                v.ahTickHaptic()
                onRemove()
            }
            addView(
                context.ahLabel(text, 11.5f, bold = true, color = ArtistHubPalette.ACCENT_BLUE_TEXT).apply {
                    maxLines = 1
                },
                LayoutParams(-2, -2),
            )
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_artist_hub_close)
                    imageTintList = ColorStateList.valueOf(ArtistHubPalette.ACCENT_BLUE_TEXT)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(context.ahDp(12), context.ahDp(12)).apply { marginStart = context.ahDp(4) },
            )
            layoutParams = LayoutParams(-2, -2).apply { marginEnd = context.ahDp(6) }
        }

    private fun openKindSheet() {
        dismissSheets()
        val cur = readQuery().kind
        activeSheet = context.showArtistSingleChoiceSheet(
            title = context.getString(R.string.artist_hub_kind_dialog_title),
            options = listOf(
                ArtistChoiceOption(ArtistHubKind.ALL, context.getString(R.string.artist_hub_kind_all), cur == ArtistHubKind.ALL),
                ArtistChoiceOption(ArtistHubKind.ILLUST, context.getString(R.string.artist_hub_kind_illust), cur == ArtistHubKind.ILLUST),
                ArtistChoiceOption(ArtistHubKind.MANGA, context.getString(R.string.artist_hub_kind_manga), cur == ArtistHubKind.MANGA),
                ArtistChoiceOption(ArtistHubKind.NOVEL, context.getString(R.string.artist_hub_kind_novel), cur == ArtistHubKind.NOVEL),
            ),
            onSelect = onSelectKind,
        )
    }

    private fun openSortSheet() {
        dismissSheets()
        val cur = readQuery().sort
        activeSheet = context.showArtistSingleChoiceSheet(
            title = context.getString(R.string.artist_hub_sort_dialog_title),
            options = listOf(
                ArtistChoiceOption(ArtistHubSort.POPULAR, context.getString(R.string.artist_hub_sort_popular), cur == ArtistHubSort.POPULAR),
                ArtistChoiceOption(ArtistHubSort.P50, context.getString(R.string.artist_hub_sort_p50), cur == ArtistHubSort.P50),
                ArtistChoiceOption(ArtistHubSort.RECENT, context.getString(R.string.artist_hub_sort_recent), cur == ArtistHubSort.RECENT),
                ArtistChoiceOption(ArtistHubSort.PROLIFIC, context.getString(R.string.artist_hub_sort_prolific), cur == ArtistHubSort.PROLIFIC),
            ),
            onSelect = onSelectSort,
        )
    }

    private fun openFilterSheet() {
        dismissSheets()
        val cur = readQuery()
        activeSheet = context.showArtistFilterSheet(
            title = context.getString(R.string.artist_hub_filter_dialog_title),
            options = listOf(
                ArtistSwitchOption(
                    label = context.getString(R.string.artist_hub_filter_request_only),
                    checked = cur.acceptRequest,
                    onToggle = onToggleRequest,
                ),
                ArtistSwitchOption(
                    label = context.getString(R.string.artist_hub_filter_profile_only),
                    checked = cur.hasProfile,
                    onToggle = onToggleProfile,
                ),
                ArtistSwitchOption(
                    label = context.getString(R.string.artist_hub_filter_exclude_ai),
                    checked = cur.excludeAi,
                    onToggle = onToggleExcludeAi,
                ),
            ),
        )
    }
}

// ── Tab 1: Pixiv Request Plaza (约稿广场) ─────────────────────────────────────

internal class ArtistHubRequestTabFragment :
    Fragment(),
    ArtistHubScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var tagsRow: LinearLayout? = null
    private var sortTrigger: ArtistHubDropdownTrigger? = null
    private var activeSheet: BottomSheetDialog? = null
    private var feedContainer: FrameLayout? = null
    private var mountedKey: String? = null
    private var renderedTagSignature: List<String> = emptyList()
    private var renderedSelectedTag: String? = null
    private var hasRenderedTags: Boolean = false
    private var bottomPaddingPx: Int = 0
    private var pullToRefreshEnabled: Boolean = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ArtistHubPalette.BG)
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.ahDp(14), ctx.ahDp(8), ctx.ahDp(14), ctx.ahDp(8))
        }
        tagsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(tagsRow, ViewGroup.LayoutParams(-2, -2))
        }
        bar.addView(scroller, LinearLayout.LayoutParams(0, -2, 1f))
        sortTrigger = ArtistHubDropdownTrigger(ctx).apply {
            setOnClickListener { openSortSheet() }
        }
        bar.addView(
            sortTrigger,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.ahDp(6) },
        )
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(ctx).apply { setBackgroundColor(ArtistHubPalette.HAIRLINE) },
            LinearLayout.LayoutParams(-1, ctx.ahHairlinePx()),
        )

        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_request_feed_host }
        root.addView(feedContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        pullToRefreshEnabled = parentHub?.isPullToRefreshEnabled() ?: true
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    hubModel.statsState,
                    hubModel.requestTag,
                    hubModel.requestSort,
                    hubModel.viewerKey,
                ) { state, tag, sort, viewer ->
                    RequestTabUiState(state, tag, sort, viewer)
                }.collect { ui ->
                    val tags = (ui.statsState as? ArtistHubStatsState.Ready)?.stats?.safeHotTags()
                        ?.filter { it.request_count > 0 }
                        .orEmpty()
                    renderRequestTags(tags, ui.requestTag)
                    bindSortTrigger(ui.requestSort)
                    syncFeedMount(ui.requestTag, ui.requestSort, ui.viewer)
                }
            }
        }
    }

    override fun onDestroyView() {
        activeSheet?.dismiss()
        activeSheet = null
        tagsRow = null
        sortTrigger = null
        feedContainer = null
        mountedKey = null
        renderedTagSignature = emptyList()
        renderedSelectedTag = null
        hasRenderedTags = false
        super.onDestroyView()
    }

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? ArtistHubScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun setPullToRefreshEnabled(enabled: Boolean) {
        pullToRefreshEnabled = enabled
        (currentChildFeed() as? ArtistHubScrollablePage)?.setPullToRefreshEnabled(enabled)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? ArtistHubScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val hub = parentHub?.hubModel
        if (hub?.statsState?.value is ArtistHubStatsState.Error) {
            hub.ensureStatsLoaded()
        }
        (currentChildFeed() as? ArtistHubScrollablePage)?.triggerRefresh()
    }

    private fun renderRequestTags(tags: List<ArtistHubHotTag>, selectedTag: String?) {
        val ctx = context ?: return
        val row = tagsRow ?: return
        val topTags = tags.take(20)
        val signature = topTags.map { "${it.safeName}:${it.request_count}" }
        if (hasRenderedTags && signature == renderedTagSignature) {
            if (selectedTag == renderedSelectedTag) return
            renderedSelectedTag = selectedTag
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as? LinearLayout ?: continue
                styleArtistFilterPill(pill, selected = pill.tag == selectedTag, emeraldAccent = true)
            }
            return
        }
        hasRenderedTags = true
        renderedTagSignature = signature
        renderedSelectedTag = selectedTag
        row.removeAllViews()

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                text = ctx.getString(R.string.artist_hub_request_all_tags),
                selected = selectedTag == null,
                emeraldAccent = true,
            ) {
                parentHub?.hubModel?.selectRequestTag(null)
            }.apply { tag = null },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
        )

        topTags.forEach { tagItem ->
            val name = tagItem.safeName
            row.addView(
                buildArtistFilterPill(
                    ctx = ctx,
                    text = "#$name · ${tagItem.request_count}",
                    selected = selectedTag == name,
                    emeraldAccent = true,
                ) {
                    parentHub?.hubModel?.selectRequestTag(name)
                }.apply { tag = name },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
            )
        }
    }

    private fun bindSortTrigger(sort: ArtistHubSort) {
        val ctx = context ?: return
        val label = when (sort) {
            ArtistHubSort.POPULAR -> ctx.getString(R.string.artist_hub_sort_short_popular)
            ArtistHubSort.P50 -> ctx.getString(R.string.artist_hub_sort_short_p50)
            ArtistHubSort.RECENT -> ctx.getString(R.string.artist_hub_sort_short_recent)
            ArtistHubSort.PROLIFIC -> ctx.getString(R.string.artist_hub_sort_short_prolific)
        }
        sortTrigger?.render(
            label = label,
            accent = sort != ArtistHubSort.POPULAR,
            leadingIconRes = R.drawable.ic_artist_hub_sort,
        )
    }

    private fun openSortSheet() {
        val ctx = context ?: return
        val cur = parentHub?.hubModel?.requestSort?.value ?: ArtistHubSort.POPULAR
        activeSheet?.dismiss()
        activeSheet = ctx.showArtistSingleChoiceSheet(
            title = ctx.getString(R.string.artist_hub_sort_dialog_title),
            options = listOf(
                ArtistChoiceOption(ArtistHubSort.POPULAR, ctx.getString(R.string.artist_hub_sort_popular), cur == ArtistHubSort.POPULAR),
                ArtistChoiceOption(ArtistHubSort.P50, ctx.getString(R.string.artist_hub_sort_p50), cur == ArtistHubSort.P50),
                ArtistChoiceOption(ArtistHubSort.RECENT, ctx.getString(R.string.artist_hub_sort_recent), cur == ArtistHubSort.RECENT),
            ),
            onSelect = { parentHub?.hubModel?.selectRequestSort(it) },
        )
    }

    private fun syncFeedMount(tag: String?, sort: ArtistHubSort, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        val query = ArtistHubQuery(
            apiTab = "request",
            sort = sort,
            tag = tag,
            acceptRequest = true,
        )
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }

    private data class RequestTabUiState(
        val statsState: ArtistHubStatsState,
        val requestTag: String?,
        val requestSort: ArtistHubSort,
        val viewer: ArtistHubViewerKey,
    )
}

// ── Tab 2: Discover Artists by Tag (题材) ────────────────────────────────────

internal class ArtistHubTagsTabFragment :
    Fragment(),
    ArtistHubScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var tagsRow: LinearLayout? = null
    private var reqTogglePill: LinearLayout? = null
    private var feedContainer: FrameLayout? = null
    private var statusContainer: LinearLayout? = null
    private var statusProgress: ProgressBar? = null
    private var statusMessage: TextView? = null
    private var statusRetryBtn: LinearLayout? = null
    private var mountedKey: String? = null
    private var renderedTagSignature: List<String> = emptyList()
    private var renderedSelectedTag: String? = null
    private var hasRenderedTags: Boolean = false
    private var renderedReqOnly: Boolean? = null
    private var bottomPaddingPx: Int = 0
    private var pullToRefreshEnabled: Boolean = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ArtistHubPalette.BG)
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.ahDp(14), ctx.ahDp(8), ctx.ahDp(14), ctx.ahDp(8))
        }
        tagsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(tagsRow, ViewGroup.LayoutParams(-2, -2))
        }
        bar.addView(scroller, LinearLayout.LayoutParams(0, -2, 1f))
        reqTogglePill = buildArtistFilterPill(
            ctx = ctx,
            text = ctx.getString(R.string.artist_hub_badge_request),
            selected = false,
            emeraldAccent = true,
        ) {
            parentHub?.hubModel?.toggleTagRequestOnly()
        }
        bar.addView(
            reqTogglePill,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.ahDp(6) },
        )
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(ctx).apply { setBackgroundColor(ArtistHubPalette.HAIRLINE) },
            LinearLayout.LayoutParams(-1, ctx.ahHairlinePx()),
        )

        val body = FrameLayout(ctx)
        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_tags_feed_host }
        body.addView(feedContainer, FrameLayout.LayoutParams(-1, -1))

        val progress = ProgressBar(ctx).apply { isVisible = false }.also { statusProgress = it }
        val message = ctx.ahLabel(
            ctx.getString(R.string.artist_hub_unavailable),
            13.5f,
            bold = false,
            color = ArtistHubPalette.TEXT_SECONDARY,
        ).apply {
            gravity = Gravity.CENTER
            isVisible = false
        }.also { statusMessage = it }
        val retryBtn = buildArtistFilterPill(
            ctx = ctx,
            text = ctx.getString(R.string.retry),
            selected = true,
        ) {
            parentHub?.hubModel?.ensureStatsLoaded(force = true)
        }.apply { isVisible = false }.also { statusRetryBtn = it }

        statusContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.ahDp(32), ctx.ahDp(56), ctx.ahDp(32), ctx.ahDp(32))
            isVisible = false
            addView(progress, LinearLayout.LayoutParams(ctx.ahDp(28), ctx.ahDp(28)))
            addView(message, LinearLayout.LayoutParams(-2, -2))
            addView(retryBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.ahDp(14) })
        }
        body.addView(statusContainer, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        pullToRefreshEnabled = parentHub?.isPullToRefreshEnabled() ?: true
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    hubModel.statsState,
                    hubModel.selectedTag,
                    hubModel.tagRequestOnly,
                    hubModel.viewerKey,
                ) { state, tag, reqOnly, viewer ->
                    TagsTabUiState(state, tag, reqOnly, viewer)
                }.collect { ui ->
                    val tags = (ui.statsState as? ArtistHubStatsState.Ready)?.stats?.safeHotTags().orEmpty()
                    if (ui.selectedTag == null && tags.isNotEmpty()) {
                        hubModel.selectTag(tags.first().safeName)
                        return@collect
                    }
                    renderTags(tags, ui.selectedTag)
                    renderRequestToggle(ui.tagRequestOnly)
                    renderFallbackStatus(ui.statsState, ui.selectedTag)
                    syncFeedMount(ui.selectedTag, ui.tagRequestOnly, ui.viewer)
                }
            }
        }
    }

    override fun onDestroyView() {
        tagsRow = null
        reqTogglePill = null
        feedContainer = null
        statusContainer = null
        statusProgress = null
        statusMessage = null
        statusRetryBtn = null
        mountedKey = null
        renderedTagSignature = emptyList()
        renderedSelectedTag = null
        hasRenderedTags = false
        renderedReqOnly = null
        super.onDestroyView()
    }

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? ArtistHubScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun setPullToRefreshEnabled(enabled: Boolean) {
        pullToRefreshEnabled = enabled
        (currentChildFeed() as? ArtistHubScrollablePage)?.setPullToRefreshEnabled(enabled)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? ArtistHubScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val child = currentChildFeed() as? ArtistHubScrollablePage
        if (child != null) {
            val hub = parentHub?.hubModel
            if (hub?.statsState?.value is ArtistHubStatsState.Error) {
                hub.ensureStatsLoaded(force = true)
            }
            child.triggerRefresh()
        } else {
            parentHub?.hubModel?.ensureStatsLoaded(force = true)
        }
    }

    private fun renderFallbackStatus(state: ArtistHubStatsState, selectedTag: String?) {
        val container = statusContainer ?: return
        if (!selectedTag.isNullOrBlank()) {
            container.isVisible = false
            return
        }
        when (state) {
            ArtistHubStatsState.Loading -> {
                container.isVisible = true
                statusProgress?.isVisible = true
                statusMessage?.isVisible = false
                statusRetryBtn?.isVisible = false
            }
            is ArtistHubStatsState.Error -> {
                container.isVisible = true
                statusProgress?.isVisible = false
                statusMessage?.text = state.message
                statusMessage?.isVisible = true
                statusRetryBtn?.isVisible = true
            }
            is ArtistHubStatsState.Ready -> {
                val empty = state.stats.safeHotTags().isEmpty()
                container.isVisible = empty
                statusProgress?.isVisible = false
                statusMessage?.text = getString(R.string.artist_hub_unavailable)
                statusMessage?.isVisible = empty
                statusRetryBtn?.isVisible = empty
            }
        }
    }

    private fun renderTags(tags: List<ArtistHubHotTag>, selectedTag: String?) {
        val ctx = context ?: return
        val row = tagsRow ?: return
        val hasCustomPinned = selectedTag != null && tags.none { it.safeName == selectedTag }
        val signature = buildList(tags.size + 1) {
            if (hasCustomPinned) add("custom:$selectedTag")
            tags.forEach { add("${it.safeName}:${it.artist_count}") }
        }
        if (hasRenderedTags && signature == renderedTagSignature) {
            if (selectedTag == renderedSelectedTag) return
            renderedSelectedTag = selectedTag
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as? LinearLayout ?: continue
                styleArtistFilterPill(pill, selected = pill.tag == selectedTag)
            }
            return
        }
        hasRenderedTags = true
        renderedTagSignature = signature
        renderedSelectedTag = selectedTag
        row.removeAllViews()

        if (hasCustomPinned) {
            row.addView(
                buildArtistFilterPill(ctx, "#$selectedTag", selected = true) {
                    parentHub?.hubModel?.selectTag(selectedTag)
                }.apply { tag = selectedTag },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
            )
        }
        tags.forEach { tagItem ->
            val name = tagItem.safeName
            row.addView(
                buildArtistFilterPill(
                    ctx = ctx,
                    text = "#$name · ${tagItem.artist_count}",
                    selected = selectedTag == name,
                ) {
                    parentHub?.hubModel?.selectTag(name)
                }.apply { tag = name },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
            )
        }
    }

    private fun renderRequestToggle(reqOnly: Boolean) {
        if (renderedReqOnly == reqOnly) return
        val pill = reqTogglePill ?: return
        renderedReqOnly = reqOnly
        styleArtistFilterPill(pill, selected = reqOnly, emeraldAccent = true)
    }

    private fun syncFeedMount(tag: String?, reqOnly: Boolean, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        if (tag.isNullOrBlank()) {
            val existing = currentChildFeed()
            if (existing != null && isAdded && !childFragmentManager.isStateSaved) {
                childFragmentManager.beginTransaction().remove(existing).commit()
                mountedKey = null
            }
            return
        }
        val query = ArtistHubQuery(
            apiTab = "all",
            tag = tag,
            acceptRequest = reqOnly,
        )
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }

    private data class TagsTabUiState(
        val statsState: ArtistHubStatsState,
        val selectedTag: String?,
        val tagRequestOnly: Boolean,
        val viewer: ArtistHubViewerKey,
    )
}

// ── Tab 3: Spotlight Profiles & Drawing Tool Lenses (特色档案) ─────────────────

internal class ArtistHubArchiveTabFragment :
    Fragment(),
    ArtistHubScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var lensRow: LinearLayout? = null
    private var feedContainer: FrameLayout? = null
    private var mountedKey: String? = null
    private var renderedToolSignature: List<String> = emptyList()
    private var renderedActiveKey: String? = null
    private var hasRenderedLenses: Boolean = false
    private var bottomPaddingPx: Int = 0
    private var pullToRefreshEnabled: Boolean = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ArtistHubPalette.BG)
        }

        lensRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.ahDp(14), ctx.ahDp(8), ctx.ahDp(14), ctx.ahDp(8))
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(lensRow, ViewGroup.LayoutParams(-2, -2))
        }
        root.addView(scroller, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(ctx).apply { setBackgroundColor(ArtistHubPalette.HAIRLINE) },
            LinearLayout.LayoutParams(-1, ctx.ahHairlinePx()),
        )

        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_archive_feed_host }
        root.addView(feedContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        pullToRefreshEnabled = parentHub?.isPullToRefreshEnabled() ?: true
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    hubModel.statsState,
                    hubModel.archiveLens,
                    hubModel.selectedTool,
                    hubModel.viewerKey,
                ) { state, lens, tool, viewer ->
                    ArchiveTabUiState(state, lens, tool, viewer)
                }.collect { ui ->
                    val tools = (ui.statsState as? ArtistHubStatsState.Ready)?.stats?.safeToolBuckets().orEmpty()
                    renderLenses(tools, ui.lens, ui.selectedTool)
                    syncFeedMount(ui.lens, ui.selectedTool, ui.viewer)
                }
            }
        }
    }

    override fun onDestroyView() {
        lensRow = null
        feedContainer = null
        mountedKey = null
        renderedToolSignature = emptyList()
        renderedActiveKey = null
        hasRenderedLenses = false
        super.onDestroyView()
    }

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? ArtistHubScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun setPullToRefreshEnabled(enabled: Boolean) {
        pullToRefreshEnabled = enabled
        (currentChildFeed() as? ArtistHubScrollablePage)?.setPullToRefreshEnabled(enabled)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? ArtistHubScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val hub = parentHub?.hubModel
        if (hub?.statsState?.value is ArtistHubStatsState.Error) {
            hub.ensureStatsLoaded(force = true)
        }
        (currentChildFeed() as? ArtistHubScrollablePage)?.triggerRefresh()
    }

    private fun renderLenses(
        tools: List<ArtistHubToolBucket>,
        lens: ArtistHubArchiveLens,
        selectedTool: String?,
    ) {
        val ctx = context ?: return
        val row = lensRow ?: return
        val activeKey = when (lens) {
            ArtistHubArchiveLens.PROLIFIC -> "prolific"
            ArtistHubArchiveLens.SERIES -> "series"
            ArtistHubArchiveLens.TOOL -> "tool:${selectedTool.orEmpty()}"
        }
        val signature = tools.map { "${it.safeKey}:${it.count}" }
        if (hasRenderedLenses && signature == renderedToolSignature) {
            if (activeKey == renderedActiveKey) return
            renderedActiveKey = activeKey
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as? LinearLayout ?: continue
                styleArtistFilterPill(pill, selected = pill.tag == activeKey)
            }
            return
        }
        hasRenderedLenses = true
        renderedToolSignature = signature
        renderedActiveKey = activeKey
        row.removeAllViews()

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                text = ctx.getString(R.string.artist_hub_lens_prolific),
                selected = activeKey == "prolific",
            ) {
                parentHub?.hubModel?.selectArchiveLens(ArtistHubArchiveLens.PROLIFIC)
            }.apply { tag = "prolific" },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
        )

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                text = ctx.getString(R.string.artist_hub_lens_series),
                selected = activeKey == "series",
            ) {
                parentHub?.hubModel?.selectArchiveLens(ArtistHubArchiveLens.SERIES)
            }.apply { tag = "series" },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
        )

        tools.forEach { bucket ->
            val key = bucket.safeKey
            val toolTag = "tool:$key"
            row.addView(
                buildArtistFilterPill(
                    ctx = ctx,
                    text = "${bucket.safeLabel} · ${bucket.count}",
                    selected = activeKey == toolTag,
                ) {
                    parentHub?.hubModel?.selectArchiveTool(key)
                }.apply { tag = toolTag },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(6) },
            )
        }
    }

    private fun syncFeedMount(lens: ArtistHubArchiveLens, tool: String?, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        val query = when (lens) {
            ArtistHubArchiveLens.PROLIFIC -> ArtistHubQuery(apiTab = "prolific", sort = ArtistHubSort.PROLIFIC)
            ArtistHubArchiveLens.SERIES -> ArtistHubQuery(apiTab = "series", sort = ArtistHubSort.POPULAR)
            ArtistHubArchiveLens.TOOL -> ArtistHubQuery(apiTab = "all", tool = tool ?: "csp", hasProfile = true)
        }
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? ArtistHubScrollablePage)?.apply {
                applyBottomPadding(bottomPaddingPx)
                setPullToRefreshEnabled(pullToRefreshEnabled)
            }
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }

    private data class ArchiveTabUiState(
        val statsState: ArtistHubStatsState,
        val lens: ArtistHubArchiveLens,
        val selectedTool: String?,
        val viewer: ArtistHubViewerKey,
    )
}
