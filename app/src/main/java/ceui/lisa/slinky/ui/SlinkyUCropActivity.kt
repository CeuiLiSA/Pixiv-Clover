package ceui.lisa.slinky.ui

import android.os.Bundle
import android.view.View
import com.yalantis.ucrop.R as UCropR
import com.yalantis.ucrop.UCropActivity

/**
 * Edge-to-edge wrapper around [UCropActivity] so background cropping handles Android 15/16/17
 * enforced edge-to-edge cleanly without the toolbar or bottom controls sliding under system bars.
 */
class SlinkyUCropActivity : UCropActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableSlinkyEdgeToEdge()
        super.onCreate(savedInstanceState)
        installEdgeToEdgeCompatDispatch()

        findViewById<View>(UCropR.id.toolbar)
            ?.applySafeDrawingPadding(left = true, top = true, right = true)
        findViewById<View>(UCropR.id.controls_wrapper)
            ?.applySafeDrawingPadding(left = true, right = true, bottom = true)
        findViewById<View>(UCropR.id.ucrop_frame)
            ?.applySafeDrawingPadding(left = true, right = true)
    }
}
