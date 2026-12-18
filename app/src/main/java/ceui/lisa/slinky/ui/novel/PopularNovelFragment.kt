package ceui.lisa.slinky.ui.novel

import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import ceui.lisa.slinky.core.SlinkyListFragment
import ceui.lisa.slinky.core.listViewModel
import ceui.lisa.slinky.core.setUpSlinkyList
import ceui.lisa.slinky.databinding.FragmentSlinkyListBinding
import ceui.lisa.slinky.ui.SearchViewModel
import ceui.lisa.slinky.ui.attachSearchQuotaBanner
import ceui.lisa.slinky.ui.popularNovelSearchRepository
import ceui.lisa.slinky.ui.viewBinding
import ceui.lisa.slinky.utils.visibleOrGone

class PopularNovelFragment : SlinkyListFragment() {

    private val binding by viewBinding(FragmentSlinkyListBinding::bind)
    private val searchViewModel by viewModels<SearchViewModel>(ownerProducer = { requireParentFragment() })
    private val viewModel by listViewModel({ searchViewModel }) { vm ->
        popularNovelSearchRepository { vm.tagList.value.orEmpty().mapNotNull { it.name }.joinToString(" ") }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setUpSlinkyList(
            binding.listView, binding.refreshLayout, binding.itemLoading, viewModel,
            searchRefreshEvent = searchViewModel.popularRefreshEvent,
        )
        binding.toolbarContainer.visibleOrGone = false
        attachSearchQuotaBanner(binding)
    }
}
