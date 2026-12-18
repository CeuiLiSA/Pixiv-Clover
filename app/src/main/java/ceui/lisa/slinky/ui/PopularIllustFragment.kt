package ceui.lisa.slinky.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import ceui.lisa.slinky.core.SlinkyListFragment
import ceui.lisa.slinky.core.listViewModel
import ceui.lisa.slinky.core.setUpSlinkyList
import ceui.lisa.slinky.databinding.FragmentSlinkyListBinding
import ceui.lisa.slinky.ui.novel.SortType
import ceui.lisa.slinky.utils.visibleOrGone

class PopularIllustFragment : SlinkyListFragment() {

    private val binding by viewBinding(FragmentSlinkyListBinding::bind)
    private val searchViewModel by viewModels<SearchViewModel>(ownerProducer = { requireParentFragment() })
    private val viewModel by listViewModel({ searchViewModel }) { vm ->
        illustSearchRepository(
            keyword = { vm.tagList.value.orEmpty().mapNotNull { it.name }.joinToString(" ") },
            sort = { vm.popularSortType.value ?: SortType.POPULAR },
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.toolbarContainer.visibleOrGone = false
        attachSearchQuotaBanner(binding)
        setUpSlinkyList(
            binding.listView, binding.refreshLayout, binding.itemLoading, viewModel,
            searchRefreshEvent = searchViewModel.popularRefreshEvent,
        )
        binding.listView.setUpStaggerLayoutManager(requireContext())
    }

    override fun isDefaultLayoutManager(): Boolean {
        return false
    }
}
