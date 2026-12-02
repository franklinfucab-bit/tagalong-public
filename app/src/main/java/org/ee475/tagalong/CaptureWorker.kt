package org.ee475.tagalong

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import org.ee475.tagalong.dsp.Rx4Bridge
import org.ee475.tagalong.dsp.Rx4Result
import org.ee475.tagalong.usb.PacketError
import org.ee475.tagalong.usb.PicoBoot
import org.ee475.tagalong.usb.PicoLink
import org.ee475.tagalong.usb.UnknownFirmwareException
import org.ee475.tagalong.usb.PicoProtocol
import org.ee475.tagalong.usb.RawPacket
import java.io.File
import java.util.Locale

/**
 * Capture loop, same order as the desktop Session.stream()/record_beacon():
 * RECORD -> validated packet -> RX4 estimate -> next RECORD. Runs on its own thread.
 * All Python calls happen on this thread.
 */
class CaptureWorker(
    context: Context,
    private val listener: Listener,
) : Thread("pico-capture") {

    interface Listener {
        fun onStatus(text: String)
        fun onLog(line: String)
        fun onNeedPermission(device: UsbDevice)
        fun onUpdate(stats: String, result: Rx4Result?)
        fun onTrial(text: String)
    }

    private val appContext = context.applicationContext
    private val usb = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val geometryFile = File(appContext.filesDir, "array_geometry.json")
    private val trialBase = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "trials")

    @Volatile var running = true
    @Volatile var profile = "coded-gap" // only beacon in use; matches BeaconLoop gap test
    @Volatile var dspEnabled = true
    @Volatile private var trialStartRequest: Double? = null
    @Volatile private var trialStopRequest = false

    private var bridge: Rx4Bridge? = null
    private var bridgeProfile: String? = null
    private val stats = Stats()

    fun requestTrial(seconds: Double) { trialStartRequest = seconds }
    fun requestTrialStop() { trialStopRequest = true }

    fun shutdown() {
        running = false
        interrupt()
    }

    override fun run() {
        ensureGeometry()
        while (running) {
            try {
                session()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                listener.onStatus("错误：${e.message}")
                listener.onLog("ERROR ${e.javaClass.simpleName}: ${e.message}")
                stats.reconnects++
                pause(2000)
            }
        }
        finishTrial("session_closed")
        listener.onStatus("已停止")
    }

    private fun pause(ms: Long) {
        try { sleep(ms) } catch (_: InterruptedException) { running = false }
    }

    /** Copy the bundled geometry once; later calibration edits the filesDir copy. */
    private fun ensureGeometry() {
        if (!geometryFile.exists()) {
            appContext.assets.open("array_geometry.json").use { input ->
                geometryFile.outputStream().use { input.copyTo(it) }
            }
        }
    }

    /** RAM firmware loads since the last good handshake; stops an endless reset loop. */
    private var firmwareLoads = 0

    private fun session() {
        val picos = usb.deviceList.values.filter { it.vendorId == PicoBoot.VID }
        if (picos.isEmpty()) {
            listener.onStatus("等待 Pico：用 OTG 线连接")
            pause(1000)
            return
        }
        if (picos.size > 1) throw IllegalStateException("检测到多个 Pico，只连接一个。")
        val device = picos[0]
        if (!usb.hasPermission(device)) {
            listener.onStatus("等待 USB 权限…")
            listener.onNeedPermission(device)
            pause(1500)
            return
        }
        when (device.productId) {
            PicoBoot.PID_BOOTSEL -> { loadRamFirmware(device); return }
            PicoBoot.PID_APP -> {}
            else -> throw IllegalStateException("未知的 Pico USB 模式 PID=0x%04x".format(device.productId))
        }
        val table = ProbeTable().apply { addProduct(PicoBoot.VID, PicoBoot.PID_APP, CdcAcmSerialDriver::class.java) }
        val driver = UsbSerialProber(table).probeDevice(device) ?: throw IllegalStateException("Pico 没有 CDC 串口")
        val connection = usb.openDevice(device) ?: throw IllegalStateException("无法打开 USB 设备")
        val port = driver.ports[0]
        port.open(connection)
        listener.onStatus("正在连接 Pico…")
        var unknownFirmware: String? = null
        PicoLink(port).use { link ->
            // Closing the link also closes the port on every path below.
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port.setDTR(true) // TinyUSB CDC output needs DTR asserted
            port.setRTS(true)
            link.start()
            val banner = try {
                PicoProtocol.handshake(link) { !running }
            } catch (e: UnknownFirmwareException) {
                unknownFirmware = e.message
                return@use
            }
            firmwareLoads = 0
            listener.onLog(banner)
            listener.onStatus("已连接：" + banner.substringBefore(';'))
            PicoProtocol.prepare(link, CENTER_HZ.getValue(profile), listener::onLog)
            var failures = 0
            // M1 cart link: sends DRIVE only while a test sequence keeps a fresh command (CartDrive).
            val cartSender = Thread({
                try {
                    while (running && !Thread.currentThread().isInterrupted) {
                        try { CartDrive.pump(link) } catch (e: Exception) { listener.onLog("DRIVE 发送失败：${e.message}") }
                        Thread.sleep(CartDrive.PUMP_PERIOD_MS)
                    }
                } catch (_: InterruptedException) {}
            }, "cart-drive").apply { isDaemon = true; start() }
            try {
                while (running) {
                    handleTrialRequests()
                    val wantProfile = profile
                    val wantDsp = dspEnabled
                    if (wantDsp && wantProfile != bridgeProfile) {
                        if (bridgeProfile != null) {
                            finishTrial("profile_changed")
                            link.write("STOP")
                            PicoProtocol.stopAndResynchronize(link, { !running })
                        }
                        initBridge(wantProfile)
                    } else if (!wantDsp && bridgeProfile != null) {
                        finishTrial("dsp_disabled")
                        bridgeProfile = null // re-init (fresh state) when RX4 is turned back on
                    }
                    try {
                        val packet = PicoProtocol.receivePacket(link, { line ->
                            if (!line.startsWith("AUDIO ")) listener.onLog(line)
                        }, { !running })
                        failures = 0
                        stats.onPacket(packet)
                        var result: Rx4Result? = null
                        if (wantDsp && bridgeProfile == wantProfile) {
                            val nowNs = SystemClock.elapsedRealtimeNanos()
                            result = bridge!!.estimate(packet, nowNs / 1e9).let { r ->
                                if (AppState.soundFlip && r.angleDeg != null) r.copy(angleDeg = AppState.mirrorAngle(r.angleDeg)) else r
                            }
                            DoaHub.push(nowNs, result)
                            stats.onResult(result)
                            if (result.trialRecording || result.trialDone) {
                                listener.onTrial(String.format(Locale.US, "录制中：%d 窗口，%d 有效，%.1f s",
                                    result.trialWindows, result.trialValid, result.trialElapsedS))
                            }
                            if (result.trialDone) finishTrial("complete")
                        }
                        listener.onUpdate(stats.render(), result)
                    } catch (e: PacketError) {
                        stats.onError(e.category)
                        listener.onLog("PACKET_ERROR ${e.category}: ${e.message}")
                        if (bridgeProfile != null) bridge?.reset()
                        val gap = Rx4Result.invalid("capture_gap")
                        DoaHub.push(SystemClock.elapsedRealtimeNanos(), gap)
                        listener.onUpdate(stats.render(), gap)
                        if (!running) break
                        if (e.category != "capture_cancelled") failures++
                        listener.onStatus("重新同步数据包（${e.category}）…")
                        val recovery = PicoProtocol.stopAndResynchronize(link, { !running })
                        listener.onLog("RECOVERY $recovery")
                        if (recovery["recovered"] != true || failures >= 3) {
                            throw IllegalStateException("数据包恢复连续失败，重新连接。")
                        }
                        stats.recoveries++
                        listener.onStatus("已连接：数据包已同步，继续采集")
                    }
                    sleep(INTER_CAPTURE_WAIT_MS)
                }
            } finally {
                cartSender.interrupt()
                try { cartSender.join(300) } catch (_: InterruptedException) {}
                CartDrive.stop("采集停止")
                try { link.write("DRIVE STOP") } catch (_: Exception) {}
                try { link.write("STOP") } catch (_: Exception) {}
            }
        }
        val other = unknownFirmware ?: return
        // Port is closed now. Same idea as the desktop launcher: replace with the RAM image.
        listener.onLog("Pico 固件不匹配：$other")
        if (firmwareLoads >= 2) {
            listener.onStatus("自动加载失败：请按住 Pico 的 BOOTSEL 键再插线")
            pause(3000)
            return
        }
        listener.onStatus("固件不匹配，软重启进入 BOOTSEL…")
        if (!PicoBoot.rebootToBootsel(usb, device)) {
            listener.onStatus("固件不支持软重启：请按住 Pico 的 BOOTSEL 键再插线")
            pause(3000)
            return
        }
        pause(1500) // wait for the BOOTSEL device to enumerate
    }

    private var ramImage: PicoBoot.Image? = null

    /** BOOTSEL device: load the bundled, hash-checked RAM firmware; flash is not touched. */
    private fun loadRamFirmware(device: UsbDevice) {
        firmwareLoads++
        listener.onStatus("加载 RAM 固件 v0.8-DRIVE…（第 $firmwareLoads 次）")
        val image = ramImage ?: PicoBoot.parseRamUf2(
            appContext.assets.open(PicoBoot.RAM_UF2_ASSET).use { it.readBytes() },
        ).also { ramImage = it }
        PicoBoot.loadAndRun(usb, device, image, listener::onLog)
        listener.onStatus("RAM 固件已启动，等待串口…")
        pause(1500) // reboot delay 500 ms + re-enumeration
    }

    private fun initBridge(wantProfile: String) {
        listener.onStatus("加载 RX4（Python + numpy）…")
        val b = bridge ?: Rx4Bridge(appContext).also { bridge = it }
        listener.onLog("RX4 init " + b.init(geometryFile.absolutePath, wantProfile))
        bridgeProfile = wantProfile
        listener.onStatus("RX4 已就绪：$wantProfile")
    }

    private fun handleTrialRequests() {
        trialStartRequest?.let { seconds ->
            trialStartRequest = null
            val b = bridge
            if (b == null || bridgeProfile == null) {
                listener.onTrial("录制需要先开启 RX4")
            } else {
                finishTrial("restarted")
                trialBase.mkdirs()
                b.trialStart(trialBase.absolutePath, seconds)
                listener.onTrial("录制开始（${seconds.toInt()} s）")
            }
        }
        if (trialStopRequest) {
            trialStopRequest = false
            finishTrial("stopped_by_user")
        }
    }

    private fun finishTrial(completion: String) {
        val b = bridge ?: return
        try {
            val path = b.trialFinish(completion)
            if (path.isNotEmpty()) listener.onTrial("已保存：$path")
        } catch (e: Exception) {
            listener.onTrial("保存失败：${e.message}")
        }
    }

    /** Engineering counters. Rates are pipeline rates, not physical accuracy. */
    private class Stats {
        var ok = 0
        var recoveries = 0
        var reconnects = 0
        var droppedPackets = 0
        var stallPackets = 0
        var seqGaps = 0
        var lastSeq: Int? = null
        var valid = 0
        var lastTotalMs = 0.0
        var meanTotalMs = 0.0
        var lastDspMs: Double? = null
        val errors = linkedMapOf<String, Int>()
        val reasons = linkedMapOf<String, Int>()
        private val doneTimes = ArrayDeque<Long>()
        private val validTimes = ArrayDeque<Long>()

        fun onPacket(packet: RawPacket) {
            ok++
            if (packet.int("dropped") != 0) droppedPackets++
            if (packet.int("rx_stall") != 0) stallPackets++
            val seq = packet.seq
            val previous = lastSeq
            if (previous != null && seq != previous + 1) seqGaps++
            lastSeq = seq
            lastTotalMs = (packet.timing["packet_total_ms"] as? Double) ?: 0.0
            meanTotalMs = if (ok == 1) lastTotalMs else meanTotalMs * 0.9 + lastTotalMs * 0.1
            push(doneTimes)
        }

        fun onResult(result: Rx4Result) {
            lastDspMs = result.dspMs
            reasons[result.reason] = (reasons[result.reason] ?: 0) + 1
            if (result.valid) { valid++; push(validTimes) }
        }

        fun onError(category: String) {
            errors[category] = (errors[category] ?: 0) + 1
            lastSeq = null
        }

        private fun push(times: ArrayDeque<Long>) {
            val now = SystemClock.elapsedRealtime()
            times.addLast(now)
            while (times.isNotEmpty() && now - times.first() > 5000) times.removeFirst()
        }

        private fun rate(times: ArrayDeque<Long>): Double {
            val now = SystemClock.elapsedRealtime()
            while (times.isNotEmpty() && now - times.first() > 5000) times.removeFirst()
            return times.size / 5.0
        }

        fun render(): String = buildString {
            append(String.format(Locale.US, "包: %d OK  %.1f 包/s  耗时 %.0f ms (均 %.0f)\n",
                ok, rate(doneTimes), lastTotalMs, meanTotalMs))
            append("seq 跳号 $seqGaps  dropped>0: $droppedPackets  rx_stall: $stallPackets\n")
            append("恢复 $recoveries  重连 $reconnects  错误 ${if (errors.isEmpty()) "无" else errors}\n")
            lastDspMs?.let {
                append(String.format(Locale.US, "RX4: dsp %.1f ms  有效 %d (%.1f/s)\n", it, valid, rate(validTimes)))
                val top = reasons.entries.sortedByDescending { e -> e.value }.take(4)
                append("原因: " + top.joinToString("  ") { e -> "${e.key}=${e.value}" })
            }
        }
    }

    companion object {
        private const val INTER_CAPTURE_WAIT_MS = 5L // runtime_tuning.INTER_CAPTURE_WAIT_SECONDS
        /** PROFILES[...]['center'] from beacon_dsp.py; sent as FREQ like the desktop. */
        val CENTER_HZ = mapOf("coded-20" to 20000, "coded-gap" to 20000)
    }
}
