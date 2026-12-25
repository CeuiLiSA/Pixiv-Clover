package ceui.lisa.slinky.ui

import android.app.Application
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import ceui.lisa.slinky.R
import ceui.lisa.slinky.billing.MembershipStore
import ceui.lisa.slinky.core.LoadState
import ceui.lisa.slinky.core.RefreshHint
import ceui.lisa.slinky.core.SLAdapter
import ceui.lisa.slinky.core.SlinkyListFragment
import ceui.lisa.slinky.core.setUpRefreshState
import ceui.lisa.slinky.databinding.FragmentSlinkyListBinding
import ceui.lisa.slinky.databinding.RankControlsBinding
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.mute.MuteStore
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.rank.Period
import ceui.lisa.slinky.network.rank.RankClient
import ceui.lisa.slinky.network.rank.RankQuery
import ceui.lisa.slinky.network.rank.ShaftRank
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class ShaftRankFragment : SlinkyListFragment(), UserAction, TagAction {
    private val model by viewModels<ShaftRankViewModel>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentSlinkyListBinding.bind(view)
        val root = binding.root as LinearLayout
        val controls = RankControlsBinding.inflate(layoutInflater, root, false)
        controls.root.applySafeDrawingPadding(left = true, right = true)
        root.addView(controls.root, 1)
        val rank = model.rank
        actionbarContent.title.value = model.title
        val list = binding.listView
        val adapter = SLAdapter(viewLifecycleOwner)
        list.adapter = adapter
        applyListEdgeToEdgeInsets(list, binding.refreshLayout)
        binding.itemLoading.root.applySafeDrawingPadding(left = true, right = true, bottom = true)
        fun setLayout() {
            while (list.itemDecorationCount > 0) list.removeItemDecorationAt(0)
            if (model.query.grid) list.setUpStaggerLayoutManager(requireContext())
            else list.setUpLinearlayoutManager(requireContext())
        }
        setLayout()
        controls.options.apply {
            isVisible = rank.options.isNotEmpty()
            rank.options.forEach { (key, title) ->
                addTab(newTab().setText(title).setTag(key), key == model.query.option)
            }
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    model.select(tab.tag as String)
                    setLayout()
                }
                override fun onTabUnselected(tab: TabLayout.Tab) = Unit
                override fun onTabReselected(tab: TabLayout.Tab) { list.smoothScrollToPosition(0) }
            })
        }
        if (rank == ShaftRank.RECENT) {
            val windows = RankQuery.recentWindows
            controls.period.isVisible = true
            fun showWindow() {
                controls.period.text = "${windows.getValue(model.query.period)} ▾"
            }
            showWindow()
            controls.period.setOnClick {
                AlertDialog.Builder(requireContext())
                    .setTitle(rank.title)
                    .setSingleChoiceItems(windows.values.toTypedArray(), windows.keys.indexOf(model.query.period)) { dialog, index ->
                        dialog.dismiss()
                        model.select(model.query.option, windows.keys.elementAt(index))
                        showWindow()
                        list.scrollToPosition(0)
                    }.show()
            }
        }
        if (rank.hasPeriod) model.periods.observe(viewLifecycleOwner) { periods ->
            controls.period.isVisible = periods.isNotEmpty()
            controls.period.isEnabled = periods.size > 1
            controls.period.text = model.query.period.orEmpty() + if (periods.size > 1) " ▾" else ""
            controls.period.setOnClick {
                val choices = periods.map { "${it.key}    ·    ${formatRankCount(it.count.toLong())} 部作品" }.toTypedArray()
                AlertDialog.Builder(requireContext())
                    .setTitle(if (rank == ShaftRank.YEAR) "选择年份" else "选择月份")
                    .setSingleChoiceItems(choices, periods.indexOfFirst { it.key == model.query.period }) { dialog, index ->
                        dialog.dismiss()
                        model.select(model.query.option, periods[index].key)
                        list.scrollToPosition(0)
                    }.show()
            }
        }
        fun openMembership() {
            pushFragment(
                R.id.membershipFragment,
                MembershipFragment.args("rank_gate:${model.rank.endpoint}"),
            )
        }
        fun updateNoticeView() {
            val text = model.notice.value.orEmpty()
            val locked = model.previewLocked.value == true
            controls.notice.text = text
            controls.notice.isVisible = text.isNotEmpty()
            if (locked && text.isNotEmpty()) {
                controls.notice.setBackgroundResource(R.drawable.bg_membership_banner)
                controls.notice.setTextColor(0xFFFFE4A8.toInt())
                controls.notice.setOnClick { openMembership() }
            } else {
                controls.notice.background = null
                controls.notice.setTextColor(requireContext().getColor(R.color.colorWhite80))
                controls.notice.setOnClickListener(null)
                controls.notice.isClickable = false
            }
        }
        model.notice.observe(viewLifecycleOwner) { updateNoticeView() }
        model.previewLocked.observe(viewLifecycleOwner) { updateNoticeView() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MembershipStore.state.collect { snapshot ->
                    val currentUid = Settings.loggedInAccount.user?.id ?: -1L
                    if (model.previewLocked.value == true &&
                        snapshot.uid == currentUid &&
                        snapshot.activeTier().satisfies(model.rank.tier)
                    ) {
                        model.unlockAndRefresh(currentUid)
                    }
                }
            }
        }
        model.items.observe(viewLifecycleOwner) { adapter.submitList(it) }
        binding.refreshLayout.setEnableLoadMoreWhenContentNotFull(true)
        binding.itemLoading.setUpRefreshState(
            this, binding.refreshLayout, model.refreshState,
            { model.refresh(RefreshHint.pullToRefresh()) }, model.moreState, model::more,
            {
                if (model.previewLocked.value == true && model.items.value.isNullOrEmpty()) {
                    openMembership()
                } else {
                    model.retryOrContinue()
                }
            },
        )
        model.refreshState.observe(viewLifecycleOwner) { state ->
            if (state is LoadState.LOADED && !state.hasContent && state.hasNext) {
                binding.itemLoading.emptyTitle.text = "本页没有符合显示条件的内容"
                binding.itemLoading.emptyActionButton.text = "查看下一页"
            } else if (state is LoadState.ERROR && model.previewLocked.value == true) {
                binding.itemLoading.emptyTitle.text = getString(
                    R.string.membership_rank_preview_cta,
                    model.rank.tier.name,
                )
                binding.itemLoading.emptyActionButton.text = getString(R.string.membership_rank_unlock_button)
            }
        }
        model.moreState.observe(viewLifecycleOwner) { state ->
            if (state is LoadState.LOADED) binding.refreshLayout.setEnableLoadMore(state.hasNext)
        }
    }

    override fun onClickUser(user: User) = onClickUserImpl(user)
    override fun searchTag(name: String) = searchTagImpl(name, false)
}

internal class ShaftRankViewModel(application: Application, private val state: SavedStateHandle) : AndroidViewModel(application) {
    val rank = ShaftRank.valueOf(requireNotNull(state["rank"]))
    val title = state.get<String>("primeTitle") ?: rank.title
    private val client = RankClient.instance
    private val maxRestrict = Settings.loggedInAccount.user?.x_restrict?.coerceIn(0, 2) ?: 0
    private fun periodKey(option: String) = when (rank) {
        ShaftRank.YEAR -> "year_$option"
        ShaftRank.RECENT -> "window"
        else -> "month"
    }
    private val initial = state.get<String>("option") ?: rank.defaultOption
    var query = RankQuery(rank, initial, state[periodKey(initial)], maxRestrict, state["primeKey"])
        private set

    val items = MutableLiveData<List<SlinkyItem>>()
    val refreshState = MutableLiveData<LoadState>()
    val moreState = MutableLiveData<LoadState>()
    val periods = MutableLiveData<List<Period>>()
    val notice = MutableLiveData<String>()
    val previewLocked = MutableLiveData(false)
    private var rows = emptyList<RankRow>()
    private var offset = 0
    private var next: String? = null
    private var job: Job? = null

    init {
        viewModelScope.launch {
            MuteStore.changes.collect {
                val visible = rows.mapNotNull { it.item() }
                items.value = visible
                if (refreshState.value is LoadState.LOADED) {
                    refreshState.value = LoadState.LOADED(visible.isNotEmpty(), next != null)
                }
            }
        }
        refresh(RefreshHint.initialLoad())
    }

    fun select(option: String, period: String? = state[periodKey(option)]) {
        val selected = query.copy(option = option, period = period)
        if (selected == query) return
        state["option"] = option
        state[periodKey(option)] = period
        query = selected
        rows = emptyList()
        items.value = emptyList()
        periods.value = emptyList()
        refresh(RefreshHint.initialLoad())
    }

    fun refresh(hint: RefreshHint) {
        job?.cancel()
        next = null
        notice.value = ""
        previewLocked.value = false
        moreState.value = LoadState.LOADED(hasNext = false)
        job = load(hint)
    }

    fun unlockAndRefresh(uid: Long) {
        job?.cancel()
        next = null
        notice.value = ""
        previewLocked.value = false
        moreState.value = LoadState.LOADED(hasNext = false)
        job = viewModelScope.launch {
            client.invalidatePlanNow(uid)
            loadPage(RefreshHint.pullToRefresh())
        }
    }

    fun retryOrContinue() {
        if (items.value.isNullOrEmpty() && next != null) more() else refresh(RefreshHint.retry())
    }

    fun more() {
        if (job?.isActive == true || next == null) return
        job = load(null)
    }

    private fun load(hint: RefreshHint?) = viewModelScope.launch {
        loadPage(hint)
    }

    private suspend fun loadPage(hint: RefreshHint?) {
        val first = hint != null
        val empty = items.value.isNullOrEmpty()
        val progress = if (first || empty) refreshState else moreState
        progress.value = LoadState.LOADING(refreshHint = hint ?: if (empty) RefreshHint.retry() else RefreshHint.loadMore())
        try {
            if (first && rank.hasPeriod) {
                val choices = client.periods(query)
                val selected = choices.firstOrNull { it.key == query.period } ?: choices.firstOrNull()
                    ?: throw IOException("暂无可用日期")
                query = query.copy(period = selected.key)
                state[periodKey(query.option)] = selected.key
                periods.value = choices
            }
            MuteStore.awaitLoaded()
            val request = query
            if (rank == ShaftRank.PRIME && request.primeKey == null) {
                rows = withContext(Dispatchers.IO) {
                    getApplication<Application>().assets.open("pixiv_prime/prime_index.json")
                        .bufferedReader().use(::readPrimeTags)
                }
                items.value = rows.mapNotNull { it.item() }
                refreshState.value = LoadState.LOADED(!items.value.isNullOrEmpty(), hasNext = false)
                return
            }
            val start = if (first) 0 else offset
            val page = client.load(request, next)
            val parsed = withContext(Dispatchers.Default) { page.payload.rows(request, start) }
            val fresh = parsed.mapNotNull { it.item() }
            rows = if (first) parsed else rows + parsed
            items.value = if (first) fresh else items.value.orEmpty() + fresh
            offset = start + page.payload.size
            next = page.next
            previewLocked.value = page.preview
            notice.value = when {
                page.preview -> getApplication<Application>().getString(
                    R.string.membership_rank_preview_cta,
                    rank.tier.name,
                )
                page.payload.complete == false -> "榜单数据仍在更新中"
                else -> ""
            }
            val loaded = LoadState.LOADED(!items.value.isNullOrEmpty(), next != null)
            if (first || empty) refreshState.value = loaded
            moreState.value = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val isPlanError = e.message?.contains("查看完整榜单的权限") == true
            if (isPlanError) {
                previewLocked.value = true
                notice.value = getApplication<Application>().getString(
                    R.string.membership_rank_preview_cta,
                    rank.tier.name,
                )
            } else if (!first && !empty) {
                notice.value = e.message.orEmpty()
            }
            progress.value = LoadState.ERROR(e)
            if (!first && empty) moreState.value = LoadState.LOADED(false, next != null)
        }
    }
}
