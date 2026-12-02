package org.ee475.tagalong.net

import android.os.Handler
import android.os.Looper
import org.ee475.tagalong.BuildConfig
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Remote control from the Wi-Fi page. Each screen registers a [Panel]; the web server calls it on the
 * UI thread. Commands press the SAME on-screen buttons (performClick), so phone and web behave alike.
 * No motor commands exist anywhere in the app.
 */
object Remote {
    interface Panel {
        /** UI thread. */
        fun status(): JSONObject
        /** UI thread. Returns a message, or null if [cmd] is unknown. */
        fun command(cmd: String): String?
    }

    @Volatile var main: Panel? = null
    @Volatile var cv: Panel? = null

    private val ui = Handler(Looper.getMainLooper())

    private fun <T> onUi(block: () -> T): T? {
        val latch = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        ui.post {
            try { result = block() } catch (e: Throwable) { error = e } finally { latch.countDown() }
        }
        if (!latch.await(3, TimeUnit.SECONDS)) return null
        error?.let { throw it }
        return result
    }

    fun statusJson(): String = try {
        onUi {
            JSONObject().put("version", BuildConfig.VERSION_NAME)
                .put("screen", if (cv != null) "cv" else if (main != null) "main" else "none")
                .put("viewers", LiveStream.viewerCount)
                .put("frame_age_ms", LiveStream.lastFrameAgeMs())
                .put("main", main?.status() ?: JSONObject.NULL)
                .put("cv", cv?.status() ?: JSONObject.NULL)
        }?.toString() ?: """{"error":"界面没响应"}"""
    } catch (e: Throwable) {
        JSONObject().put("error", e.toString()).toString()
    }

    fun command(target: String, cmd: String): String = try {
        onUi {
            val panel = if (target == "cv") cv else main
            if (panel == null) {
                JSONObject().put("ok", false).put("msg", if (target == "cv") "相机界面没打开" else "主界面不在")
            } else {
                val msg = panel.command(cmd)
                JSONObject().put("ok", msg != null).put("msg", msg ?: "未知命令 $cmd")
            }
        }?.toString() ?: """{"ok":false,"msg":"界面没响应"}"""
    } catch (e: Throwable) {
        JSONObject().put("ok", false).put("msg", e.toString()).toString()
    }
}
