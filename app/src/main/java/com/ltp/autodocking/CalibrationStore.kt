package com.ltp.autodocking

import android.content.Context

data class CalibrationProfile(
    val padThreshOverride: Int = 0,       // 0 = auto-adapt from flat-desk baseline; >0 = calibrated fixed threshold
    val coilCliffLa: Int = 0,             // Measured [LA, LF, RF, RA] while charging on the grey dot
    val coilCliffLf: Int = 0,
    val coilCliffRf: Int = 0,
    val coilCliffRa: Int = 0,
    val climbActionId: Int = 64,          // Default 64 (high-lift back climb); bench-testable against 110
    val climbSpeed: Int = 3,              // Default 3; bench-testable against 2
    val qiHandshakeMs: Long = 1000L,      // Motionless WPC Qi handshake settle window
    val preferHardwareFiAg: Boolean = false, // MCU FiAGW,0 drifts runaway & floods ttyS5; QMI8658 50Hz is ±1° rock-solid!
    val enableIrCenterline: Boolean = true,
    val turn180CrabCompSteps: Int = -2    // Bipedal CW 180° semicircle comp: act=5 (CRAB_LEFT) x2 at spd=2 centers over coil!
) {
    fun hasCoilFingerprint(): Boolean =
        coilCliffLa > 0 && coilCliffLf > 0 && coilCliffRf > 0 && coilCliffRa > 0

    fun summary(): String {
        val fp = if (hasCoilFingerprint()) {
            "[$coilCliffLa,$coilCliffLf,$coilCliffRf,$coilCliffRa]"
        } else "uncalibrated"
        return "climb=($climbActionId,spd=$climbSpeed) padTh=${if (padThreshOverride > 0) padThreshOverride else "auto"} " +
            "qi=${qiHandshakeMs}ms fiag=$preferHardwareFiAg irCenter=$enableIrCenterline turnCrab=$turn180CrabCompSteps coilFP=$fp"
    }
}

class CalibrationStore(context: Context) {
    companion object {
        private const val PREFS = "autodock_calibration_v2"
        private const val K_PAD_TH = "pad_thresh_override"
        private const val K_COIL_LA = "coil_la"
        private const val K_COIL_LF = "coil_lf"
        private const val K_COIL_RF = "coil_rf"
        private const val K_COIL_RA = "coil_ra"
        private const val K_CLIMB_ACT = "climb_action_id"
        private const val K_CLIMB_SPD = "climb_speed"
        private const val K_QI_MS = "qi_handshake_ms"
        private const val K_FIAG = "prefer_hw_fiag"
        private const val K_IR_CENTER = "enable_ir_centerline"
        private const val K_TURN_CRAB = "turn180_crab_comp"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): CalibrationProfile = CalibrationProfile(
        padThreshOverride = prefs.getInt(K_PAD_TH, 0),
        coilCliffLa = prefs.getInt(K_COIL_LA, 0),
        coilCliffLf = prefs.getInt(K_COIL_LF, 0),
        coilCliffRf = prefs.getInt(K_COIL_RF, 0),
        coilCliffRa = prefs.getInt(K_COIL_RA, 0),
        climbActionId = prefs.getInt(K_CLIMB_ACT, 64),
        climbSpeed = prefs.getInt(K_CLIMB_SPD, 3),
        qiHandshakeMs = prefs.getLong(K_QI_MS, 1000L),
        preferHardwareFiAg = prefs.getBoolean(K_FIAG, false),
        enableIrCenterline = prefs.getBoolean(K_IR_CENTER, true),
        turn180CrabCompSteps = prefs.getInt(K_TURN_CRAB, -2)
    )

    fun save(p: CalibrationProfile) {
        prefs.edit()
            .putInt(K_PAD_TH, p.padThreshOverride)
            .putInt(K_COIL_LA, p.coilCliffLa)
            .putInt(K_COIL_LF, p.coilCliffLf)
            .putInt(K_COIL_RF, p.coilCliffRf)
            .putInt(K_COIL_RA, p.coilCliffRa)
            .putInt(K_CLIMB_ACT, p.climbActionId)
            .putInt(K_CLIMB_SPD, p.climbSpeed)
            .putLong(K_QI_MS, p.qiHandshakeMs)
            .putBoolean(K_FIAG, p.preferHardwareFiAg)
            .putBoolean(K_IR_CENTER, p.enableIrCenterline)
            .putInt(K_TURN_CRAB, p.turn180CrabCompSteps)
            .apply()
    }
}
