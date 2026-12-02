package org.ee475.tagalong.ui

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View

/**
 * Draws over a FIT_CENTER PreviewView (image coordinates -> view):
 *  - tracked person boxes; the fusion TARGET thick red, the CANDIDATE yellow
 *  - the sound direction (1 s median, camera frame) as an orange line, or an edge arrow when outside the view
 *  - the steering readout (display only, no motor command)
 * The drawing itself is in [OverlayPainter] (also used for the Wi-Fi live stream).
 */
class DetectionOverlay(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    class Item(val id: Int, val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float,
               val bearing: Double, val role: Int = ROLE_NONE, val note: String = "")

    /** soundX: image x of the sound direction, or null; soundSide: -1/+1 when outside the view. */
    class Fusion(val soundDeg: Double?, val soundX: Float?, val soundSide: Int, val steerDeg: Double?,
                 val steerText: String, val stateText: String)

    companion object {
        const val ROLE_NONE = 0
        const val ROLE_CANDIDATE = 1
        const val ROLE_TARGET = 2
    }

    private var imageW = 0
    private var imageH = 0
    private var items: List<Item> = emptyList()
    private var fusion: Fusion? = null
    private val painter = OverlayPainter(resources.displayMetrics.density)

    fun update(imageWidth: Int, imageHeight: Int, newItems: List<Item>, newFusion: Fusion? = null) {
        imageW = imageWidth; imageH = imageHeight; items = newItems; fusion = newFusion
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        painter.draw(canvas, width, height, imageW, imageH, items, fusion)
    }
}
