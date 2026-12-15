package ceui.lisa.slinky.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.findFragment
import androidx.recyclerview.widget.GridLayoutManager
import ceui.lisa.annotations.ItemHolder
import ceui.lisa.slinky.R
import ceui.lisa.slinky.core.SLAdapter
import ceui.lisa.slinky.core.SlinkyListFragment
import ceui.lisa.slinky.databinding.FragmentSlinkyListBinding
import ceui.lisa.slinky.databinding.ItemRankLinkBinding
import ceui.lisa.slinky.network.rank.ShaftRank.*
import ceui.lisa.slinky.styles.LinearItemDecoration
import ceui.lisa.slinky.utils.toGlideUrl
import com.bumptech.glide.Glide

class ShaftRankIndexFragment : SlinkyListFragment() {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        actionbarContent.title.value = "特色榜单"
        val binding = FragmentSlinkyListBinding.bind(view)
        binding.refreshLayout.setEnableRefresh(false).setEnableLoadMore(false)
        val rows = buildList {
            groups.forEach { (name, ranks) ->
                add(RedSectionHeaderHolder(name))
                ranks.forEach { rank ->
                    add(RankLink(rank.title) {
                        pushFragment(R.id.shaftRankFragment, ShaftRankFragmentArgs(rank.name).toBundle())
                    })
                }
            }
        }
        val columns = if (resources.configuration.screenWidthDp >= 600) 3 else 2
        binding.listView.layoutManager = GridLayoutManager(requireContext(), columns).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (rows[position] is RankLink) 1 else columns
            }
        }
        binding.listView.addItemDecoration(LinearItemDecoration(10.pxValue, withLeftRight = false))
        binding.listView.adapter = SLAdapter(viewLifecycleOwner).apply { submitList(rows) }
    }

    companion object {
        internal val groups = linkedMapOf(
            "作品" to listOf(BOOKMARK, VIEW, RECENT, TRENDING, AI, UGOIRA, WALLPAPER, LENGTH),
            "时间与系列" to listOf(YEAR, MONTH, SERIES),
            "画师与标签" to listOf(ARTIST, AVERAGE, CONSISTENT, TAG, PRIME),
            "精选" to listOf(CONVERSION, SINGLE, GALLERY),
        )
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
