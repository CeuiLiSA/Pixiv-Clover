package ceui.lisa.slinky.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.navArgs
import androidx.viewpager2.adapter.FragmentStateAdapter
import ceui.lisa.slinky.R
import ceui.lisa.slinky.databinding.FragmentTabCommonListBinding
import ceui.lisa.slinky.models.IllustSeriesDetail
import ceui.lisa.slinky.models.ObjectType
import ceui.lisa.slinky.network.ObjectPool
import ceui.lisa.slinky.utils.loadMedia

class StyleFragment : NavFragment(R.layout.fragment_tab_common_list) {

    private val safeArgs: StyleFragmentArgs by navArgs<StyleFragmentArgs>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentTabCommonListBinding.bind(view)
        val actionBarHeight = requireContext().resolveActionBarHeightPx()
        binding.root.doOnApplyWindowInsets { _, insets, _ ->
            val safe = insets.safeDrawingInsets()
            applyToolbarInsets(safe)
            val minHeight = safe.top + actionBarHeight
            if (binding.toolbarLayout.minimumHeight != minHeight) {
                binding.toolbarLayout.minimumHeight = minHeight
            }
            insets
        }
        binding.tabLayout.applySafeDrawingPadding(left = true, right = true)

        if (safeArgs.objectType == ObjectType.NOVEL) {
            ObjectPool.get<IllustSeriesDetail>(safeArgs.seriesId).observe(viewLifecycleOwner) { detail ->
                binding.headerImage.loadMedia(detail.url)
                actionbarContent.title.value = detail?.title
            }
        } else {
            ObjectPool.get<IllustSeriesDetail>(safeArgs.seriesId).observe(viewLifecycleOwner) { detail ->
                binding.headerImage.loadMedia(detail.cover_image_urls?.medium)
                actionbarContent.title.value = detail?.title
            }
        }
        binding.viewPager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int {
                return 1
            }

            override fun createFragment(position: Int): Fragment {
                return IllustSeriesFragment().apply {
                    arguments = IllustSeriesFragmentArgs(safeArgs.seriesId, safeArgs.objectType).toBundle()
                }
            }

        }
    }
}