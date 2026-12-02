package org.ee475.tagalong

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import android.widget.EditText
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.ee475.tagalong.dsp.Rx4Result
import org.ee475.tagalong.net.FileServer
import org.ee475.tagalong.net.Remote
import org.json.JSONArray
import org.json.JSONObject
import org.ee475.tagalong.net.Updater
import org.ee475.tagalong.ui.RadarView
import java.util.Locale

class MainActivity : AppCompatActivity(), CaptureWorker.Listener {
    private lateinit var statusText: TextView
    private lateinit var resultText: TextView
    private lateinit var statsText: TextView
    private lateinit var trialText: TextView
    private lateinit var logText: TextView
    private lateinit var radar: RadarView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var trialButton: Button
    private lateinit var trialStopButton: Button
    private lateinit var dspCheck: CheckBox

    private var worker: CaptureWorker? = null
    private var fileServer: FileServer? = null
    private val logLines = ArrayDeque<String>()
    private var permissionPending = false

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) permissionPending = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        statusText = findViewById(R.id.statusText)
        resultText = findViewById(R.id.resultText)
        statsText = findViewById(R.id.statsText)
        trialText = findViewById(R.id.trialText)
        logText = findViewById(R.id.logText)
        radar = findViewById(R.id.radar)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        trialButton = findViewById(R.id.trialButton)
        trialStopButton = findViewById(R.id.trialStopButton)
        dspCheck = findViewById(R.id.dspCheck)

        ContextCompat.registerReceiver(this, permissionReceiver, IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED)

        startButton.setOnClickListener { startCapture() }
        stopButton.setOnClickListener { stopCapture() }
        trialButton.setOnClickListener { worker?.requestTrial(60.0) }
        trialStopButton.setOnClickListener { worker?.requestTrialStop() }
        findViewById<Button>(R.id.serverButton).setOnClickListener { toggleServer(it as Button) }
        findViewById<Button>(R.id.cvButton).setOnClickListener { startActivity(Intent(this, CvActivity::class.java)) }
        findViewById<Button>(R.id.importButton).setOnClickListener { importPicker.launch(arrayOf("video/*")) }
        dspCheck.setOnCheckedChangeListener { _, checked ->
            worker?.dspEnabled = checked
            AppState.rx4Running = worker != null && checked
            trialButton.isEnabled = worker != null && checked
        }
        flipCheck = findViewById(R.id.flipCheck)
        val soundPrefs = getSharedPreferences("sound", MODE_PRIVATE)
        flipCheck.isChecked = soundPrefs.getBoolean("flip", false)
        AppState.soundFlip = flipCheck.isChecked
        flipCheck.setOnCheckedChangeListener { _, checked ->
            AppState.soundFlip = checked
            soundPrefs.edit().putBoolean("flip", checked).apply()
            onLog(if (checked) "声音方向：已翻转（a → 360−a），建议重新标定" else "声音方向：不翻转，建议重新标定")
        }
        setupUpdater()
        setupBeacon()
        setupCart()
        Remote.main = remotePanel
    }

    // ---- M1 cart test (phone -> Pico v0.8-DRIVE -> UART -> cart), same moves as test_drive.py ----

    private val cartTicker = object : Runnable {
        override fun run() {
            val on = worker != null
            for (id in intArrayOf(R.id.cartFbButton, R.id.cartLeftButton, R.id.cartRightButton)) findViewById<Button>(id).isEnabled = on
            findViewById<TextView>(R.id.cartText).text = CartDrive.status + "  ·  已发送 DRIVE ${CartDrive.sent} 次" +
                if (on) "" else "\n（先点开始采集：命令经过 Pico 转发）"
            statusText.postDelayed(this, 300)
        }
    }

    private fun setupCart() {
        findViewById<Button>(R.id.cartFbButton).setOnClickListener { cartTest("fb") }
        findViewById<Button>(R.id.cartLeftButton).setOnClickListener { cartTest("left") }
        findViewById<Button>(R.id.cartRightButton).setOnClickListener { cartTest("right") }
        findViewById<Button>(R.id.cartStopButton).setOnClickListener { CartDrive.stop("按了 STOP") }
        statusText.post(cartTicker)
    }

    /** w > 0 turns LEFT (cart firmware convention). Speeds are the teammate's safe defaults. */
    private fun cartTest(which: String): String {
        if (worker == null) return "先开始采集（Pico 要连上）"
        val steps = when (which) {
            "fb" -> listOf(Triple(0f, 0f, 1.0), Triple(0.10f, 0f, 2.0), Triple(0f, 0f, 1.0), Triple(-0.10f, 0f, 2.0), Triple(0f, 0f, 1.0))
            "left" -> listOf(Triple(0f, 0f, 0.5), Triple(0f, 0.5f, 1.5), Triple(0f, 0f, 0.5))
            "right" -> listOf(Triple(0f, 0f, 0.5), Triple(0f, -0.5f, 1.5), Triple(0f, 0f, 0.5))
            else -> return "未知测试"
        }
        CartDrive.runSequence(mapOf("fb" to "前进/后退", "left" to "左转", "right" to "右转")[which]!!, steps)
        return "小车测试开始：$which"
    }

    // ---- Beacon mode (this phone is carried by the followed person) ----

    private lateinit var beaconButton: Button
    private val beaconTicker = object : Runnable {
        override fun run() {
            refreshBeacon()
            statusText.postDelayed(this, 1000)
        }
    }

    private fun setupBeacon() {
        beaconButton = findViewById(R.id.beaconButton)
        beaconButton.setOnClickListener { toggleBeacon() }
        statusText.post(beaconTicker)
    }

    private fun refreshBeacon() {
        beaconButton.text = if (BeaconService.playing) "停止信标" else "信标模式：播放间隙测试声 18–22 kHz"
        if (BeaconService.playing || BeaconService.status != "信标没在播放") {
            findViewById<TextView>(R.id.beaconText).text = BeaconService.status
        }
    }

    private fun toggleBeacon(): String {
        if (BeaconService.playing) {
            BeaconService.stop(this)
            return "信标已停止"
        }
        // The receiving phone (Pico + RX4) must never emit sound.
        if (worker != null) {
            val msg = "这台手机正在接收声音（已开始采集），不能同时当信标。先停止采集，或用另一台手机播放"
            findViewById<TextView>(R.id.beaconText).text = msg
            return msg
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)  // only for the stop button in the notification
        }
        BeaconService.start(this)
        return "信标开始播放"
    }

    private lateinit var flipCheck: CheckBox

    /** Wi-Fi page remote control (the phone sits at the camera position). Wi-Fi itself can't be switched off remotely. */
    private val remotePanel = object : Remote.Panel {
        override fun status(): JSONObject {
            val list = JSONArray()
            fun add(id: String, label: String, enabled: Boolean, on: Boolean = false) =
                list.put(JSONObject().put("id", id).put("label", label).put("enabled", enabled).put("on", on))
            add("start", "开始采集", startButton.isEnabled)
            add("stop", "停止采集", stopButton.isEnabled)
            add("rx4", if (dspCheck.isChecked) "RX4：开" else "RX4：关", dspCheck.isEnabled, dspCheck.isChecked)
            add("flip", if (flipCheck.isChecked) "声音翻转：开" else "声音翻转：关", true, flipCheck.isChecked)
            add("trial", "录制 60 s 试验", trialButton.isEnabled)
            add("trial_stop", "结束录制", trialStopButton.isEnabled)
            add("cv", "打开相机界面", Remote.cv == null)
            add("cart_fb", "小车：前进/后退", worker != null)
            add("cart_left", "小车：左转", worker != null)
            add("cart_right", "小车：右转", worker != null)
            add("cart_stop", "小车 STOP", true)
            add("beacon", if (BeaconService.playing) "停止信标" else "信标：播放", worker == null || BeaconService.playing,
                BeaconService.playing)
            return JSONObject().put("buttons", list)
                .put("status", statusText.text.toString()).put("result", resultText.text.toString())
                .put("stats", statsText.text.toString()).put("trial", trialText.text.toString())
                .put("log", logText.text.toString())
                .put("compass", compassJson())
        }

        /** Last 6 s of RX4 results (after the flip) + where the camera looks, for the web compass. */
        private fun compassJson(): JSONObject {
            val now = SystemClock.elapsedRealtimeNanos()
            val doa = JSONArray()
            for (d in DoaHub.since(now - 6_000_000_000L)) {
                doa.put(JSONObject().put("age", (now - d.tNs) / 1e9).put("valid", d.valid)
                    .put("angle", d.angleDeg ?: JSONObject.NULL).put("conf", d.confidence ?: JSONObject.NULL)
                    .put("reason", d.reason))
            }
            val cv = getSharedPreferences("cv", MODE_PRIVATE)
            val calib = cv.getBoolean("calib_ok", false)
            // fusion: cam = s*raw - offset (s = -1 if mirror)  =>  camera centre (cam 0) is at raw = s*offset
            val s = if (cv.getBoolean("calib_mirror", false)) -1.0 else 1.0
            return JSONObject().put("doa", doa).put("flip", AppState.soundFlip).put("calibrated", calib)
                .put("camera_center", if (calib) s * cv.getFloat("calib_offset", 0f) else JSONObject.NULL)
                .put("camera_mirror", calib && s < 0)
                .put("hfov", 73.2)
        }

        override fun command(cmd: String): String? {
            val b = when (cmd) {
                "start" -> startButton
                "stop" -> stopButton
                "trial" -> trialButton
                "trial_stop" -> trialStopButton
                "rx4" -> { dspCheck.toggle(); return if (dspCheck.isChecked) "RX4 已打开" else "RX4 已关闭" }
                "beacon" -> return toggleBeacon()
                "cart_fb" -> return cartTest("fb")
                "cart_left" -> return cartTest("left")
                "cart_right" -> return cartTest("right")
                "cart_stop" -> { CartDrive.stop("网页 STOP"); return "小车已停止" }
                "flip" -> { flipCheck.toggle(); return if (flipCheck.isChecked) "声音方向已翻转，建议重新标定" else "声音方向不翻转，建议重新标定" }
                "cv" -> {
                    if (Remote.cv != null) return "相机界面已经开着"
                    startActivity(Intent(this@MainActivity, CvActivity::class.java))
                    return "正在打开相机界面…"
                }
                else -> return null
            }
            if (!b.isEnabled) return "暂时不能按：${b.text}"
            b.performClick()
            return "已按：${b.text}"
        }
    }

    // ---- In-app OTA from the laptop ----

    private val installReceiver = Updater.StatusReceiver { msg -> runOnUiThread { updateText.text = msg } }
    private lateinit var updateText: TextView

    private fun setupUpdater() {
        updateText = findViewById(R.id.updateText)
        val urlField = findViewById<EditText>(R.id.updateUrl)
        val prefs = getSharedPreferences("ota", MODE_PRIVATE)
        urlField.setText(prefs.getString("base", DEFAULT_UPDATE_BASE))
        updateText.text = "当前版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        ContextCompat.registerReceiver(this, installReceiver, IntentFilter(Updater.ACTION_INSTALL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        findViewById<Button>(R.id.updateButton).setOnClickListener {
            val base = urlField.text.toString().trim()
            prefs.edit().putString("base", base).apply()
            if (!packageManager.canRequestPackageInstalls()) {
                updateText.text = "第一次需要允许本 App 安装更新：打开设置后，开启\"允许安装应用\"，再回来点检查更新"
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return@setOnClickListener
            }
            updateText.text = "检查中…"
            Thread {
                try {
                    val release = Updater.fetchRelease(base)
                    if (release.versionCode <= BuildConfig.VERSION_CODE) {
                        runOnUiThread { updateText.text = "已是最新：${BuildConfig.VERSION_NAME}" }
                        return@Thread
                    }
                    runOnUiThread { updateText.text = "下载 ${release.versionName}…" }
                    Updater.downloadAndInstall(this, release) { pct ->
                        runOnUiThread { updateText.text = "下载 ${release.versionName}：$pct%" }
                    }
                } catch (e: Exception) {
                    runOnUiThread { updateText.text = "更新失败：${e.message}" }
                }
            }.start()
        }
    }

    private fun startCapture() {
        if (worker != null) return
        if (BeaconService.playing) {  // the receiver must not emit sound: it would hear its own beacon
            onLog("这台手机正在播放信标，不能同时接收。先点\"停止信标\"")
            return
        }
        val w = CaptureWorker(this, this)
        w.dspEnabled = dspCheck.isChecked
        worker = w
        AppState.captureRunning = true
        AppState.rx4Running = dspCheck.isChecked
        w.start()
        startButton.isEnabled = false
        stopButton.isEnabled = true
        trialButton.isEnabled = dspCheck.isChecked
        trialStopButton.isEnabled = true
    }

    private fun stopCapture() {
        val old = worker ?: return
        old.shutdown()
        worker = null
        AppState.captureRunning = false
        AppState.rx4Running = false
        // Re-enable Start only after the old thread has released the USB port.
        startButton.isEnabled = false
        Thread {
            old.join(5000)
            runOnUiThread { startButton.isEnabled = true }
        }.start()
        stopButton.isEnabled = false
        trialButton.isEnabled = false
        trialStopButton.isEnabled = false
    }

    private fun toggleServer(button: Button) {
        val text = findViewById<TextView>(R.id.serverText)
        val running = fileServer
        if (running != null) {
            running.stop(); fileServer = null
            button.text = "开启 Wi-Fi 传输"; text.text = ""
            return
        }
        val root = getExternalFilesDir(null) ?: filesDir
        val server = FileServer(root)
        try {
            server.start()
        } catch (e: Exception) {
            text.text = "启动失败：${e.message}"
            return
        }
        fileServer = server
        button.text = "关闭 Wi-Fi 传输"
        val urls = server.urls()
        server.onUploaded = { f -> onLog("收到上传：uploads/${f.name}（${"%.1f".format(f.length() / 1048576.0)} MB）") }
        text.text = if (urls.isEmpty()) "没有找到 Wi-Fi 地址，请先连接 Wi-Fi" else
            "在同一 Wi-Fi 的笔记本浏览器打开：\n" + urls.joinToString("\n") +
                "\n实时画面 + 遥控：地址后加 live（先打开相机界面）" +
                "\n（只能看到本 App 的文件夹；上传页面：地址后加 upload，文件存到 uploads/，不会覆盖）"
    }

    // ---- Import a video from the gallery into uploads/ (so the laptop can download it over Wi-Fi) ----

    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importVideos(uris)
    }

    private fun importVideos(uris: List<Uri>) {
        val status = findViewById<TextView>(R.id.importText)
        val button = findViewById<Button>(R.id.importButton)
        val dir = File(getExternalFilesDir(null) ?: filesDir, "uploads").apply { mkdirs() }
        button.isEnabled = false
        Thread {
            val done = ArrayList<String>()
            try {
                for ((index, uri) in uris.withIndex()) {
                    var name = "video-${System.currentTimeMillis()}.mp4"
                    var size = -1L
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            c.getString(0)?.let { n -> name = n.replace(Regex("[\\\\/:*?\"<>|]"), "_") }
                            if (!c.isNull(1)) size = c.getLong(1)
                        }
                    }
                    var dest = File(dir, name)
                    var i = 1
                    while (dest.exists()) dest = File(dir, name.substringBeforeLast('.') + "-${i++}." + name.substringAfterLast('.', "mp4"))
                    val part = File(dir, dest.name + ".part")
                    var copied = 0L
                    var lastShown = 0L
                    contentResolver.openInputStream(uri)?.use { input ->
                        part.outputStream().use { output ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                copied += n
                                if (copied - lastShown > 8L * 1024 * 1024) {
                                    lastShown = copied
                                    val pct = if (size > 0) " ${100 * copied / size}%" else ""
                                    runOnUiThread { status.text = "导入 ${index + 1}/${uris.size} ${dest.name}$pct" }
                                }
                            }
                        }
                    } ?: throw java.io.IOException("无法打开 $name")
                    if (!part.renameTo(dest)) throw java.io.IOException("保存失败 $name")
                    done.add("uploads/${dest.name}（${"%.1f".format(copied / 1048576.0)} MB）")
                }
                runOnUiThread { status.text = "已导入：\n" + done.joinToString("\n") + "\n开启 Wi-Fi 传输后在笔记本的 uploads/ 里下载" }
            } catch (e: Exception) {
                dir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
                runOnUiThread { status.text = "导入失败：${e.message}" + if (done.isEmpty()) "" else "\n已完成：" + done.joinToString("，") }
            } finally {
                runOnUiThread { button.isEnabled = true }
            }
        }.start()
    }

    override fun onDestroy() {
        CartDrive.stop("App 关闭")
        if (Remote.main === remotePanel) Remote.main = null
        fileServer?.stop()
        stopCapture()
        unregisterReceiver(permissionReceiver)
        unregisterReceiver(installReceiver)
        super.onDestroy()
    }

    // ---- CaptureWorker.Listener (called on the worker thread) ----

    override fun onStatus(text: String) = runOnUiThread { statusText.text = text }

    override fun onLog(line: String) = runOnUiThread {
        logLines.addLast(line)
        while (logLines.size > 12) logLines.removeFirst()
        logText.text = logLines.joinToString("\n")
    }

    override fun onTrial(text: String) = runOnUiThread { trialText.text = text }

    override fun onNeedPermission(device: UsbDevice) = runOnUiThread {
        if (permissionPending) return@runOnUiThread
        permissionPending = true
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, intent, flags))
    }

    override fun onUpdate(stats: String, result: Rx4Result?) = runOnUiThread {
        statsText.text = stats
        if (result == null) {
            resultText.text = "阶段0：只收包，未运行 RX4"
            return@runOnUiThread
        }
        radar.update(result.valid, result.angleDeg)
        resultText.text = if (result.valid) {
            String.format(Locale.US, "方向 %.1f°  (raw %.1f°)  confidence %.3f\n通道 %d  PNR %.1f dB  %s",
                result.angleDeg ?: 0.0, result.rawAngleDeg ?: 0.0, result.confidence ?: 0.0,
                result.codeChannels ?: 0, result.codePnrDb ?: 0.0, result.directionSource ?: result.method ?: "")
        } else {
            // A rejected window is not a 0 deg bearing.
            String.format(Locale.US, "无有效方向：%s\n通道 %s  PNR %s dB  频带 %s dBFS",
                result.reason, result.codeChannels?.toString() ?: "-",
                result.codePnrDb?.let { String.format(Locale.US, "%.1f", it) } ?: "-",
                result.bandLevelDbfs?.let { String.format(Locale.US, "%.1f", it) } ?: "-")
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "org.ee475.tagalong.USB_PERMISSION"
        private const val DEFAULT_UPDATE_BASE = "http://10.0.0.183:8000"
    }
}
