package org.ee475.tagalong

/** Process-wide flags shared between screens (e.g. so the CV log can note CPU contention). */
object AppState {
    /** True while MainActivity's capture worker is running. */
    @Volatile var captureRunning = false
    /** True while that worker also runs RX4 (Chaquopy) on each packet. */
    @Volatile var rx4Running = false
    /**
     * Sensor mounted flipped: mirror the RX4 angle about 0 deg (a -> 360 - a) before anything uses it
     * (radar, DoaHub/fusion, logs, web). RX4 itself and trial recordings stay raw/unchanged.
     */
    @Volatile var soundFlip = false

    fun mirrorAngle(a: Double): Double = if (a >= 0) (360.0 - a) % 360.0 else -a
}
