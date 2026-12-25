package ceui.lisa.slinky.ui

import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.slinky.R
import ceui.lisa.slinky.databinding.FragmentSlinkyListBinding
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.search.PremiumSearch
import kotlinx.coroutines.launch

/**
 * Attaches a tappable quota-exhausted banner above popular search results so users who hit
 * the free borrowed-search cap can jump directly to [MembershipFragment] to upgrade.
 */
internal fun NavFragment.attachSearchQuotaBanner(binding: FragmentSlinkyListBinding) {
    val root = binding.root as? LinearLayout ?: return
    val density = resources.displayMetrics.density
    val banner = TextView(requireContext()).apply {
        isVisible = false
        setBackgroundResource(R.drawable.bg_membership_banner)
        setTextColor(0xFFFFE4A8.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        gravity = Gravity.CENTER_VERTICAL
        val padH = (12 * density).toInt()
        val padV = (9 * density).toInt()
        setPadding(padH, padV, padH, padV)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            val marginH = (12 * density).toInt()
            val marginV = (6 * density).toInt()
            setMargins(marginH, marginV, marginH, marginV)
        }
        setOnClick {
            pushFragment(R.id.membershipFragment, MembershipFragment.args("search_quota"))
        }
    }
    val insertIndex = if (root.childCount > 1) 1 else 0
    root.addView(banner, insertIndex)
    banner.applySafeDrawingMargin(left = true, right = true)

    viewLifecycleOwner.lifecycleScope.launch {
        viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            PremiumSearch.rateLimitedNotice.collect { notice ->
                val currentUid = Settings.loggedInAccount.user?.id ?: -1L
                val show = notice != null && currentUid > 0L && notice.uid == currentUid
                banner.isVisible = show
                if (show) {
                    banner.text = getString(R.string.membership_search_quota_cta)
                }
            }
        }
    }
}
