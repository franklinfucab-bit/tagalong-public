package org.ee475.tagalong.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Loads the repository's validated RAM-only firmware (sen0325_setup-RAM.uf2) into Pico SRAM,
 * the same thing the desktop launcher does, without touching flash.
 *
 *  1. Running firmware with the SDK USB reset interface -> RESET_REQUEST_BOOTSEL (picotool reboot -u).
 *  2. BOOTSEL device (PID 0x0003) -> PICOBOOT: EXCLUSIVE_ACCESS, WRITE 4 KiB chunks, READ back
 *     and compare, REBOOT(pc=0x20000000, sp=0x20042000, 500 ms), as picotool load -x does on RP2040.
 *
 * Flash is never erased or written; removing power returns the Pico to whatever is in flash.
 */
object PicoBoot {
    const val VID = 0x2E8A
    const val PID_APP = 0x000A
    const val PID_BOOTSEL = 0x0003

    /** sha256 of assets/sen0325_setup-v0.8-DRIVE-RAM.uf2 (built from tagalong-follow/firmware/sen0325-drive). */
    const val RAM_UF2_SHA256 = "aaf7e08037d7bee3a6f42dca6bd14c995add73be7efa31004dc0a72373bf1ab2"
    const val RAM_UF2_ASSET = "sen0325_setup-v0.8-DRIVE-RAM.uf2"

    private const val SRAM_START = 0x20000000L
    private const val SRAM_END = 0x20042000L
    private const val RP2040_FAMILY = 0xe48bff56L

    private const val PICOBOOT_MAGIC = 0x431fd10b
    private const val PC_EXCLUSIVE_ACCESS = 0x01
    private const val PC_REBOOT = 0x02
    private const val PC_WRITE = 0x05
    private const val PC_READ = 0x84
    private const val PICOBOOT_IF_RESET = 0x41
    private const val RESET_REQUEST_BOOTSEL = 0x01
    private const val CHUNK = 4096

    class Image(val start: Long, val data: ByteArray)

    /** Parses a RAM-only RP2040 UF2 into one contiguous SRAM image; rejects anything else. */
    fun parseRamUf2(bytes: ByteArray): Image {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (sha != RAM_UF2_SHA256) throw IOException("RAM 固件哈希不符，拒绝加载 ($sha)")
        if (bytes.isEmpty() || bytes.size % 512 != 0) throw IOException("UF2 长度不是 512 的倍数")
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val blocks = sortedMapOf<Long, ByteArray>()
        for (offset in bytes.indices step 512) {
            val m0 = b.getInt(offset).toLong() and 0xffffffffL
            val m1 = b.getInt(offset + 4).toLong() and 0xffffffffL
            val flags = b.getInt(offset + 8)
            val addr = b.getInt(offset + 12).toLong() and 0xffffffffL
            val size = b.getInt(offset + 16)
            val family = b.getInt(offset + 28).toLong() and 0xffffffffL
            val mEnd = b.getInt(offset + 508).toLong() and 0xffffffffL
            if (m0 != 0x0A324655L || m1 != 0x9E5D5157L || mEnd != 0x0AB16F30L) throw IOException("UF2 块格式错误")
            if ((flags and 0x1) != 0) continue // "not main flash" blocks are skipped by the bootrom too
            if ((flags and 0x2000) != 0 && family != RP2040_FAMILY) throw IOException("不是 RP2040 固件")
            if (size !in 1..476 || addr < SRAM_START || addr + size > SRAM_END) {
                throw IOException("固件不是纯 RAM 镜像（地址 0x%08x），拒绝加载".format(addr))
            }
            blocks[addr] = bytes.copyOfRange(offset + 32, offset + 32 + size)
        }
        if (blocks.isEmpty()) throw IOException("UF2 里没有数据块")
        val start = blocks.firstKey()
        val last = blocks.lastKey()
        val image = ByteArray((last + blocks.getValue(last).size - start).toInt())
        var expected = start
        for ((addr, data) in blocks) {
            if (addr != expected) throw IOException("RAM 镜像不连续（0x%08x）".format(addr))
            System.arraycopy(data, 0, image, (addr - start).toInt(), data.size)
            expected = addr + data.size
        }
        return Image(start, image)
    }

    /**
     * Asks running firmware to reboot into BOOTSEL through the SDK reset interface
     * (class 0xFF, subclass 0x00, protocol 0x01). Returns false if the interface is absent.
     * The device drops off the bus immediately, so a failed status is expected and ignored.
     */
    fun rebootToBootsel(usb: UsbManager, device: UsbDevice): Boolean {
        val iface = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && it.interfaceSubclass == 0x00 && it.interfaceProtocol == 0x01
        } ?: return false
        val connection = usb.openDevice(device) ?: return false
        try {
            connection.claimInterface(iface, true)
            // LIBUSB_REQUEST_TYPE_CLASS | LIBUSB_RECIPIENT_INTERFACE = 0x21; wValue 0 = no LED / all interfaces.
            connection.controlTransfer(0x21, RESET_REQUEST_BOOTSEL, 0, iface.id, null, 0, 2000)
        } finally {
            connection.close()
        }
        return true
    }

    /** Writes [image] to SRAM over PICOBOOT, verifies it, and starts it. Device must be PID 0x0003. */
    fun loadAndRun(usb: UsbManager, device: UsbDevice, image: Image, log: (String) -> Unit) {
        val iface = findPicobootInterface(device) ?: throw IOException("BOOTSEL 设备上没有 PICOBOOT 接口")
        var outEp: UsbEndpoint? = null
        var inEp: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep else inEp = ep
        }
        val out = outEp ?: throw IOException("PICOBOOT 缺少 OUT 端点")
        val input = inEp ?: throw IOException("PICOBOOT 缺少 IN 端点")
        val connection = usb.openDevice(device) ?: throw IOException("无法打开 BOOTSEL 设备")
        try {
            if (!connection.claimInterface(iface, true)) throw IOException("无法占用 PICOBOOT 接口")
            connection.controlTransfer(0x41, PICOBOOT_IF_RESET, 0, iface.id, null, 0, 1000)
            var token = 1

            fun command(id: Int, args: ByteArray, transferLength: Int, data: ByteArray?, timeoutMs: Int = 5000) {
                val cmd = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
                cmd.putInt(PICOBOOT_MAGIC).putInt(token++).put(id.toByte()).put(args.size.toByte())
                    .putShort(0).putInt(transferLength).put(args)
                if (connection.bulkTransfer(out, cmd.array(), 32, 3000) != 32) throw IOException("PICOBOOT 命令 0x%02x 发送失败".format(id))
                if (transferLength > 0 && data != null) {
                    val n = if ((id and 0x80) != 0) {
                        var got = 0
                        while (got < transferLength) {
                            val r = connection.bulkTransfer(input, data, got, transferLength - got, timeoutMs)
                            if (r <= 0) break
                            got += r
                        }
                        got
                    } else {
                        connection.bulkTransfer(out, data, 0, transferLength, timeoutMs)
                    }
                    if (n != transferLength) throw IOException("PICOBOOT 数据传输不完整（0x%02x: %d/%d）".format(id, n, transferLength))
                }
                // Status/ack phase is a zero-length packet in the opposite direction.
                val ack = if ((id and 0x80) != 0) connection.bulkTransfer(out, ByteArray(0), 0, 3000)
                          else connection.bulkTransfer(input, ByteArray(64), 64, 3000)
                if (ack < 0) throw IOException("PICOBOOT 命令 0x%02x 没有确认".format(id))
            }

            fun range(addr: Long, size: Int) =
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(addr.toInt()).putInt(size).array()

            command(PC_EXCLUSIVE_ACCESS, byteArrayOf(1), 0, null)
            log("PICOBOOT: 写入 ${image.data.size} 字节到 0x%08x".format(image.start))
            var offset = 0
            while (offset < image.data.size) {
                val n = minOf(CHUNK, image.data.size - offset)
                command(PC_WRITE, range(image.start + offset, n), n, image.data.copyOfRange(offset, offset + n))
                offset += n
            }
            offset = 0
            while (offset < image.data.size) {
                val n = minOf(CHUNK, image.data.size - offset)
                val back = ByteArray(n)
                command(PC_READ, range(image.start + offset, n), n, back)
                for (i in 0 until n) {
                    if (back[i] != image.data[offset + i]) throw IOException("RAM 校验失败（0x%08x）".format(image.start + offset + i))
                }
                offset += n
            }
            log("PICOBOOT: 校验通过，启动固件")
            val reboot = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(image.start.toInt()).putInt(SRAM_END.toInt()).putInt(500).array()
            command(PC_REBOOT, reboot, 0, null)
        } finally {
            connection.close()
        }
    }

    private fun findPicobootInterface(device: UsbDevice): UsbInterface? =
        (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull { iface ->
            iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
                (0 until iface.endpointCount).count { iface.getEndpoint(it).type == UsbConstants.USB_ENDPOINT_XFER_BULK } == 2
        }
}
