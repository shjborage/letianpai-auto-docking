package com.ltp.autodocking

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

enum class DockingState {
    IDLE,
    SEARCH,
    EXPLORE,
    APPROACH_STAGING,
    ALIGN_PRECISE,
    BOARDING,
    FINE_DOCK_SEARCH,
    VERIFY_CHARGING,
    RECOVER,
    DOCKED,
    PAUSED_DANGLING,
    ABORTED
}

data class DockingConfig(
    val stagingDistCm: Float = 14.5f,
    val stagingMinCm: Float = 13.0f,
    val stagingMaxCm: Float = 15.8f,
    val targetXOffset: Float = 0.0f,
    val alignXTol: Float = 0.09f,
    val alignTurnThresh: Float = 0.16f,
    val approachXTol: Float = 0.22f,
    val settleMs: Long = 500L,
    val chargeConfirmMs: Long = 2000L,
    val maxRecoveries: Int = 5,
    val maxExploreHops: Int = 4,
    val totalTimeoutMs: Long = 240_000L
)

/**
 * LTP Auto-Docking v2.0 Invariant-Driven Closed-Loop Controller:
 * - Off-axis IR=2/3 centerline homing + 14ms HouseBoltDetector visual alignment
 * - Dual-backend HeadingTracker (MCU native AT+FiAGW/AT+FiAGR with QMI8658 50Hz fallback)
 * - Two-stage zero-overshoot 180° & yaw-trim turning + 1.8s mechanical lip-hook stall watchdog
 * - 4-corner optical PadFootSensor (LA/LF/RF/RA) factory Area==-13 climb with On-Pad No-Spin Lock
 * - Strict flat-desk exit invariant + ToF book-wall guard in RECOVER
 * - Built-in zero-motion static pad calibration (cal_pad) & isolated gait benching (bench_gait)
 */
class DockingFsmController(
    private val mcu: McuSerialBridge,
    private val power: PowerMonitor,
    private val calStore: CalibrationStore,
    private val latestDetectionProvider: () -> Pair<HouseBoltDetection?, Long>,
    private val logSink: (String) -> Unit,
    private val onStateChanged: (DockingState, String) -> Unit,
    var config: DockingConfig = DockingConfig()
) {
    companion object {
        private const val TAG = "DockingFSM"
        const val ACT_STAND = 0
        const val ACT_FORWARD = 1
        const val ACT_BACK = 2
        const val ACT_TURN_LEFT = 3
        const val ACT_TURN_RIGHT = 4
        const val ACT_CRAB_LEFT = 5
        const val ACT_CRAB_RIGHT = 6
        const val ACT_LOCAL_ROUND_LEFT = 21
        const val ACT_LOCAL_ROUND_RIGHT = 22
        const val ACT_FWD_CLIMB = 63
        const val ACT_BACK_CLIMB = 64
        const val ACT_ONBOARD_110 = 110
    }

    @Volatile
    var state: DockingState = DockingState.IDLE
        private set

    private val running = AtomicBoolean(false)
    private var fsmThread: Thread? = null

    @Volatile
    private var cliffInterruptFlag: String? = null
    private var cliffCountRecent = 0
    private var lastCliffTs = 0L

    fun isRunning(): Boolean = running.get()

    fun notifyCliffInterrupt(dir: String) {
        cliffInterruptFlag = dir
        if (running.get()) {
            mcu.emergencyStop()
        }
    }

    fun start(delaySeconds: Int = 0) {
        if (running.getAndSet(true)) return
        cliffInterruptFlag = null
        cliffCountRecent = 0
        fsmThread = Thread({ runLoop(delaySeconds) }, "DockingFSM").apply {
            isDaemon = true
            start()
        }
    }

    fun stop(reason: String = "Manual stop") {
        if (!running.getAndSet(false)) return
        log("STOP requested: $reason")
        fsmThread?.interrupt()
        try {
            mcu.emergencyStop()
            mcu.sendCommand("AT+FiAGW,1", 250L, expectPayload = false)
            mcu.sendCommand("AT+LEDOff", 300L)
        } catch (_: Exception) {
        }
        setState(DockingState.IDLE, reason)
    }

    /**
     * Zero-motion static charger calibration (`cmd=cal_pad`):
     * Place robot manually on the wireless charging dot and run this to capture:
     * 1. Exact 4-corner CLIFFR fingerprint [LA, LF, RF, RA] while charging
     * 2. Power supply telemetry (ac/usb/status/current_now)
     * 3. Hardware MCU yaw probe (AT+FiAGW,0 -> AT+FiAGR)
     * Saves measured charging fingerprint into CalibrationStore!
     */
    fun calibrateStaticPad(): String {
        if (running.get()) return "Busy (FSM running)"
        if (!mcu.isOpen()) return "MCU serial not open"

        mcu.sendCommand("AT+FunCtr,3,1", 500L, expectPayload = true)
        mcu.sendCommand("AT+FunCtr,5,1", 500L, expectPayload = true)
        Thread.sleep(150)
        val tof = mcu.readTofMm()

        val samples = mutableListOf<IntArray>()
        repeat(5) {
            mcu.readCliffAdc()?.let { samples.add(it) }
            Thread.sleep(80)
        }
        val avg = if (samples.isNotEmpty()) {
            IntArray(4) { ch -> samples.map { it[ch] }.average().toInt() }
        } else null

        mcu.sendCommand("AT+FiAGW,4", 400L, expectPayload = false)
        Thread.sleep(100)
        mcu.sendCommand("AT+FiAGW,1", 400L, expectPayload = false)
        Thread.sleep(100)
        val fiAvg = mcu.sendCommand("AT+FiAGW,2,300", 500L, expectPayload = false)
        Thread.sleep(3100)
        val fiStart = mcu.sendCommand("AT+FiAGW,0", 500L, expectPayload = false)
        Thread.sleep(150)
        val fiRead1 = mcu.sendCommand("AT+FiAGR", 400L, expectPayload = true)
        Thread.sleep(80)
        val fiRead2 = mcu.sendCommand("AT+FiAGR", 400L, expectPayload = true)
        mcu.sendCommand("AT+FiAGW,1", 300L, expectPayload = false)

        val p = power.refreshSysfs()
        val curProf = calStore.load()
        if (avg != null && (p.isCharging || p.acOnline == 1)) {
            val updated = curProf.copy(
                coilCliffLa = avg[0],
                coilCliffLf = avg[1],
                coilCliffRf = avg[2],
                coilCliffRa = avg[3]
            )
            calStore.save(updated)
        }

        val report = buildString {
            appendLine("=== CAL_PAD (ZERO-MOTION) ===")
            appendLine("CLIFFR_SAMPLES(${samples.size}): ${samples.joinToString(" | ") { it.joinToString(",") }}")
            appendLine("CLIFFR_AVG[LA,LF,RF,RA]: ${avg?.joinToString(",") ?: "FAIL"}")
            appendLine("TOF: ${tof ?: -1}mm")
            appendLine("FIAG: avg=$fiAvg start=$fiStart r1=$fiRead1 r2=$fiRead2")
            appendLine("POWER: ${p.level}% ${p.pluggedName()} st=${p.status} ac=${p.acOnline} usb=${p.usbOnline} ${p.currentUa / 1000}mA chg=${p.isCharging}")
            appendLine("PROFILE: ${calStore.load().summary()}")
        }
        log(report)
        return report
    }

    /**
     * Isolated single-gait bench test (`cmd=bench_gait`):
     * Measures exact yaw drift (via HeadingTracker), 4-corner CLIFFR before/after, and ToF delta
     * for ONE isolated action (e.g., act=64 spd=2 vs act=64 spd=3 vs act=110 spd=2).
     */
    fun benchSingleGait(actionId: Int, steps: Int, speed: Int): String {
        if (running.get()) return "Busy (FSM running)"
        if (!mcu.isOpen()) return "MCU serial not open"

        val flag = AtomicBoolean(true)
        val profile = calStore.load()
        mcu.sendCommand("AT+FunCtr,3,1", 500L, expectPayload = true)
        mcu.sendCommand("AT+FunCtr,5,1", 500L, expectPayload = true)
        Thread.sleep(150)

        val tracker = HeadingTracker(
            mcu = mcu,
            running = flag,
            preferHardwareFiAg = profile.preferHardwareFiAg,
            isInterruptedOrUnsafe = { cliffInterruptFlag != null || mcu.snapshot.dangling || mcu.snapshot.fallDown },
            isChargingNow = { false }, // Allow USB-tethered bench_gait without stopping on USB power
            log = { log(it) }
        )
        tracker.startSession()
        tracker.zeroReference()

        val cBefore = mcu.readCliffAdc()
        val tofBefore = mcu.readTofMm()
        val t0 = System.currentTimeMillis()
        val dYaw = tracker.moveAndTrack(
            actionId = actionId,
            steps = steps,
            speed = speed,
            minWaitMs = 1200L * steps.coerceAtMost(3),
            maxWaitMs = 2600L * steps.coerceAtMost(4) + 1200L,
            stopAtEnd = true
        )
        val durMs = System.currentTimeMillis() - t0
        val cAfter = mcu.readCliffAdc()
        val tofAfter = mcu.readTofMm()
        val p = power.refreshSysfs()
        tracker.stopSession()

        val report = "BENCH_GAIT act=$actionId steps=$steps spd=$speed backend=${tracker.backend} " +
            "dur=${durMs}ms dYaw=${fmt(dYaw)}° tof=${tofBefore}->${tofAfter}mm " +
            "cliff=${cBefore?.joinToString(",") ?: "-"} -> ${cAfter?.joinToString(",") ?: "-"} " +
            "pwr=${p.pluggedName()}/ac=${p.acOnline}/${p.currentUa / 1000}mA"
        log(report)
        return report
    }

    private fun runLoop(delaySeconds: Int) {
        var heading: HeadingTracker? = null
        try {
            if (delaySeconds > 0) {
                for (rem in delaySeconds downTo 1) {
                    if (!running.get()) return
                    setState(DockingState.IDLE, "Starting in ${rem}s...")
                    Thread.sleep(1000)
                }
            }

            if (!mcu.isOpen()) {
                setState(DockingState.ABORTED, "MCU serial not open")
                running.set(false)
                return
            }

            val profile = calStore.load()
            log("FSM v2.0 START: ${profile.summary()}")

            // CRITICAL SAFETY: Power ON foot servos (3) & foot cliff+ToF sensors (5), enable IR beacon!
            mcu.sendCommand("AT+IRstart", 400L)
            mcu.sendCommand("AT+FunCtr,3,1", 500L, expectPayload = true)
            mcu.sendCommand("AT+FunCtr,5,1", 500L, expectPayload = true)
            Thread.sleep(150)
            mcu.sendCommand("AT+TofSet,1,800", 500L)
            mcu.sendCommand("AT+LEDOn,8", 300L) // Cyan = searching

            val padSensor = PadFootSensor(mcu, profile)
            val tracker = HeadingTracker(
                mcu = mcu,
                running = running,
                preferHardwareFiAg = profile.preferHardwareFiAg,
                isInterruptedOrUnsafe = {
                    cliffInterruptFlag != null || mcu.snapshot.dangling || mcu.snapshot.fallDown
                },
                isChargingNow = { isChargingNow() },
                log = { log(it) }
            )
            heading = tracker
            tracker.startSession()

            val startMs = System.currentTimeMillis()
            var searchSteps = 0
            var sawIrInSearch = false
            var exploreHops = 0
            var lostCycles = 0
            var alignedStreak = 0
            var alignLoopCount = 0
            var alignCrabTries = 0
            var rearBlocked = false
            var recoveryCount = 0

            // Off-axis IR=2/3 centerline homing state
            var seenIrSide: String? = null
            var centerlineSteps = 0
            var centerlineDone = !profile.enableIrCenterline

            setState(DockingState.SEARCH, "Scanning for Energy Station")

            while (running.get()) {
                val elapsedMs = System.currentTimeMillis() - startMs
                val effectiveTimeoutMs = if (state == DockingState.FINE_DOCK_SEARCH) config.totalTimeoutMs + 25_000L else config.totalTimeoutMs
                if (state != DockingState.VERIFY_CHARGING && elapsedMs > effectiveTimeoutMs) {
                    abort("Timeout (${config.totalTimeoutMs / 1000}s)")
                    return
                }

                // Invariant 0: Instant charge capture
                if (state != DockingState.VERIFY_CHARGING && isChargingNow()) {
                    mcu.emergencyStop()
                    setState(DockingState.VERIFY_CHARGING, "Charging detected!")
                }

                // Hard safety interlocks (fall, dangling, cliff)
                if (!checkSafety()) {
                    if (!running.get()) return
                    continue
                }

                when (state) {
                    DockingState.SEARCH -> {
                        val det = awaitFreshDetection(450L)
                        if (det != null) {
                            log("SEARCH LOCK: x=${fmt(det.xNorm)} z=${fmt(det.estDistCm)}cm h=${det.height}")
                            searchSteps = 0
                            sawIrInSearch = false
                            exploreHops = 0
                            lostCycles = 0
                            mcu.sendCommand("AT+LEDOn,3", 300L)
                            setState(DockingState.APPROACH_STAGING, "Locked z=${fmt(det.estDistCm)}cm")
                            continue
                        }
                        // Complete 1 clean unidirectional 360° sweep (~15 steps of act=22).
                        // If IR beacon was seen during the sweep without visual lock, we are likely too close
                        // to the stand (<10cm, icon above FOV) -> back up 2 steps before roaming!
                        if (searchSteps >= 15) {
                            if (sawIrInSearch) {
                                sawIrInSearch = false
                                searchSteps = 0
                                log("SEARCH 360° saw IR but no icon (too close?) -> backing up 2 steps & re-scanning")
                                stepAndSettle(ACT_BACK, 2, 2, config.settleMs)
                                continue
                            }
                            if (exploreHops < config.maxExploreHops) {
                                exploreHops++
                                searchSteps = 0
                                log("SEARCH 360° empty -> entering safe EXPLORE hop #$exploreHops/${config.maxExploreHops}")
                                setState(DockingState.EXPLORE, "Exploring desk ($exploreHops/${config.maxExploreHops})")
                                continue
                            } else {
                                abort("Target not found after ${config.maxExploreHops} desk explore hops")
                                return
                            }
                        }
                        val mSnap = mcu.snapshot
                        val irFresh = (System.currentTimeMillis() - mSnap.irTimestampMs) < 3000L
                        val irNow = if (irFresh) mSnap.irZone else "--"
                        if (irNow == "1" || irNow == "2" || irNow == "3" || irNow == "4") {
                            sawIrInSearch = true
                        }
                        // Keep sweep unidirectional (ACT_LOCAL_ROUND_RIGHT = 22) so we never oscillate back-and-forth!
                        log("SEARCH step=${searchSteps + 1}/15 ir=$irNow act=$ACT_LOCAL_ROUND_RIGHT")
                        stepAndSettle(ACT_LOCAL_ROUND_RIGHT, 1, 3, config.settleMs)
                        searchSteps++
                    }

                    DockingState.EXPLORE -> {
                        // Safe Desk Exploration: find an open direction (ToF clear >260mm, no cliff),
                        // walk forward 1 step at a time (up to 4 steps) watching vision + IR + ToF + cliff live,
                        // then re-scan 360° from the new vantage point!
                        mcu.sendCommand("AT+LEDOn,8", 300L)
                        var openFound = false
                        for (probe in 1..6) {
                            if (!running.get() || !checkSafety()) break
                            val det = awaitFreshDetection(320L)
                            if (det != null) {
                                log("EXPLORE LOCK while probing: x=${fmt(det.xNorm)} z=${fmt(det.estDistCm)}cm")
                                searchSteps = 0
                                setState(DockingState.APPROACH_STAGING, "Found target!")
                                openFound = true
                                break
                            }
                            val tof = mcu.readTofMm() ?: mcu.snapshot.tofMm
                            log("EXPLORE heading probe #$probe: tof=${tof}mm")
                            if (tof <= 0 || tof > 260) {
                                openFound = true
                                break
                            }
                            // Obstacle ahead -> turn ~45° right to seek open space
                            stepAndSettle(ACT_LOCAL_ROUND_RIGHT, 2, 2, config.settleMs)
                        }
                        if (!running.get() || state != DockingState.EXPLORE) continue

                        if (openFound) {
                            var moved = 0
                            for (stepIdx in 1..2) {
                                if (!running.get() || !checkSafety()) break
                                if (state != DockingState.EXPLORE) break
                                val det = awaitFreshDetection(320L)
                                if (det != null) {
                                    log("EXPLORE LOCK on step #$stepIdx: x=${fmt(det.xNorm)} z=${fmt(det.estDistCm)}cm")
                                    setState(DockingState.APPROACH_STAGING, "Found target!")
                                    break
                                }
                                val tof = mcu.readTofMm() ?: mcu.snapshot.tofMm
                                if (tof in 25..170) {
                                    log("EXPLORE obstacle at ${tof}mm after $moved steps -> re-scanning")
                                    break
                                }
                                setState(DockingState.EXPLORE, "Roam $exploreHops/${config.maxExploreHops} step $stepIdx/2")
                                log("EXPLORE safe fwd step $stepIdx/2 (tof=${tof}mm)")
                                stepAndSettle(ACT_FORWARD, 1, 2, config.settleMs)
                                moved++
                                // If we just entered an IR beacon sector, stop walking and scan immediately!
                                val snap = mcu.snapshot
                                val irHit = (System.currentTimeMillis() - snap.irTimestampMs) < 1200L &&
                                    (snap.irZone == "1" || snap.irZone == "2" || snap.irZone == "3" || snap.irZone == "4")
                                if (irHit) {
                                    log("EXPLORE detected IR=${snap.irZone} after $moved steps -> switching to SEARCH!")
                                    break
                                }
                            }
                        }
                        if (running.get() && state == DockingState.EXPLORE) {
                            searchSteps = 0
                            setState(DockingState.SEARCH, "Scanning from new position")
                        }
                    }

                    DockingState.APPROACH_STAGING -> {
                        val det = awaitFreshDetection(450L)
                        if (det == null) {
                            lostCycles++
                            log("APPROACH target lost ($lostCycles/4)")
                            if (lostCycles >= 4) {
                                mcu.sendCommand("AT+LEDOn,8", 300L)
                                setState(DockingState.SEARCH, "Re-acquiring target")
                            } else {
                                Thread.sleep(200)
                            }
                            continue
                        }
                        lostCycles = 0
                        val distCm = fusedDistCm(det)
                        // Long-range IR=1/2/3/4 Centerline Intercept Arc (when >21cm away):
                        // If physically left of centerline (IR=1/2), aim slightly right of icon (desiredX < 0)
                        // so each forward step arcs smoothly onto the physical perpendicular centerline!
                        // If physically right (IR=3/4), aim slightly left of icon (desiredX > 0).
                        val mSnap = mcu.snapshot
                        val irFresh = (System.currentTimeMillis() - mSnap.irTimestampMs) < 2500L
                        val irZone = if (irFresh) mSnap.irZone else "--"
                        val irInterceptOffset = if (profile.enableIrCenterline && distCm > 21f) {
                            when (irZone) {
                                "1" -> -0.22f
                                "2" -> -0.14f
                                "3" -> 0.14f
                                "4" -> 0.22f
                                else -> 0f
                            }
                        } else 0f
                        val xErr = det.xNorm - (config.targetXOffset + irInterceptOffset)
                        setState(DockingState.APPROACH_STAGING, "x=${fmt(xErr)} z=${fmt(distCm)}cm IR=$irZone")

                        if (distCm <= config.stagingDistCm) {
                            alignedStreak = 0
                            alignLoopCount = 0
                            alignCrabTries = 0
                            seenIrSide = null
                            centerlineSteps = 0
                            centerlineDone = !profile.enableIrCenterline
                            setState(DockingState.ALIGN_PRECISE, "Reached staging (${fmt(distCm)}cm)")
                            continue
                        }

                        if (abs(xErr) > config.approachXTol) {
                            val act = if (xErr < 0f) ACT_LOCAL_ROUND_LEFT else ACT_LOCAL_ROUND_RIGHT
                            log("APPROACH steer x=${fmt(xErr)} (irOff=${fmt(irInterceptOffset)} IR=$irZone) -> act=$act")
                            stepAndSettle(act, 1, 3, config.settleMs)
                        } else {
                            val steps = if (distCm > 38f) 2 else 1
                            log("APPROACH fwd z=${fmt(distCm)}cm IR=$irZone steps=$steps")
                            stepAndSettle(ACT_FORWARD, steps, 3, config.settleMs + (steps - 1) * 200L)
                        }
                    }

                    DockingState.ALIGN_PRECISE -> {
                        val det = awaitFreshDetection(500L)
                        if (det == null) {
                            val tof = mcu.snapshot.tofMm
                            if (tof in 30..145 && !rearBlocked) {
                                log("ALIGN too close (tof=${tof}mm), backing 1 step")
                                stepAndSettle(ACT_BACK, 1, 2, config.settleMs)
                            } else {
                                lostCycles++
                                if (lostCycles >= 3) {
                                    setState(DockingState.SEARCH, "Lost in align")
                                }
                            }
                            continue
                        }
                        lostCycles = 0
                        alignLoopCount++
                        if (alignLoopCount > 22) {
                            log("ALIGN exceeded 22 steps -> re-searching")
                            alignLoopCount = 0
                            setState(DockingState.SEARCH, "Re-acquiring alignment")
                            continue
                        }

                        val distCm = fusedDistCm(det)
                        val xErr = det.xNorm - config.targetXOffset
                        val mSnap = mcu.snapshot
                        val irFresh = (System.currentTimeMillis() - mSnap.irTimestampMs) < 2500L
                        val irZone = if (irFresh) mSnap.irZone else "--"
                        setState(DockingState.ALIGN_PRECISE, "Align x=${fmt(xErr)} z=${fmt(distCm)}cm IR=$irZone")

                        when {
                            distCm > config.stagingMaxCm -> {
                                alignedStreak = 0
                                log("ALIGN too far (${fmt(distCm)}cm) -> FWD 1")
                                stepAndSettle(ACT_FORWARD, 1, 2, config.settleMs)
                            }
                            distCm < config.stagingMinCm && !rearBlocked -> {
                                alignedStreak = 0
                                log("ALIGN too close (${fmt(distCm)}cm) -> BACK 1")
                                stepAndSettle(ACT_BACK, 1, 2, config.settleMs)
                                if (cliffInterruptFlag == "2" || cliffInterruptFlag == "3" || cliffInterruptFlag == "6") {
                                    rearBlocked = true
                                    log("ALIGN rear cliff detected -> locking rearBlocked=true")
                                }
                            }
                            abs(xErr) > config.alignTurnThresh -> {
                                alignedStreak = 0
                                alignCrabTries = 0
                                val act = if (xErr < 0f) ACT_LOCAL_ROUND_LEFT else ACT_LOCAL_ROUND_RIGHT
                                log("ALIGN turn x=${fmt(xErr)} -> act=$act")
                                stepAndSettle(act, 1, 2, config.settleMs)
                            }
                            abs(xErr) > config.alignXTol && alignCrabTries < 2 && (seenIrSide == null || centerlineDone) -> {
                                alignedStreak = 0
                                alignCrabTries++
                                val act = if (xErr < 0f) ACT_CRAB_LEFT else ACT_CRAB_RIGHT
                                log("ALIGN crab #$alignCrabTries x=${fmt(xErr)} -> act=$act")
                                stepAndSettle(act, 1, 2, config.settleMs)
                            }
                            // Off-Axis Centerline Homing (factory Area==-2):
                            // Once facing 🏠⚡ dead-center, if IR=1/2 (left sector) or IR=3/4 (right sector),
                            // crab laterally at spd=2 (zero yaw twist!) until IR flips across the 2<->3 perpendicular centerline!
                            !centerlineDone && !rearBlocked && (irZone == "1" || irZone == "2" || irZone == "3" || irZone == "4") && centerlineSteps < 6 -> {
                                alignedStreak = 0
                                val side = if (irZone == "1" || irZone == "2") "L" else "R"
                                if (seenIrSide == null) {
                                    seenIrSide = side
                                    val crabAct = if (side == "L") ACT_CRAB_RIGHT else ACT_CRAB_LEFT
                                    centerlineSteps++
                                    log("ALIGN IR-centerline start: IR=$irZone($side) -> crab act=$crabAct (2 steps, spd=2)")
                                    stepAndSettle(crabAct, 2, 2, config.settleMs)
                                } else if (seenIrSide != side) {
                                    // Crossed the physical L<->R (2<->3) perpendicular centerline! Step back 1 to sit on it.
                                    val backCrab = if (side == "R") ACT_CRAB_LEFT else ACT_CRAB_RIGHT
                                    centerlineDone = true
                                    log("ALIGN IR-centerline CROSSED ($seenIrSide -> $side, IR=$irZone)! Settling with act=$backCrab")
                                    stepAndSettle(backCrab, 1, 2, config.settleMs)
                                } else {
                                    val crabAct = if (side == "L") ACT_CRAB_RIGHT else ACT_CRAB_LEFT
                                    centerlineSteps++
                                    log("ALIGN IR-centerline step #$centerlineSteps: still IR=$irZone($side) -> crab act=$crabAct (spd=2)")
                                    stepAndSettle(crabAct, 2, 2, config.settleMs)
                                    if (centerlineSteps >= 6) {
                                        centerlineDone = true
                                        log("ALIGN IR-centerline reached step cap (6) -> proceeding")
                                    }
                                }
                            }
                            else -> {
                                alignedStreak++
                                log("ALIGN OK #$alignedStreak (x=${fmt(xErr)} z=${fmt(distCm)}cm IR=$irZone center=$centerlineDone)")
                                if (alignedStreak >= 2) {
                                    setState(DockingState.BOARDING, "Aligned! Turning 180°")
                                } else {
                                    Thread.sleep(220)
                                }
                            }
                        }
                    }

                    DockingState.BOARDING -> {
                        mcu.sendCommand("AT+LEDOn,7", 300L) // Purple = boarding
                        val deskRaw = padSensor.calibrateFlatDesk()
                        log("BOARDING v2.2 Phase 1 (two-stage 180°): deskCliff=${deskRaw?.joinToString(",") ?: "-"} padThresh=${padSensor.padThresh} lowContrast=${padSensor.lowContrastDesk} backend=${tracker.backend}")

                        // Phase 1: Two-stage zero-overshoot 180° turnaround on flat desk!
                        val turnOut = tracker.turn180(ACT_LOCAL_ROUND_RIGHT)
                        if (!running.get()) return
                        when (turnOut.status) {
                            TurnStatus.CHARGING_DETECTED -> {
                                setState(DockingState.VERIFY_CHARGING, "Charging right after 180°!")
                                continue
                            }
                            TurnStatus.SAFETY_ABORT -> {
                                checkSafety()
                                continue
                            }
                            TurnStatus.TIMEOUT, TurnStatus.STALLED_HOOKED -> {
                                log("BOARDING Phase 1 turn incomplete (${turnOut.status} yaw=${fmt(turnOut.finalRelYawDeg)}°) -> RECOVER")
                                triggerRecovery(++recoveryCount)
                                continue
                            }
                            TurnStatus.OK -> { /* proceed to Phase 2 */ }
                        }

                        // Phase 2: Carry TRUE residual heading from turn180 into BOARDING2!
                        // Example: if turn180 landed at -173°, residual = +7° (ideal pre-lead for ACT_64!);
                        // if turn180 overshot to -198°, residual = -18° -> immediately corrected BEFORE step #1!
                        val turnResidualDeg = (turnOut.finalRelYawDeg + 180f).coerceIn(-45f, 45f)
                        tracker.zeroReference(turnResidualDeg)
                        log("BOARDING2 init: turn180=${fmt(turnOut.finalRelYawDeg)}° -> carried residualYaw=${fmt(turnResidualDeg)}°")

                        // Bipedal CW 180° semicircle lateral compensation (matches factory Area==2 post-turn crab!):
                        // Turning 180° CW via act=22 shifts the body ~2cm to the robot's left (facing away from pad),
                        // causing RA-only hits 10/10 times. Shifting back 2 crab steps puts BOTH heels squarely on-center!
                        val compSteps = profile.turn180CrabCompSteps
                        if (compSteps != 0 && running.get() && checkSafety()) {
                            val crabAct = if (compSteps > 0) ACT_CRAB_RIGHT else ACT_CRAB_LEFT
                            val nSteps = abs(compSteps).coerceAtMost(4)
                            setState(DockingState.BOARDING, "Center shift (${if (compSteps > 0) "R" else "L"} x$nSteps)")
                            log("BOARDING2 post-turn180 semicircle comp: act=$crabAct steps=$nSteps")
                            tracker.moveAndTrack(crabAct, nSteps, 2, 700L * nSteps, 1800L * nSteps, stopAtEnd = false)
                        }
                        var consecutiveYawFixes = 0
                        var noPadBursts = 0
                        var rightOnlyTries = 0
                        var leftOnlyTries = 0
                        var raHits = 0
                        var laHits = 0
                        var straddleShifts = 0
                        var all4BackSteps = 0
                        var reachedPad = false
                        var failFastRecover = false

                        for (cycle in 1..20) {
                            if (!running.get() || !checkSafety()) break
                            if (isChargingNow()) {
                                mcu.emergencyStop()
                                setState(DockingState.VERIFY_CHARGING, "Charging during climb #$cycle!")
                                break
                            }

                            val r = padSensor.read()
                            val relYaw = tracker.currentRelYawDeg()
                            log("BOARDING2 #$cycle: yaw=${fmt(relYaw)}° cliff=${r.rawStr()} pad=[${r.tag()}] (${r.onCount}/4 th=${r.padThresh}) ${r.contact}")

                            if (r.onCount > 0) {
                                reachedPad = true
                                noPadBursts = 0
                            }
                            when (r.contact) {
                                PadContact.BOTH_HEELS, PadContact.THREE_ON, PadContact.ALL_ON -> {
                                    raHits = 0
                                    laHits = 0
                                    straddleShifts = 0
                                }
                                PadContact.RIGHT_ONLY -> {
                                    raHits++
                                    laHits = 0
                                }
                                PadContact.LEFT_ONLY -> {
                                    laHits++
                                    raHits = 0
                                }
                                else -> {}
                            }

                            // Invariant 1: Fail-Fast ONLY if severely twisted (>65°) off/barely on pad!
                            if (r.onCount <= 1 && abs(relYaw) > 65f) {
                                log("BOARDING2 FAIL-FAST: severely crooked yaw=${fmt(relYaw)}° with ${r.onCount}/4 on pad -> clean RECOVER")
                                failFastRecover = true
                                break
                            }

                            // Invariant 1.5: Cumulative Single-Side Straddle Recovery (runs BEFORE needYawFix!)
                            // Prevents the infinite RA-hit -> pre-unhook -> yaw-fix -> RA-hit loop!
                            // Always: unhook FWD(1) -> straighten(0°) -> CRAB at spd=2 (zero yaw twist!) -> pre-lead(+5°).
                            val isRightStraddle = (r.contact == PadContact.RIGHT_ONLY && (raHits >= 2 || r.rf))
                            val isLeftStraddle = (r.contact == PadContact.LEFT_ONLY && (laHits >= 2 || r.lf))
                            if (isRightStraddle || isLeftStraddle) {
                                straddleShifts++
                                if (straddleShifts > 3) {
                                    log("BOARDING2 straddle limit (3) reached without both heels -> clean RECOVER")
                                    failFastRecover = true
                                    break
                                }
                                val crabAct = if (isRightStraddle) ACT_CRAB_RIGHT else ACT_CRAB_LEFT
                                val sideTag = if (isRightStraddle) "R" else "L"
                                val crabSteps = if (straddleShifts >= 2) 3 else 2
                                setState(DockingState.BOARDING, "${sideTag}-straddle #$straddleShifts -> shift $sideTag")
                                log("BOARDING2 ${sideTag}-straddle #$straddleShifts (ra=$raHits la=$laHits yaw=${fmt(relYaw)}°) -> unhook + zero(0°) + CRAB($crabAct,$crabSteps,2)")
                                tracker.moveAndTrack(ACT_FORWARD, 1, 2, 500L, 1400L, stopAtEnd = false)
                                if (!running.get() || !checkSafety()) break
                                // Guarantee both feet are 100% off the 3mm lip before turning/crabbing!
                                if (!padSensor.lowContrastDesk && padSensor.read().onCount > 0) {
                                    log("BOARDING2 ${sideTag}-straddle still on lip -> extra unhook FWD(1,1,2)")
                                    tracker.moveAndTrack(ACT_FORWARD, 1, 2, 500L, 1400L, stopAtEnd = false)
                                    if (!running.get() || !checkSafety()) break
                                }
                                if (abs(tracker.currentRelYawDeg()) > 8f) {
                                    val zOut = tracker.turnToTarget(0f, toleranceDeg = 5f)
                                    if (zOut.status == TurnStatus.CHARGING_DETECTED) {
                                        setState(DockingState.VERIFY_CHARGING, "Charging during straddle straighten!")
                                        break
                                    }
                                    if (zOut.status == TurnStatus.SAFETY_ABORT) {
                                        checkSafety()
                                        break
                                    }
                                }
                                if (!running.get() || !checkSafety()) break
                                tracker.moveAndTrack(crabAct, crabSteps, 2, 700L * crabSteps, 1800L * crabSteps, stopAtEnd = false)
                                if (!running.get() || !checkSafety()) break
                                val postCrabYaw = tracker.currentRelYawDeg()
                                if (postCrabYaw < -4f || postCrabYaw > 12f) {
                                    tracker.turnToTarget(4f, toleranceDeg = 5f)
                                }
                                raHits = 0
                                laHits = 0
                                rightOnlyTries = 0
                                leftOnlyTries = 0
                                consecutiveYawFixes = 0
                                continue
                            }

                            // Invariant 2: On-Pad No-Spin Lock + Tight Pre-Climb Heading Guard!
                            // Never enter an ACT_64 burst already skewed right (<-9°), which causes right heel to pivot -37° on the lip!
                            val needYawFix = when {
                                r.onCount >= 3 -> abs(relYaw) > 38f
                                r.onCount == 2 -> abs(relYaw) > 16f
                                else -> (relYaw < -9f || relYaw > 15f)
                            }
                            if (needYawFix && consecutiveYawFixes < 2) {
                                consecutiveYawFixes++
                                // Whenever a single heel is on the 3mm lip and needs a yaw fix (>14°),
                                // step FWD 1 first so turnToTarget spins freely on flat desk instead of stalling on the lip!
                                if (r.onCount == 1 && abs(relYaw) > 14f) {
                                    log("BOARDING2 pre-unhook single heel (${r.contact}) -> ACT_FORWARD(1,1,2)")
                                    tracker.moveAndTrack(ACT_FORWARD, 1, 2, 500L, 1400L, stopAtEnd = false)
                                }
                                // Pre-aim +4° left before 0/4 climb bursts to neutralize ACT_64's natural right drift!
                                val targetYaw = if (r.onCount <= 1 && relYaw < 0f) 4f else 0f
                                setState(DockingState.BOARDING, "Straighten ${relYaw.toInt()}°->${targetYaw.toInt()}°")
                                val fixOut = tracker.turnToTarget(targetYaw, toleranceDeg = 6f)
                                if (fixOut.status == TurnStatus.CHARGING_DETECTED) {
                                    setState(DockingState.VERIFY_CHARGING, "Charging after yaw trim!")
                                    break
                                }
                                if (fixOut.status == TurnStatus.SAFETY_ABORT) {
                                    checkSafety()
                                    break
                                }
                                if (fixOut.status == TurnStatus.STALLED_HOOKED) {
                                    log("BOARDING2 lip-hook detected -> immediate unhook ACT_FORWARD(1,1,2)")
                                    tracker.moveAndTrack(ACT_FORWARD, 1, 2, 500L, 1400L, stopAtEnd = false)
                                }
                                continue
                            }
                            consecutiveYawFixes = 0

                            // Invariant 3: Factory Area==-13 4-Corner Contact State Machine
                            when (r.contact) {
                                PadContact.ALL_ON -> {
                                    setState(DockingState.BOARDING, "All 4 on pad! Locking coil...")
                                    if (waitForQiHandshake(profile.qiHandshakeMs)) {
                                        setState(DockingState.VERIFY_CHARGING, "Docked cleanly (4/4 on pad)!")
                                        break
                                    }
                                    if (all4BackSteps >= 5) {
                                        log("BOARDING2 all 4 on pad after $all4BackSteps steps -> FINE_DOCK_SEARCH")
                                        break
                                    }
                                    all4BackSteps++
                                    log("BOARDING2 all-4 seat #$all4BackSteps: ACT_BACK(2,1,2)")
                                    tracker.moveAndTrack(ACT_BACK, 1, 2, 550L, 1500L, stopAtEnd = false)
                                }

                                PadContact.THREE_ON -> {
                                    setState(DockingState.BOARDING, "3/4 on pad -> gentle seat")
                                    if (waitForQiHandshake(profile.qiHandshakeMs)) {
                                        setState(DockingState.VERIFY_CHARGING, "Docked (3/4 on pad)!")
                                        break
                                    }
                                    log("BOARDING2 3-corner [${r.tag()}] -> gentle ACT_BACK(2,1,2)")
                                    tracker.moveAndTrack(ACT_BACK, 1, 2, 550L, 1500L, stopAtEnd = false)
                                    if (waitForQiHandshake(profile.qiHandshakeMs)) {
                                        setState(DockingState.VERIFY_CHARGING, "Docked after 3/4 seat!")
                                        break
                                    }
                                }

                                PadContact.BOTH_HEELS -> {
                                    setState(DockingState.BOARDING, "Both heels up! Sliding onto coil")
                                    log("BOARDING2 BOTH HEELS (LA+RA) -> smooth ACT_BACK(2,2,3)")
                                    tracker.moveAndTrack(ACT_BACK, 2, 3, 1400L, 3400L, stopAtEnd = true)
                                    if (waitForQiHandshake(profile.qiHandshakeMs)) {
                                        setState(DockingState.VERIFY_CHARGING, "Docked after both heels climbed!")
                                        break
                                    }
                                }

                                PadContact.RIGHT_ONLY -> {
                                    rightOnlyTries++
                                    setState(DockingState.BOARDING, "RA on pad -> high-lift climb")
                                    log("BOARDING2 RA-only #$rightOnlyTries (straight!) -> climb(${profile.climbActionId},2,${profile.climbSpeed})")
                                    tracker.moveAndTrack(profile.climbActionId, 2, profile.climbSpeed, 2000L, 5000L, stopAtEnd = true, abortYawRange = -34f..34f)
                                }

                                PadContact.LEFT_ONLY -> {
                                    leftOnlyTries++
                                    setState(DockingState.BOARDING, "LA on pad -> high-lift climb")
                                    log("BOARDING2 LA-only #$leftOnlyTries (straight!) -> climb(${profile.climbActionId},2,${profile.climbSpeed})")
                                    tracker.moveAndTrack(profile.climbActionId, 2, profile.climbSpeed, 2000L, 5000L, stopAtEnd = true, abortYawRange = -34f..34f)
                                }

                                PadContact.FRONT_ONLY -> {
                                    setState(DockingState.BOARDING, "Front on pad -> gentle FWD")
                                    log("BOARDING2 front-only [${r.tag()}] -> ACT_FORWARD(1,1,2)")
                                    tracker.moveAndTrack(ACT_FORWARD, 1, 2, 550L, 1400L, stopAtEnd = false)
                                }

                                PadContact.LOW_CONTRAST_BLIND -> {
                                    // Universal Dark-Desk Fallback: optical contrast vs black pad is too small,
                                    // so climb straight with gyro heading lock + full Qi handshake check after every burst!
                                    noPadBursts++
                                    if (noPadBursts > 6) {
                                        log("BOARDING2 dark-desk blind climb reached 6 bursts -> FINE_DOCK_SEARCH")
                                        reachedPad = true
                                        break
                                    }
                                    setState(DockingState.BOARDING, "Dark-desk climb #$noPadBursts/6")
                                    log("BOARDING2 dark-desk climb #$noPadBursts: act=${profile.climbActionId},2,spd=${profile.climbSpeed}")
                                    tracker.moveAndTrack(profile.climbActionId, 2, profile.climbSpeed, 2000L, 5000L, stopAtEnd = true)
                                    if (waitForQiHandshake(profile.qiHandshakeMs)) {
                                        setState(DockingState.VERIFY_CHARGING, "Docked on dark-desk climb #$noPadBursts!")
                                        break
                                    }
                                }

                                PadContact.ALL_OFF, PadContact.UNKNOWN -> {
                                    noPadBursts++
                                    if (noPadBursts > 5) {
                                        log("BOARDING2 no pad contact after 5 bursts -> clean RECOVER")
                                        failFastRecover = true
                                        break
                                    }
                                    if (!reachedPad && noPadBursts == 1) {
                                        // Step 1 on flat desk: smooth ACT_BACK(2,2,2) closes the flat-desk gap straight
                                        // (guard at ±32° ignores normal ±14° bipedal hip sway!)
                                        setState(DockingState.BOARDING, "Backing straight to pad lip")
                                        log("BOARDING2 flat-desk back-in #1: ACT_BACK(2,2,2)")
                                        tracker.moveAndTrack(ACT_BACK, 2, 2, 1200L, 2800L, stopAtEnd = true, abortYawRange = -32f..32f)
                                    } else {
                                        // Full 2-step bipedal high-lift climb (both heels complete a stride over the 3mm lip!)
                                        setState(DockingState.BOARDING, "High-lift climb #$noPadBursts/5")
                                        log("BOARDING2 climb #$noPadBursts: act=${profile.climbActionId},2,spd=${profile.climbSpeed}")
                                        tracker.moveAndTrack(profile.climbActionId, 2, profile.climbSpeed, 2000L, 5000L, stopAtEnd = true, abortYawRange = -32f..32f)
                                    }
                                    if (waitForQiHandshake(550L)) {
                                        setState(DockingState.VERIFY_CHARGING, "Docked on climb #$noPadBursts!")
                                        break
                                    }
                                }
                            }
                        }

                        val pAfter = power.refreshSysfs()
                        val padExit = padSensor.read()
                        log("BOARDING2 exit: state=$state reachedPad=$reachedPad onPad=${padExit.onCount}/4 failFast=$failFastRecover yaw=${fmt(tracker.currentRelYawDeg())}° pwr=${pAfter.pluggedName()}/ac=${pAfter.acOnline}/${pAfter.currentUa / 1000}mA")

                        if (running.get() && state == DockingState.BOARDING) {
                            when {
                                isChargingNow() -> setState(DockingState.VERIFY_CHARGING, "Charging confirmed!")
                                reachedPad && !failFastRecover && (padSensor.lowContrastDesk || padExit.onCount >= 2) ->
                                    setState(DockingState.FINE_DOCK_SEARCH, "Micro-searching coil sweet spot")
                                else -> triggerRecovery(++recoveryCount)
                            }
                        }
                    }

                    DockingState.FINE_DOCK_SEARCH -> {
                        mcu.sendCommand("AT+LEDOn,6", 300L) // Yellow = fine search
                        // First pause 1.2s motionless in case Qi is mid-rehandshake on the current spot!
                        if (waitForQiHandshake(1200L)) {
                            setState(DockingState.VERIFY_CHARGING, "Re-locked coil motionless!")
                            continue
                        }
                        // Pad-bounded gentle 1-step micro-search (FWD first in case last BACK slightly overshot dot!)
                        val pattern = listOf(
                            ACT_FORWARD to "FWD",
                            ACT_BACK to "BACK",
                            ACT_BACK to "BACK",
                            ACT_CRAB_LEFT to "CRAB_L",
                            ACT_CRAB_RIGHT to "CRAB_R",
                            ACT_CRAB_RIGHT to "CRAB_R",
                            ACT_FORWARD to "FWD",
                            ACT_BACK to "BACK"
                        )
                        var hit = false
                        for ((idx, pair) in pattern.withIndex()) {
                            if (!running.get() || !checkSafety()) break
                            val padNow = padSensor.read()
                            if (padNow.contact == PadContact.ALL_OFF) {
                                log("FINE_SEARCH stepped off pad (0/4) -> aborting sweep to clean RECOVER")
                                break
                            }
                            val (act, label) = pair
                            setState(DockingState.FINE_DOCK_SEARCH, "Sweep ${idx + 1}/${pattern.size}: $label (${padNow.onCount}/4)")
                            stepAndSettle(act, 1, 2, profile.qiHandshakeMs + 300L)
                            val p = power.refreshSysfs()
                            log("FINE_SEARCH ${idx + 1}/${pattern.size}: $label pad=[${padNow.tag()}] pwr=${p.pluggedName()}/ac=${p.acOnline}/${p.currentUa / 1000}mA")
                            if (isChargingNow()) {
                                mcu.emergencyStop()
                                hit = true
                                setState(DockingState.VERIFY_CHARGING, "Sweet spot hit ($label)!")
                                break
                            }
                        }
                        if (!hit && running.get()) {
                            triggerRecovery(++recoveryCount)
                        }
                    }

                    DockingState.VERIFY_CHARGING -> {
                        mcu.emergencyStop()
                        val tStart = System.currentTimeMillis()
                        var stable = true
                        var currentSumMa = 0L
                        var currentSamples = 0
                        var consecutiveMisses = 0
                        var sawChargingCount = 0
                        while (running.get() && (System.currentTimeMillis() - tStart) < config.chargeConfirmMs) {
                            val elapsed = System.currentTimeMillis() - tStart
                            val pNow = power.refreshSysfs()
                            val chg = isChargingNow()
                            if (chg) {
                                consecutiveMisses = 0
                                sawChargingCount++
                                currentSumMa += (pNow.currentUa / 1000)
                                currentSamples++
                                setState(DockingState.VERIFY_CHARGING, "Confirming charge ${elapsed}ms (${pNow.currentUa / 1000}mA)")
                            } else {
                                consecutiveMisses++
                                // Real WPC Qi negotiation (and 98-100% FULL battery EOC cutoff) can blink ac=0 briefly!
                                // Only declare charge dropped after 4 consecutive misses (~1000ms continuous loss),
                                // and NEVER kick a 98-100% full battery off the pad if it already saw ac=1 on-pad!
                                if (pNow.level >= 98 && sawChargingCount >= 2) {
                                    log("VERIFY_CHARGING: battery ${pNow.level}% FULL (EOC toggle tolerated after $sawChargingCount hits)")
                                    break
                                }
                                if (consecutiveMisses >= 4) {
                                    log("Charge dropped continuously for ${consecutiveMisses * 250}ms at ${elapsed}ms -> FINE_DOCK_SEARCH")
                                    stable = false
                                    break
                                }
                                setState(DockingState.VERIFY_CHARGING, "Qi settle blink ($consecutiveMisses/4)...")
                            }
                            Thread.sleep(250)
                        }
                        if (stable && running.get()) {
                            // IRON RULE (verified in v231_trial.log):
                            // Never step off a confirmed 2s wireless charge! While Camera2 + 50fps vision + servos are
                            // still active, battery current_now reads negative (~-1.2A) until AutoDock exits & releases MCU.
                            val p = power.refreshSysfs()
                            val avgMa = if (currentSamples > 0) (currentSumMa / currentSamples).toInt() else (p.currentUa / 1000)
                            mcu.sendCommand("AT+LEDOn,2", 300L) // Green = DOCKED!
                            val durSec = (System.currentTimeMillis() - startMs) / 1000f
                            log("DOCKED SUCCESS in ${fmt(durSec)}s! pwr=${p.level}% ${p.pluggedName()} ac=${p.acOnline} cur=${avgMa}mA")
                            setState(DockingState.DOCKED, "Docked in ${fmt(durSec)}s! (ac=${p.acOnline})")
                            running.set(false)
                            return
                        } else if (running.get()) {
                            setState(DockingState.FINE_DOCK_SEARCH, "Re-locking sweet spot")
                        }
                    }

                    DockingState.RECOVER -> {
                        mcu.sendCommand("AT+LEDOn,4", 300L) // Orange = recover
                        log("RECOVER #$recoveryCount: enforcing strict flat-desk exit invariant")
                        // Strict Flat-Desk Exit Invariant: walk forward until ALL 4 corners are clearly off the pad,
                        // stopping early if ToF detects a book/wall obstacle < 120mm ahead!
                        for (exitStep in 1..4) {
                            if (!running.get() || !checkSafety()) break
                            val r = padSensor.read()
                            val tof = mcu.readTofMm() ?: mcu.snapshot.tofMm
                            log("RECOVER exit #$exitStep: pad=[${r.tag()}] offPad=${padSensor.isClearlyOffPad(r)} tof=${tof}mm")
                            if (padSensor.lowContrastDesk) {
                                // Dark desk: cannot distinguish pad optically -> take 3 safe forward steps if ToF clear
                                if (tof <= 0 || tof > 140) {
                                    stepAndSettle(ACT_FORWARD, 3, 2, 600L)
                                }
                                break
                            }
                            if (padSensor.isClearlyOffPad(r)) {
                                // Step 2 extra steps clear of the pad lip if ToF is open so TURN180 never snags!
                                if (tof <= 0 || tof > 180) {
                                    stepAndSettle(ACT_FORWARD, 2, 2, 500L)
                                }
                                break
                            }
                            if (tof in 25..120) {
                                log("RECOVER obstacle ahead (tof=${tof}mm) -> stopping forward exit")
                                break
                            }
                            stepAndSettle(ACT_FORWARD, 2, 2, 550L)
                        }
                        if (!running.get() || !checkSafety()) continue

                        mcu.emergencyStop()
                        Thread.sleep(350)
                        val recTurn = tracker.turn180(ACT_LOCAL_ROUND_RIGHT)
                        if (recTurn.status == TurnStatus.STALLED_HOOKED && running.get() && checkSafety()) {
                            log("RECOVER turn180 stalled -> stepping FWD(2) to clear obstacle")
                            stepAndSettle(ACT_FORWARD, 2, 2, 550L)
                        }
                        searchSteps = 0
                        lostCycles = 0
                        mcu.sendCommand("AT+LEDOn,8", 300L)
                        setState(DockingState.SEARCH, "Re-searching after clean recovery")
                    }

                    else -> return
                }
            }
        } catch (_: InterruptedException) {
            log("FSM thread interrupted")
        } catch (e: Exception) {
            Log.e(TAG, "FSM unexpected error", e)
            abort("Error: ${e.message}")
        } finally {
            try {
                heading?.stopSession()
            } catch (_: Exception) {
            }
        }
    }

    private fun triggerRecovery(count: Int) {
        if (count > config.maxRecoveries) {
            abort("Failed after ${config.maxRecoveries} docking attempts")
            return
        }
        setState(DockingState.RECOVER, "Clean retry $count/${config.maxRecoveries}")
    }

    private fun checkSafety(): Boolean {
        val snap = mcu.snapshot
        if (snap.fallDown) {
            abort("Safety: Robot fallDown detected")
            return false
        }
        if (snap.dangling) {
            mcu.emergencyStop()
            setState(DockingState.PAUSED_DANGLING, "Picked up - waiting to land")
            while (running.get() && mcu.snapshot.dangling) {
                Thread.sleep(300)
            }
            if (running.get()) {
                Thread.sleep(1000)
                setState(DockingState.SEARCH, "Resumed after landing")
            }
            return false
        }
        val cliff = cliffInterruptFlag
        if (cliff != null) {
            cliffInterruptFlag = null
            val code = cliff.trim().toIntOrNull()
            if (code == 0 || code == 9) return true
            val now = System.currentTimeMillis()
            if (now - lastCliffTs < 15_000L) cliffCountRecent++ else cliffCountRecent = 1
            lastCliffTs = now
            log("CLIFF SAFETY TRIGGERED (code=$cliff) count=$cliffCountRecent state=$state")
            mcu.emergencyStop()
            Thread.sleep(150)

            // Verified hardware cliff direction mapping (1..8 active edges; 0 and 9 safe):
            val escape = when {
                code == 1 || code == 4 || code == 8 -> ACT_BACK
                code == 2 || code == 3 || code == 6 -> ACT_FORWARD
                code == 5 -> ACT_CRAB_RIGHT
                code == 7 -> ACT_CRAB_LEFT
                else -> ACT_STAND
            }
            if (escape != ACT_STAND) {
                // Retreat 2 slow steps away from edge if hit during BOARDING/EXPLORE, else 1 step
                val retreatSteps = if (state == DockingState.BOARDING || state == DockingState.EXPLORE) 2 else 1
                log("CLIFF SAFE RETREAT: code=$cliff -> act=$escape ($retreatSteps slow steps)")
                stepAndSettle(escape, retreatSteps, 2, 550L)
            }
            // Resilient cliff recovery (v2.3):
            // Only ABORT if trapped (3+ cliff hits within 15s). Otherwise turn ~90° away into open desk
            // and re-enter SEARCH so the robot re-identifies the charger and tries from a safer angle!
            if (cliffCountRecent >= 3) {
                abort("Safety: Trapped near cliff edge (code=$cliff x$cliffCountRecent) - stopped safely")
                return false
            }
            if (state == DockingState.BOARDING || state == DockingState.FINE_DOCK_SEARCH || state == DockingState.EXPLORE) {
                if (cliffInterruptFlag == null && running.get()) {
                    log("CLIFF RECOVER: turning away from edge and re-searching charger")
                    stepAndSettle(ACT_LOCAL_ROUND_RIGHT, 4, 2, 550L)
                }
                setState(DockingState.SEARCH, "Re-acquiring charger safely")
            }
            return false
        }
        return true
    }

    private fun stepAndSettle(actionId: Int, steps: Int, speed: Int, settleMs: Long) {
        val res = mcu.move(actionId, steps, speed, 1200L)
        if (res != null && res.contains("Err")) {
            log("MOVE($actionId,$steps,$speed) -> $res (retrying after 300ms)")
            Thread.sleep(300)
            mcu.move(actionId, steps, speed, 1200L)
        }
        val stepTimeMs = when (actionId) {
            ACT_FORWARD, ACT_BACK -> 480L * steps
            ACT_LOCAL_ROUND_LEFT, ACT_LOCAL_ROUND_RIGHT -> 420L * steps
            ACT_CRAB_LEFT, ACT_CRAB_RIGHT -> 520L * steps
            else -> 380L * steps
        }
        val deadline = System.currentTimeMillis() + stepTimeMs + settleMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            if (cliffInterruptFlag != null) return
            if (mcu.snapshot.dangling || mcu.snapshot.fallDown) return
            if (state == DockingState.BOARDING || state == DockingState.FINE_DOCK_SEARCH) {
                if (isChargingNow()) {
                    mcu.emergencyStop()
                    return
                }
            }
            Thread.sleep(40)
        }
    }

    private fun waitForQiHandshake(maxMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            if (cliffInterruptFlag != null || mcu.snapshot.dangling || mcu.snapshot.fallDown) return false
            if (isChargingNow()) {
                mcu.emergencyStop()
                return true
            }
            Thread.sleep(60)
        }
        return false
    }

    private fun awaitFreshDetection(maxWaitMs: Long): HouseBoltDetection? {
        val reqTs = System.currentTimeMillis() + 60L
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            val (det, detTs) = latestDetectionProvider()
            if (det != null && detTs >= reqTs) {
                return det
            }
            Thread.sleep(35)
        }
        return null
    }

    private fun fusedDistCm(det: HouseBoltDetection): Float {
        val tofMm = mcu.snapshot.tofMm
        if (tofMm in 60..280) {
            val tofCm = tofMm / 10f
            if (abs(tofCm - det.estDistCm) < 5.0f) {
                return tofCm * 0.4f + det.estDistCm * 0.6f
            }
        }
        return det.estDistCm
    }

    private fun isChargingNow(): Boolean {
        val p = power.refreshSysfs()
        return p.isCharging || p.acOnline == 1 || p.currentUa > 40_000
    }

    private fun abort(msg: String) {
        log("ABORT: $msg")
        mcu.emergencyStop()
        mcu.sendCommand("AT+LEDOn,1", 300L) // Red = error/abort
        setState(DockingState.ABORTED, msg)
        running.set(false)
    }

    private fun setState(next: DockingState, detail: String) {
        state = next
        onStateChanged(next, detail)
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        logSink("[FSM] $msg")
    }

    private fun fmt(v: Float): String = String.format("%.2f", v)
}
