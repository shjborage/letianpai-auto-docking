package com.ltp.autodocking

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File

data class PowerSnapshot(
    val level: Int = -1,
    val status: Int = BatteryManager.BATTERY_STATUS_UNKNOWN,
    val plugged: Int = 0,
    val voltageMv: Int = 0,
    val currentUa: Int = 0,
    val acOnline: Int = -1,
    val usbOnline: Int = -1,
    val isCharging: Boolean = false,
    val chargingSinceMs: Long = 0L
) {
    fun pluggedName(): String = when (plugged) {
        BatteryManager.BATTERY_PLUGGED_AC -> "AC"
        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "WIRELESS"
        0 -> "NONE"
        else -> "P$plugged"
    }

    fun stableChargingMs(nowMs: Long = System.currentTimeMillis()): Long {
        return if (isCharging && chargingSinceMs > 0L) (nowMs - chargingSinceMs) else 0L
    }
}

class PowerMonitor(private val context: Context) {
    @Volatile
    var snapshot = PowerSnapshot()
        private set

    var onChanged: ((PowerSnapshot) -> Unit)? = null
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent != null) updateFromIntent(intent)
        }
    }

    fun start() {
        if (registered) return
        val sticky = context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registered = true
        if (sticky != null) updateFromIntent(sticky)
    }

    fun stop() {
        if (!registered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        registered = false
    }

    fun refreshSysfs(): PowerSnapshot {
        val ac = readSysfsInt("/sys/class/power_supply/ac/online")
        val usb = readSysfsInt("/sys/class/power_supply/usb/online")
        val curUa = readSysfsInt("/sys/class/power_supply/battery/current_now")
        val voltUv = readSysfsInt("/sys/class/power_supply/battery/voltage_now")
        val statusStr = readSysfsStr("/sys/class/power_supply/battery/status")
        val extPower = (ac == 1 || usb == 1)
        val charging = extPower || statusStr.equals("Charging", true)
        val now = System.currentTimeMillis()
        val prev = snapshot
        val since = if (charging) {
            if (prev.chargingSinceMs > 0L) prev.chargingSinceMs else now
        } else 0L
        val next = prev.copy(
            acOnline = ac,
            usbOnline = usb,
            currentUa = if (curUa != Int.MIN_VALUE) curUa else prev.currentUa,
            voltageMv = if (voltUv > 10000) voltUv / 1000 else prev.voltageMv,
            isCharging = charging,
            chargingSinceMs = since
        )
        snapshot = next
        onChanged?.invoke(next)
        return next
    }

    private fun updateFromIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val ac = readSysfsInt("/sys/class/power_supply/ac/online")
        val usb = readSysfsInt("/sys/class/power_supply/usb/online")
        val curUa = readSysfsInt("/sys/class/power_supply/battery/current_now")

        val extPower = (plugged != 0 || ac == 1 || usb == 1)
        val charging = extPower || status == BatteryManager.BATTERY_STATUS_CHARGING
        val now = System.currentTimeMillis()
        val prev = snapshot
        val since = if (charging) {
            if (prev.chargingSinceMs > 0L) prev.chargingSinceMs else now
        } else 0L

        val next = PowerSnapshot(
            level = level,
            status = status,
            plugged = plugged,
            voltageMv = voltage,
            currentUa = if (curUa != Int.MIN_VALUE) curUa else 0,
            acOnline = ac,
            usbOnline = usb,
            isCharging = charging,
            chargingSinceMs = since
        )
        snapshot = next
        onChanged?.invoke(next)
    }

    private fun readSysfsInt(path: String): Int {
        return try {
            File(path).readText().trim().toInt()
        } catch (_: Exception) {
            Int.MIN_VALUE
        }
    }

    private fun readSysfsStr(path: String): String {
        return try {
            File(path).readText().trim()
        } catch (_: Exception) {
            ""
        }
    }
}
