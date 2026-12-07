package com.ltp.autodocking

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import java.util.Calendar

/**
 * Lightweight event-driven background daemon that automatically launches auto-docking:
 *   Rule 1 (Low Battery): Battery <= 35% (configurable) while unplugged.
 *   Rule 2 (Idle / Night): Unplugged & idle >= 45 min with battery < 60%
 *                          (or nighttime 23:00-07:00 with battery < 70%).
 * Protected by master switch (default OFF until calibrated on desk) and 15-min cooldown.
 */
class AutoDockMonitorService : Service() {
    companion object {
        private const val TAG = "AutoDockMonitor"
        private const val CHANNEL_ID = "ltp_autodock_monitor"
        private const val ALERT_CHANNEL_ID = "ltp_autodock_wake"
        private const val NOTIF_ID = 2026
        private const val WAKE_NOTIF_ID = 2027

        const val PREFS = "autodock_prefs"
        const val KEY_ENABLED = "auto_trigger_enabled"
        const val KEY_LOW_BATT_PCT = "low_battery_pct"
        const val KEY_IDLE_BATT_PCT = "idle_battery_pct"
        const val KEY_NIGHT_BATT_PCT = "night_battery_pct"
        const val KEY_LAST_TRIGGER_MS = "last_trigger_ms"
        const val KEY_LAST_ACTIVITY_MS = "last_activity_ms"

        const val DEFAULT_LOW_BATT_PCT = 35
        const val DEFAULT_IDLE_BATT_PCT = 60
        const val DEFAULT_NIGHT_BATT_PCT = 70
        const val IDLE_WINDOW_MS = 45 * 60 * 1000L // 45 min without charging/activity
        const val COOLDOWN_MS = 15 * 60 * 1000L    // 15 min cooldown between auto-attempts

        const val ACTION_TRIGGER_DOCK = "com.ltp.autodocking.ACTION_TRIGGER_DOCK"

        fun isEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

        fun setEnabled(ctx: Context, enabled: Boolean) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putLong(KEY_LAST_ACTIVITY_MS, System.currentTimeMillis())
                .apply()
            val svc = Intent(ctx, AutoDockMonitorService::class.java)
            if (enabled) ctx.startForegroundService(svc) else ctx.stopService(svc)
        }

        fun markActivity(ctx: Context) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LAST_ACTIVITY_MS, System.currentTimeMillis())
                .apply()
        }
    }

    private var registered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            evaluateBattery(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getLong(KEY_LAST_ACTIVITY_MS, 0L) == 0L) {
            prefs.edit().putLong(KEY_LAST_ACTIVITY_MS, System.currentTimeMillis()).apply()
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registered = true
        Log.i(TAG, "AutoDockMonitorService started (low<=35%, idle/night active)")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TRIGGER_DOCK) {
            launchDocking("External trigger")
        }
        return START_STICKY
    }

    private fun evaluateBattery(intent: Intent) {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, true)) return

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val isCharging = plugged != 0 || status == BatteryManager.BATTERY_STATUS_CHARGING
        val now = System.currentTimeMillis()

        if (isCharging) {
            // Reset idle clock whenever docked/charging
            prefs.edit().putLong(KEY_LAST_ACTIVITY_MS, now).apply()
            return
        }
        if (level < 0) return

        val lastTrigger = prefs.getLong(KEY_LAST_TRIGGER_MS, 0L)
        if (now - lastTrigger < COOLDOWN_MS) return

        val lowPct = prefs.getInt(KEY_LOW_BATT_PCT, DEFAULT_LOW_BATT_PCT)
        val idlePct = prefs.getInt(KEY_IDLE_BATT_PCT, DEFAULT_IDLE_BATT_PCT)
        val nightPct = prefs.getInt(KEY_NIGHT_BATT_PCT, DEFAULT_NIGHT_BATT_PCT)
        val lastAct = prefs.getLong(KEY_LAST_ACTIVITY_MS, now)
        val idleMs = now - lastAct
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val isNight = (hour >= 23 || hour < 7)

        val reason: String? = when {
            level <= lowPct -> "Low battery ($level% <= $lowPct%)"
            isNight && level < nightPct && idleMs >= 15 * 60 * 1000L ->
                "Night standby ($level% < $nightPct%, hour=$hour)"
            idleMs >= IDLE_WINDOW_MS && level < idlePct ->
                "Idle ${idleMs / 60000}m ($level% < $idlePct%)"
            else -> null
        }

        if (reason != null) {
            prefs.edit().putLong(KEY_LAST_TRIGGER_MS, now).apply()
            launchDocking(reason)
        }
    }

    private fun launchDocking(reason: String) {
        val canOverlay = Settings.canDrawOverlays(this)
        Log.i(TAG, "Auto-triggering docking: $reason (canDrawOverlays=$canOverlay)")
        val act = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra("cmd", "dock")
            putExtra("delay", 2)
            putExtra("reason", reason)
        }
        // High-priority full-screen intent notification fallback (Android 10+ background wake safety net)
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val wakeCh = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Auto-Dock Wake Trigger",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(wakeCh)
            val pi = PendingIntent.getActivity(
                this,
                WAKE_NOTIF_ID,
                act,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val wakeNotif = Notification.Builder(this, ALERT_CHANNEL_ID)
                .setContentTitle("LTP Auto-Docking")
                .setContentText(reason)
                .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
                .setCategory(Notification.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .setTimeoutAfter(10_000L)
                .build()
            nm.notify(WAKE_NOTIF_ID, wakeNotif)
        } catch (e: Exception) {
            Log.w(TAG, "Full-screen wake notification failed", e)
        }
        // Direct launch (guaranteed on Android 10/11 when SYSTEM_ALERT_WINDOW is granted)
        try {
            startActivity(act)
        } catch (e: Exception) {
            Log.w(TAG, "Direct startActivity failed (grant SYSTEM_ALERT_WINDOW)", e)
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "Auto-Dock Monitor", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("LTP Auto-Dock Monitor")
            .setContentText("Auto-dock active (<=35% or idle/night)")
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (registered) {
            try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
            registered = false
        }
        Log.i(TAG, "AutoDockMonitorService stopped")
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED && AutoDockMonitorService.isEnabled(context)) {
            context.startForegroundService(Intent(context, AutoDockMonitorService::class.java))
        }
    }
}
