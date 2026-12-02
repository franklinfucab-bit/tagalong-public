package org.ee475.tagalong

import org.ee475.tagalong.usb.PicoLink
import java.util.Locale

/**
 * M1: drive the cart through the Pico. Phone -> USB "DRIVE v w" -> Pico v0.8-DRIVE -> UART0 frame
 * [0xAA][v][w][CRC8] -> cart. v in m/s (+ forward), w in rad/s (+ = turn LEFT, as the cart firmware).
 *
 * Safety layers: (1) a command is only sent while it is fresh (set within [FRESH_MS]); a sequence
 * refreshes it, nothing else does; (2) the Pico stops forwarding 300 ms after the last DRIVE;
 * (3) the cart firmware stops 250 ms after the last frame. stop() also sends "DRIVE STOP" at once.
 * Only the M1 test sequences use this; nothing in the CV/fusion path calls it.
 */
object CartDrive {
    private const val SEND_MS = 100L
    private const val FRESH_MS = 400L

    @Volatile private var v = 0f
    @Volatile private var w = 0f
    @Volatile private var setAtMs = 0L
    @Volatile private var stopRequested = false
    @Volatile var status = "小车：未发送"; private set
    @Volatile var sent = 0L; private set
    @Volatile private var sequence: Thread? = null

    val connected: Boolean get() = AppState.captureRunning

    private fun set(nv: Float, nw: Float) { v = nv; w = nw; setAtMs = System.currentTimeMillis() }

    fun stop(reason: String = "STOP") {
        sequence?.interrupt(); sequence = null
        v = 0f; w = 0f; setAtMs = 0L
        stopRequested = true
        status = "小车：已停止（$reason）"
    }

    /** Hold (v, w) for each step's seconds, refreshing the command; ends with a stop. */
    fun runSequence(name: String, steps: List<Triple<Float, Float, Double>>) {
        stop("开始新的测试")
        stopRequested = false
        sequence = Thread({
            try {
                for ((sv, sw, secs) in steps) {
                    status = String.format(Locale.US, "小车测试「%s」：v %+.2f m/s，w %+.2f rad/s，%.1f s", name, sv, sw, secs)
                    val end = System.currentTimeMillis() + (secs * 1000).toLong()
                    while (System.currentTimeMillis() < end) {
                        set(sv, sw)
                        Thread.sleep(50)
                    }
                }
                stop("测试「$name」完成")
            } catch (_: InterruptedException) {
                // stop() already zeroed the command
            }
        }, "cart-sequence").apply { isDaemon = true; start() }
    }

    /** Called by CaptureWorker's sender thread every [SEND_MS] while the Pico link is open. */
    internal fun pump(link: PicoLink) {
        if (stopRequested) {
            stopRequested = false
            link.write("DRIVE STOP")
            return
        }
        if (System.currentTimeMillis() - setAtMs > FRESH_MS) return  // nothing fresh: Pico times out by itself
        link.write(String.format(Locale.US, "DRIVE %.3f %.3f", v, w))
        sent++
    }

    internal const val PUMP_PERIOD_MS = SEND_MS
}
