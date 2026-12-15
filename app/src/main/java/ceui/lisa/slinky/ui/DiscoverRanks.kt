package ceui.lisa.slinky.ui

import android.view.LayoutInflater
import androidx.annotation.DrawableRes
import androidx.core.view.isVisible
import androidx.fragment.app.findFragment
import ceui.lisa.annotations.ItemHolder
import ceui.lisa.slinky.R
import ceui.lisa.slinky.databinding.ItemDiscoverRanksBinding
import ceui.lisa.slinky.databinding.ItemRankCategoryBinding
import ceui.lisa.slinky.databinding.ItemRankLinkBinding
import ceui.lisa.slinky.databinding.ItemRankShortcutBinding
import ceui.lisa.slinky.network.rank.ShaftRank
import ceui.lisa.slinky.network.rank.ShaftRank.*
import ceui.lisa.slinky.utils.toGlideUrl
import com.bumptech.glide.Glide
import com.google.android.material.tabs.TabLayout

class DiscoverRanksHolder : SlinkyItem() {
    var selectedCategory = 0

    internal class Entry(val rank: ShaftRank, @DrawableRes val cover: Int, val summary: String)

    companion object {
        internal val shortcuts = linkedMapOf(
            BOOKMARK to R.drawable.ic_rank_bookmark,
            VIEW to R.drawable.ic_rank_view,
            ARTIST to R.drawable.ic_rank_artist,
            TRENDING to R.drawable.ic_rank_trending,
        )
        internal val groups = linkedMapOf(
            "精选" to listOf(
                Entry(CONVERSION, R.drawable.rank_cover_conversion, "高收藏率作品与冷门佳作"),
                Entry(SINGLE, R.drawable.rank_cover_single, "用一张画讲完一个故事"),
                Entry(GALLERY, R.drawable.rank_cover_gallery, "从多图插画到独立短漫"),
            ),
            "作品" to listOf(
                Entry(WALLPAPER, R.drawable.rank_cover_wallpaper, "为手机和桌面挑一张新壁纸"),
                Entry(UGOIRA, R.drawable.rank_cover_ugoira, "人气动图与循环动画"),
                Entry(AI, R.drawable.rank_cover_ai, "AI 创作的插画与漫画"),
                Entry(LENGTH, R.drawable.rank_cover_length, "按篇幅挑选长篇、中篇和短篇小说"),
                Entry(SERIES, R.drawable.rank_cover_series, "成系列的漫画与小说"),
            ),
            "画师" to listOf(
                Entry(AVERAGE, R.drawable.rank_cover_average, "按每部作品的平均收藏数排名"),
                Entry(CONSISTENT, R.drawable.rank_cover_consistent, "多部作品都广受欢迎的画师"),
            ),
            "标签" to listOf(
                Entry(TAG, R.drawable.rank_cover_tag, "按作品数量发现热门题材"),
                Entry(PRIME, R.drawable.rank_cover_prime, "从精选标签探索相关插画"),
            ),
            "时间" to listOf(
                Entry(YEAR, R.drawable.rank_cover_year, "按年份回顾高收藏作品"),
                Entry(MONTH, R.drawable.rank_cover_month, "看看每个月脱颖而出的新作"),
            ),
        )
    }
}

@ItemHolder(DiscoverRanksHolder::class)
class DiscoverRanksViewHolder(binding: ItemDiscoverRanksBinding) :
    SlinkyViewHolder<ItemDiscoverRanksBinding, DiscoverRanksHolder>(binding) {

    private val inflater = LayoutInflater.from(context)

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
        binding.categories.apply {
            clearOnTabSelectedListeners()
            val position = item.selectedCategory.coerceIn(0, tabCount - 1)
            getTabAt(position)?.select()
            showCategory(position)
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    item.selectedCategory = tab.position
                    showCategory(tab.position)
                }
                override fun onTabUnselected(tab: TabLayout.Tab) = Unit
                override fun onTabReselected(tab: TabLayout.Tab) = Unit
            })
        }
    }

    private fun showCategory(position: Int) {
        binding.entries.removeAllViews()
        DiscoverRanksHolder.groups.values.elementAt(position).forEach { entry ->
            val row = ItemRankCategoryBinding.inflate(inflater, binding.entries, false)
            row.title.text = entry.rank.title
            row.summary.text = entry.summary
            row.root.clipToOutline = true
            row.cover.clipToOutline = true
            row.cover.setImageResource(entry.cover)
            row.root.setOnClick { openRank(entry.rank) }
            binding.entries.addView(row.root)
        }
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
