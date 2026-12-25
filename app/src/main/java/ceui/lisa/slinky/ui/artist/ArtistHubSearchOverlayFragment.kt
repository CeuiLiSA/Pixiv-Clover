package ceui.lisa.slinky.ui.artist

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.getSystemService
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.LiveData
import androidx.lifecycle.lifecycleScope
import ceui.lisa.slinky.R
import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.styles.ProgressTextButton
import ceui.lisa.slinky.ui.doOnApplyWindowInsets
import ceui.lisa.slinky.ui.safeDrawingInsets
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen OLED dark instant artist search overlay backed by `GET /v1/artists/search`.
 *
 * Mounted as a same-window child Fragment inside [ArtistHubFragment] (rather than a separate
 * DialogFragment window) so Clover's activity-level AnyLayer alerts (`alertYesOrCancel`,
 * `alertNotice`, `showPush`) always render above search results instead of being hidden behind
 * a modal Dialog window.
 */
internal class ArtistHubSearchOverlayFragment : Fragment(), ArtistHubHostActions {

    internal interface DismissHost {
        fun dismissArtistSearchOverlay()
    }

    private var input: EditText? = null
    private var clearBtn: View? = null
    private var toggleRow: LinearLayout? = null
    private var emptyPrompt: TextView? = null
    private var resultsHost: FrameLayout? = null

    private var currentQuery: String = ""
    private var acceptRequestOnly: Boolean = false
    private var excludeAi: Boolean = false
    private var mountedKey: String? = null
    private var bottomInsetPx: Int = 0
    private var restoringInput: Boolean = false
    private var debounceJob: Job? = null

    private val parentActions: ArtistHubHostActions?
        get() = parentFragment as? ArtistHubHostActions

    private val dismissHost: DismissHost?
        get() = parentFragment as? DismissHost

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let {
            currentQuery = it.getString(STATE_QUERY).orEmpty()
            acceptRequestOnly = it.getBoolean(STATE_REQUEST_ONLY, false)
            excludeAi = it.getBoolean(STATE_EXCLUDE_AI, false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_QUERY, currentQuery)
        outState.putBoolean(STATE_REQUEST_ONLY, acceptRequestOnly)
        outState.putBoolean(STATE_EXCLUDE_AI, excludeAi)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ArtistHubPalette.BG)
            isClickable = true
            isFocusable = true
        }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.ahDp(8), ctx.ahDp(8), ctx.ahDp(14), ctx.ahDp(8))
        }

        val backBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_artist_hub_back)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(ctx.ahDp(10), ctx.ahDp(10), ctx.ahDp(10), ctx.ahDp(10))
            background = ahRipple(null, ctx.ahDpF(999f))
            isClickable = true
            isFocusable = true
            contentDescription = ctx.getString(R.string.artist_hub_back)
            setOnClickListener { v ->
                v.ahTickHaptic()
                closeOverlay()
            }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(ctx.ahDp(44), ctx.ahDp(44)))

        val searchBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.ahDp(42)
            setPadding(ctx.ahDp(14), ctx.ahDp(4), ctx.ahDp(6), ctx.ahDp(4))
            background = ahShape(
                ctx.ahDpF(999f),
                ArtistHubPalette.CARD_FILL,
                ArtistHubPalette.CARD_STROKE,
                ctx.ahHairlinePx(),
            )
        }
        val edit = EditText(ctx).apply {
            hint = ctx.getString(R.string.artist_hub_search_hint)
            setTextColor(ArtistHubPalette.TEXT_PRIMARY)
            setHintTextColor(ArtistHubPalette.TEXT_MUTED)
            textSize = 14f
            typeface = Typeface.SANS_SERIF
            background = null
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(MAX_QUERY_LEN))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    debounceJob?.cancel()
                    submitSearch(text?.toString().orEmpty())
                    hideSoftKeyboard()
                    true
                } else {
                    false
                }
            }
            doAfterTextChanged { editable ->
                val raw = editable?.toString().orEmpty()
                clearBtn?.isVisible = raw.isNotEmpty()
                if (restoringInput || view == null) return@doAfterTextChanged
                debounceJob?.cancel()
                debounceJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(DEBOUNCE_MS)
                    submitSearch(raw)
                }
            }
        }.also { input = it }
        searchBox.addView(edit, LinearLayout.LayoutParams(0, -2, 1f))

        val clear = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_artist_hub_close)
            imageTintList = ColorStateList.valueOf(ArtistHubPalette.TEXT_SECONDARY)
            setPadding(ctx.ahDp(8), ctx.ahDp(8), ctx.ahDp(8), ctx.ahDp(8))
            background = ahRipple(null, ctx.ahDpF(999f))
            isClickable = true
            isFocusable = true
            isVisible = false
            setOnClickListener {
                debounceJob?.cancel()
                edit.setText("")
                submitSearch("")
            }
        }.also { clearBtn = it }
        searchBox.addView(clear, LinearLayout.LayoutParams(ctx.ahDp(34), ctx.ahDp(34)))

        topBar.addView(
            searchBox,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.ahDp(4) },
        )
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        toggleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.ahDp(16), ctx.ahDp(2), ctx.ahDp(16), ctx.ahDp(10))
        }
        root.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))
        renderToggles()

        root.addView(
            View(ctx).apply { setBackgroundColor(ArtistHubPalette.HAIRLINE) },
            LinearLayout.LayoutParams(-1, ctx.ahHairlinePx()),
        )

        val body = FrameLayout(ctx)
        resultsHost = FrameLayout(ctx).apply { id = R.id.artist_hub_search_feed_host }
        emptyPrompt = ctx.ahLabel(
            ctx.getString(R.string.artist_hub_search_empty_prompt),
            13.5f,
            bold = false,
            color = ArtistHubPalette.TEXT_SECONDARY,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.ahDp(32), ctx.ahDp(52), ctx.ahDp(32), ctx.ahDp(32))
        }
        body.addView(resultsHost, FrameLayout.LayoutParams(-1, -1))
        body.addView(emptyPrompt, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        val baseTopH = ctx.ahDp(12)
        val baseTopPad = ctx.ahDp(8)
        val baseToggleH = ctx.ahDp(16)
        root.doOnApplyWindowInsets { _, insets, _ ->
            val safe = insets.safeDrawingInsets(includeIme = true)
            topBar.updatePadding(
                left = baseTopH + safe.left,
                top = safe.top + baseTopPad,
                right = baseTopH + safe.right,
            )
            toggleRow?.updatePadding(
                left = baseToggleH + safe.left,
                right = baseToggleH + safe.right,
            )
            bottomInsetPx = safe.bottom + ctx.ahDp(16)
            currentFeed()?.applyBottomPadding(bottomInsetPx)
            insets
        }
        if (currentQuery.isNotEmpty()) {
            restoringInput = true
            edit.setText(currentQuery)
            edit.setSelection(currentQuery.length)
            restoringInput = false
            clear.isVisible = true
            emptyPrompt?.isVisible = false
        }
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.requestApplyInsets(view)
        if (currentQuery.isNotEmpty()) {
            submitSearch(currentQuery)
        } else {
            input?.postDelayed({
                if (!isAdded || getView() == null) return@postDelayed
                input?.requestFocus()
                context?.getSystemService<InputMethodManager>()
                    ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }, 120L)
        }
    }

    override fun onResume() {
        super.onResume()
        val activeQuery = input?.text?.toString().orEmpty().trim()
        if (activeQuery.isNotEmpty()) {
            submitSearch(activeQuery)
        }
    }

    override fun onDestroyView() {
        debounceJob?.cancel()
        debounceJob = null
        input = null
        clearBtn = null
        toggleRow = null
        emptyPrompt = null
        resultsHost = null
        mountedKey = null
        super.onDestroyView()
    }

    internal fun closeOverlay() {
        hideSoftKeyboard()
        dismissHost?.dismissArtistSearchOverlay()
    }

    // ── ArtistHubHostActions proxy ───────────────────────────────────────────

    override fun onHeroCoverCandidate(url: String) = Unit

    override fun onSelectTag(tag: String) {
        parentActions?.onSelectTag(tag)
        closeOverlay()
    }

    override fun onSelectTool(toolGroup: String) {
        parentActions?.onSelectTool(toolGroup)
        closeOverlay()
    }

    override fun openUser(user: User) {
        hideSoftKeyboard()
        parentActions?.openUser(user)
    }

    override fun openIllust(illust: Illust) {
        hideSoftKeyboard()
        parentActions?.openIllust(illust)
    }

    override fun openNovel(novel: Novel) {
        hideSoftKeyboard()
        parentActions?.openNovel(novel)
    }

    override fun followUser(liveUser: LiveData<User>, button: ProgressTextButton) {
        hideSoftKeyboard()
        parentActions?.followUser(liveUser, button)
    }

    override fun privateFollowUser(liveUser: LiveData<User>, button: ProgressTextButton) {
        hideSoftKeyboard()
        parentActions?.privateFollowUser(liveUser, button)
    }

    override fun openMembership(entry: String) {
        hideSoftKeyboard()
        parentActions?.openMembership(entry)
    }

    private fun renderToggles() {
        val ctx = context ?: return
        val row = toggleRow ?: return
        row.removeAllViews()

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                text = ctx.getString(R.string.artist_hub_filter_request_only),
                selected = acceptRequestOnly,
                emeraldAccent = true,
            ) {
                acceptRequestOnly = !acceptRequestOnly
                renderToggles()
                debounceJob?.cancel()
                submitSearch(input?.text?.toString().orEmpty())
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.ahDp(8) },
        )

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                text = ctx.getString(R.string.artist_hub_filter_exclude_ai),
                selected = excludeAi,
            ) {
                excludeAi = !excludeAi
                renderToggles()
                debounceJob?.cancel()
                submitSearch(input?.text?.toString().orEmpty())
            },
        )
    }

    private fun submitSearch(raw: String) {
        val q = raw.trim()
        currentQuery = q
        val host = resultsHost ?: return
        if (q.isEmpty()) {
            emptyPrompt?.isVisible = true
            mountedKey = null
            currentFeed()?.let { existing ->
                if (isAdded && !childFragmentManager.isStateSaved) {
                    childFragmentManager.beginTransaction().remove(existing).commit()
                }
            }
            return
        }
        emptyPrompt?.isVisible = false
        val uid = Settings.loggedInAccount.user?.id ?: -1L
        val r18 = Settings.loggedInAccount.user?.x_restrict?.coerceIn(0, 2) ?: 0
        val key = "q:$uid:$r18:$q:$acceptRequestOnly:$excludeAi"
        val existing = currentFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            if (bottomInsetPx > 0) existing.applyBottomPadding(bottomInsetPx)
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(
                host.id,
                ArtistHubFeedFragment.newSearch(
                    query = q,
                    acceptRequest = acceptRequestOnly,
                    excludeAi = excludeAi,
                    r18 = r18,
                ),
                key,
            )
            .commit()
        host.post {
            if (bottomInsetPx > 0) currentFeed()?.applyBottomPadding(bottomInsetPx)
        }
    }

    private fun currentFeed(): ArtistHubFeedFragment? =
        resultsHost?.id?.let { childFragmentManager.findFragmentById(it) as? ArtistHubFeedFragment }

    private fun hideSoftKeyboard() {
        val v = input ?: view ?: return
        context?.getSystemService<InputMethodManager>()?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    companion object {
        const val TAG = "ArtistHubSearchOverlay"
        private const val DEBOUNCE_MS = 320L
        private const val MAX_QUERY_LEN = 64
        private const val STATE_QUERY = "ah_search_q"
        private const val STATE_REQUEST_ONLY = "ah_search_req"
        private const val STATE_EXCLUDE_AI = "ah_search_no_ai"
    }
}
