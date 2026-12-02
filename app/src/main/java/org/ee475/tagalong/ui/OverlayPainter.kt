package org.ee475.tagalong.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * The detection / fusion drawing, shared by the on-screen overlay (unit = dp) and the Wi-Fi live
 * stream (drawn straight onto the camera frame). Image coordinates are mapped FIT_CENTER into the canvas.
 * Not thread-safe: one painter per thread.
 */
class OverlayPainter(private val u: Float) {
    private val colors = intArrayOf(Color.GREEN, Color.CYAN, Color.rgb(120, 200, 255), Color.MAGENTA, Color.rgb(160, 255, 160))
    private val box = Paint().apply { style = Paint.Style.STROKE; isAntiAlias = true }
    private val label = Paint().apply { textSize = 16 * u; isAntiAlias = true; isFakeBoldText = true }
    private val labelBg = Paint().apply { color = Color.argb(160, 0, 0, 0) }
    private val centre = Paint().apply { color = Color.argb(120, 255, 255, 255); strokeWidth = 1 * u }
    private val sound = Paint().apply {
        color = Color.rgb(255, 140, 0); strokeWidth = 4 * u; isAntiAlias = true
        pathEffect = DashPathEffect(floatArrayOf(18 * u, 10 * u), 0f)
    }
    private val soundFill = Paint().apply { color = Color.rgb(255, 140, 0); isAntiAlias = true }
    private val steerText = Paint().apply { textSize = 26 * u; isAntiAlias = true; isFakeBoldText = true; color = Color.WHITE }

    fun draw(canvas: Canvas, width: Int, height: Int, imageW: Int, imageH: Int,
             items: List<DetectionOverlay.Item>, fusion: DetectionOverlay.Fusion?) {
        if (imageW == 0) return
        val s = min(width.toFloat() / imageW, height.toFloat() / imageH)
        val ox = (width - imageW * s) / 2f
        val oy = (height - imageH * s) / 2f
        val bottom = oy + imageH * s
        canvas.drawLine(width / 2f, oy, width / 2f, bottom, centre)

        for (it in items) {
            val c = when (it.role) {
                DetectionOverlay.ROLE_TARGET -> Color.RED
                DetectionOverlay.ROLE_CANDIDATE -> Color.YELLOW
                else -> colors[it.id % colors.size]
            }
            box.color = c; label.color = c
            box.strokeWidth = (if (it.role == DetectionOverlay.ROLE_TARGET) 7 else 3) * u
            val l = ox + it.x1 * s; val t = oy + it.y1 * s
            canvas.drawRect(l, t, ox + it.x2 * s, oy + it.y2 * s, box)
            val tag = when (it.role) { DetectionOverlay.ROLE_TARGET -> "目标 "; DetectionOverlay.ROLE_CANDIDATE -> "候选 "; else -> "" }
            val text = String.format(Locale.US, "%s#%d  %+.0f°  %.2f", tag, it.id, it.bearing, it.score) +
                if (it.note.isEmpty()) "" else "  " + it.note
            val ty = maxOf(t, oy + label.textSize + 4 * u)
            canvas.drawRect(l, ty - label.textSize - 2 * u, l + label.measureText(text) + 8 * u, ty + 4 * u, labelBg)
            canvas.drawText(text, l + 4 * u, ty, label)
        }

        val f = fusion ?: return
        // Sound direction.
        if (f.soundDeg != null) {
            val txt = String.format(Locale.US, "声音 %+.0f°", f.soundDeg)
            label.color = soundFill.color
            if (f.soundX != null) {
                val x = ox + f.soundX * s
                canvas.drawLine(x, oy, x, bottom, sound)
                val tx = (x + 6 * u).coerceAtMost(width - label.measureText(txt) - 8 * u)
                canvas.drawRect(tx - 4 * u, bottom - 52 * u, tx + label.measureText(txt) + 4 * u, bottom - 30 * u, labelBg)
                canvas.drawText(txt, tx, bottom - 36 * u, label)
            } else {
                val cy = oy + imageH * s / 2f
                val edge = if (f.soundSide > 0) ox + imageW * s - 6 * u else ox + 6 * u
                val dir = if (f.soundSide > 0) 1f else -1f
                val p = Path().apply {
                    moveTo(edge, cy); lineTo(edge - dir * 34 * u, cy - 24 * u); lineTo(edge - dir * 34 * u, cy + 24 * u); close()
                }
                canvas.drawPath(p, soundFill)
                val tx = if (dir > 0) edge - 40 * u - label.measureText(txt) else edge + 40 * u
                canvas.drawRect(tx - 4 * u, cy - label.textSize - 2 * u, tx + label.measureText(txt) + 4 * u, cy + 6 * u, labelBg)
                canvas.drawText(txt, tx, cy, label)
            }
        }
        // Steering readout (bottom centre) + fusion state line above it.
        val st = f.steerText
        val sw = steerText.measureText(st)
        val sy = bottom - 8 * u
        canvas.drawRect(width / 2f - sw / 2 - 10 * u, sy - steerText.textSize - 4 * u, width / 2f + sw / 2 + 10 * u, sy + 8 * u, labelBg)
        steerText.color = if (f.steerDeg != null && abs(f.steerDeg) < 5) Color.GREEN else Color.WHITE
        canvas.drawText(st, width / 2f - sw / 2, sy, steerText)
        label.color = Color.WHITE
        val lw = label.measureText(f.stateText)
        val ly = sy - steerText.textSize - 14 * u
        canvas.drawRect(width / 2f - lw / 2 - 6 * u, ly - label.textSize - 2 * u, width / 2f + lw / 2 + 6 * u, ly + 6 * u, labelBg)
        canvas.drawText(f.stateText, width / 2f - lw / 2, ly, label)
    }
}
