package org.ee475.tagalong.cv

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File

/**
 * JSON-lines log of the B-side output, for offline fusion replay (stage C):
 *   line 1: {"type":"header", ...camera/model info...}
 *   then  : {"type":"frame","t_ns":..,"sensor_ts_ns":..,"frame_id":..,"tracks":[{"track_id","bbox","score","bearing_deg"}],...}
 * t_ns is SystemClock.elapsedRealtimeNanos() when the frame reached the analyzer: the same clock as
 * the RX4 side (CaptureWorker) so the two logs can be joined.
 */
class CvLogger(val file: File, header: JSONObject) : Closeable {
    private val out: BufferedWriter = file.bufferedWriter()
    var frames = 0; private set

    init {
        header.put("type", "header")
        out.write(header.toString()); out.newLine()
    }

    /** [timing] = per-step ms (convert, pre, run, post, track); [state] = engine / RX4 flags. */
    fun frame(tNs: Long, sensorTsNs: Long, frameId: Long, detections: Int, tracks: List<Track>,
              bearings: List<Double>, inferMs: Double, timing: Map<String, Double>, state: Map<String, Any>,
              apps: List<DoubleArray?> = emptyList(), cleans: List<Boolean> = emptyList()) {
        val arr = JSONArray()
        tracks.forEachIndexed { i, t ->
            val b = t.box
            val o = JSONObject()
                .put("track_id", t.id)
                .put("bbox", JSONArray(listOf(r1(b.x1), r1(b.y1), r1(b.x2), r1(b.y2))))
                .put("score", Math.round(b.score * 1000) / 1000.0)
                // Full precision: fusion used this exact value, so replay must too (rounding broke parity at the tol edge).
                .put("bearing_deg", bearings[i])
            // Stage D: exactly the descriptor fusion.py received (already rounded in Appearance).
            if (i < apps.size) o.put("app", appJson(apps[i]))
            if (i < cleans.size) o.put("clean", cleans[i])
            arr.put(o)
        }
        val line = JSONObject()
            .put("type", "frame").put("t_ns", tNs).put("sensor_ts_ns", sensorTsNs).put("frame_id", frameId)
            .put("detections", detections).put("infer_ms", Math.round(inferMs * 10) / 10.0).put("tracks", arr)
        val ms = JSONObject()
        for ((k, v) in timing) ms.put(k, Math.round(v * 10) / 10.0)
        line.put("ms", ms)
        for ((k, v) in state) line.put(k, v)
        out.write(line.toString()); out.newLine()
        frames++
    }

    /** RX4 result as fed to fusion (raw array-frame angle; valid=false is not 0 deg). */
    fun doa(tNs: Long, valid: Boolean, angleDeg: Double?, confidence: Double?, reason: String) {
        val line = JSONObject().put("type", "doa").put("t_ns", tNs).put("valid", valid)
            .put("angle_deg", angleDeg ?: JSONObject.NULL).put("confidence", confidence ?: JSONObject.NULL)
            .put("reason", reason)
        out.write(line.toString()); out.newLine()
    }

    /** Any other record: "fusion" output, "calib" start/result, "config" change. */
    fun record(type: String, tNs: Long, body: JSONObject) {
        body.put("type", type).put("t_ns", tNs)
        out.write(body.toString()); out.newLine()
    }

    private fun r1(v: Float) = Math.round(v * 10) / 10.0

    override fun close() { out.close() }

    companion object {
        fun appJson(v: DoubleArray?): Any = if (v == null) JSONObject.NULL else JSONArray().apply { for (x in v) put(x) }
    }
}
