package ceui.lisa.slinky.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.ViewGroupCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.slinky.R
import ceui.lisa.slinky.dipToPx
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.scwang.smart.refresh.layout.SmartRefreshLayout
import kotlin.math.max

/**
 * 2026 edge-to-edge helpers for Pixiv-Clover's always-dark View hierarchy (API 23–37+).
 *
 * Key guarantees:
 * - Status bar is always transparent with light icons (dark-surface UI regardless of OS theme).
 * - Navigation bar uses `SystemBarStyle.auto(..., detectDarkMode = { true })` so API 29+ keeps
 *   gesture nav completely transparent while enabling system contrast scrim on 3-button nav,
 *   and API 23–28 receives a translucent dark scrim.
 * - `ViewGroupCompat.installCompatInsetsDispatch` backports API 30+ sibling inset dispatch to API <= 29.
 * - All padding/margin listeners use `WindowInsetsCompat.Type.systemBars() or displayCutout()`
 *   (and optional `ime()`), capture initial bounds once, and request insets on attach.
 */
internal const val SLINKY_DEFAULT_DARK_SCRIM: Int = 0x801B1B1B.toInt()
internal const val SLINKY_TOP_BAR_PROTECTION_COLOR: Int = 0xB309090B.toInt()

data class InsetState(val margin: Rect, val padding: Rect) {
    companion object {
        fun create(view: View): InsetState {
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
            return InsetState(
                if (lp != null) Rect(
                    lp.leftMargin,
                    lp.topMargin,
                    lp.rightMargin,
                    lp.bottomMargin,
                ) else Rect(0, 0, 0, 0),
                Rect(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom),
            )
        }
    }
}

data class SafeInsetValues(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
)

internal fun safeDrawingTypeMask(includeIme: Boolean = false): Int {
    val base = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
    return if (includeIme) base or WindowInsetsCompat.Type.ime() else base
}

internal fun combineBottomWithIme(
    systemBottom: Int,
    imeBottom: Int,
    includeIme: Boolean,
): Int {
    return if (includeIme) max(systemBottom, imeBottom) else systemBottom
}

internal fun computeEdgeValues(
    initial: SafeInsetValues,
    insets: SafeInsetValues,
    applyLeft: Boolean = false,
    applyTop: Boolean = false,
    applyRight: Boolean = false,
    applyBottom: Boolean = false,
    extraLeft: Int = 0,
    extraTop: Int = 0,
    extraRight: Int = 0,
    extraBottom: Int = 0,
): SafeInsetValues {
    return SafeInsetValues(
        left = initial.left + (if (applyLeft) insets.left else 0) + extraLeft,
        top = initial.top + (if (applyTop) insets.top else 0) + extraTop,
        right = initial.right + (if (applyRight) insets.right else 0) + extraRight,
        bottom = initial.bottom + (if (applyBottom) insets.bottom else 0) + extraBottom,
    )
}

fun WindowInsetsCompat.safeDrawingInsets(includeIme: Boolean = false): SafeInsetValues {
    val system = getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
    val imeBottom = if (includeIme) getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
    return SafeInsetValues(
        left = system.left,
        top = system.top,
        right = system.right,
        bottom = combineBottomWithIme(system.bottom, imeBottom, includeIme),
    )
}

fun ComponentActivity.enableSlinkyEdgeToEdge() {
    enableEdgeToEdge(
        statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        navigationBarStyle = SystemBarStyle.auto(
            lightScrim = Color.TRANSPARENT,
            darkScrim = SLINKY_DEFAULT_DARK_SCRIM,
            detectDarkMode = { true },
        ),
    )
}

fun ComponentActivity.installEdgeToEdgeCompatDispatch() {
    ViewGroupCompat.installCompatInsetsDispatch(window.decorView)
}

fun View.getOrCaptureInitialInsets(): InsetState {
    val existing = getTag(R.id.initial_insets) as? InsetState
    if (existing != null) {
        return existing
    }
    return InsetState.create(this).also {
        setTag(R.id.initial_insets, it)
    }
}

fun View.requestApplyInsetsWhenAttached() {
    if (isAttachedToWindow) {
        ViewCompat.requestApplyInsets(this)
    } else {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                ViewCompat.requestApplyInsets(v)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }
}

fun View.doOnApplyWindowInsets(
    block: (view: View, insets: WindowInsetsCompat, initial: InsetState) -> WindowInsetsCompat,
) {
    val initial = getOrCaptureInitialInsets()
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, windowInsets ->
        block(v, windowInsets, initial)
    }
    requestApplyInsetsWhenAttached()
}

fun View.applySafeDrawingPadding(
    left: Boolean = false,
    top: Boolean = false,
    right: Boolean = false,
    bottom: Boolean = false,
    includeIme: Boolean = false,
    extraLeftPx: () -> Int = { 0 },
    extraTopPx: () -> Int = { 0 },
    extraRightPx: () -> Int = { 0 },
    extraBottomPx: () -> Int = { 0 },
    onApplied: ((SafeInsetValues) -> Unit)? = null,
) {
    val initial = getOrCaptureInitialInsets()
    val applyFromInsets: (View, WindowInsetsCompat) -> Unit = { view, insets ->
        val safe = insets.safeDrawingInsets(includeIme = includeIme)
        val initialPadding = SafeInsetValues(
            left = initial.padding.left,
            top = initial.padding.top,
            right = initial.padding.right,
            bottom = initial.padding.bottom,
        )
        val target = computeEdgeValues(
            initial = initialPadding,
            insets = safe,
            applyLeft = left,
            applyTop = top,
            applyRight = right,
            applyBottom = bottom,
            extraLeft = extraLeftPx(),
            extraTop = extraTopPx(),
            extraRight = extraRightPx(),
            extraBottom = extraBottomPx(),
        )
        if (view.paddingLeft != target.left ||
            view.paddingTop != target.top ||
            view.paddingRight != target.right ||
            view.paddingBottom != target.bottom
        ) {
            view.updatePadding(
                left = target.left,
                top = target.top,
                right = target.right,
                bottom = target.bottom,
            )
        }
        onApplied?.invoke(safe)
    }

    // Prime synchronously when the host window already has live insets (e.g. fragment
    // recreation / back-stack pop) so first layout and scroll restoration see final padding.
    findCurrentWindowInsets()?.let { current ->
        applyFromInsets(this, current)
    }

    doOnApplyWindowInsets { view, insets, _ ->
        applyFromInsets(view, insets)
        insets
    }
}

fun View.applySafeDrawingMargin(
    left: Boolean = false,
    top: Boolean = false,
    right: Boolean = false,
    bottom: Boolean = false,
    includeIme: Boolean = false,
    extraLeftPx: () -> Int = { 0 },
    extraTopPx: () -> Int = { 0 },
    extraRightPx: () -> Int = { 0 },
    extraBottomPx: () -> Int = { 0 },
    onApplied: ((SafeInsetValues) -> Unit)? = null,
) {
    doOnApplyWindowInsets { view, insets, initial ->
        val safe = insets.safeDrawingInsets(includeIme = includeIme)
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) {
            val initialMargin = SafeInsetValues(
                left = initial.margin.left,
                top = initial.margin.top,
                right = initial.margin.right,
                bottom = initial.margin.bottom,
            )
            val target = computeEdgeValues(
                initial = initialMargin,
                insets = safe,
                applyLeft = left,
                applyTop = top,
                applyRight = right,
                applyBottom = bottom,
                extraLeft = extraLeftPx(),
                extraTop = extraTopPx(),
                extraRight = extraRightPx(),
                extraBottom = extraBottomPx(),
            )
            if (lp.leftMargin != target.left ||
                lp.topMargin != target.top ||
                lp.rightMargin != target.right ||
                lp.bottomMargin != target.bottom
            ) {
                lp.setMargins(target.left, target.top, target.right, target.bottom)
                view.layoutParams = lp
            }
        }
        onApplied?.invoke(safe)
        insets
    }
}

fun RecyclerView.applyEdgeToEdgeListInsets(
    refreshLayout: SmartRefreshLayout? = null,
    applyTop: Boolean = false,
    applyHorizontal: Boolean = true,
    applyBottom: Boolean = true,
    extraTopPx: () -> Int = { 0 },
    extraBottomPx: () -> Int = { 0 },
    onApplied: ((SafeInsetValues) -> Unit)? = null,
) {
    clipToPadding = false
    var previousTopPadding = paddingTop
    applySafeDrawingPadding(
        left = applyHorizontal,
        top = applyTop,
        right = applyHorizontal,
        bottom = applyBottom,
        extraTopPx = extraTopPx,
        extraBottomPx = extraBottomPx,
    ) { safe ->
        val newTopPadding = paddingTop
        if (applyTop && newTopPadding > previousTopPadding && childCount > 0) {
            // If cached items laid out before first inset dispatch (paddingTop 0 -> statusBar),
            // keep item 0 anchored below the new paddingTop instead of tucked behind it.
            val firstChild = getChildAt(0)
            if (firstChild != null && getChildAdapterPosition(firstChild) == 0 && firstChild.top < newTopPadding) {
                scrollToPosition(0)
            }
        }
        previousTopPadding = newTopPadding
        if (refreshLayout != null && applyTop) {
            refreshLayout.setHeaderInsetStartPx(safe.top + extraTopPx())
        }
        onApplied?.invoke(safe)
    }
}

private fun View.findCurrentWindowInsets(): WindowInsetsCompat? {
    ViewCompat.getRootWindowInsets(this)?.let { return it }
    if (isInsideBottomSheet()) return null
    val decor = context.findActivity()?.window?.decorView ?: return null
    return ViewCompat.getRootWindowInsets(decor)
}

private fun View.isInsideBottomSheet(): Boolean {
    var ctx: Context? = context
    while (ctx is ContextWrapper) {
        if (ctx.javaClass.name.contains("BottomSheet", ignoreCase = true)) {
            return true
        }
        ctx = ctx.baseContext
    }
    return false
}

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/**
 * Synchronizes padding with frame-by-frame IME animations on Android 11+ (graceful static
 * inset fallback on API 23–29 via [WindowInsetsCompat]).
 */
fun View.applyImeAnimatedBottomPadding(
    applyHorizontal: Boolean = true,
    extraBottomPx: () -> Int = { 0 },
) {
    val initial = getOrCaptureInitialInsets()
    val applyPaddingFromInsets: (WindowInsetsCompat) -> Unit = { insets ->
        val safe = insets.safeDrawingInsets(includeIme = true)
        val left = initial.padding.left + if (applyHorizontal) safe.left else 0
        val right = initial.padding.right + if (applyHorizontal) safe.right else 0
        val bottom = initial.padding.bottom + safe.bottom + extraBottomPx()
        if (paddingLeft != left || paddingRight != right || paddingBottom != bottom) {
            updatePadding(left = left, right = right, bottom = bottom)
        }
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
        applyPaddingFromInsets(insets)
        insets
    }

    ViewCompat.setWindowInsetsAnimationCallback(
        this,
        object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onProgress(
                insets: WindowInsetsCompat,
                runningAnimations: MutableList<WindowInsetsAnimationCompat>,
            ): WindowInsetsCompat {
                applyPaddingFromInsets(insets)
                return insets
            }
        },
    )

    requestApplyInsetsWhenAttached()
}

fun Window.setImmersiveSystemBars(hidden: Boolean) {
    val controller = WindowCompat.getInsetsController(this, decorView)
    controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    if (hidden) {
        controller.hide(WindowInsetsCompat.Type.systemBars())
    } else {
        controller.show(WindowInsetsCompat.Type.systemBars())
    }
}

fun BottomSheetDialog.configureEdgeToEdgeDarkBars() {
    window?.let { w ->
        WindowCompat.setDecorFitsSystemWindows(w, false)
        ViewGroupCompat.installCompatInsetsDispatch(w.decorView)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                w.isStatusBarContrastEnforced = false
            }
            w.isNavigationBarContrastEnforced = true
        }
        WindowCompat.getInsetsController(w, w.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }
}

fun android.content.Context.resolveActionBarHeightPx(): Int {
    val tv = TypedValue()
    return if (theme.resolveAttribute(android.R.attr.actionBarSize, tv, true)) {
        TypedValue.complexToDimensionPixelSize(tv.data, resources.displayMetrics)
    } else {
        dipToPx(56f)
    }
}
