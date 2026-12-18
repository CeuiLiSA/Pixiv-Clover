package ceui.lisa.slinky.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.navArgs
import ceui.lisa.slinky.core.SlinkyListFragment
import ceui.lisa.slinky.core.listViewModel
import ceui.lisa.slinky.core.setUpSlinkyList
import ceui.lisa.slinky.databinding.FragmentSlinkyListBinding
import ceui.lisa.slinky.ui.novel.SortType
import ceui.lisa.slinky.utils.visibleOrGone

class SearchIllustFragment : SlinkyListFragment() {

    private val binding by viewBinding(FragmentSlinkyListBinding::bind)
    private val safeArgs: SearchIllustFragmentArgs by navArgs()
    private val searchViewModel by viewModels<SearchViewModel>(ownerProducer = { requireParentFragment() })
    private val viewModel by listViewModel(
        { safeArgs.index },
        { searchViewModel }) { index, vm ->
        illustSearchRepository(
            keyword = { vm.tagList.value.orEmpty().mapNotNull { it.name }.joinToString(" ") },
            sort = {
                if (index == 0) {
                    vm.regularSortType.value ?: SortType.DATE_DESC
                } else {
                    vm.popularSortType.value ?: SortType.POPULAR
                }
            },
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val refreshEvent = if (safeArgs.index == 0) {
            searchViewModel.normalRefreshEvent
        } else {
            searchViewModel.popularRefreshEvent
        }
        binding.toolbarContainer.visibleOrGone = false
        if (safeArgs.index != 0) {
            attachSearchQuotaBanner(binding)
        }
        setUpSlinkyList(
            binding.listView, binding.refreshLayout, binding.itemLoading, viewModel,
            searchRefreshEvent = refreshEvent,
        )
        binding.listView.setUpStaggerLayoutManager(requireContext())
    }

    override fun isDefaultLayoutManager(): Boolean {
        return false
    }
}
