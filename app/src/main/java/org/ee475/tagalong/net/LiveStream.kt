package org.ee475.tagalong.net

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import org.ee475.tagalong.ui.DetectionOverlay
import org.ee475.tagalong.ui.OverlayPainter
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wi-Fi live view: the analysed camera frame with the same overlay as the phone screen, as MJPEG.
 * The camera thread only hands over a reference (and only while a browser is watching); drawing and
 * JPEG encoding run on a separate low-priority thread, and frames are dropped if it falls behind.
 */
object LiveStream {
    private const val QUALITY = 75
    private val viewers = AtomicInteger(0)
    private val lock = Object()
    private var pending: Triple<Bitmap, List<DetectionOverlay.Item>, DetectionOverlay.Fusion?>? = null
    private var jpeg: ByteArray? = null
    private var jpegAtMs = 0L
    private var seq = 0L
    private var started = false

    val viewerCount: Int get() = viewers.get()

    /** Called by the camera analyzer. The bitmap must not be modified afterwards (it is only read). */
    fun offer(frame: Bitmap, items: List<DetectionOverlay.Item>, fusion: DetectionOverlay.Fusion?) {
        if (viewers.get() == 0) return
        synchronized(lock) {
            pending = Triple(frame, items, fusion)
            if (!started) {
                started = true
                Thread(::encodeLoop, "live-jpeg").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
            }
            lock.notifyAll()
        }
    }

    private fun encodeLoop() {
        val out = ByteArrayOutputStream(64 * 1024)
        var painter: OverlayPainter? = null
        var painterW = 0
        while (true) {
            val job = synchronized(lock) {
                while (pending == null) lock.wait()
                pending.also { pending = null }
            } ?: continue
            try {
                val (src, items, fusion) = job
                val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
                if (painter == null || painterW != bmp.width) {
                    painter = OverlayPainter(bmp.width / 800f); painterW = bmp.width
                }
                painter.draw(Canvas(bmp), bmp.width, bmp.height, bmp.width, bmp.height, items, fusion)
                out.reset()
                bmp.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
                bmp.recycle()
                synchronized(lock) {
                    jpeg = out.toByteArray(); jpegAtMs = SystemClock.elapsedRealtime(); seq++
                    lock.notifyAll()
                }
            } catch (_: Throwable) {
                // skip this frame
            }
        }
    }

    /** Next frame newer than [after]; null on timeout. */
    private fun awaitFrame(after: Long, timeoutMs: Long): Pair<Long, ByteArray>? = synchronized(lock) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (seq <= after || jpeg == null) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            lock.wait(left)
        }
        seq to jpeg!!
    }

    /** Age of the newest frame in ms, or -1 if none yet. */
    fun lastFrameAgeMs(): Long = synchronized(lock) { if (jpeg == null) -1 else SystemClock.elapsedRealtime() - jpegAtMs }

    /** Blocks, writing multipart/x-mixed-replace until the client goes away (IOException). */
    fun serve(out: OutputStream) {
        viewers.incrementAndGet()
        try {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
            out.flush()
            var last = 0L
            while (true) {
                val f = awaitFrame(last, 5000) ?: continue
                last = f.first
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.second.size}\r\n\r\n".toByteArray())
                out.write(f.second)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            viewers.decrementAndGet()
        }
    }
}
