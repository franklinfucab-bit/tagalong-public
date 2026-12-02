package org.ee475.tagalong.fusion

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thin Chaquopy wrapper around app/src/main/python/fusion.py (the same file the laptop replays).
 * Times are seconds on the elapsedRealtime clock. Call from ONE thread (the camera analyzer).
 */
class FusionBridge(context: Context) {
    private val module: PyObject

    init {
        // Rx4Bridge may start Python at the same moment on the capture thread.
        synchronized(Python::class.java) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        }
        module = Python.getInstance().getModule("fusion")
    }

    /** Returns the effective config (defaults merged with [config]). */
    fun init(config: JSONObject): JSONObject = JSONObject(module.callAttr("init", config.toString()).toString())

    fun setConfig(config: JSONObject): JSONObject = JSONObject(module.callAttr("set_config", config.toString()).toString())

    fun setCalibration(offsetDeg: Double, mirror: Boolean) {
        module.callAttr("set_calibration", offsetDeg, mirror)
    }

    /** angleDeg is the RAW RX4 angle; null / valid=false is a rejected window, never 0 deg. */
    fun doa(tSeconds: Double, valid: Boolean, angleDeg: Double?, confidence: Double?) {
        module.callAttr("doa", tSeconds, valid, angleDeg, confidence)
    }

    /** [select] = track id picked by hand this frame (pinned lock), or null. */
    fun frame(tSeconds: Double, tracks: JSONArray, select: Int? = null): JSONObject =
        JSONObject(module.callAttr("frame", tSeconds, tracks.toString(), select).toString())

    fun calibStart(tSeconds: Double) {
        module.callAttr("calib_start", tSeconds)
    }

    /** Full fusion state (locks, templates, memory, recent DOA/frames) for the log header. */
    fun snapshot(): JSONObject = JSONObject(module.callAttr("snapshot").toString())

    fun calibFinish(tSeconds: Double): JSONObject = JSONObject(module.callAttr("calib_finish", tSeconds).toString())
}
