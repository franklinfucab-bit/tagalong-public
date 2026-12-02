package org.ee475.tagalong.usb

import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock

class FramingException(message: String) : IOException(message)

/**
 * Byte FIFO in front of the Pico CDC port.
 *
 * SerialInputOutputManager reads continuously on its own thread, so no USB data is
 * lost between our reads. Text lines and the binary payload are taken from the
 * same FIFO, so a payload that arrives in the same USB transfer as its header is
 * not lost. All deadlines are System.nanoTime() values.
 */
class PicoLink(private val port: UsbSerialPort) : Closeable, SerialInputOutputManager.Listener {
    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()
    private var buf = ByteArray(1 shl 18)
    private var start = 0
    private var end = 0
    private var failure: Exception? = null
    private val io = SerialInputOutputManager(port, this)

    fun start() {
        io.readBufferSize = 16 * 1024
        io.start()
    }

    override fun onNewData(data: ByteArray) {
        lock.lock()
        try {
            if (failure != null) return
            if (end + data.size > buf.size) {
                val used = end - start
                if (used + data.size > buf.size) {
                    if (used + data.size > MAX_BUFFER) {
                        failure = IOException("USB receive buffer overflow (${used + data.size} bytes)")
                        arrived.signalAll()
                        return
                    }
                    var size = buf.size
                    while (size < used + data.size) size *= 2
                    val grown = ByteArray(size)
                    System.arraycopy(buf, start, grown, 0, used)
                    buf = grown
                } else {
                    System.arraycopy(buf, start, buf, 0, used)
                }
                start = 0
                end = used
            }
            System.arraycopy(data, 0, buf, end, data.size)
            end += data.size
            arrived.signalAll()
        } finally {
            lock.unlock()
        }
    }

    override fun onRunError(e: Exception) {
        lock.lock()
        try {
            failure = e
            arrived.signalAll()
        } finally {
            lock.unlock()
        }
    }

    private fun checkFailure() {
        val error = failure ?: return
        throw IOException("USB link stopped: ${error.message}", error)
    }

    fun available(): Int {
        lock.lock()
        try { return end - start } finally { lock.unlock() }
    }

    /**
     * One text line without CR/LF, or null at the deadline. A partial line stays
     * queued for the next call. Lines longer than [maxLength] throw
     * FramingException, unless [discardOverlong] (used while resynchronizing),
     * which drops all but the last [maxLength] bytes instead.
     */
    fun readLine(deadline: Long, maxLength: Int = 1024, discardOverlong: Boolean = false): String? {
        lock.lock()
        try {
            while (true) {
                checkFailure()
                var newline = -1
                for (i in start until end) {
                    if (buf[i] == '\n'.code.toByte()) { newline = i; break }
                }
                if (newline >= 0) {
                    val line = String(buf, start, newline - start, Charsets.US_ASCII)
                    start = newline + 1
                    return line.trim()
                }
                if (end - start > maxLength) {
                    if (!discardOverlong) throw FramingException("Raw packet text boundary exceeds $maxLength bytes.")
                    start = end - maxLength
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return null
                arrived.awaitNanos(remaining)
            }
        } finally {
            lock.unlock()
        }
    }

    /** Copies up to [length] queued bytes into [out]; waits until at least one byte or the deadline. */
    fun readInto(out: ByteArray, offset: Int, length: Int, deadline: Long): Int {
        lock.lock()
        try {
            while (true) {
                checkFailure()
                val n = minOf(length, end - start)
                if (n > 0) {
                    System.arraycopy(buf, start, out, offset, n)
                    start += n
                    return n
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return 0
                arrived.awaitNanos(remaining)
            }
        } finally {
            lock.unlock()
        }
    }

    // Synchronized: the capture thread (RECORD/STOP) and the cart sender (DRIVE) share the port;
    // each command line must reach the Pico in one piece.
    @Synchronized
    fun write(command: String) {
        port.write((command + "\n").toByteArray(Charsets.US_ASCII), WRITE_TIMEOUT_MS)
    }

    @Synchronized
    fun writeRaw(bytes: ByteArray) {
        port.write(bytes, WRITE_TIMEOUT_MS)
    }

    override fun close() {
        try { io.stop() } catch (_: Exception) {}
        try { port.close() } catch (_: Exception) {}
    }

    companion object {
        private const val MAX_BUFFER = 8 shl 20
        private const val WRITE_TIMEOUT_MS = 1000
    }
}
