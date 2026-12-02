package org.ee475.tagalong

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import org.ee475.tagalong.cv.Appearance
import org.ee475.tagalong.cv.CvLogger
import org.ee475.tagalong.cv.SimpleTracker
import org.ee475.tagalong.cv.YoloxDetector
import org.ee475.tagalong.cv.bearingDeg
import org.ee475.tagalong.fusion.FusionBridge
import org.ee475.tagalong.net.LiveStream
import org.ee475.tagalong.net.Remote
import org.ee475.tagalong.ui.DetectionOverlay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/**
 * Stages B3 + C: live person detection (YOLOX) + simple IoU tracking + per-track bearing, fused with the
 * RX4 sound direction (DoaHub, produced by MainActivity's capture worker) by python/fusion.py.
 * Landscape, back camera. Optional JSON-lines session log in files/cv-logs/ for laptop replay.
 * Steering is DISPLAY ONLY: no motor commands are sent anywhere.
 */
class CvActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var overlay: DetectionOverlay
    private lateinit var statsText: TextView
    private lateinit var logButton: Button
    private lateinit var engineButton: Button
    private lateinit var modelButton: Button
    private lateinit var calibButton: Button
    private lateinit var strategyButton: Button
    private lateinit var tolButton: Button
    private lateinit var backButton: Button
    private lateinit var camFlipButton: Button
    /** Mounting correction: 0 normal, 1 rotate 180 deg (phone upside down), 2 left-right mirror. */
    @Volatile private var camFlip = FLIP_NONE
    @Volatile private var pendingFlipReset = false

    /** The preview gets the same transform as the analysed frame, so the overlay boxes line up. */
    private fun applyPreviewFlip() {
        previewView.rotation = if (camFlip == FLIP_ROT180) 180f else 0f
        previewView.scaleX = if (camFlip == FLIP_MIRROR) -1f else 1f
        camFlipButton.text = "画面：" + FLIP_NAMES[camFlip]
    }
    private lateinit var selectButton: Button
    private lateinit var soundSelButton: Button
    @Volatile private var pendingSelect = false

    /** Wi-Fi page remote control: presses the same buttons as the screen. */
    private val remotePanel = object : Remote.Panel {
        private fun buttons() = listOf("select" to selectButton, "soundsel" to soundSelButton, "calib" to calibButton, "strategy" to strategyButton, "tol" to tolButton,
            "log" to logButton, "model" to modelButton, "engine" to engineButton, "flip" to camFlipButton, "back" to backButton)

        override fun status(): JSONObject = JSONObject().put("stats", statsText.text.toString())
            .put("buttons", JSONArray().apply {
                for ((id, b) in buttons()) put(JSONObject().put("id", id).put("label", if (id == "back") "返回主界面" else b.text.toString())
                    .put("enabled", b.isEnabled).put("on", (id == "log" && logger != null) || (id == "soundsel" && savedSoundSelect())))
            })

        override fun command(cmd: String): String? {
            val b = buttons().firstOrNull { it.first == cmd }?.second ?: return null
            val label = b.text.toString()
            if (!b.isEnabled) return "暂时不能按：$label"
            b.performClick()
            return "已按：$label"
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var detector: YoloxDetector? = null
    private var fusion: FusionBridge? = null
    private val tracker = SimpleTracker()
    @Volatile private var hfovDeg = DEFAULT_HFOV
    @Volatile private var hfovSource = "默认值"
    @Volatile private var logger: CvLogger? = null

    // Requests from the UI thread, applied on the analyzer thread (the only thread touching detector/fusion/logger).
    @Volatile private var pendingLog: Boolean? = null
    @Volatile private var pendingReload = false
    @Volatile private var pendingConfig = false
    @Volatile private var pendingCalib = false
    private var calibEndNs = 0L
    private var lastDoaNs = 0L
    private var calibNote = ""

    private val prefs by lazy { getSharedPreferences("cv", MODE_PRIVATE) }

    private var frameId = 0L
    private var emaTotal = 0.0
    private val emaStep = LinkedHashMap<String, Double>()  // convert / pre / run / post / track / fusion
    private var engineFrames = 0
    private var lastFrameNs = 0L
    private var emaFps = 0.0
    private var lastStatsNs = 0L

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startDetector() else statsText.text = "没有相机权限，无法检测。请在系统设置里允许相机权限。"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cv)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewView = findViewById(R.id.previewView)
        overlay = findViewById(R.id.overlay)
        statsText = findViewById(R.id.cvStats)
        logButton = findViewById(R.id.cvLogButton)
        engineButton = findViewById(R.id.cvEngineButton)
        modelButton = findViewById(R.id.cvModelButton)
        calibButton = findViewById(R.id.cvCalibButton)
        strategyButton = findViewById(R.id.cvStrategyButton)
        tolButton = findViewById(R.id.cvTolButton)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        // TextureView mode: a SurfaceView ignores View rotation/scale, so the flip would not show on screen.
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        camFlipButton = findViewById(R.id.cvFlipButton)
        camFlip = prefs.getInt("cam_flip", FLIP_NONE)
        applyPreviewFlip()
        camFlipButton.setOnClickListener {
            camFlip = (camFlip + 1) % FLIP_NAMES.size
            prefs.edit().putInt("cam_flip", camFlip).apply()
            applyPreviewFlip()
            pendingFlipReset = true
            selectNote = "画面已改为：${FLIP_NAMES[camFlip]}。方向变了，请重新标定"
        }
        selectButton = findViewById(R.id.cvSelectButton)
        soundSelButton = findViewById(R.id.cvSoundSelButton)
        selectButton.setOnClickListener { pendingSelect = true }
        soundSelButton.setOnClickListener {
            prefs.edit().putBoolean("sound_select", !savedSoundSelect()).apply()
            refreshFusionButtons(); pendingConfig = true
        }
        backButton = findViewById(R.id.cvBackButton)
        backButton.setOnClickListener { finish() }
        Remote.cv = remotePanel

        engineButton.text = "引擎：" + savedEngine()
        modelButton.text = "模型：" + savedModel()
        refreshFusionButtons()
        engineButton.setOnClickListener {
            val all = YoloxDetector.ENGINES
            val next = all[(all.indexOf(savedEngine()) + 1) % all.size]
            prefs.edit().putString("engine", next).apply()
            engineButton.text = "切换到 $next…"
            requestReload()
        }
        modelButton.setOnClickListener {
            val all = YoloxDetector.MODELS.keys.toList()
            val next = all[(all.indexOf(savedModel()) + 1) % all.size]
            prefs.edit().putString("model", next).apply()
            modelButton.text = "切换到 $next…"
            requestReload()
        }
        strategyButton.setOnClickListener {
            prefs.edit().putString("strategy", if (savedStrategy() == "score") "simple" else "score").apply()
            refreshFusionButtons(); pendingConfig = true
        }
        tolButton.setOnClickListener {
            val i = TOLERANCES.indexOf(savedTol())
            prefs.edit().putFloat("tol", TOLERANCES[(i + 1) % TOLERANCES.size].toFloat()).apply()
            refreshFusionButtons(); pendingConfig = true
        }
        calibButton.setOnClickListener {
            calibButton.isEnabled = false
            calibButton.text = "标定中…"
            pendingCalib = true
        }
        logButton.setOnClickListener {
            pendingLog = logger == null
            logButton.isEnabled = false
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startDetector()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    // ---- settings ----

    /** Default XNNPACK: fastest on the Honor 50 in the 2026-11-22 engine test. */
    private fun savedEngine(): String =
        prefs.getString("engine", null)?.takeIf { it in YoloxDetector.ENGINES } ?: "XNNPACK"

    private fun savedModel(): String =
        prefs.getString("model", null)?.takeIf { it in YoloxDetector.MODELS } ?: "Nano"

    private fun savedStrategy(): String = prefs.getString("strategy", "score")!!
    private fun savedTol(): Double = prefs.getFloat("tol", 20f).toDouble()

    private fun savedSoundSelect(): Boolean = prefs.getBoolean("sound_select", true)

    private fun fusionConfig() = JSONObject().put("strategy", savedStrategy()).put("tol_deg", savedTol())
        .put("sound_select", savedSoundSelect())

    private fun refreshFusionButtons() {
        soundSelButton.text = if (savedSoundSelect()) "声音选人：开" else "声音选人：关"
        strategyButton.text = if (savedStrategy() == "score") "策略：打分" else "策略：简单"
        tolButton.text = String.format(Locale.US, "容差 ±%.0f°", savedTol())
        calibButton.text = if (prefs.getBoolean("calib_ok", false)) "重新标定" else "标定（10 s）"
    }

    private fun requestReload() {
        engineButton.isEnabled = false
        modelButton.isEnabled = false
        pendingReload = true
    }

    // ---- setup ----

    private fun startDetector() {
        statsText.text = "加载 YOLOX-${savedModel()} 和融合模块…"
        executor.execute {
            loadDetector()
            loadFusion()
            if (detector != null) runOnUiThread { bindCamera() }
        }
    }

    private fun loadFusion() {
        try {
            val f = FusionBridge(this)
            f.init(fusionConfig())
            if (prefs.getBoolean("calib_ok", false)) {
                f.setCalibration(prefs.getFloat("calib_offset", 0f).toDouble(), prefs.getBoolean("calib_mirror", false))
            }
            fusion = f
            lastDoaNs = SystemClock.elapsedRealtimeNanos() - 3_000_000_000L
        } catch (e: Throwable) {
            runOnUiThread { statsText.append("\n融合模块加载失败：${e.message}") }
        }
    }

    /** Runs on the analyzer thread, so no frame is using the old session while it is replaced. */
    private fun loadDetector() {
        val engine = savedEngine()
        val model = savedModel()
        detector?.close(); detector = null
        var note = ""
        val d = try {
            YoloxDetector(this, engine, model)
        } catch (e: Throwable) {
            note = "$engine 加载失败（${e.message}），改用 CPU"
            try { YoloxDetector(this, "CPU", model) } catch (e2: Throwable) {
                runOnUiThread { statsText.text = "模型加载失败：${e2.message}" }
                return
            }
        }
        detector = d
        tracker.reset()
        emaTotal = 0.0; emaStep.clear(); engineFrames = 0; emaFps = 0.0; lastFrameNs = 0L
        val msg = String.format(Locale.US, "YOLOX-%s（阈值 %.1f）· %s 加载 %.0f ms", d.model, d.threshold, d.engine, d.loadMs) +
            if (note.isEmpty()) "" else "\n$note"
        runOnUiThread {
            engineButton.text = "引擎：" + d.engine
            modelButton.text = "模型：" + d.model
            engineButton.isEnabled = true
            modelButton.isEnabled = true
            statsText.text = msg
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val aspect = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                val preview = Preview.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
                    .build()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect)
                        .setResolutionStrategy(ResolutionStrategy(Size(640, 360),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor, ::analyze)
                provider.unbindAll()
                val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                // Horizontal FOV from the lens/sensor data (sensor long side = landscape width). Not calibrated.
                val info = Camera2CameraInfo.from(camera.cameraInfo)
                val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val sensor = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                if (focal != null && focal > 0f && sensor != null) {
                    hfovDeg = Math.toDegrees(2 * atan(maxOf(sensor.width, sensor.height) / (2.0 * focal)))
                    hfovSource = "镜头参数"
                }
            } catch (e: Exception) {
                statsText.text = "相机启动失败：${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---- per frame (analyzer thread) ----

    private fun analyze(image: ImageProxy) {
        val tNs = SystemClock.elapsedRealtimeNanos()
        try {
            applyLogToggle()
            if (pendingReload) { pendingReload = false; loadDetector(); return }
            val det = detector ?: return
            if (pendingFlipReset) { pendingFlipReset = false; tracker.reset() }  // boxes jump when the flip changes
            var bmp = image.toBitmap()
            val rot = image.imageInfo.rotationDegrees
            val flip = camFlip
            if (rot != 0 || flip != FLIP_NONE) {
                // Sensor rotation first, then the user's mounting correction (same transform as the preview).
                val m = Matrix().apply {
                    postRotate(rot.toFloat())
                    when (flip) {
                        FLIP_ROT180 -> postRotate(180f)
                        FLIP_MIRROR -> postScale(-1f, 1f)
                    }
                }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            val convertMs = (SystemClock.elapsedRealtimeNanos() - tNs) / 1e6
            val dets = det.detect(bmp)
            val tTrack = SystemClock.elapsedRealtimeNanos()
            val tracks = tracker.update(dets)
            val bearings = tracks.map { bearingDeg(it.box.cx, bmp.width, hfovDeg) }
            val tApp = SystemClock.elapsedRealtimeNanos()
            // Stage D: colour descriptor + "clean" (fully in view, not occluded) per track, for re-ID in fusion.py.
            val apps = tracks.map { Appearance.describe(bmp, it.box) }
            val cleans = tracks.map { Appearance.isClean(it.box, dets, bmp.width, bmp.height) }
            val tFusion = SystemClock.elapsedRealtimeNanos()
            val trackMs = (tApp - tTrack) / 1e6
            val appMs = (tFusion - tApp) / 1e6

            // Frame time for fusion: the camera sensor timestamp when it is on the elapsedRealtime clock
            // (checked on the Honor 50: ~100 ms before analyzer entry), else analyzer entry time.
            val sensorTs = image.imageInfo.timestamp
            val tFrameNs = if (tNs - sensorTs in 0L..1_000_000_000L) sensorTs else tNs
            val state = mapOf<String, Any>("model" to det.model, "threshold" to det.threshold.toDouble(),
                "engine" to det.engine, "capture_running" to AppState.captureRunning,
                "rx4_running" to AppState.rx4Running)
            val partialTiming = linkedMapOf("convert" to convertMs, "pre" to det.lastPreMs, "run" to det.lastRunMs,
                "post" to det.lastPostMs, "track" to trackMs, "app" to appMs)
            // The frame line goes first: replay reads frame -> doa lines -> fusion line, the order used here.
            logger?.frame(tNs, sensorTs, frameId, dets.size, tracks, bearings, (tFusion - tNs) / 1e6, partialTiming, state,
                apps, cleans)

            var selectId: Int? = null
            if (pendingSelect) {
                pendingSelect = false
                selectId = pickCentre(tracks, bearings, bmp.width)
                selectNote = if (selectId == null) "中间线上没有人：让目标站到画面中间再按" else "已手动选中 #$selectId（声音不会再换人）"
            }
            val fz = runFusion(tNs, tFrameNs, tracks.map { it.id }, bearings, apps, cleans, selectId)
            val fusionMs = (SystemClock.elapsedRealtimeNanos() - tFusion) / 1e6
            val totalMs = (SystemClock.elapsedRealtimeNanos() - tNs) / 1e6
            val timing = LinkedHashMap(partialTiming).apply { put("fusion", fusionMs) }
            frameId++
            engineFrames++
            // Skip the first frames after an engine switch (warm-up) in the on-screen averages.
            if (engineFrames > 3) for ((k, v) in timing) emaStep[k] = emaStep[k]?.let { 0.9 * it + 0.1 * v } ?: v

            val target = fz?.optIntOrNull("target")
            val candidate = fz?.optIntOrNull("candidate")
            val items = tracks.mapIndexed { i, t ->
                val role = when (t.id) {
                    target -> DetectionOverlay.ROLE_TARGET
                    candidate -> DetectionOverlay.ROLE_CANDIDATE
                    else -> DetectionOverlay.ROLE_NONE
                }
                // Appearance similarity to the learned target (stage D); "*" = box not clean (edge/occluded).
                val sim = fz?.optJSONObject("app_sim")?.optDoubleOrNull(t.id.toString())
                val note = if (sim == null) "" else String.format(Locale.US, "外观%.2f%s", sim, if (cleans[i]) "" else "*")
                DetectionOverlay.Item(t.id, t.box.x1, t.box.y1, t.box.x2, t.box.y2, t.box.score, bearings[i], role, note)
            }
            val w = bmp.width; val h = bmp.height
            val overlayFusion = fz?.let { overlayState(it, w) }
            overlay.post { overlay.update(w, h, items, overlayFusion) }
            LiveStream.offer(bmp, items, overlayFusion)  // no-op unless a browser is watching

            if (engineFrames > 3) emaTotal = if (emaTotal == 0.0) totalMs else 0.9 * emaTotal + 0.1 * totalMs
            if (lastFrameNs != 0L) {
                val fps = 1e9 / (tNs - lastFrameNs)
                emaFps = if (emaFps == 0.0) fps else 0.9 * emaFps + 0.1 * fps
            }
            lastFrameNs = tNs
            if (tNs - lastStatsNs > 500_000_000L) {
                lastStatsNs = tNs
                updateStats(det, w, h, tracks.size, dets.size, fz, tNs)
            }
        } catch (e: Throwable) {
            runOnUiThread { statsText.text = "检测出错：${e.message}" }
        } finally {
            image.close()
        }
    }

    /** Feed new DOA + this frame to fusion.py; handle config / calibration requests. Returns the fusion output. */
    /**
     * The person on the image centre line: a box that spans the centre (the tallest = nearest if several),
     * else the track within 8 deg of the centre. Null if none.
     */
    private fun pickCentre(tracks: List<org.ee475.tagalong.cv.Track>, bearings: List<Double>, w: Int): Int? {
        val cx = w / 2f
        tracks.filter { it.box.x1 <= cx && cx <= it.box.x2 }.maxByOrNull { it.box.h }?.let { return it.id }
        val i = bearings.indices.minByOrNull { abs(bearings[it]) } ?: return null
        return if (abs(bearings[i]) <= 8.0) tracks[i].id else null
    }

    private var selectNote = ""

    private fun runFusion(tNs: Long, tFrameNs: Long, ids: List<Int>, bearings: List<Double>,
                          apps: List<DoubleArray?>, cleans: List<Boolean>, selectId: Int?): JSONObject? {
        val f = fusion ?: return null
        val log = logger
        if (pendingConfig) {
            pendingConfig = false
            val cfg = f.setConfig(fusionConfig())
            log?.record("config", tNs, JSONObject().put("config", cfg))
        }
        for (d in DoaHub.since(lastDoaNs)) {
            f.doa(d.tNs / 1e9, d.valid, d.angleDeg, d.confidence)
            log?.doa(d.tNs, d.valid, d.angleDeg, d.confidence, d.reason)
            lastDoaNs = d.tNs
        }
        val tFrame = tFrameNs / 1e9
        if (pendingCalib) {
            pendingCalib = false
            f.calibStart(tFrame)
            calibEndNs = tNs + CALIB_NS
            calibNote = "标定中：拿信标的人单独在画面里，慢慢左右走动…"
            log?.record("calib", tNs, JSONObject().put("action", "start").put("t", tFrame))
        }
        val arr = JSONArray()
        ids.forEachIndexed { i, id ->
            arr.put(JSONObject().put("track_id", id).put("bearing_deg", bearings[i])
                .put("app", CvLogger.appJson(apps[i])).put("clean", cleans[i]))
        }
        if (selectId != null) log?.record("select", tNs, JSONObject().put("t", tFrame).put("track_id", selectId))
        val out = f.frame(tFrame, arr, selectId)
        log?.record("fusion", tNs, JSONObject(out.toString()))
        if (calibEndNs != 0L && tNs >= calibEndNs) {
            calibEndNs = 0L
            val res = f.calibFinish(tFrame)
            log?.record("calib", tNs, JSONObject().put("action", "finish").put("t", tFrame).put("result", res))
            calibNote = if (res.optBoolean("ok")) {
                prefs.edit().putBoolean("calib_ok", true)
                    .putFloat("calib_offset", res.getDouble("offset_deg").toFloat())
                    .putBoolean("calib_mirror", res.getBoolean("mirror")).apply()
                String.format(Locale.US, "标定完成：偏差 %.1f°%s，%d 对，残差中位 %.1f°（90%% %.1f°）%s",
                    res.getDouble("offset_deg"), if (res.getBoolean("mirror")) "，镜像" else "", res.getInt("pairs"),
                    res.getDouble("resid_med_deg"), res.getDouble("resid_p90_deg"),
                    if (res.getBoolean("direction_checked")) "" else "\n方向没检查（走动范围 < 15°），沿用之前的镜像设置")
            } else {
                "标定失败：${res.optString("why")}（${res.optInt("pairs")} 对）"
            }
            runOnUiThread { calibButton.isEnabled = true; refreshFusionButtons() }
        }
        return out
    }

    private fun overlayState(fz: JSONObject, imageW: Int): DetectionOverlay.Fusion {
        val sound = fz.optDoubleOrNull("doa_cam_med")
        var soundX: Float? = null
        var side = 0
        if (sound != null) {
            if (abs(sound) < hfovDeg / 2 - 0.5) {
                val fx = (imageW / 2.0) / tan(Math.toRadians(hfovDeg / 2))
                soundX = (imageW / 2.0 + fx * tan(Math.toRadians(sound))).toFloat()
            } else side = if (sound > 0) 1 else -1
        }
        val steer = fz.optDoubleOrNull("steer_deg")
        val target = fz.optIntOrNull("target")
        val steerText = when {
            steer == null -> "转向 —（没有声音）"
            else -> String.format(Locale.US, "转向 %+.0f°  %s", steer, when (fz.optString("steer_src")) {
                "target" -> "跟目标 #$target"
                "target_hold" -> "目标暂时不见 #$target"
                "memory" -> "目标离开，朝最后位置（找回中）"
                else -> "跟声音"
            })
        }
        val active = fz.optString("active")
        val other = if (active == "score") "simple" else "score"
        val stateText = if (!AppState.rx4Running) "声音未运行：回主界面点开始，并勾选 RX4" else
            "${strategyName(active)} ${lockText(fz.optJSONObject(active))} | ${strategyName(other)} ${lockText(fz.optJSONObject(other))}" +
                (if (fz.optBoolean("calibrated")) "" else " | 未标定")
        return DetectionOverlay.Fusion(sound, soundX, side, steer, steerText, stateText)
    }

    /** Re-ID numbers of the active strategy: own similarity vs. the threshold raised by nearby people. */
    private fun appNote(fz: JSONObject?): String {
        val a = fz?.optJSONObject(fz.optString("active"))?.optJSONObject("app") ?: return ""
        val self = if (a.isNull("self_med")) "-" else String.format(Locale.US, "%.2f", a.getDouble("self_med"))
        return String.format(Locale.US, "\n外观：自身 %s · 旁人最高 %.2f · 找回阈值 %.2f%s", self, a.optDouble("other_hi"),
            a.optDouble("thr"), if (a.optBoolean("ambiguous")) "  ⚠ 衣服颜色太像，找回不可靠" else "")
    }

    private fun strategyName(s: String) = if (s == "score") "打分版" else "简单版"

    private fun lockText(o: JSONObject?): String {
        if (o == null) return "-"
        return when (o.optString("state")) {
            "locked" -> (if (o.optBoolean("pinned")) "手选 " else "") + "锁定 #${o.optInt("target")}" + (if (o.optInt("tmpl_n") > 0) "（外观 ${o.optInt("tmpl_n")}）" else "（外观未学）")
            "candidate" -> "候选 #${o.optInt("candidate")}"
            "recovering" -> {
                val r = o.optJSONObject("reid")
                if (r == null) "找回中" else String.format(Locale.US, "找回 #%d 中 %.0f s%s", r.optInt("lost_id"), r.optDouble("since_s"),
                    if (r.isNull("best_id")) "" else String.format(Locale.US, "，最像 #%d %.2f", r.optInt("best_id"), r.optDouble("best_sim")))
            }
            else -> "搜索中"
        }
    }

    private fun updateStats(det: YoloxDetector, w: Int, h: Int, nTracks: Int, nDets: Int, fz: JSONObject?, tNs: Long) {
        val log = logger
        val steps = if (emaStep.isEmpty()) "预热中…" else
            emaStep.entries.joinToString(" ") { (k, v) -> String.format(Locale.US, "%s %.0f", STEP_NAMES[k] ?: k, v) }
        val rx4 = when {
            AppState.rx4Running -> "RX4 运行中"
            AppState.captureRunning -> "只收包（没开 RX4）"
            else -> "声音采集已停"
        }
        val calib = if (prefs.getBoolean("calib_ok", false)) String.format(Locale.US, "标定 偏差 %.1f°%s",
            prefs.getFloat("calib_offset", 0f), if (prefs.getBoolean("calib_mirror", false)) " 镜像" else "") else "未标定"
        val calibLeft = if (calibEndNs != 0L) String.format(Locale.US, "（还剩 %.0f s）", (calibEndNs - tNs) / 1e9) else ""
        val sound = fz?.let { String.format(Locale.US, "声音 1 s 内有效 %d 个", it.optInt("doa_n")) } ?: "融合未加载"
        val text = String.format(Locale.US,
            "YOLOX-%s · %s · %.1f fps · 每帧 %.0f ms\n%s ms\n%dx%d · HFOV %.1f°（%s）· %s\n人数 %d（检测 %d）· %s · %s%s",
            det.model, det.engine, emaFps, emaTotal, steps, w, h, hfovDeg, hfovSource, rx4, nTracks, nDets, sound, calib,
            if (log != null) "\n记录中 ${log.frames} 帧 → ${log.file.name}" else "") +
            (if (calibNote.isNotEmpty()) "\n$calibNote$calibLeft" else "") +
            (if (selectNote.isNotEmpty()) "\n$selectNote" else "") +
            appNote(fz)
        runOnUiThread { statsText.text = text }
    }

    /** Open/close the log on the analyzer thread so writes never race with close(). */
    private fun applyLogToggle() {
        val want = pendingLog ?: return
        pendingLog = null
        if (want && logger == null) {
            val dir = File(getExternalFilesDir(null) ?: filesDir, "cv-logs").apply { mkdirs() }
            val name = "cv-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jsonl"
            val header = JSONObject()
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("model", "YOLOX official ONNX, 416, nms 0.45; Tiny thr 0.3, Nano thr 0.5 (per-frame 'model')")
                .put("model_at_start", detector?.model ?: "?")
                .put("engine_at_start", detector?.engine ?: "?")
                .put("timing", "ms: convert = toBitmap+rotate, pre = letterbox+CHW, run = ORT, post = decode+NMS, track")
                .put("tracker", "greedy IoU>=0.3 + centre<0.5h, confirm 3 hits, drop after 10 misses")
                .put("hfov_deg", hfovDeg).put("hfov_source", hfovSource).put("hfov_calibrated", false)
                .put("bearing", "0 = image centre, + = right (clockwise), pinhole")
                .put("camera_flip", FLIP_NAMES[camFlip])  // applied to the analysed frame before detection
                .put("clock", "t_ns = SystemClock.elapsedRealtimeNanos() at analyzer entry; doa t_ns = RX4 result time")
                .put("records", "frame -> doa* -> fusion per camera frame; calib/config when they happen")
                // Full config (incl. re-ID thresholds) so later default changes don't alter replay of this log.
                .put("fusion_config", try { fusion?.setConfig(fusionConfig()) } catch (_: Throwable) { null } ?: fusionConfig())
                .put("appearance", "stage D: per track 'app' = upper+lower body colour hist (8 hue x 3 sat + 3 grey) x 2, " +
                    "central half width, rounded 3 dp; 'clean' = in view (2% margin) and <15% covered")
                .put("sound_flip", AppState.soundFlip)  // doa angles below are already mirrored if true
                // Lock/template/memory already in effect when recording starts, so the laptop replay is exact.
                .put("fusion_state", try { fusion?.snapshot() } catch (_: Throwable) { null } ?: JSONObject.NULL)
                .put("calibration", JSONObject().put("ok", prefs.getBoolean("calib_ok", false))
                    .put("offset_deg", prefs.getFloat("calib_offset", 0f).toDouble())
                    .put("mirror", prefs.getBoolean("calib_mirror", false)))
            logger = CvLogger(File(dir, name), header)
            tracker.reset()
            runOnUiThread { logButton.text = "停止记录"; logButton.isEnabled = true }
        } else if (!want && logger != null) {
            val l = logger!!
            logger = null
            l.close()
            runOnUiThread {
                logButton.text = "记录日志"; logButton.isEnabled = true
                statsText.append("\n已保存 cv-logs/${l.file.name}（${l.frames} 帧）")
            }
        } else {
            runOnUiThread { logButton.isEnabled = true }
        }
    }

    override fun onDestroy() {
        if (Remote.cv === remotePanel) Remote.cv = null
        super.onDestroy()
        executor.execute {
            logger?.close(); logger = null
            detector?.close(); detector = null
        }
        executor.shutdown()
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? = if (has(key) && !isNull(key)) getDouble(key) else null
    private fun JSONObject.optIntOrNull(key: String): Int? = if (has(key) && !isNull(key)) getInt(key) else null

    companion object {
        /** Used only if the camera does not report focal length / sensor size. */
        private const val DEFAULT_HFOV = 70.0
        private const val CALIB_NS = 10_000_000_000L
        private val TOLERANCES = listOf(10.0, 15.0, 20.0, 25.0, 30.0)
        private const val FLIP_NONE = 0
        private const val FLIP_ROT180 = 1
        private const val FLIP_MIRROR = 2
        private val FLIP_NAMES = listOf("正常", "旋转 180°", "左右镜像")
        private val STEP_NAMES = mapOf("convert" to "取图", "pre" to "预处理", "run" to "推理", "post" to "后处理",
            "track" to "跟踪", "app" to "外观", "fusion" to "融合")
    }
}
