package ceui.lisa.slinky.ui.artist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.LiveData
import ceui.lisa.slinky.R
import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.styles.ProgressTextButton
import ceui.lisa.slinky.ui.applySafeDrawingPadding
import ceui.lisa.slinky.ui.configureEdgeToEdgeDarkBars
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.security.MessageDigest
import kotlin.math.roundToInt

/** OLED dark visual tokens shared across Artist Hub surfaces. */
internal object ArtistHubPalette {
    const val BG = 0xFF09090B.toInt()
    const val CARD_FILL = 0xFF121319.toInt()
    const val CARD_STROKE = 0x1AFFFFFF
    const val SURFACE_ELEVATED = 0xFF181A22.toInt()
    const val HAIRLINE = 0x16FFFFFF
    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT_SECONDARY = 0x99FFFFFF.toInt()
    const val TEXT_MUTED = 0x66FFFFFF.toInt()
    const val ACCENT_BLUE = 0xFF34A6FF.toInt()
    const val ACCENT_BLUE_TEXT = 0xFF59B8FF.toInt()
    const val ACCENT_BLUE_FILL = 0x2634A6FF
    const val ACCENT_BLUE_STROKE = 0x5234A6FF
    const val ACCENT_EMERALD = 0xFF059669.toInt()
    const val ACCENT_EMERALD_FILL = 0x3310B981
    const val ACCENT_EMERALD_STROKE = 0x6610B981
    const val ACCENT_EMERALD_INK = 0xFF6EE7B7.toInt()
    const val TOOL_CHIP_FILL = 0x14FFFFFF
    const val RIPPLE = 0x33FFFFFF
}

internal interface ArtistHubScrollablePage {
    fun applyBottomPadding(bottomPx: Int)
    fun setPullToRefreshEnabled(enabled: Boolean)
    fun scrollPageToTop()
    fun triggerRefresh()
}

/**
 * Unified host callbacks implemented by [ArtistHubFragment] (and proxied by [ArtistHubSearchDialog])
 * so nested tab/search feeds never rely on fragile ancestor Fragment casting.
 */
internal interface ArtistHubHostActions {
    fun onHeroCoverCandidate(url: String)
    fun onSelectTag(tag: String)
    fun onSelectTool(toolGroup: String)
    fun openUser(user: User)
    fun openIllust(illust: Illust)
    fun openNovel(novel: Novel)
    fun followUser(liveUser: LiveData<User>, button: ProgressTextButton)
    fun privateFollowUser(liveUser: LiveData<User>, button: ProgressTextButton)
    fun openMembership(entry: String)
}

internal fun Fragment.findArtistHubHostActions(): ArtistHubHostActions? {
    var cur = parentFragment
    while (cur != null) {
        if (cur is ArtistHubHostActions) return cur
        cur = cur.parentFragment
    }
    return null
}

internal fun Context.ahDp(value: Int): Int =
    (value * resources.displayMetrics.density).roundToInt()

internal fun Context.ahDpF(value: Float): Float =
    value * resources.displayMetrics.density

internal fun Context.ahHairlinePx(): Int =
    (resources.displayMetrics.density * 0.75f).roundToInt().coerceAtLeast(1)

internal fun View.ahTickHaptic() {
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

internal fun ahShape(
    radiusPx: Float,
    @ColorInt fill: Int,
    @ColorInt stroke: Int = Color.TRANSPARENT,
    strokeWidthPx: Int = 0,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = radiusPx
    setColor(fill)
    if (stroke != Color.TRANSPARENT && strokeWidthPx > 0) {
        setStroke(strokeWidthPx, stroke)
    }
}

internal fun ahTopRoundedShape(
    topRadiusPx: Float,
    @ColorInt fill: Int,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadii = floatArrayOf(topRadiusPx, topRadiusPx, topRadiusPx, topRadiusPx, 0f, 0f, 0f, 0f)
    setColor(fill)
}

internal fun ahRipple(
    content: Drawable?,
    radiusPx: Float,
    @ColorInt rippleColor: Int = ArtistHubPalette.RIPPLE,
): RippleDrawable = RippleDrawable(
    ColorStateList.valueOf(rippleColor),
    content,
    ahShape(radiusPx, Color.WHITE),
)

internal fun Context.ahLabel(
    text: CharSequence,
    sp: Float,
    bold: Boolean = false,
    @ColorInt color: Int = ArtistHubPalette.TEXT_PRIMARY,
): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    setTypeface(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    includeFontPadding = false
}

internal fun styleArtistFilterPill(
    pill: LinearLayout,
    selected: Boolean,
    emeraldAccent: Boolean = false,
) {
    val ctx = pill.context
    val fill = when {
        selected && emeraldAccent -> ArtistHubPalette.ACCENT_EMERALD
        selected -> ArtistHubPalette.ACCENT_BLUE
        else -> ArtistHubPalette.CARD_FILL
    }
    val stroke = if (selected) Color.TRANSPARENT else ArtistHubPalette.CARD_STROKE
    val ink = if (selected) Color.WHITE else 0xD9FFFFFF.toInt()
    pill.background = ahRipple(
        ahShape(ctx.ahDpF(999f), fill, stroke, ctx.ahHairlinePx()),
        ctx.ahDpF(999f),
    )
    (pill.getChildAt(0) as? TextView)?.apply {
        setTextColor(ink)
        setTypeface(Typeface.SANS_SERIF, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }
}

internal fun buildArtistFilterPill(
    ctx: Context,
    text: CharSequence,
    selected: Boolean,
    emeraldAccent: Boolean = false,
    onClick: () -> Unit,
): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = ctx.ahDp(34)
    setPadding(ctx.ahDp(12), ctx.ahDp(6), ctx.ahDp(12), ctx.ahDp(6))
    isClickable = true
    isFocusable = true
    setOnClickListener { v ->
        v.ahTickHaptic()
        onClick()
    }
    addView(
        ctx.ahLabel(text, 12.5f, bold = selected).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        },
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ),
    )
    styleArtistFilterPill(this, selected, emeraldAccent)
}

internal class ArtistHubDropdownTrigger(context: Context) : LinearLayout(context) {
    private val leadingIcon = ImageView(context).apply {
        isVisible = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val labelView = context.ahLabel("", 12.5f, bold = false).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val chevron = ImageView(context).apply {
        setImageResource(R.drawable.ic_artist_hub_dropdown)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.ahDp(34)
        setPadding(context.ahDp(11), context.ahDp(6), context.ahDp(9), context.ahDp(6))
        isClickable = true
        isFocusable = true
        addView(
            leadingIcon,
            LayoutParams(context.ahDp(15), context.ahDp(15)).apply { marginEnd = context.ahDp(5) },
        )
        addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(
            chevron,
            LayoutParams(context.ahDp(14), context.ahDp(14)).apply { marginStart = context.ahDp(4) },
        )
        render(label = "", accent = false)
    }

    fun render(
        label: CharSequence,
        accent: Boolean,
        @DrawableRes leadingIconRes: Int = 0,
    ) {
        labelView.text = label
        val ink = if (accent) ArtistHubPalette.ACCENT_BLUE_TEXT else 0xE6FFFFFF.toInt()
        val fill = if (accent) ArtistHubPalette.ACCENT_BLUE_FILL else ArtistHubPalette.CARD_FILL
        val stroke = if (accent) ArtistHubPalette.ACCENT_BLUE_STROKE else ArtistHubPalette.CARD_STROKE
        labelView.setTextColor(ink)
        labelView.setTypeface(Typeface.SANS_SERIF, if (accent) Typeface.BOLD else Typeface.NORMAL)
        chevron.imageTintList = ColorStateList.valueOf(ink)
        if (leadingIconRes != 0) {
            leadingIcon.isVisible = true
            leadingIcon.setImageResource(leadingIconRes)
            leadingIcon.imageTintList = ColorStateList.valueOf(ink)
        } else {
            leadingIcon.isVisible = false
        }
        background = ahRipple(
            ahShape(context.ahDpF(999f), fill, stroke, context.ahHairlinePx()),
            context.ahDpF(999f),
        )
    }
}

internal data class ArtistChoiceOption<T>(
    val value: T,
    val label: CharSequence,
    val selected: Boolean,
)

internal fun <T> Context.showArtistSingleChoiceSheet(
    title: CharSequence,
    options: List<ArtistChoiceOption<T>>,
    onSelect: (T) -> Unit,
): BottomSheetDialog {
    val dialog = BottomSheetDialog(this, R.style.SlinkyBottomSheetDialogTheme)
    val sheet = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ahTopRoundedShape(ahDpF(22f), ArtistHubPalette.SURFACE_ELEVATED)
        setPadding(ahDp(18), ahDp(14), ahDp(18), ahDp(26))
    }

    val handle = View(this).apply {
        background = ahShape(ahDpF(99f), 0x38FFFFFF)
    }
    sheet.addView(
        handle,
        LinearLayout.LayoutParams(ahDp(36), ahDp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = ahDp(14)
        },
    )
    sheet.addView(
        ahLabel(title, 15.5f, bold = true, color = ArtistHubPalette.TEXT_PRIMARY),
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = ahDp(10) },
    )

    options.forEach { opt ->
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ahDp(48)
            setPadding(ahDp(14), ahDp(10), ahDp(14), ahDp(10))
            val bg = if (opt.selected) {
                ahShape(ahDpF(14f), ArtistHubPalette.ACCENT_BLUE_FILL, ArtistHubPalette.ACCENT_BLUE_STROKE, ahHairlinePx())
            } else {
                ahShape(ahDpF(14f), Color.TRANSPARENT)
            }
            background = ahRipple(bg, ahDpF(14f))
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                v.ahTickHaptic()
                dialog.dismiss()
                onSelect(opt.value)
            }
            addView(
                ahLabel(
                    opt.label,
                    14.5f,
                    bold = opt.selected,
                    color = if (opt.selected) ArtistHubPalette.ACCENT_BLUE_TEXT else ArtistHubPalette.TEXT_PRIMARY,
                ),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (opt.selected) {
                addView(
                    ahLabel("✓", 15f, bold = true, color = ArtistHubPalette.ACCENT_BLUE_TEXT),
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }
        sheet.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ahDp(4) },
        )
    }

    sheet.applySafeDrawingPadding(left = true, right = true, bottom = true)
    dialog.setContentView(sheet)
    dialog.show()
    dialog.configureEdgeToEdgeDarkBars()
    return dialog
}

internal data class ArtistSwitchOption(
    val label: CharSequence,
    val checked: Boolean,
    val onToggle: (Boolean) -> Unit,
)

internal fun Context.showArtistFilterSheet(
    title: CharSequence,
    options: List<ArtistSwitchOption>,
): BottomSheetDialog {
    val dialog = BottomSheetDialog(this, R.style.SlinkyBottomSheetDialogTheme)
    val sheet = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ahTopRoundedShape(ahDpF(22f), ArtistHubPalette.SURFACE_ELEVATED)
        setPadding(ahDp(18), ahDp(14), ahDp(18), ahDp(24))
    }

    val handle = View(this).apply {
        background = ahShape(ahDpF(99f), 0x38FFFFFF)
    }
    sheet.addView(
        handle,
        LinearLayout.LayoutParams(ahDp(36), ahDp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = ahDp(14)
        },
    )

    val headerRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            ahLabel(title, 15.5f, bold = true, color = ArtistHubPalette.TEXT_PRIMARY),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val done = ahLabel(
            getString(R.string.artist_hub_filter_done),
            13.5f,
            bold = true,
            color = ArtistHubPalette.ACCENT_BLUE_TEXT,
        ).apply {
            setPadding(ahDp(10), ahDp(6), ahDp(4), ahDp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        addView(done, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    sheet.addView(
        headerRow,
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = ahDp(10) },
    )

    options.forEach { opt ->
        val switchView = SwitchCompat(this).apply {
            isChecked = opt.checked
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.WHITE, 0xFFCBD5E1.toInt()),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ArtistHubPalette.ACCENT_BLUE, 0x33FFFFFF),
            )
            setOnCheckedChangeListener { buttonView, isChecked ->
                buttonView.ahTickHaptic()
                opt.onToggle(isChecked)
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ahDp(50)
            setPadding(ahDp(12), ahDp(8), ahDp(8), ahDp(8))
            background = ahRipple(ahShape(ahDpF(14f), Color.TRANSPARENT), ahDpF(14f))
            isClickable = true
            isFocusable = true
            setOnClickListener { switchView.toggle() }
            addView(
                ahLabel(opt.label, 14.5f, bold = false, color = ArtistHubPalette.TEXT_PRIMARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                switchView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        sheet.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ahDp(2) },
        )
    }

    sheet.applySafeDrawingPadding(left = true, right = true, bottom = true)
    dialog.setContentView(sheet)
    dialog.show()
    dialog.configureEdgeToEdgeDarkBars()
    return dialog
}

/**
 * Applies a smooth vertical alpha falloff (100% at top -> 48% at mid -> 0% at bottom) onto the
 * small blurred profile backdrop bitmap so it melts seamlessly into the dark card surface.
 */
internal class TopAtmosphericFadeTransformation : BitmapTransformation() {
    override fun transform(
        pool: BitmapPool,
        toTransform: Bitmap,
        outWidth: Int,
        outHeight: Int,
    ): Bitmap {
        val w = toTransform.width.coerceAtLeast(1)
        val h = toTransform.height.coerceAtLeast(1)
        val out = pool.get(w, h, Bitmap.Config.ARGB_8888)
        out.density = toTransform.density
        out.setHasAlpha(true)
        val canvas = Canvas(out)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.drawBitmap(toTransform, 0f, 0f, null)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(
                0f,
                0f,
                0f,
                h.toFloat(),
                intArrayOf(0xFFFFFFFF.toInt(), 0x7AFFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)
        return out
    }

    override fun equals(other: Any?): Boolean = other is TopAtmosphericFadeTransformation

    override fun hashCode(): Int = ID.hashCode()

    override fun updateDiskCacheKey(messageDigest: MessageDigest) {
        messageDigest.update(ID_BYTES)
    }

    private companion object {
        const val ID = "ceui.lisa.slinky.ui.artist.TopAtmosphericFadeTransformation.1"
        val ID_BYTES: ByteArray = ID.toByteArray(CHARSET)
    }
}
