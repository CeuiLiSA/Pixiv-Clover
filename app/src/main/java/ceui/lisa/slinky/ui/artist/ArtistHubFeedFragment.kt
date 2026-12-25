package ceui.lisa.slinky.ui.artist

import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.slinky.R
import ceui.lisa.slinky.billing.CloverTier
import ceui.lisa.slinky.billing.MembershipStore
import ceui.lisa.slinky.core.LoadState
import ceui.lisa.slinky.core.RefreshHint
import ceui.lisa.slinky.core.SlinkyFooter
import ceui.lisa.slinky.databinding.FragmentArtistHubFeedBinding
import ceui.lisa.slinky.databinding.ItemArtistHubCardBinding
import ceui.lisa.slinky.getHumanReadableMessage
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.mute.MuteStore
import ceui.lisa.slinky.network.ObjectPool
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.artist.ArtistHubClient
import ceui.lisa.slinky.network.artist.ArtistHubItem
import ceui.lisa.slinky.network.artist.ArtistHubKind
import ceui.lisa.slinky.network.artist.ArtistHubPlanRequiredException
import ceui.lisa.slinky.network.artist.ArtistHubQuery
import ceui.lisa.slinky.network.artist.ArtistHubSort
import ceui.lisa.slinky.ui.applySafeDrawingPadding
import ceui.lisa.slinky.network.artist.displayablePreviewNovels
import ceui.lisa.slinky.network.artist.formatArtistHubMetricsSummary
import ceui.lisa.slinky.network.artist.realCoverUrl
import ceui.lisa.slinky.ui.isPublicSearchResult
import ceui.lisa.slinky.ui.setOnClick
import ceui.lisa.slinky.ui.withViewerState
import ceui.lisa.slinky.utils.toGlideUrl
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.MultiTransformation
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.flexbox.FlexboxLayout
import com.scwang.smart.refresh.header.FalsifyFooter
import com.scwang.smart.refresh.header.MaterialHeader
import jp.wasabeef.glide.transformations.BlurTransformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CHIP_KIND_TOOL = Any()
private val CHIP_KIND_TAG = Any()
private val CHIP_KIND_PROFILE = Any()

internal class ArtistHubFeedViewModel(
    state: SavedStateHandle,
) : ViewModel() {
    val isSearchMode: Boolean = state.get<Boolean>(ArtistHubFeedFragment.ARG_IS_SEARCH) == true
    val searchQuery: String = state.get<String>(ArtistHubFeedFragment.ARG_SEARCH_Q).orEmpty()
    val r18: Int = state.get<Int>(ArtistHubFeedFragment.ARG_R18) ?: 0
    val directoryQuery = ArtistHubQuery(
        apiTab = state.get<String>(ArtistHubFeedFragment.ARG_API_TAB) ?: "all",
        kind = ArtistHubKind.fromApi(state.get<String>(ArtistHubFeedFragment.ARG_KIND)),
        sort = ArtistHubSort.fromApi(state.get<String>(ArtistHubFeedFragment.ARG_SORT)),
        tag = state.get<String>(ArtistHubFeedFragment.ARG_TAG)?.takeIf { it.isNotBlank() },
        tool = state.get<String>(ArtistHubFeedFragment.ARG_TOOL)?.takeIf { it.isNotBlank() },
        acceptRequest = state.get<Boolean>(ArtistHubFeedFragment.ARG_ACCEPT_REQUEST) == true,
        hasProfile = state.get<Boolean>(ArtistHubFeedFragment.ARG_HAS_PROFILE) == true,
        excludeAi = state.get<Boolean>(ArtistHubFeedFragment.ARG_EXCLUDE_AI) == true,
    )

    private val client = ArtistHubClient.instance
    val items = MutableLiveData<List<ArtistHubItem>>(emptyList())
    val refreshState = MutableLiveData<LoadState>()
    val moreState = MutableLiveData<LoadState>()
    val previewLocked = MutableLiveData(false)

    private var rawItems: List<ArtistHubItem> = emptyList()
    private var nextCursor: String? = null
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            MuteStore.changes.collect {
                val filtered = filterVisibleItems(rawItems)
                items.value = filtered
                if (refreshState.value is LoadState.LOADED) {
                    refreshState.value = LoadState.LOADED(filtered.isNotEmpty(), nextCursor != null)
                }
            }
        }
        refresh(RefreshHint.initialLoad())
    }

    fun refresh(hint: RefreshHint) {
        loadJob?.cancel()
        nextCursor = null
        previewLocked.value = false
        moreState.value = LoadState.LOADED(hasNext = false)
        loadJob = viewModelScope.launch { loadPage(hint) }
    }

    fun unlockAndRefresh(uid: Long) {
        loadJob?.cancel()
        nextCursor = null
        previewLocked.value = false
        moreState.value = LoadState.LOADED(hasNext = false)
        val hint = if (items.value.isNullOrEmpty()) RefreshHint.initialLoad() else RefreshHint.pullToRefresh()
        loadJob = viewModelScope.launch {
            client.invalidatePlanNow(uid)
            loadPage(hint)
        }
    }

    fun retryOrContinue() {
        if (items.value.isNullOrEmpty() && nextCursor != null && previewLocked.value != true) {
            loadMore()
        } else {
            refresh(RefreshHint.retry())
        }
    }

    fun loadMore(): Boolean {
        if (loadJob?.isActive == true || nextCursor == null || previewLocked.value == true) return false
        loadJob = viewModelScope.launch { loadPage(null) }
        return true
    }

    private suspend fun loadPage(hint: RefreshHint?) {
        val first = hint != null
        val empty = items.value.isNullOrEmpty()
        val targetState = if (first || empty) refreshState else moreState
        targetState.value = LoadState.LOADING(
            refreshHint = hint ?: if (empty) RefreshHint.retry() else RefreshHint.loadMore(),
        )
        try {
            MuteStore.awaitLoaded()
            val page = if (isSearchMode) {
                client.search(
                    q = searchQuery,
                    acceptRequest = directoryQuery.acceptRequest,
                    excludeAi = directoryQuery.excludeAi,
                    r18 = r18,
                    cursor = if (first) null else nextCursor,
                )
            } else {
                client.directory(
                    query = directoryQuery,
                    r18 = r18,
                    cursor = if (first) null else nextCursor,
                )
            }

            val sanitized = withContext(Dispatchers.Default) {
                page.artists.mapNotNull { sanitizeArtistItem(it) }
            }
            val fresh = if (first) {
                sanitized
            } else {
                val seen = rawItems.mapNotNull { it.user?.id }.toHashSet()
                sanitized.filter { (it.user?.id ?: 0L) !in seen }
            }
            seedObjectPoolIfAbsent(fresh)
            val merged = if (first) fresh else rawItems + fresh
            rawItems = merged
            val visible = filterVisibleItems(merged)
            items.value = visible
            nextCursor = page.nextCursor
            previewLocked.value = page.preview

            val loaded = LoadState.LOADED(visible.isNotEmpty(), nextCursor != null)
            if (first || empty) refreshState.value = loaded
            moreState.value = loaded
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (e is ArtistHubPlanRequiredException) {
                previewLocked.value = true
                nextCursor = null
            }
            targetState.value = LoadState.ERROR(e)
            if (!first && empty) {
                moreState.value = LoadState.LOADED(false, nextCursor != null)
            }
        }
    }

    private fun sanitizeArtistItem(item: ArtistHubItem): ArtistHubItem? {
        val user = item.user ?: return null
        if (user.id <= 0L) return null
        val cleanIllusts = item.safeIllusts().filter {
            it.id > 0L && it.width > 0 && it.height > 0 &&
                it.isPublicSearchResult() && !it.isDisabled() &&
                (it.x_restrict ?: 0) <= r18
        }
        val cleanNovels = item.safeNovels().filter {
            it.id > 0L && it.isPublicSearchResult() && !it.isDisabled() &&
                (it.x_restrict ?: if (it.is_x_restricted == true) 1 else 0) <= r18
        }
        return item.copy(
            illusts = cleanIllusts,
            novels = cleanNovels,
            top_tags = item.safeTopTags(),
        )
    }

    /**
     * Seeds [ObjectPool] only for newly fetched records not already cached in memory, avoiding
     * clobbering richer profile/follow/bookmark states fetched elsewhere or re-broadcasting O(N^2)
     * LiveData updates on every subsequent page.
     */
    private fun seedObjectPoolIfAbsent(freshItems: List<ArtistHubItem>) {
        for (item in freshItems) {
            val u = item.user ?: continue
            if (MuteStore.isUserMuted(u.id)) continue
            item.safeIllusts()
                .filterNot { MuteStore.shouldHide(it) }
                .take(3)
                .forEach { work ->
                    if (ObjectPool.get<ceui.lisa.slinky.models.Illust>(work.id).value == null) {
                        ObjectPool.update(work.withViewerState())
                    }
                }
            item.safeNovels()
                .filterNot { MuteStore.shouldHide(it) }
                .take(3)
                .forEach { novel ->
                    if (ObjectPool.get<ceui.lisa.slinky.models.Novel>(novel.id).value == null) {
                        ObjectPool.update(novel.withViewerState())
                    }
                }
            if (ObjectPool.get<User>(u.id).value == null) {
                ObjectPool.update(u.withViewerState())
            }
        }
    }

    private fun filterVisibleItems(source: List<ArtistHubItem>): List<ArtistHubItem> {
        val out = ArrayList<ArtistHubItem>(source.size)
        for (item in source) {
            val u = item.user ?: continue
            if (MuteStore.isUserMuted(u.id)) continue
            val visibleIllusts = item.safeIllusts()
                .filterNot { MuteStore.shouldHide(it) }
                .take(3)
            val visibleNovels = item.safeNovels()
                .filterNot { MuteStore.shouldHide(it) }
                .take(3)
            out += item.copy(
                user = u.withViewerState(),
                illusts = visibleIllusts,
                novels = visibleNovels,
            )
        }
        return out
    }
}

/**
 * Reusable Artist Hub feed fragment powering both `/v1/artists/directory` tabs
 * and `/v1/artists/search` results.
 */
internal class ArtistHubFeedFragment :
    Fragment(R.layout.fragment_artist_hub_feed),
    ArtistHubScrollablePage {

    private val model: ArtistHubFeedViewModel by viewModels()
    private val glide: RequestManager by lazy { Glide.with(this) }

    private var binding: FragmentArtistHubFeedBinding? = null
    private var adapter: ArtistHubCardAdapter? = null
    private var bottomPaddingPx: Int = 0
    private var pullToRefreshEnabled: Boolean = true
    private var heroOffered: Boolean = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = FragmentArtistHubFeedBinding.bind(view)
        binding = b

        val hostActions = findArtistHubHostActions()
        val cardAdapter = ArtistHubCardAdapter(
            glide = glide,
            lifecycleOwner = viewLifecycleOwner,
            actionsProvider = { findArtistHubHostActions() },
        )
        adapter = cardAdapter

        b.listView.layoutManager = LinearLayoutManager(requireContext())
        b.listView.adapter = cardAdapter
        b.listView.clipToPadding = false
        b.listView.itemAnimator = null
        b.listView.addItemDecoration(ArtistHubCardSpacingDecoration(requireContext()))
        b.listView.applySafeDrawingPadding(
            left = true,
            right = true,
            extraBottomPx = { bottomPaddingPx },
        )
        b.previewNotice.applySafeDrawingPadding(left = true, right = true)
        if (bottomPaddingPx > 0) {
            b.listView.updatePadding(bottom = bottomPaddingPx)
        }

        val slinkyFooter = SlinkyFooter(requireContext())
        b.refreshLayout.setRefreshHeader(MaterialHeader(requireContext()))
        b.refreshLayout.setEnableRefresh(pullToRefreshEnabled)
        b.refreshLayout.setEnableLoadMoreWhenContentNotFull(true)
        b.refreshLayout.setOnRefreshListener {
            model.refresh(RefreshHint.pullToRefresh())
        }
        b.refreshLayout.setOnLoadMoreListener {
            if (!model.loadMore()) {
                b.refreshLayout.finishLoadMore()
            }
        }

        b.previewNotice.setOnClick {
            findArtistHubHostActions()?.openMembership("artist_hub_preview")
        }

        b.itemLoading.emptyActionButton.setOnClick {
            if (model.previewLocked.value == true && model.items.value.isNullOrEmpty()) {
                findArtistHubHostActions()?.openMembership("artist_hub_gate")
            } else {
                model.retryOrContinue()
            }
        }

        model.items.observe(viewLifecycleOwner) { list ->
            cardAdapter.submitList(list)
            if (!heroOffered && !model.isSearchMode && list.isNotEmpty()) {
                val cover = list.asSequence().mapNotNull { item ->
                    item.profile?.background_image_url?.takeIf { it.startsWith("https://") }
                        ?: item.safeIllusts().firstOrNull { (it.x_restrict ?: 0) == 0 }?.image_urls?.let { it.large ?: it.medium }
                }.firstOrNull()
                if (cover != null) {
                    heroOffered = true
                    hostActions?.onHeroCoverCandidate(cover)
                }
            }
        }

        model.previewLocked.observe(viewLifecycleOwner) { locked ->
            b.previewNotice.isVisible = locked && !model.items.value.isNullOrEmpty()
            if (locked) {
                b.refreshLayout.setEnableLoadMore(false)
                b.refreshLayout.setRefreshFooter(FalsifyFooter(requireContext()))
            }
        }

        model.refreshState.observe(viewLifecycleOwner) { state ->
            val loading = b.itemLoading
            when (state) {
                is LoadState.LOADING -> {
                    loading.emptyFrame.isVisible = false
                    if (state.refreshHint?.cause == RefreshHint.Cause.PULL_TO_REFRESH) {
                        loading.loadingFrame.isVisible = false
                        loading.progressCircular.showProgress(false)
                    } else {
                        loading.loadingFrame.isVisible = true
                        loading.progressCircular.showProgress(true)
                    }
                }
                is LoadState.LOADED -> {
                    loading.progressCircular.showProgress(false)
                    loading.loadingFrame.isVisible = false
                    b.refreshLayout.finishRefresh()
                    b.previewNotice.isVisible = model.previewLocked.value == true && state.hasContent
                    if (state.hasContent) {
                        loading.emptyFrame.isVisible = false
                    } else if (state.hasNext && model.previewLocked.value != true) {
                        loading.emptyFrame.isVisible = true
                        loading.emptyTitle.text = getString(R.string.artist_hub_page_all_muted)
                        loading.emptyActionButton.text = getString(R.string.artist_hub_load_next_page)
                    } else {
                        loading.emptyFrame.isVisible = true
                        loading.emptyActionButton.text = getString(R.string.refresh)
                        loading.emptyTitle.text = if (model.isSearchMode && model.searchQuery.isNotBlank()) {
                            getString(R.string.artist_hub_search_no_results, model.searchQuery)
                        } else {
                            getString(R.string.artist_hub_directory_empty)
                        }
                    }
                    val canLoadMore = state.hasNext && model.previewLocked.value != true
                    b.refreshLayout.setEnableLoadMore(canLoadMore)
                    b.refreshLayout.setRefreshFooter(
                        if (canLoadMore) slinkyFooter else FalsifyFooter(requireContext()),
                    )
                }
                is LoadState.ERROR -> {
                    loading.progressCircular.showProgress(false)
                    loading.loadingFrame.isVisible = false
                    b.refreshLayout.finishRefresh()
                    b.refreshLayout.finishLoadMore()
                    loading.emptyFrame.isVisible = true
                    if (state.exception is ArtistHubPlanRequiredException) {
                        b.previewNotice.isVisible = false
                        loading.emptyTitle.text = state.exception.message ?: getString(R.string.artist_hub_preview_cta)
                        loading.emptyActionButton.text = getString(R.string.artist_hub_unlock_button)
                    } else {
                        loading.emptyTitle.text = state.exception.getHumanReadableMessage(requireContext())
                        loading.emptyActionButton.text = getString(R.string.retry)
                    }
                }
            }
        }

        model.moreState.observe(viewLifecycleOwner) { state ->
            when (state) {
                is LoadState.LOADED -> {
                    b.refreshLayout.finishLoadMore()
                    val canLoadMore = state.hasNext && model.previewLocked.value != true
                    b.refreshLayout.setEnableLoadMore(canLoadMore)
                    b.refreshLayout.setRefreshFooter(
                        if (canLoadMore) slinkyFooter else FalsifyFooter(requireContext()),
                    )
                }
                is LoadState.LOADING -> {
                    slinkyFooter.loadingBinding.loadingFrame.isVisible = true
                    slinkyFooter.loadingBinding.emptyFrame.isVisible = false
                }
                is LoadState.ERROR -> {
                    b.refreshLayout.finishLoadMore(false)
                    if (state.exception is ArtistHubPlanRequiredException) {
                        b.refreshLayout.setEnableLoadMore(false)
                        b.refreshLayout.setRefreshFooter(FalsifyFooter(requireContext()))
                        b.previewNotice.isVisible = !model.items.value.isNullOrEmpty()
                    } else {
                        slinkyFooter.loadingBinding.loadingFrame.isVisible = false
                        slinkyFooter.loadingBinding.emptyFrame.isVisible = true
                        slinkyFooter.loadingBinding.emptyTitle.text = getString(R.string.artist_hub_load_more_failed)
                        slinkyFooter.loadingBinding.emptyActionButton.text = getString(R.string.retry)
                        slinkyFooter.loadingBinding.emptyActionButton.setOnClick {
                            if (!model.loadMore()) {
                                b.refreshLayout.finishLoadMore()
                            }
                        }
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MembershipStore.state.collect { snapshot ->
                    val currentUid = Settings.loggedInAccount.user?.id ?: -1L
                    if (model.previewLocked.value == true &&
                        snapshot.uid == currentUid &&
                        snapshot.activeTier().satisfies(CloverTier.MAX)
                    ) {
                        model.unlockAndRefresh(currentUid)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        binding?.listView?.adapter = null
        adapter = null
        binding = null
        super.onDestroyView()
    }

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        binding?.listView?.updatePadding(bottom = bottomPx)
    }

    override fun setPullToRefreshEnabled(enabled: Boolean) {
        pullToRefreshEnabled = enabled
        binding?.refreshLayout?.setEnableRefresh(enabled)
    }

    override fun scrollPageToTop() {
        binding?.listView?.smoothScrollToPosition(0)
    }

    override fun triggerRefresh() {
        model.refresh(RefreshHint.pullToRefresh())
    }

    companion object {
        const val ARG_IS_SEARCH = "ah_is_search"
        const val ARG_SEARCH_Q = "ah_search_q"
        const val ARG_API_TAB = "ah_api_tab"
        const val ARG_KIND = "ah_kind"
        const val ARG_SORT = "ah_sort"
        const val ARG_TAG = "ah_tag"
        const val ARG_TOOL = "ah_tool"
        const val ARG_ACCEPT_REQUEST = "ah_accept_req"
        const val ARG_HAS_PROFILE = "ah_has_profile"
        const val ARG_EXCLUDE_AI = "ah_exclude_ai"
        const val ARG_R18 = "ah_r18"

        fun newDirectory(
            query: ArtistHubQuery,
            r18: Int,
        ): ArtistHubFeedFragment = ArtistHubFeedFragment().apply {
            arguments = bundleOf(
                ARG_IS_SEARCH to false,
                ARG_API_TAB to query.apiTab,
                ARG_KIND to query.kind.apiValue,
                ARG_SORT to query.sort.apiValue,
                ARG_TAG to query.tag,
                ARG_TOOL to query.tool,
                ARG_ACCEPT_REQUEST to query.acceptRequest,
                ARG_HAS_PROFILE to query.hasProfile,
                ARG_EXCLUDE_AI to query.excludeAi,
                ARG_R18 to r18,
            )
        }

        fun newSearch(
            query: String,
            acceptRequest: Boolean,
            excludeAi: Boolean,
            r18: Int,
        ): ArtistHubFeedFragment = ArtistHubFeedFragment().apply {
            arguments = bundleOf(
                ARG_IS_SEARCH to true,
                ARG_SEARCH_Q to query.trim(),
                ARG_ACCEPT_REQUEST to acceptRequest,
                ARG_EXCLUDE_AI to excludeAi,
                ARG_R18 to r18,
            )
        }
    }
}

private class ArtistHubCardSpacingDecoration(context: android.content.Context) : RecyclerView.ItemDecoration() {
    private val sidePx = context.ahDp(14)
    private val gapPx = context.ahDp(12)

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State,
    ) {
        outRect.left = sidePx
        outRect.right = sidePx
        outRect.bottom = gapPx
    }
}

private class ArtistHubCardAdapter(
    private val glide: RequestManager,
    private val lifecycleOwner: LifecycleOwner,
    private val actionsProvider: () -> ArtistHubHostActions?,
) : ListAdapter<ArtistHubItem, ArtistHubCardViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ArtistHubCardViewHolder {
        val binding = ItemArtistHubCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ArtistHubCardViewHolder(binding, glide, lifecycleOwner, actionsProvider)
    }

    override fun onBindViewHolder(holder: ArtistHubCardViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: ArtistHubCardViewHolder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<ArtistHubItem>() {
            override fun areItemsTheSame(oldItem: ArtistHubItem, newItem: ArtistHubItem): Boolean =
                (oldItem.user?.id ?: 0L) == (newItem.user?.id ?: 0L)

            override fun areContentsTheSame(oldItem: ArtistHubItem, newItem: ArtistHubItem): Boolean =
                oldItem == newItem
        }
    }
}

private class ArtistHubCardViewHolder(
    private val b: ItemArtistHubCardBinding,
    private val glide: RequestManager,
    private val lifecycleOwner: LifecycleOwner,
    private val actionsProvider: () -> ArtistHubHostActions?,
) : RecyclerView.ViewHolder(b.root) {

    private val ctx = b.root.context
    private val chipPadH = ctx.ahDp(9)
    private val chipPadV = ctx.ahDp(4)
    private val chipGap = ctx.ahDp(6)
    private val chipRadius = ctx.ahDpF(12f)
    private val chipStroke = ctx.ahHairlinePx()
    private val identityBottomWithMetaPx = ctx.ahDp(8)
    private val identityBottomAlonePx = ctx.ahDp(12)

    private var boundItem: ArtistHubItem? = null
    private var observedLiveUser: LiveData<User>? = null
    private val userObserver = Observer<User> { u -> renderFollowButtons(u) }

    init {
        b.root.clipToOutline = true
        b.root.setOnClickListener {
            val user = boundItem?.user ?: return@setOnClickListener
            if (user.id > 0L) actionsProvider()?.openUser(user)
        }
        b.artistInlineRequestPill.background = ahShape(
            ctx.ahDpF(999f),
            ArtistHubPalette.ACCENT_EMERALD_FILL,
            ArtistHubPalette.ACCENT_EMERALD_STROKE,
            ctx.ahHairlinePx(),
        )

        val slots = listOf(b.artistWorkOne, b.artistWorkTwo, b.artistWorkThree)
        slots.forEachIndexed { idx, iv ->
            iv.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                val illusts = item.safeIllusts()
                val illust = illusts.getOrNull(idx)
                if (illust != null && illust.id > 0L) {
                    actionsProvider()?.openIllust(illust)
                    return@setOnClickListener
                }
                val novel = item.displayablePreviewNovels().getOrNull(idx - illusts.size)
                if (novel != null && novel.id > 0L) {
                    actionsProvider()?.openNovel(novel)
                    return@setOnClickListener
                }
                item.user?.takeIf { it.id > 0L }?.let { actionsProvider()?.openUser(it) }
            }
        }

        b.artistFollowBtn.setOnClick {
            val live = observedLiveUser ?: return@setOnClick
            actionsProvider()?.followUser(live, b.artistFollowBtn)
        }
        b.artistFollowBtn.setOnLongClickListener {
            val live = observedLiveUser ?: return@setOnLongClickListener true
            actionsProvider()?.privateFollowUser(live, b.artistFollowBtn)
            true
        }
        b.artistUnfollowBtn.setOnClick {
            val live = observedLiveUser ?: return@setOnClick
            actionsProvider()?.followUser(live, b.artistUnfollowBtn)
        }
    }

    fun bind(item: ArtistHubItem) {
        unbindUserObserver()
        boundItem = item
        val user = item.user
        val profile = item.profile

        // 1. Top-3 representative work previews
        val illusts = item.safeIllusts()
        val previewNovels = item.displayablePreviewNovels()
        val hasAnyPreview = illusts.isNotEmpty() || previewNovels.isNotEmpty()
        val slots: List<ImageView> = listOf(b.artistWorkOne, b.artistWorkTwo, b.artistWorkThree)
        b.artistPreviewsGrid.isVisible = hasAnyPreview
        if (hasAnyPreview) {
            slots.forEachIndexed { idx, iv ->
                val url = illusts.getOrNull(idx)?.image_urls?.let { it.square_medium ?: it.medium }
                    ?: previewNovels.getOrNull(idx - illusts.size)?.realCoverUrl()
                if (!url.isNullOrBlank()) {
                    glide.load(url.toGlideUrl())
                        .transition(DrawableTransitionOptions.withCrossFade(140))
                        .into(iv)
                } else {
                    glide.clear(iv)
                    iv.setImageDrawable(null)
                }
            }
        } else {
            slots.forEach { glide.clear(it) }
        }

        // 2. Optional low-opacity blurred profile banner wash behind identity row
        val bannerUrl = profile?.background_image_url?.takeIf { it.startsWith("https://") }
        if (bannerUrl != null) {
            b.artistBackdropImage.isVisible = true
            glide.load(bannerUrl.toGlideUrl())
                .override(BACKDROP_WIDTH_PX, BACKDROP_HEIGHT_PX)
                .transform(BACKDROP_TRANSFORM)
                .transition(DrawableTransitionOptions.withCrossFade(160))
                .into(b.artistBackdropImage)
        } else {
            b.artistBackdropImage.isVisible = false
            glide.clear(b.artistBackdropImage)
        }

        // 3. Identity + live follow observation via ObjectPool
        val isAcceptReq = profile?.is_accept_request == true || user?.is_accept_request == true
        b.artistInlineRequestPill.isVisible = isAcceptReq
        b.artistName.text = user?.name.orEmpty()
        val account = user?.account?.takeIf { it.isNotBlank() }
        b.artistAccount.isVisible = account != null
        if (account != null) {
            b.artistAccount.text = "@$account"
        }

        val avatarUrl = user?.profile_image_urls?.findMaxSizeUrl()
        if (!avatarUrl.isNullOrBlank()) {
            glide.load(avatarUrl.toGlideUrl())
                .placeholder(R.drawable.mask_src_circle)
                .error(R.drawable.mask_src_circle)
                .into(b.artistAvatar)
        } else {
            glide.clear(b.artistAvatar)
            b.artistAvatar.setImageResource(R.drawable.mask_src_circle)
        }

        val currentUid = Settings.loggedInAccount.user?.id ?: -1L
        if (user != null && user.id > 0L && user.id != currentUid) {
            val live = ObjectPool.get<User>(user.id)
            observedLiveUser = live
            renderFollowButtons(live.value ?: user)
            live.observe(lifecycleOwner, userObserver)
            b.artistFollowContainer.isVisible = true
        } else {
            b.artistFollowContainer.isVisible = false
        }

        // 4. Metrics summary, bio snippet, and Flexbox chips (tool + top tags + profile shortcut)
        val summary = formatArtistHubMetricsSummary(item)
        b.artistBadgeSummary.isVisible = summary != null
        if (summary != null) {
            b.artistBadgeSummary.text = summary
        }

        val bio = profile?.comment_snippet?.takeIf { it.isNotBlank() }
        b.artistBioSnippet.isVisible = bio != null
        if (bio != null) {
            b.artistBioSnippet.text = bio
        }

        val flow = b.artistChipsFlow
        var chipIndex = 0

        val toolLabel = profile?.tool?.takeIf { it.isNotBlank() }
        val toolGroup = profile?.tool_group?.takeIf { it.isNotBlank() }
        if (toolLabel != null) {
            obtainChipView(flow, chipIndex++, CHIP_KIND_TOOL).apply {
                text = toolLabel
                if (toolGroup != null) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { v ->
                        v.ahTickHaptic()
                        actionsProvider()?.onSelectTool(toolGroup)
                    }
                } else {
                    isClickable = false
                    isFocusable = false
                    setOnClickListener(null)
                }
            }
        }

        item.safeTopTags().take(4).forEach { tag ->
            obtainChipView(flow, chipIndex++, CHIP_KIND_TAG).apply {
                text = "#$tag"
                setOnClickListener { v ->
                    v.ahTickHaptic()
                    actionsProvider()?.onSelectTag(tag)
                }
            }
        }

        if (user != null && user.id > 0L && (item.stats?.corpus_works ?: 0) > 0) {
            obtainChipView(flow, chipIndex++, CHIP_KIND_PROFILE).apply {
                text = ctx.getString(R.string.artist_hub_action_profile)
                setOnClickListener { v ->
                    v.ahTickHaptic()
                    actionsProvider()?.openUser(user)
                }
            }
        }

        for (i in chipIndex until flow.childCount) {
            flow.getChildAt(i).apply {
                isVisible = false
                setOnClickListener(null)
            }
        }

        flow.isVisible = chipIndex > 0
        val hasMeta = b.artistBadgeSummary.isVisible || b.artistBioSnippet.isVisible || flow.isVisible
        b.artistMetaContainer.isVisible = hasMeta
        b.artistIdentityRow.updatePadding(
            bottom = if (hasMeta) identityBottomWithMetaPx else identityBottomAlonePx,
        )
    }

    fun recycle() {
        unbindUserObserver()
        boundItem = null
        glide.clear(b.artistBackdropImage)
        glide.clear(b.artistAvatar)
        glide.clear(b.artistWorkOne)
        glide.clear(b.artistWorkTwo)
        glide.clear(b.artistWorkThree)
    }

    private fun unbindUserObserver() {
        observedLiveUser?.removeObserver(userObserver)
        observedLiveUser = null
    }

    private fun renderFollowButtons(user: User?) {
        val followed = user?.is_followed == true
        b.artistFollowBtn.isVisible = !followed
        b.artistUnfollowBtn.isVisible = followed
    }

    private fun obtainChipView(flow: FlexboxLayout, index: Int, kind: Any): TextView {
        val tv = if (index < flow.childCount) {
            (flow.getChildAt(index) as TextView).apply { isVisible = true }
        } else {
            TextView(ctx).apply {
                textSize = 11f
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                includeFontPadding = false
                setPadding(chipPadH, chipPadV, chipPadH, chipPadV)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }.also {
                flow.addView(
                    it,
                    FlexboxLayout.LayoutParams(
                        FlexboxLayout.LayoutParams.WRAP_CONTENT,
                        FlexboxLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = chipGap
                        bottomMargin = chipGap
                    },
                )
            }
        }
        if (tv.tag !== kind) {
            tv.tag = kind
            when (kind) {
                CHIP_KIND_TOOL -> {
                    tv.setTextColor(0xB8FFFFFF.toInt())
                    tv.background = ahRipple(
                        ahShape(chipRadius, ArtistHubPalette.TOOL_CHIP_FILL, ArtistHubPalette.CARD_STROKE, chipStroke),
                        chipRadius,
                    )
                    tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
                CHIP_KIND_TAG -> {
                    tv.setTextColor(ArtistHubPalette.ACCENT_BLUE_TEXT)
                    tv.background = ahRipple(
                        ahShape(chipRadius, ArtistHubPalette.ACCENT_BLUE_FILL, ArtistHubPalette.ACCENT_BLUE_STROKE, chipStroke),
                        chipRadius,
                    )
                    tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    tv.isClickable = true
                    tv.isFocusable = true
                }
                else -> {
                    tv.setTextColor(0xD9FFFFFF.toInt())
                    tv.background = ahRipple(
                        ahShape(chipRadius, 0x1AFFFFFF, ArtistHubPalette.CARD_STROKE, chipStroke),
                        chipRadius,
                    )
                    tv.gravity = Gravity.CENTER
                    tv.isClickable = true
                    tv.isFocusable = true
                }
            }
        }
        return tv
    }

    private companion object {
        const val BACKDROP_WIDTH_PX = 240
        const val BACKDROP_HEIGHT_PX = 72
        val BACKDROP_TRANSFORM = MultiTransformation(
            CenterCrop(),
            BlurTransformation(14, 2),
            TopAtmosphericFadeTransformation(),
        )
    }
}
