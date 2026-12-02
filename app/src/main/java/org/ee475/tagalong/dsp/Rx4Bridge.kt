package org.ee475.tagalong.dsp

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.ee475.tagalong.usb.RawPacket
import org.json.JSONObject

/** Result of one RX4 window. valid=false is NOT a 0 degree bearing. */
data class Rx4Result(
    val valid: Boolean,
    val reason: String,
    val angleDeg: Double?,
    val rawAngleDeg: Double?,
    val confidence: Double?,
    val codeChannels: Int?,
    val codePnrDb: Double?,
    val bandLevelDbfs: Double?,
    val method: String?,
    val directionSource: String?,
    val dspMs: Double?,
    val receivedAt: Double?,
    val trialRecording: Boolean = false,
    val trialDone: Boolean = false,
    val trialWindows: Int = 0,
    val trialValid: Int = 0,
    val trialElapsedS: Double = 0.0,
) {
    companion object {
        fun invalid(reason: String) = Rx4Result(false, reason, null, null, null, null, null, null, null, null, null, null)

        private fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (has(key) && !isNull(key)) getDouble(key) else null

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) getInt(key) else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) getString(key) else null

        fun fromJson(text: String): Rx4Result {
            val o = JSONObject(text)
            val trial = if (o.has("trial") && !o.isNull("trial")) o.getJSONObject("trial") else null
            return Rx4Result(
                valid = o.optBoolean("valid", false),
                reason = o.optString("reason", "unknown"),
                angleDeg = o.optDoubleOrNull("angle_deg"),
                rawAngleDeg = o.optDoubleOrNull("raw_angle_deg"),
                confidence = o.optDoubleOrNull("confidence"),
                codeChannels = o.optIntOrNull("code_channels"),
                codePnrDb = o.optDoubleOrNull("code_pnr_db"),
                bandLevelDbfs = o.optDoubleOrNull("band_level_dbfs"),
                method = o.optStringOrNull("method"),
                directionSource = o.optStringOrNull("direction_source"),
                dspMs = o.optDoubleOrNull("dsp_ms"),
                receivedAt = o.optDoubleOrNull("received_at"),
                trialRecording = trial?.optBoolean("recording", false) ?: false,
                trialDone = trial?.optBoolean("done", false) ?: false,
                trialWindows = trial?.optInt("windows", 0) ?: 0,
                trialValid = trial?.optInt("valid", 0) ?: 0,
                trialElapsedS = trial?.optDouble("elapsed_s", 0.0) ?: 0.0,
            )
        }
    }
}

/** Calls the unchanged desktop RX4 Python modules through Chaquopy. Use from ONE thread. */
class Rx4Bridge(context: Context) {
    private val module: PyObject

    init {
        // FusionBridge may start Python at the same moment on the camera thread.
        synchronized(Python::class.java) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        }
        module = Python.getInstance().getModule("tagalong_bridge")
    }

    fun init(geometryPath: String, profile: String): String =
        module.callAttr("init", geometryPath, profile).toString()

    fun reset() {
        module.callAttr("reset")
    }

    fun estimate(packet: RawPacket, nowSeconds: Double): Rx4Result {
        val timing = JSONObject()
        for ((key, value) in packet.timing) timing.put(key, value ?: JSONObject.NULL)
        val text = module.callAttr(
            "estimate", packet.data, packet.seq, packet.int("dropped"), packet.int("rx_stall"),
            packet.int("process_us"), nowSeconds, timing.toString(),
        ).toString()
        return Rx4Result.fromJson(text)
    }

    fun trialStart(baseFolder: String, seconds: Double): String =
        module.callAttr("trial_start", baseFolder, seconds).toString()

    /** Returns trial.json path, or "" if none was active. */
    fun trialFinish(completion: String): String =
        module.callAttr("trial_finish", completion).toString()
}
