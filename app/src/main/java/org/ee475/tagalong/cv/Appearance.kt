package org.ee475.tagalong.cv

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * Stage D appearance descriptor (v2) for re-identification. Three horizontal bands of the box
 * (10-35 % = shoulders/chest, 35-55 % = waist, 55-90 % = legs), central half of the width only
 * (less background). Per band 21 bins: 8 hues x 2 saturations for coloured pixels (s >= 0.15)
 * + 5 brightness levels for grey/black/white pixels; each band sums to 1. Rounded to 3 decimals HERE,
 * so fusion.py on the phone and the laptop replay see exactly the logged numbers.
 * v1 (0.3-1124-1648) had 2 bands x 27 bins and treated muted colours as grey, so most clothes
 * landed in the same few grey bins and different people scored ~0.9.
 * Matching (histogram intersection, template, thresholds) lives in python/fusion.py.
 */
object Appearance {
    const val BINS = 21
    private val BANDS = arrayOf(floatArrayOf(0.10f, 0.35f), floatArrayOf(0.35f, 0.55f), floatArrayOf(0.55f, 0.90f))
    private const val STEP = 2  // sample every 2nd pixel in x and y

    /** Descriptor (3 x 21 values) or null if the box is too small. */
    fun describe(bmp: Bitmap, b: Detection): DoubleArray? {
        val bw = b.x2 - b.x1
        val bh = b.y2 - b.y1
        if (bw < 12 || bh < 40) return null
        val x1 = b.x1 + 0.25f * bw
        val x2 = b.x1 + 0.75f * bw
        val out = DoubleArray(BANDS.size * BINS)
        for ((i, band) in BANDS.withIndex()) {
            if (!region(bmp, x1, b.y1 + band[0] * bh, x2, b.y1 + band[1] * bh, out, i * BINS)) return null
        }
        for (i in out.indices) out[i] = Math.round(out[i] * 1000) / 1000.0
        return out
    }

    /**
     * Clean = not cut at the LEFT/RIGHT image edge (2 % margin) and not covered more than 15 % by another
     * box. Only clean observations update the template or are used for re-ID.
     * Top/bottom cuts are allowed: with the camera at ground level ~90 % of boxes touch the bottom edge
     * (2026-11-24 log), and requiring a full box meant the template was never learned.
     */
    fun isClean(b: Detection, others: List<Detection>, w: Int, @Suppress("UNUSED_PARAMETER") h: Int): Boolean {
        val mx = 0.02f * w
        if (b.x1 < mx || b.x2 > w - mx) return false
        val area = (b.x2 - b.x1) * (b.y2 - b.y1)
        for (o in others) {
            if (o === b) continue
            val iw = min(b.x2, o.x2) - max(b.x1, o.x1)
            val ih = min(b.y2, o.y2) - max(b.y1, o.y1)
            if (iw > 0 && ih > 0 && iw * ih > 0.15f * area) return false
        }
        return true
    }

    private fun region(bmp: Bitmap, fx1: Float, fy1: Float, fx2: Float, fy2: Float, out: DoubleArray, base: Int): Boolean {
        val x1 = fx1.toInt().coerceIn(0, bmp.width - 1)
        val x2 = fx2.toInt().coerceIn(x1 + 1, bmp.width)
        val y1 = fy1.toInt().coerceIn(0, bmp.height - 1)
        val y2 = fy2.toInt().coerceIn(y1 + 1, bmp.height)
        val w = x2 - x1
        val h = y2 - y1
        if (w < 4 || h < 4) return false
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, x1, y1, w, h)
        var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                out[base + bin(px[y * w + x])] += 1.0
                n++
                x += STEP
            }
            y += STEP
        }
        if (n == 0) return false
        for (i in base until base + BINS) out[i] /= n
        return true
    }

    private fun bin(c: Int): Int {
        val r = (c shr 16) and 0xff
        val g = (c shr 8) and 0xff
        val bl = c and 0xff
        val mx = max(r, max(g, bl))
        val mn = min(r, min(g, bl))
        val v = mx / 255f
        val s = if (mx == 0) 0f else (mx - mn).toFloat() / mx
        if (s < 0.15f || v < 0.15f) {
            return 16 + min(4, (v * 5f).toInt())  // 5 grey levels, black .. white
        }
        val d = (mx - mn).toFloat()
        var hue = when (mx) {
            r -> 60f * (((g - bl) / d) % 6f)
            g -> 60f * ((bl - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        if (hue < 0) hue += 360f
        val hb = min(7, (hue / 45f).toInt())
        return hb * 2 + (if (s < 0.45f) 0 else 1)
    }
}
