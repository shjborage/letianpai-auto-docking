package com.ltp.autodocking

import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class McuSensorSnapshot(
    val mcuVersion: String = "--",
    val irZone: String = "--",
    val irTimestampMs: Long = 0L,
    val tofMm: Int = -1,
    val tofInt: String = "--",
    val cliffRaw: IntArray = intArrayOf(-1, -1, -1, -1),
    val cliffAlert: String = "OK",
    val cliffAlertTsMs: Long = 0L,
    val dangling: Boolean = false,
    val fallDown: Boolean = false,
    val lastTouch: String = "--",
    val lightVal: Int = -1,
    val lastRawRes: String = "--"
)

/**
 * Exclusive single-flight serial bridge for /dev/ttyS5 (115200 8N1 raw).
 * Parses AT+INT asynchronous interrupts and resolves synchronous AT+RES responses.
 */
class McuSerialBridge(
    private val devicePath: String = "/dev/ttyS5",
    private val baudRate: Int = 115200
) {
    companion object {
        private const val TAG = "McuSerialBridge"
    }

    interface Listener {
        fun onSnapshotUpdated(snapshot: McuSensorSnapshot)
        fun onCliffAlert(direction: String, rawLine: String) {}
        fun onTouch(touchType: String) {}
        fun onRawLine(line: String) {}
    }

    private var fd: Int = -1
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    private val cmdLock = Any()
    private val resQueue = LinkedBlockingQueue<String>(64)

    @Volatile
    var snapshot = McuSensorSnapshot()
        private set

    @Volatile
    var listener: Listener? = null

    fun isOpen(): Boolean = fd >= 0 && running.get()

    fun open(): Boolean {
        if (isOpen()) return true
        val openedFd = SerialPortNative.openPort(devicePath, baudRate)
        if (openedFd < 0) {
            Log.e(TAG, "Failed to open $devicePath (rc=$openedFd)")
            return false
        }
        fd = openedFd
        running.set(true)
        resQueue.clear()

        readerThread = Thread({ readLoop() }, "McuSerialReader").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "McuSerialBridge opened $devicePath@$baudRate (fd=$fd)")
        return true
    }

    fun close() {
        running.set(false)
        val curFd = fd
        fd = -1
        readerThread?.interrupt()
        try {
            readerThread?.join(500)
        } catch (_: InterruptedException) {
        }
        readerThread = null
        if (curFd >= 0) {
            SerialPortNative.closePort(curFd)
        }
        Log.i(TAG, "McuSerialBridge closed")
    }

    /**
     * Single-flight AT command: sends "<cmd>\\r\\n".
     * If expectPayload == true, skips the immediate "AT+RES,ACK" and waits for the
     * subsequent "AT+RES,<data>" response line (MCU sends ACK then payload ~10ms later).
     */
    fun sendCommand(cmd: String, timeoutMs: Long = 1000L, expectPayload: Boolean = false): String? {
        synchronized(cmdLock) {
            if (!isOpen()) {
                Log.w(TAG, "sendCommand($cmd) failed: port not open")
                return null
            }
            resQueue.clear()
            // IMPORTANT: Letianpai MCU firmware (1.1.31) parses literal 4-byte "\r\n" (5c 72 5c 6e)
            // as command terminator (verified in LTPMcuService classes.dex & libSerialAllLib.so)!
            val clean = cmd.trimEnd('\r', '\n').removeSuffix("\\r\\n")
            val wire = "$clean\\r\\n"
            Log.d(TAG, "TX >> $wire")
            val written = SerialPortNative.writeBytes(fd, wire.toByteArray(Charsets.US_ASCII))
            if (written < 0) {
                Log.e(TAG, "TX failed for $cmd")
                return null
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            var lastLine: String? = null
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0L) break
                val line = try {
                    resQueue.poll(remain, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: break
                Log.d(TAG, "RX << $line")
                lastLine = line
                if (line.startsWith("AT+RES,Err")) return line
                if (!expectPayload) return line
                if (line.equals("AT+RES,ACK", ignoreCase = true) || line.equals("AT+RES,end", ignoreCase = true)) {
                    continue
                }
                return line
            }
            if (lastLine == null) Log.d(TAG, "RX << <TIMEOUT>")
            return lastLine
        }
    }

    /**
     * Sends AT+MOVEW,<actionId>,<steps>,<speed> and waits for ACK + optional settle delay.
     */
    fun move(actionId: Int, steps: Int = 1, speed: Int = 3, timeoutMs: Long = 1200L): String? {
        return sendCommand("AT+MOVEW,$actionId,$steps,$speed", timeoutMs)
    }

    fun emergencyStop(): String? {
        return sendCommand("AT+MOVEW,0,1,3", 800L)
    }

    /**
     * Reads 4-corner foot optical ADC: [0]=LeftAfter, [1]=LeftFront, [2]=RightFront, [3]=RightAfter
     * Verified channel order: [LA, LF, RF, RA].
     * Retries up to 3x to filter out any leaked async AT+RES,gyro / AT+RES,end lines.
     */
    fun readCliffAdc(): IntArray? {
        repeat(3) { attempt ->
            val res = sendCommand("AT+CLIFFR", 700L, expectPayload = true)
            if (res != null && !res.contains("gyro") && !res.contains("yaw") && !res.contains("Err")) {
                val parts = res.removePrefix("AT+RES,").split(",")
                if (parts.size >= 4) {
                    val arr = IntArray(4) { i -> parts[i].trim().toIntOrNull() ?: -1 }
                    if (arr.all { it in 50..4095 }) {
                        updateSnapshot { it.copy(cliffRaw = arr, lastRawRes = res) }
                        return arr
                    }
                }
            }
            if (attempt < 2) {
                try {
                    Thread.sleep(60)
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
        return null
    }

    fun readTofMm(): Int? {
        val res = sendCommand("AT+TofR", 800L, expectPayload = true) ?: return null
        val payload = res.removePrefix("AT+RES,").trim()
        val firstNum = payload.split(",").firstOrNull()?.trim()?.toIntOrNull()
        if (firstNum != null) {
            updateSnapshot { it.copy(tofMm = firstNum, lastRawRes = res) }
        }
        return firstNum
    }

    fun readVersion(): String? {
        val res = sendCommand("AT+VerR", 800L, expectPayload = true) ?: return null
        val ver = res.removePrefix("AT+RES,").trim()
        updateSnapshot { it.copy(mcuVersion = ver, lastRawRes = res) }
        return ver
    }

    private fun readLoop() {
        val buf = ByteArray(512)
        val lineBuf = StringBuilder(256)
        while (running.get() && fd >= 0) {
            val n = SerialPortNative.readBytes(fd, buf, 100)
            if (n < 0) {
                Log.e(TAG, "readBytes returned $n, stopping loop")
                break
            }
            if (n == 0) continue
            for (i in 0 until n) {
                val c = buf[i].toInt().and(0xFF).toChar()
                if (c == '\n') {
                    val line = lineBuf.toString().trim().removeSuffix("\\r\\n").trim()
                    lineBuf.setLength(0)
                    if (line.isNotEmpty()) {
                        handleLine(line)
                    }
                } else if (c != '\r') {
                    if (lineBuf.length < 512) {
                        lineBuf.append(c)
                        if (lineBuf.endsWith("\\r\\n")) {
                            val line = lineBuf.substring(0, lineBuf.length - 4).trim()
                            lineBuf.setLength(0)
                            if (line.isNotEmpty()) {
                                handleLine(line)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleLine(line: String) {
        listener?.onRawLine(line)
        when {
            line.startsWith("AT+INT,") -> handleInterrupt(line)
            line.startsWith("AT+RES") -> {
                updateSnapshot { it.copy(lastRawRes = line) }
                resQueue.offer(line)
            }
            else -> Log.d(TAG, "OTHER << $line")
        }
    }

    private fun handleInterrupt(line: String) {
        val parts = line.split(",")
        if (parts.size < 3) return
        val sensor = parts[1].trim()
        val value = parts.subList(2, parts.size).joinToString(",").trim()
        val now = System.currentTimeMillis()
        when (sensor) {
            "IR" -> {
                Log.i(TAG, "INT IR=$value")
                updateSnapshot { it.copy(irZone = value, irTimestampMs = now) }
            }
            "cliff" -> {
                val code = value.trim().toIntOrNull()
                if (code == null || code !in 1..8) {
                    // Only 1..8 are active cliff directions (0 and 9 denote safe/no-cliff state).
                    // 0 and 9 are non-cliff / clear states.
                    updateSnapshot { it.copy(cliffAlert = "OK") }
                } else {
                    Log.w(TAG, "INT CLIFF=$value")
                    updateSnapshot { it.copy(cliffAlert = value, cliffAlertTsMs = now) }
                    listener?.onCliffAlert(value, line)
                }
            }
            "suspend" -> {
                val isSusp = value == "1" || value.equals("true", true)
                Log.w(TAG, "INT SUSPEND=$value")
                updateSnapshot { it.copy(dangling = isSusp) }
            }
            "down" -> {
                val isDown = value == "1" || value.equals("true", true)
                Log.w(TAG, "INT DOWN=$value")
                updateSnapshot { it.copy(fallDown = isDown) }
            }
            "tof" -> {
                Log.i(TAG, "INT TOF=$value")
                val mm = value.toIntOrNull()
                updateSnapshot {
                    it.copy(
                        tofInt = value,
                        tofMm = mm ?: it.tofMm
                    )
                }
            }
            "touch" -> {
                Log.i(TAG, "INT TOUCH=$value")
                updateSnapshot { it.copy(lastTouch = value) }
                listener?.onTouch(value)
            }
            "light" -> {
                val lv = value.toIntOrNull() ?: -1
                updateSnapshot { it.copy(lightVal = lv) }
            }
            else -> Log.d(TAG, "INT $sensor=$value")
        }
    }

    private inline fun updateSnapshot(transform: (McuSensorSnapshot) -> McuSensorSnapshot) {
        val next = transform(snapshot)
        snapshot = next
        listener?.onSnapshotUpdated(next)
    }
}
