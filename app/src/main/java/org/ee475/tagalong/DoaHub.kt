package org.ee475.tagalong

import org.ee475.tagalong.dsp.Rx4Result

/**
 * Process-wide ring buffer of RX4 results, so the camera/fusion screen sees the sound direction
 * produced by MainActivity's capture worker. valid=false entries are kept (they are not 0 deg).
 */
object DoaHub {
    class Doa(val tNs: Long, val valid: Boolean, val angleDeg: Double?, val confidence: Double?, val reason: String)

    private const val KEEP_NS = 15_000_000_000L
    private val buf = ArrayDeque<Doa>()

    @Synchronized
    fun push(tNs: Long, r: Rx4Result) {
        buf.addLast(Doa(tNs, r.valid && r.angleDeg != null, r.angleDeg, r.confidence, r.reason))
        while (buf.isNotEmpty() && buf.first().tNs < tNs - KEEP_NS) buf.removeFirst()
    }

    /** Entries newer than [afterNs], oldest first. */
    @Synchronized
    fun since(afterNs: Long): List<Doa> = buf.filter { it.tNs > afterNs }
}
