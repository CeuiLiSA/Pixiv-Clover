package ceui.lisa.slinky.ui

import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Test

class EdgeToEdgeInsetsTest {

    @Test
    fun safeDrawingTypeMask_includesSystemBarsAndDisplayCutout() {
        val withoutIme = safeDrawingTypeMask(includeIme = false)
        assertEquals(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            withoutIme,
        )

        val withIme = safeDrawingTypeMask(includeIme = true)
        assertEquals(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime(),
            withIme,
        )
    }

    @Test
    fun combineBottomWithIme_respectsIncludeImeFlag() {
        assertEquals(48, combineBottomWithIme(systemBottom = 48, imeBottom = 800, includeIme = false))
        assertEquals(800, combineBottomWithIme(systemBottom = 48, imeBottom = 800, includeIme = true))
        assertEquals(48, combineBottomWithIme(systemBottom = 48, imeBottom = 0, includeIme = true))
    }

    @Test
    fun computeEdgeValues_isIdempotentAndPreservesInitialPaddingAndExtras() {
        val initial = SafeInsetValues(left = 12, top = 8, right = 12, bottom = 40)
        val portraitInsets = SafeInsetValues(left = 0, top = 110, right = 0, bottom = 64)

        val portraitResult = computeEdgeValues(
            initial = initial,
            insets = portraitInsets,
            applyLeft = true,
            applyTop = false,
            applyRight = true,
            applyBottom = true,
            extraBottom = 180,
        )
        assertEquals(SafeInsetValues(left = 12, top = 8, right = 12, bottom = 284), portraitResult)

        // Simulating a landscape cutout on the left and 3-button nav on the right.
        val landscapeInsets = SafeInsetValues(left = 96, top = 72, right = 126, bottom = 0)
        val landscapeResult = computeEdgeValues(
            initial = initial,
            insets = landscapeInsets,
            applyLeft = true,
            applyTop = true,
            applyRight = true,
            applyBottom = true,
            extraTop = 168,
            extraBottom = 0,
        )
        assertEquals(SafeInsetValues(left = 108, top = 248, right = 138, bottom = 40), landscapeResult)
    }
}
