package ceui.lisa.slinky.ui

import android.view.LayoutInflater
import androidx.core.view.isVisible
import androidx.fragment.app.findFragment
import androidx.lifecycle.Observer
import ceui.lisa.annotations.ItemHolder
import ceui.lisa.slinky.R
import ceui.lisa.slinky.databinding.ItemDiscoverRanksBinding
import ceui.lisa.slinky.databinding.ItemRankCategoryBinding
import ceui.lisa.slinky.databinding.ItemRankLinkBinding
import ceui.lisa.slinky.databinding.ItemRankShortcutBinding
import ceui.lisa.slinky.network.rank.DiscoverRankCoverStore
import ceui.lisa.slinky.network.rank.DiscoverRankCoversSnapshot
import ceui.lisa.slinky.network.rank.ShaftRank
import ceui.lisa.slinky.network.rank.ShaftRank.*
import ceui.lisa.slinky.utils.toGlideUrl
import com.bumptech.glide.Glide
import com.google.android.material.tabs.TabLayout

class DiscoverRanksHolder : SlinkyItem() {
    var selectedCategory = 0

    internal class Entry(
        val rank: ShaftRank?,
        val title: String,
        val summary: String,
        val isArtistHub: Boolean = false,
    ) {
        constructor(rank: ShaftRank, summary: String) : this(rank, rank.title, summary, false)
    }

    companion object {
        internal val shortcuts = linkedMapOf(
            BOOKMARK to R.drawable.ic_rank_bookmark,
            VIEW to R.drawable.ic_rank_view,
            ARTIST to R.drawable.ic_rank_artist,
            TRENDING to R.drawable.ic_rank_trending,
        )
        internal val groups = linkedMapOf(
            "精选" to listOf(
                Entry(CONVERSION, "高收藏率作品与冷门佳作"),
                Entry(SINGLE, "用一张画讲完一个故事"),
                Entry(GALLERY, "从多图插画到独立短漫"),
            ),
            "作品" to listOf(
                Entry(WALLPAPER, "为手机和桌面挑一张新壁纸"),
                Entry(UGOIRA, "人气动图与循环动画"),
                Entry(AI, "AI 创作的插画与漫画"),
                Entry(LENGTH, "按篇幅挑选长篇、中篇和短篇小说"),
                Entry(SERIES, "成系列的漫画与小说"),
            ),
            "画师" to listOf(
                Entry(
                    rank = null,
                    title = "画师专区",
                    summary = "约稿广场、热门题材、作画工具与极速检索",
                    isArtistHub = true,
                ),
                Entry(AVERAGE, "按每部作品的平均收藏数排名"),
                Entry(CONSISTENT, "多部作品都广受欢迎的画师"),
            ),
            "标签" to listOf(
                Entry(TAG, "按作品数量发现热门题材"),
                Entry(PRIME, "从精选标签探索相关插画"),
            ),
            "时间" to listOf(
                Entry(YEAR, "按年份回顾高收藏作品"),
                Entry(MONTH, "看看每个月脱颖而出的新作"),
            ),
        )
    }
}

@ItemHolder(DiscoverRanksHolder::class)
class DiscoverRanksViewHolder(binding: ItemDiscoverRanksBinding) :
    SlinkyViewHolder<ItemDiscoverRanksBinding, DiscoverRanksHolder>(binding) {

    private val inflater = LayoutInflater.from(context)
    private var currentHeroUrl: String? = null
    private var currentCovers: Map<ShaftRank, String> = emptyMap()
    private var currentArtistHubCoverUrl: String? = null
    private var currentCategoryPosition: Int = 0
    private val renderedRows = mutableListOf<Pair<DiscoverRanksHolder.Entry, ItemRankCategoryBinding>>()

    private val coversObserver = Observer<DiscoverRankCoversSnapshot> { snapshot ->
        val (heroUrl, covers) = DiscoverRankCoverStore.resolveForDisplay(snapshot)
        val artistHubCover = DiscoverRankCoverStore.resolveArtistHubCover(snapshot, covers.values)
        if (heroUrl != currentHeroUrl) {
            currentHeroUrl = heroUrl
            bindHeroCover(heroUrl)
        }
        if (covers != currentCovers || artistHubCover != currentArtistHubCoverUrl) {
            currentCovers = covers
            currentArtistHubCoverUrl = artistHubCover
            renderedRows.forEach { (entry, rowBinding) ->
                bindEntryCover(rowBinding, resolveCoverForEntry(entry))
            }
        }
    }

    init {
        binding.hero.clipToOutline = true
        binding.heroTitle.text = RECENT.title
        binding.hero.setOnClick { openRank(RECENT) }
        DiscoverRanksHolder.shortcuts.forEach { (rank, icon) ->
            val shortcut = ItemRankShortcutBinding.inflate(inflater, binding.shortcuts, false).root
            shortcut.text = rank.title
            shortcut.setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
            shortcut.setOnClick { openRank(rank) }
            binding.shortcuts.addView(shortcut)
        }
        binding.categories.apply {
            DiscoverRanksHolder.groups.keys.forEach { addTab(newTab().setText(it), false) }
        }
    }

    override fun onBindViewHolder(item: DiscoverRanksHolder) {
        val snapshot = DiscoverRankCoverStore.state.value
        val (heroUrl, covers) = DiscoverRankCoverStore.resolveForDisplay(snapshot)
        currentHeroUrl = heroUrl
        currentCovers = covers
        currentArtistHubCoverUrl = DiscoverRankCoverStore.resolveArtistHubCover(snapshot, covers.values)
        bindHeroCover(heroUrl)
        DiscoverRankCoverStore.stateLiveData.observe(lifecycleOwner, coversObserver)
        DiscoverRankCoverStore.refreshAsync()

        binding.categories.apply {
            clearOnTabSelectedListeners()
            val position = item.selectedCategory.coerceIn(0, tabCount - 1)
            currentCategoryPosition = position
            getTabAt(position)?.select()
            showCategory(position)
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    item.selectedCategory = tab.position
                    currentCategoryPosition = tab.position
                    showCategory(tab.position)
                }
                override fun onTabUnselected(tab: TabLayout.Tab) = Unit
                override fun onTabReselected(tab: TabLayout.Tab) = Unit
            })
        }
    }

    private fun showCategory(position: Int) {
        renderedRows.forEach { (_, rowBinding) -> Glide.with(rowBinding.cover).clear(rowBinding.cover) }
        renderedRows.clear()
        binding.entries.removeAllViews()
        DiscoverRanksHolder.groups.values.elementAt(position).forEach { entry ->
            val row = ItemRankCategoryBinding.inflate(inflater, binding.entries, false)
            row.title.text = entry.title
            row.summary.text = entry.summary
            row.root.clipToOutline = true
            row.cover.clipToOutline = true
            bindEntryCover(row, resolveCoverForEntry(entry))
            row.root.setOnClick { openEntry(entry) }
            binding.entries.addView(row.root)
            renderedRows.add(entry to row)
        }
    }

    private fun resolveCoverForEntry(entry: DiscoverRanksHolder.Entry): String? =
        if (entry.isArtistHub) currentArtistHubCoverUrl else entry.rank?.let { currentCovers[it] }

    private fun bindHeroCover(url: String?) {
        if (!url.isNullOrBlank()) {
            Glide.with(binding.heroCover)
                .load(url.toGlideUrl())
                .into(binding.heroCover)
        } else {
            Glide.with(binding.heroCover).clear(binding.heroCover)
            binding.heroCover.setImageDrawable(null)
        }
    }

    private fun bindEntryCover(row: ItemRankCategoryBinding, url: String?) {
        if (!url.isNullOrBlank()) {
            Glide.with(row.cover)
                .load(url.toGlideUrl())
                .placeholder(R.drawable.rank_cover_mask)
                .error(R.drawable.rank_cover_mask)
                .into(row.cover)
        } else {
            Glide.with(row.cover).clear(row.cover)
            row.cover.setImageDrawable(null)
        }
    }

    private fun openEntry(entry: DiscoverRanksHolder.Entry) {
        if (entry.isArtistHub) {
            binding.root.findFragment<NavFragment>().pushFragment(R.id.artistHubFragment)
            return
        }
        entry.rank?.let(::openRank)
    }

    private fun openRank(rank: ShaftRank) {
        binding.root.findFragment<NavFragment>()
            .pushFragment(R.id.shaftRankFragment, ShaftRankFragmentArgs(rank.name).toBundle())
    }
}

class RankLink(
    val title: String,
    val summary: String? = null,
    val position: Int? = null,
    val cover: String? = null,
    val open: NavFragment.() -> Unit,
) : SlinkyItem()

@ItemHolder(RankLink::class)
class RankLinkViewHolder(binding: ItemRankLinkBinding) :
    SlinkyViewHolder<ItemRankLinkBinding, RankLink>(binding) {

    override fun onBindViewHolder(item: RankLink) {
        binding.title.text = item.title
        binding.summary.isVisible = !item.summary.isNullOrBlank()
        binding.summary.text = item.summary
        binding.position.isVisible = item.position != null
        binding.position.text = item.position?.let { "#$it" }
        binding.cover.isVisible = !item.cover.isNullOrBlank()
        if (binding.cover.isVisible) {
            Glide.with(binding.cover).load(item.cover?.toGlideUrl()).into(binding.cover)
        } else {
            Glide.with(binding.cover).clear(binding.cover)
        }
        binding.root.setOnClick { item.open(it.findFragment<NavFragment>()) }
    }
}
