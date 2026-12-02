package org.ee475.tagalong.cv

import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.tan

class Track(val id: Int, var box: Detection) {
    var hits = 1
    var misses = 0
    val confirmed get() = hits >= CONFIRM_HITS

    companion object { const val CONFIRM_HITS = 3 }
}

/**
 * Prototype tracker from the plan: frame-to-frame greedy IoU matching, then nearest-centre for
 * leftovers. No SORT / Kalman / re-ID. A track is shown once it has 3 hits and is dropped after
 * [maxMisses] frames without a match (so a short detector miss keeps the same id).
 */
class SimpleTracker(private val maxMisses: Int = 10, private val minIou: Float = 0.3f) {
    private var nextId = 1
    private val tracks = ArrayList<Track>()

    /** Returns confirmed tracks that were matched in this frame. */
    fun update(dets: List<Detection>): List<Track> {
        val freeTracks = tracks.toMutableSet()
        val freeDets = dets.toMutableSet()
        fun assign(t: Track, d: Detection) {
            t.box = d; t.hits++; t.misses = 0
            freeTracks.remove(t); freeDets.remove(d)
        }
        val pairs = ArrayList<Triple<Float, Track, Detection>>()
        for (t in tracks) for (d in dets) { val v = iou(t.box, d); if (v >= minIou) pairs.add(Triple(v, t, d)) }
        pairs.sortByDescending { it.first }
        for ((_, t, d) in pairs) if (t in freeTracks && d in freeDets) assign(t, d)
        // Fast motion: allow centre distance up to half the track's box height.
        val near = ArrayList<Triple<Float, Track, Detection>>()
        for (t in freeTracks) for (d in freeDets) {
            val dist = hypot(t.box.cx - d.cx, t.box.cy - d.cy)
            if (dist < 0.5f * t.box.h) near.add(Triple(dist, t, d))
        }
        near.sortBy { it.first }
        for ((_, t, d) in near) if (t in freeTracks && d in freeDets) assign(t, d)
        for (t in freeTracks) t.misses++
        tracks.removeAll { it.misses > maxMisses }
        for (d in freeDets) tracks.add(Track(nextId++, d))
        return tracks.filter { it.misses == 0 && it.confirmed }
    }

    fun reset() { tracks.clear() }
}

/**
 * Horizontal bearing of an image column, pinhole model. 0 deg = image centre, positive = right
 * (clockwise, same sign as the radar). [hfovDeg] comes from the camera characteristics and is NOT
 * calibrated against the microphone array (that is stage C1).
 */
fun bearingDeg(x: Float, imageWidth: Int, hfovDeg: Double): Double {
    val fx = (imageWidth / 2.0) / tan(Math.toRadians(hfovDeg / 2.0))
    return Math.toDegrees(atan((x - imageWidth / 2.0) / fx))
}
