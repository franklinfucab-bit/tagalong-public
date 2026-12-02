package org.ee475.tagalong.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Same convention as the desktop radar: 0 deg at the top, clockwise increasing.
 * Rings are decorative, not distance. The shaded wedge is the planned camera
 * field of view (about +/-35 deg) for later stages; it is not calibrated yet.
 */
class RadarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.GRAY }
    private val fov = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(40, 33, 150, 243) }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 8f; strokeCap = Paint.Cap.ROUND; color = Color.rgb(229, 57, 53) }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.rgb(255, 152, 0) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 30f; color = Color.GRAY; textAlign = Paint.Align.CENTER }

    private var angleDeg: Double? = null
    private var lastValidAt = 0L
    private val history = ArrayDeque<Double>()

    /** angle = calibrated view bearing (angle_deg). Pass null for a rejected window. */
    fun update(valid: Boolean, angle: Double?) {
        if (valid && angle != null) {
            angleDeg = angle
            lastValidAt = SystemClock.elapsedRealtime()
            history.addLast(angle)
            while (history.size > 20) history.removeFirst()
        }
        invalidate()
    }

    private fun point(cx: Float, cy: Float, r: Float, deg: Double): Pair<Float, Float> {
        val rad = Math.toRadians(deg)
        return Pair(cx + (r * sin(rad)).toFloat(), cy - (r * cos(rad)).toFloat())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 36f
        canvas.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -90f - 35f, 70f, true, fov)
        for (k in 1..3) canvas.drawCircle(cx, cy, r * k / 3f, ring)
        for ((deg, text) in listOf(0.0 to "0°", 90.0 to "90°", 180.0 to "180°", 270.0 to "270°")) {
            val (x, y) = point(cx, cy, r + 22f, deg)
            canvas.drawText(text, x, y + 10f, label)
        }
        for (h in history) {
            val (x, y) = point(cx, cy, r * 0.85f, h)
            canvas.drawCircle(x, y, 7f, dot)
        }
        val a = angleDeg ?: return
        // Fade after 0.75 s without a new valid window (desktop smoothing horizon).
        val age = SystemClock.elapsedRealtime() - lastValidAt
        arrow.alpha = if (age < 750) 255 else 70
        val (x, y) = point(cx, cy, r, a)
        canvas.drawLine(cx, cy, x, y, arrow)
        if (age >= 750) postInvalidateDelayed(500)
    }
}
