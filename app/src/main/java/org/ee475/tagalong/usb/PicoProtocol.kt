package org.ee475.tagalong.usb

import java.util.zip.CRC32

/**
 * Kotlin port of SEN0325-Pico-Setup/raw_packet.py and the handshake in
 * sen0325_launcher.Session. Firmware and packet format are unchanged:
 * RECORD -> "AUDIO ..." header -> 4096 x 7 x int16 LE payload -> "AUDIO_END seq=N".
 * Failure categories match the desktop names.
 */
/** The Pico answered, but not with a v0.6/v0.7 SEN0325 banner (other or legacy firmware). */
class UnknownFirmwareException(message: String) : Exception(message)

class PacketError(val category: String, message: String, val timing: Map<String, Any?>) : Exception(message)

class RawPacket(
    val data: ByteArray,
    val header: Map<String, String>,
    val timing: Map<String, Any?>,
) {
    val seq: Int get() = header.getValue("seq").toInt()
    fun int(key: String): Int = header.getValue(key).toInt()
}

object PicoProtocol {
    const val FRAMES = 4096
    const val RATE = 48000
    const val CHANNELS = 7
    const val PAYLOAD_BYTES = FRAMES * CHANNELS * 2

    private const val MS = 1_000_000L

    private fun ms(from: Long, to: Long): Double = Math.round((to - from) / 1e3) / 1e3

    /** Same acceptance as the desktop launcher: v0.6 or v0.7 banner; v0.5 is legacy. */
    fun handshake(link: PicoLink, cancelled: () -> Boolean): String {
        Thread.sleep(350) // let DTR/USB settle, as the desktop does
        link.writeRaw("\nHELP\n".toByteArray(Charsets.US_ASCII))
        val deadline = System.nanoTime() + 4000 * MS
        var nextHelp = System.nanoTime() + 800 * MS
        while (System.nanoTime() < deadline && !cancelled()) {
            val line = link.readLine(minOf(deadline, System.nanoTime() + 150 * MS), discardOverlong = true)
            if (line != null) {
                // Only v0.8-DRIVE (v0.7-LINK + cart forwarding) is accepted; v0.5/v0.6/v0.7 still in
                // RAM or flash are replaced by the bundled RAM image, like any other firmware.
                if (line.startsWith("SEN0325_SETUP v0.8-DRIVE;")) return line
                if (line.startsWith("SEN0325_SETUP v")) {
                    throw UnknownFirmwareException("固件 " + line.substringAfter("SEN0325_SETUP ").substringBefore(';') + "，需要 v0.8-DRIVE")
                }
            }
            if (System.nanoTime() > nextHelp) {
                link.writeRaw("\nHELP\n".toByteArray(Charsets.US_ASCII))
                nextHelp = System.nanoTime() + 800 * MS
            }
        }
        throw UnknownFirmwareException("没有收到 SEN0325_SETUP v0.8-DRIVE 固件标识")
    }

    /** Same opening commands as Session.stream() for a beacon profile. */
    fun prepare(link: PicoLink, centerFrequency: Int, log: (String) -> Unit) {
        for (command in listOf("STOP", "LEDOFF", "FREQ $centerFrequency")) {
            log("TX $command")
            link.write(command)
        }
    }

    fun receivePacket(
        link: PicoLink,
        log: (String) -> Unit,
        cancelled: () -> Boolean,
        headerTimeoutMs: Long = 4000,
        payloadTimeoutMs: Long = 4000,
        trailerTimeoutMs: Long = 1000,
        idleTimeoutMs: Long = 600,
    ): RawPacket {
        val started = System.nanoTime()
        val timing = linkedMapOf<String, Any?>(
            "request_elapsed_ns" to started,
            "read_strategy" to "android_fifo",
            "expected_bytes" to PAYLOAD_BYTES,
            "received_bytes" to 0,
        )

        fun fail(category: String, message: String): Nothing {
            timing["packet_total_ms"] = ms(started, System.nanoTime())
            timing["in_waiting_at_error"] = link.available()
            throw PacketError(category, message, timing)
        }

        fun checkCancelled() {
            if (cancelled()) fail("capture_cancelled", "Capture cancelled by scan, profile or connection change.")
        }

        fun textLine(deadline: Long): String {
            while (System.nanoTime() < deadline) {
                checkCancelled()
                val line = try {
                    link.readLine(minOf(deadline, System.nanoTime() + 50 * MS))
                } catch (e: FramingException) {
                    fail("text_framing", e.message ?: "text framing")
                }
                if (line != null) return line
            }
            return ""
        }

        link.write("RECORD")
        val sent = System.nanoTime()
        timing["command_write_ms"] = ms(started, sent)

        var header: Map<String, String>? = null
        var expectedCrc = 0L
        val headerDeadline = sent + headerTimeoutMs * MS
        while (System.nanoTime() < headerDeadline) {
            val line = textLine(headerDeadline)
            if (line.isNotEmpty()) log(line)
            if (line.startsWith("AUDIO ")) {
                try {
                    val fields = line.split(Regex("\\s+")).drop(1)
                        .filter { it.contains('=') }
                        .associate { it.substringBefore('=') to it.substringAfter('=') }
                    timing["seq"] = fields.getValue("seq").toInt()
                    val shape = listOf("frames", "fs", "channels", "bytes").map { fields.getValue(it).toInt() }
                    expectedCrc = fields.getValue("crc32").toLong(16)
                    for (key in listOf("dropped", "rx_stall", "process_us")) fields.getValue(key).toLong()
                    if (shape != listOf(FRAMES, RATE, CHANNELS, PAYLOAD_BYTES) || expectedCrc !in 0..0xffffffffL) {
                        fail("header_format", "Unexpected raw packet length or format.")
                    }
                    header = fields
                } catch (e: PacketError) {
                    throw e
                } catch (e: Exception) {
                    fail("header_format", "Malformed raw packet header.")
                }
                break
            }
            if (line.contains("STOP_FIRST")) fail("device_state", "Unexpected raw capture state; reconnecting.")
        }
        val headerDone = System.nanoTime()
        timing["header_wait_ms"] = ms(sent, headerDone)
        if (header == null) fail("header_timeout", "No raw capture header received. Reconnect Pico.")
        timing["expected_crc32"] = "%08x".format(expectedCrc)

        val data = ByteArray(PAYLOAD_BYTES)
        var got = 0
        var reads = 0
        var lastProgress = headerDone
        val payloadDeadline = headerDone + payloadTimeoutMs * MS
        while (got < PAYLOAD_BYTES && System.nanoTime() < payloadDeadline) {
            checkCancelled()
            val n = link.readInto(data, got, PAYLOAD_BYTES - got, minOf(payloadDeadline, System.nanoTime() + 50 * MS))
            reads++
            if (n > 0) {
                got += n
                lastProgress = System.nanoTime()
            } else if (System.nanoTime() - lastProgress >= idleTimeoutMs * MS) {
                break
            }
        }
        val payloadDone = System.nanoTime()
        timing["received_bytes"] = got
        timing["payload_read_calls"] = reads
        timing["payload_read_ms"] = ms(headerDone, payloadDone)

        val crcStarted = System.nanoTime()
        val crc = CRC32().apply { update(data, 0, got) }.value
        timing["crc_check_ms"] = ms(crcStarted, System.nanoTime())
        timing["actual_crc32"] = "%08x".format(crc)
        checkCancelled()
        if (got != PAYLOAD_BYTES) fail("short_payload", "Incomplete raw packet: $got/$PAYLOAD_BYTES bytes; bearing suppressed.")
        if (crc != expectedCrc) fail("crc_mismatch", "Raw packet CRC mismatch; bearing suppressed.")

        val trailerStarted = System.nanoTime()
        val trailerDeadline = trailerStarted + trailerTimeoutMs * MS
        var trailer = ""
        while (System.nanoTime() < trailerDeadline && trailer.isEmpty()) trailer = textLine(trailerDeadline)
        timing["trailer"] = trailer
        timing["trailer_wait_ms"] = ms(trailerStarted, System.nanoTime())
        if (trailer != "AUDIO_END seq=" + header.getValue("seq")) {
            fail(if (trailer.isNotEmpty()) "trailer_mismatch" else "trailer_timeout", "Raw packet trailer missing or sequence mismatch.")
        }
        val done = System.nanoTime()
        timing["packet_done_elapsed_ns"] = done
        timing["packet_total_ms"] = ms(started, done)
        return RawPacket(data, header, timing)
    }

    /**
     * Port of stop_and_resynchronize(): send STOP (again every 200 ms) and drain until a
     * fresh "STOPPED; clocks LOW". Failed samples never reach the DSP.
     */
    fun stopAndResynchronize(link: PicoLink, cancelled: () -> Boolean, timeoutMs: Long = 1200): Map<String, Any> {
        val started = System.nanoTime()
        var attempts = 0
        link.write("STOP"); attempts++
        var nextStop = System.nanoTime() + 200 * MS
        try {
            while (System.nanoTime() - started < timeoutMs * MS && !cancelled()) {
                if (System.nanoTime() >= nextStop) {
                    link.write("STOP"); attempts++
                    nextStop = System.nanoTime() + 200 * MS
                }
                val line = link.readLine(minOf(nextStop, System.nanoTime() + 20 * MS), discardOverlong = true)
                if (line == "STOPPED; clocks LOW") {
                    return mapOf("recovered" to true, "stop_attempts" to attempts, "recovery_ms" to ms(started, System.nanoTime()))
                }
            }
        } catch (_: Exception) {
        }
        return mapOf("recovered" to false, "stop_attempts" to attempts, "recovery_ms" to ms(started, System.nanoTime()))
    }
}
