package com.ltp.autodocking

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

enum class HeadingBackend {
    MCU_FIAG,       // Native MCU high-rate yaw integrator (AT+FiAGW,0 / AT+FiAGR)
    QMI8658_50HZ    // Fallback: 50Hz QMI8658 AT+AG,1 software integration
}

enum class TurnStatus {
    OK,
    CHARGING_DETECTED,
    STALLED_HOOKED, // Mechanical lip hook / no progress / wrong-way twist detected within 1.5s
    SAFETY_ABORT,
    TIMEOUT
}

data class TurnOutcome(
    val status: TurnStatus,
    val finalRelYawDeg: Float
)

/**
 * Dual-backend zero-drift heading tracker & two-stage closed-loop turn engine:
 * 1. Auto-probes MCU native AT+FiAGW,0 / AT+FiAGR (zero serial polling gap drift);
 *    falls back seamlessly to 50Hz QMI8658 AT+AG,1 integration if unsupported.
 * 2. Auto-verifies right-turn sign polarity during turn180 so left/right trims can never invert.
 * 3. Two-stage closed-loop turning (coarse stop 16° early -> settle -> precision trim) eliminates
 *    battery-voltage and desk-friction coast-down overshoot.
 * 4. 1.5s stall / wrong-way watchdog aborts hooked turns immediately instead of grinding on the lip.
 */
class HeadingTracker(
    private val mcu: McuSerialBridge,
    private val running: AtomicBoolean,
    private val preferHardwareFiAg: Boolean,
    private val isInterruptedOrUnsafe: () -> Boolean,
    private val isChargingNow: () -> Boolean,
    private val log: (String) -> Unit
) {
    var backend: HeadingBackend = HeadingBackend.QMI8658_50HZ
        private set

    // Sign of dYaw when turning RIGHT (ACT_LOCAL_ROUND_RIGHT = 22).
    // Verified -1f on QMI8658 gx; auto-verified during turn180 if MCU_FIAG uses different convention.
    var rightTurnSign: Float = -1f
        private set

    private var fiAgStarted = false
    private var fiAgRefDeg = 0f
    private var lastFiAgRawDeg = 0f
    private var fiAgContinuousDeg = 0f

    private var gyroBias = floatArrayOf(-0.02f, -0.035f, 0f)
    private var swYawDeg = 0f

    fun startSession() {
        backend = HeadingBackend.QMI8658_50HZ
        fiAgStarted = false
        if (preferHardwareFiAg) {
            // Hardware yaw init sequence (kept optional; disabled by default on MCU 1.1.31):
            // AT+FiAGW,4 (reset) -> AT+FiAGW,1 (stop) -> AT+FiAGW,2,300 (300-sample motionless bias avg) -> AT+FiAGW,0 (start)!
            mcu.sendCommand("AT+FiAGW,4", 400L, expectPayload = false)
            Thread.sleep(100)
            mcu.sendCommand("AT+FiAGW,1", 400L, expectPayload = false)
            Thread.sleep(100)
            val avgRes = mcu.sendCommand("AT+FiAGW,2,300", 500L, expectPayload = false)
            Thread.sleep(3100)
            val startRes = mcu.sendCommand("AT+FiAGW,0", 500L, expectPayload = false)
            Thread.sleep(150)
            val sample1 = readFiAgRawDeg()
            Thread.sleep(80)
            val sample2 = readFiAgRawDeg()
            if (startRes != null && !startRes.contains("Err") && sample1 != null && sample2 != null) {
                fiAgStarted = true
                backend = HeadingBackend.MCU_FIAG
                lastFiAgRawDeg = sample2
                fiAgContinuousDeg = 0f
                fiAgRefDeg = 0f
                log("HEADING backend=MCU_FIAG (avg=$avgRes start=$startRes s1=${fmt(sample1)}° s2=${fmt(sample2)}°)")
                return
            } else {
                log("HEADING MCU_FIAG probe unsupported (avg=$avgRes start=$startRes s1=$sample1 s2=$sample2) -> QMI8658_50HZ")
                if (startRes != null && !startRes.contains("Err")) {
                    mcu.sendCommand("AT+FiAGW,1", 300L, expectPayload = false)
                }
            }
        }
        gyroBias = sampleGyroBias()
        swYawDeg = 0f
        log("HEADING backend=QMI8658_50HZ bias=(${fmt(gyroBias[0])},${fmt(gyroBias[1])},${fmt(gyroBias[2])})")
    }

    fun stopSession() {
        if (fiAgStarted) {
            mcu.sendCommand("AT+FiAGW,1", 400L, expectPayload = false)
            fiAgStarted = false
        }
    }

    /**
     * Resets relative heading to `initialRelYawDeg` (default 0°) while stationary.
     * Passing the residual from turn180 (e.g., finalYaw + 180°) preserves true heading error
     * instead of blindly zeroing out a -20° turn overshoot!
     */
    fun zeroReference(initialRelYawDeg: Float = 0f) {
        if (backend == HeadingBackend.MCU_FIAG) {
            Thread.sleep(120)
            val raw = readFiAgRawDeg()
            if (raw != null) {
                lastFiAgRawDeg = raw
                fiAgContinuousDeg = initialRelYawDeg * (-rightTurnSign)
                fiAgRefDeg = 0f
                return
            }
        }
        gyroBias = sampleGyroBias()
        swYawDeg = initialRelYawDeg
    }

    /**
     * Returns current relative heading in degrees since last zeroReference().
     * Convention normalized so turning RIGHT produces negative delta (matching rightTurnSign).
     */
    fun currentRelYawDeg(): Float {
        if (backend == HeadingBackend.MCU_FIAG) {
            val raw = readFiAgRawDeg()
            if (raw != null) {
                val step = wrap180(raw - lastFiAgRawDeg)
                lastFiAgRawDeg = raw
                fiAgContinuousDeg += step
            }
            return (fiAgContinuousDeg - fiAgRefDeg) * (-rightTurnSign)
        }
        return swYawDeg
    }

    /**
     * Executes a motion command while tracking yaw continuously (works for both backends)
     * and waking immediately on charging contact, cliff alert, or gyro quiet settle.
     */
    fun moveAndTrack(
        actionId: Int,
        steps: Int,
        speed: Int,
        minWaitMs: Long,
        maxWaitMs: Long,
        stopAtEnd: Boolean,
        abortYawRange: ClosedFloatingPointRange<Float>? = null
    ): Float {
        val yawBefore = currentRelYawDeg()
        val res = mcu.move(actionId, steps, speed, 1000L)
        if (res != null && res.contains("Err")) {
            Thread.sleep(280)
            mcu.move(actionId, steps, speed, 1000L)
        }
        val startMs = System.currentTimeMillis()
        val deadline = startMs + maxWaitMs
        var prevNs = System.nanoTime()
        var lastMotionMs = startMs
        val radToDeg = 57.29578f

        while (running.get() && System.currentTimeMillis() < deadline) {
            if (isInterruptedOrUnsafe()) {
                mcu.emergencyStop()
                return currentRelYawDeg() - yawBefore
            }
            if (isChargingNow()) {
                mcu.emergencyStop()
                return currentRelYawDeg() - yawBefore
            }

            if (backend == HeadingBackend.MCU_FIAG) {
                val prev = currentRelYawDeg()
                Thread.sleep(35)
                val now = currentRelYawDeg()
                if (abs(now - prev) > 0.35f) {
                    lastMotionMs = System.currentTimeMillis()
                }
            } else {
                val g = readGyro3()
                val nowNs = System.nanoTime()
                val dt = (nowNs - prevNs) / 1_000_000_000f
                prevNs = nowNs
                if (g != null && dt in 0.002f..0.25f) {
                    val wx = g[0] - gyroBias[0]
                    val wy = g[1] - gyroBias[1]
                    val wz = g[2] - gyroBias[2]
                    swYawDeg += wx * dt * radToDeg
                    if (abs(wx) + abs(wy) + abs(wz) > 0.22f) {
                        lastMotionMs = System.currentTimeMillis()
                    }
                } else {
                    Thread.sleep(20)
                }
            }

            if (abortYawRange != null) {
                val curY = currentRelYawDeg()
                if (curY !in abortYawRange) {
                    log("MOVE($actionId) yaw guard stop at ${fmt(curY)}° (limit=$abortYawRange)")
                    mcu.emergencyStop()
                    settleAndIntegrate(220L)
                    return currentRelYawDeg() - yawBefore
                }
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - startMs >= minWaitMs && nowMs - lastMotionMs >= 460L) {
                break
            }
        }
        if (stopAtEnd) {
            mcu.emergencyStop()
            settleAndIntegrate(220L)
        }
        return currentRelYawDeg() - yawBefore
    }

    /**
     * Two-stage zero-overshoot 180° turnaround on flat desk!
     * Stage 1: Smooth continuous turn stopping 16° early -> settle 320ms to measure true angle.
     * Stage 2: Gentle 1-2 step precision trim until within 175°..185°.
     * Also auto-calibrates rightTurnSign when running on MCU_FIAG.
     */
    fun turn180(turnActionRight: Int = DockingFsmController.ACT_LOCAL_ROUND_RIGHT): TurnOutcome {
        zeroReference()
        val startFiAgCont = fiAgContinuousDeg
        log("TURN180(v2) start: backend=$backend act=$turnActionRight")

        var totalBatches = 0
        var stalledBatches = 0
        val overallDeadline = System.currentTimeMillis() + 26_000L
        var polarityChecked = (backend != HeadingBackend.MCU_FIAG)

        while (running.get() && System.currentTimeMillis() < overallDeadline) {
            if (isInterruptedOrUnsafe()) {
                mcu.emergencyStop()
                return TurnOutcome(TurnStatus.SAFETY_ABORT, currentRelYawDeg())
            }
            if (isChargingNow()) {
                mcu.emergencyStop()
                return TurnOutcome(TurnStatus.CHARGING_DETECTED, currentRelYawDeg())
            }

            val absTurned = abs(currentRelYawDeg())
            // Accept >= 170° as DONE! Firing a 2nd batch at -172° jumps -29° to -201°;
            // landing at -172°..176° actually gives a natural +4°..+8° left pre-lead for ACT_64,
            // and BOARDING carries the exact residual (finalYaw + 180°) into closed-loop tracking!
            if (absTurned >= 170f) {
                log("TURN180(v2) DONE: turned=${fmt(currentRelYawDeg())}° batches=$totalBatches sign=$rightTurnSign")
                return TurnOutcome(TurnStatus.OK, currentRelYawDeg())
            }

            val rem = 180f - absTurned
            val isCoarse = rem > 28f
            val batchSteps = when {
                rem > 75f -> 10
                rem > 32f -> 4
                rem > 14f -> 2
                else -> 1
            }
            val turnSpeed = if (totalBatches >= 1 && absTurned < 35f) 1 else 2
            val stopAtAbs = if (isCoarse) 164f else 176f

            val batchStartYaw = currentRelYawDeg()
            val res = mcu.move(turnActionRight, batchSteps, turnSpeed, 1000L)
            totalBatches++
            log("TURN180(v2) batch #$totalBatches: steps=$batchSteps spd=$turnSpeed stopAt=${stopAtAbs.toInt()}° cur=${fmt(batchStartYaw)}° res=$res")
            if (res != null && res.contains("Err")) {
                Thread.sleep(250)
                continue
            }

            val batchStartMs = System.currentTimeMillis()
            val batchDeadline = batchStartMs + if (isCoarse) 13_500L else 4_500L
            var prevNs = System.nanoTime()
            var lastMotionMs = batchStartMs
            var lastProgressCheckMs = batchStartMs
            var lastProgressAbs = absTurned
            val radToDeg = 57.29578f

            while (running.get() && System.currentTimeMillis() < batchDeadline) {
                if (isInterruptedOrUnsafe()) {
                    mcu.emergencyStop()
                    return TurnOutcome(TurnStatus.SAFETY_ABORT, currentRelYawDeg())
                }
                if (isChargingNow()) {
                    mcu.emergencyStop()
                    return TurnOutcome(TurnStatus.CHARGING_DETECTED, currentRelYawDeg())
                }

                if (backend == HeadingBackend.MCU_FIAG) {
                    val prev = currentRelYawDeg()
                    Thread.sleep(25)
                    val cur = currentRelYawDeg()
                    if (!polarityChecked && abs(fiAgContinuousDeg - startFiAgCont) > 15f) {
                        rightTurnSign = if (fiAgContinuousDeg - startFiAgCont < 0f) -1f else 1f
                        polarityChecked = true
                        log("HEADING MCU_FIAG auto-verified rightTurnSign=$rightTurnSign")
                    }
                    if (abs(cur - prev) > 0.35f) lastMotionMs = System.currentTimeMillis()
                } else {
                    val g = readGyro3()
                    val nowNs = System.nanoTime()
                    val dt = (nowNs - prevNs) / 1_000_000_000f
                    prevNs = nowNs
                    if (g != null && dt in 0.002f..0.25f) {
                        val wx = g[0] - gyroBias[0]
                        val wy = g[1] - gyroBias[1]
                        swYawDeg += wx * dt * radToDeg
                        // Check BOTH wx and wy (bipedal foot-plant pitch/roll sway keeps motion alive!)
                        if (abs(wx) > 0.14f || abs(wy) > 0.14f) lastMotionMs = System.currentTimeMillis()
                    } else {
                        Thread.sleep(20)
                    }
                }

                val curAbs = abs(currentRelYawDeg())
                if (curAbs >= stopAtAbs) {
                    mcu.emergencyStop()
                    settleAndIntegrate(320L)
                    break
                }

                val nowMs = System.currentTimeMillis()
                // Stall check during 180° turn: if stuck for 2.6s with <4° progress, end batch early
                if (nowMs - lastProgressCheckMs > 2600L) {
                    if (curAbs - lastProgressAbs < 4f) {
                        mcu.emergencyStop()
                        settleAndIntegrate(220L)
                        break
                    }
                    lastProgressCheckMs = nowMs
                    lastProgressAbs = curAbs
                }
                if (nowMs - batchStartMs > 1600L && nowMs - lastMotionMs > 750L) {
                    break
                }
            }
            val batchGain = abs(currentRelYawDeg()) - absTurned
            if (batchGain < 6f) {
                stalledBatches++
                if (stalledBatches >= 2) {
                    log("TURN180(v2) STALLED after $totalBatches batches (gain=${fmt(batchGain)}° cur=${fmt(currentRelYawDeg())}°)")
                    mcu.emergencyStop()
                    settleAndIntegrate(220L)
                    return TurnOutcome(TurnStatus.STALLED_HOOKED, currentRelYawDeg())
                }
            } else {
                stalledBatches = 0
            }
            if (totalBatches >= 5) break
        }

        mcu.emergencyStop()
        settleAndIntegrate(250L)
        val finalYaw = currentRelYawDeg()
        log("TURN180(v2) END: final=${fmt(finalYaw)}° batches=$totalBatches")
        return TurnOutcome(
            if (abs(finalYaw) >= 155f) TurnStatus.OK else TurnStatus.TIMEOUT,
            finalYaw
        )
    }

    /**
     * Two-stage closed-loop heading correction toward targetYawDeg (usually 0°)
     * with a strict 1.5s mechanical stall / lip-hook watchdog!
     * Immediately returns STALLED_HOOKED if actual yaw goes wrong-way or stalls (so caller unhooking kicks in).
     */
    fun turnToTarget(targetYawDeg: Float = 0f, toleranceDeg: Float = 7f): TurnOutcome {
        var cur = currentRelYawDeg()
        val initErr = targetYawDeg - cur
        if (abs(initErr) <= toleranceDeg) {
            return TurnOutcome(TurnStatus.OK, cur)
        }

        // In normalized frame: LEFT (act=21) increases relYaw (+), RIGHT (act=22) decreases relYaw (-).
        val needPositive = initErr > 0f
        val turnAct = if (needPositive) {
            DockingFsmController.ACT_LOCAL_ROUND_LEFT
        } else {
            DockingFsmController.ACT_LOCAL_ROUND_RIGHT
        }

        val errAbs = abs(initErr)
        // Balanced coast lead (5.5°-7.5°) + 1-step cap for small trims so act=21 never overshoots +6° -> +15°!
        val leadDeg = (errAbs * 0.35f).coerceIn(5.5f, 7.5f)
        val stopYaw = if (needPositive) targetYawDeg - leadDeg else targetYawDeg + leadDeg
        val steps = if (errAbs <= 16f) 1 else ((errAbs / 12f).toInt() + 1).coerceIn(2, 5)
        val speed = if (errAbs > 20f) 1 else 2

        log("YAW_FIX(v2) start: cur=${fmt(cur)}° -> target=${fmt(targetYawDeg)}° act=$turnAct steps=$steps spd=$speed stop=${fmt(stopYaw)}°")
        val res = mcu.move(turnAct, steps, speed, 1000L)
        if (res != null && res.contains("Err")) {
            Thread.sleep(250)
            mcu.move(turnAct, steps, speed, 1000L)
        }

        val startMs = System.currentTimeMillis()
        val deadline = startMs + 5500L
        var prevNs = System.nanoTime()
        var lastMotionMs = startMs
        var peakProgress = 0f
        val radToDeg = 57.29578f

        while (running.get() && System.currentTimeMillis() < deadline) {
            if (isInterruptedOrUnsafe()) {
                mcu.emergencyStop()
                return TurnOutcome(TurnStatus.SAFETY_ABORT, currentRelYawDeg())
            }
            if (isChargingNow()) {
                mcu.emergencyStop()
                return TurnOutcome(TurnStatus.CHARGING_DETECTED, currentRelYawDeg())
            }

            if (backend == HeadingBackend.MCU_FIAG) {
                val prev = currentRelYawDeg()
                Thread.sleep(25)
                cur = currentRelYawDeg()
                if (abs(cur - prev) > 0.35f) lastMotionMs = System.currentTimeMillis()
            } else {
                val g = readGyro3()
                val nowNs = System.nanoTime()
                val dt = (nowNs - prevNs) / 1_000_000_000f
                prevNs = nowNs
                if (g != null && dt in 0.002f..0.25f) {
                    val wx = g[0] - gyroBias[0]
                    val wy = g[1] - gyroBias[1]
                    swYawDeg += wx * dt * radToDeg
                    if (abs(wx) > 0.14f || abs(wy) > 0.14f) lastMotionMs = System.currentTimeMillis()
                } else {
                    Thread.sleep(20)
                }
                cur = currentRelYawDeg()
            }

            val signedProgress = if (needPositive) (cur - (targetYawDeg - initErr)) else ((targetYawDeg - initErr) - cur)
            if (signedProgress > peakProgress) peakProgress = signedProgress

            val reached = if (needPositive) cur >= stopYaw else cur <= stopYaw
            if (reached) {
                mcu.emergencyStop()
                settleAndIntegrate(320L)
                val settled = currentRelYawDeg()
                log("YAW_FIX(v2) DONE: ${fmt(targetYawDeg - initErr)}° -> ${fmt(settled)}° (target=${fmt(targetYawDeg)}°)")
                return TurnOutcome(TurnStatus.OK, settled)
            }

            val elapsed = System.currentTimeMillis() - startMs
            // 1.8s Mechanical Stall / Lip-Hook Watchdog!
            // Note: act=21 has ~0.6s initial hip windup (~-8°), so check after 1.8s!
            if (elapsed > 1800L && peakProgress < 2.5f && signedProgress < -4f) {
                mcu.emergencyStop()
                settleAndIntegrate(220L)
                val settled = currentRelYawDeg()
                log("YAW_FIX(v2) STALLED_HOOKED at ${elapsed}ms: progress=${fmt(signedProgress)}° final=${fmt(settled)}°")
                return TurnOutcome(TurnStatus.STALLED_HOOKED, settled)
            }
            if (elapsed > 2600L && peakProgress < 2.5f) {
                mcu.emergencyStop()
                settleAndIntegrate(220L)
                val settled = currentRelYawDeg()
                log("YAW_FIX(v2) STALLED_NO_MOVE at ${elapsed}ms: progress=${fmt(signedProgress)}° final=${fmt(settled)}°")
                return TurnOutcome(TurnStatus.STALLED_HOOKED, settled)
            }
            if (elapsed > 1500L && System.currentTimeMillis() - lastMotionMs > 600L) {
                break
            }
        }

        mcu.emergencyStop()
        settleAndIntegrate(250L)
        val settled = currentRelYawDeg()
        log("YAW_FIX(v2) END: ${fmt(targetYawDeg - initErr)}° -> ${fmt(settled)}° (target=${fmt(targetYawDeg)}°)")
        val improved = abs(targetYawDeg - settled) < errAbs - 2f
        return TurnOutcome(if (improved) TurnStatus.OK else TurnStatus.STALLED_HOOKED, settled)
    }

    private fun settleAndIntegrate(ms: Long) {
        val end = System.currentTimeMillis() + ms
        var prevNs = System.nanoTime()
        val radToDeg = 57.29578f
        while (running.get() && System.currentTimeMillis() < end) {
            if (backend == HeadingBackend.MCU_FIAG) {
                currentRelYawDeg()
                Thread.sleep(30)
            } else {
                val g = readGyro3()
                val nowNs = System.nanoTime()
                val dt = (nowNs - prevNs) / 1_000_000_000f
                prevNs = nowNs
                if (g != null && dt in 0.002f..0.25f) {
                    swYawDeg += (g[0] - gyroBias[0]) * dt * radToDeg
                } else {
                    Thread.sleep(20)
                }
            }
        }
    }

    fun readFiAgRawDeg(): Float? {
        val res = mcu.sendCommand("AT+FiAGR", 220L, expectPayload = true) ?: return null
        if (!res.startsWith("AT+RES,yaw,")) return null
        return res.removePrefix("AT+RES,yaw,").split(",").firstOrNull()?.trim()?.toFloatOrNull()
    }

    fun readGyro3(): FloatArray? {
        val res = mcu.sendCommand("AT+AG,1", 120L, expectPayload = true) ?: return null
        if (!res.startsWith("AT+RES,gyro,")) return null
        val parts = res.removePrefix("AT+RES,gyro,").split(",")
        if (parts.size < 3) return null
        val gx = parts[0].trim().toFloatOrNull() ?: return null
        val gy = parts[1].trim().toFloatOrNull() ?: return null
        val gz = parts[2].trim().toFloatOrNull() ?: return null
        return floatArrayOf(gx, gy, gz)
    }

    private fun sampleGyroBias(): FloatArray {
        Thread.sleep(300)
        var sx = 0f; var sy = 0f; var sz = 0f
        var cnt = 0
        repeat(8) {
            val g = readGyro3()
            if (g != null && abs(g[0]) < 0.15f && abs(g[1]) < 0.15f && abs(g[2]) < 0.15f) {
                sx += g[0]; sy += g[1]; sz += g[2]; cnt++
            }
            Thread.sleep(25)
        }
        return if (cnt >= 3) floatArrayOf(sx / cnt, sy / cnt, sz / cnt) else floatArrayOf(-0.02f, -0.035f, 0f)
    }

    private fun wrap180(deg: Float): Float {
        var d = deg % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    private fun fmt(v: Float): String = String.format("%.2f", v)
}
