package com.ltp.autodocking

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.TextureView
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * LTP Auto-Docking v0.2 (M2 Vision + M3 Docking FSM)
 * Circular 480x480 HUD with live HouseBoltDetector overlay, DOCK/STOP & SNAP controls,
 * head-touch E-STOP during docking, and ADB intent hooks:
 *   am start -n com.ltp.autodocking/.MainActivity --es cmd dock --ei delay 15
 *   am start -n com.ltp.autodocking/.MainActivity --es cmd stop
 *   am start -n com.ltp.autodocking/.MainActivity --es cmd probe
 *   am start -n com.ltp.autodocking/.MainActivity --es cmd snap --es tag home_30cm
 *   am start -n com.ltp.autodocking/.MainActivity --es cmd release
 */
class MainActivity : Activity(), McuSerialBridge.Listener {
    companion object {
        private const val TAG = "AutoDockMain"
        private const val REQ_PERMS = 1001
    }

    private val logDir: File by lazy { File(getExternalFilesDir(null), "logs") }
    private val capDir: File by lazy { File(getExternalFilesDir(null), "captures") }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val visionExecutor = Executors.newSingleThreadExecutor()

    private lateinit var handoff: LetianpaiHandoff
    private lateinit var mcu: McuSerialBridge
    private lateinit var power: PowerMonitor
    private lateinit var calStore: CalibrationStore
    private lateinit var camera: Camera2FrameSource
    private lateinit var detector: HouseBoltDetector
    private lateinit var fsm: DockingFsmController

    private lateinit var textureView: TextureView
    private lateinit var visionOverlay: VisionOverlayView
    private lateinit var statusHeader: TextView
    private lateinit var telemetryText: TextView
    private lateinit var logTailText: TextView
    private lateinit var dockBtn: Button
    private lateinit var autoBtn: Button

    @Volatile
    private var mcuAcquired = false
    @Volatile
    private var visionBusy = false
    @Volatile
    private var latestDet: HouseBoltDetection? = null
    @Volatile
    private var latestDetTs = 0L
    @Volatile
    private var lastDetectMs = 0f

    private var frameCounter = 0L
    private var snapCounter = 0
    private var fsmDetail = "Ready (Tap DOCK or head to SNAP)"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTurnScreenOn(true)
        setShowWhenLocked(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        handoff = LetianpaiHandoff(this)
        mcu = McuSerialBridge()
        mcu.listener = this
        power = PowerMonitor(this)
        calStore = CalibrationStore(this)
        camera = Camera2FrameSource(this, 640, 480)
        detector = HouseBoltDetector(640, 480)

        fsm = DockingFsmController(
            mcu = mcu,
            power = power,
            calStore = calStore,
            latestDetectionProvider = { latestDet to latestDetTs },
            logSink = { line -> appendSessionLog(line) },
            onStateChanged = { st, detail ->
                fsmDetail = detail
                postLog("${st.name}: $detail")
                updateDockButton()
                refreshHud()
                if (st == DockingState.DOCKED) {
                    // Show green DOCKED status for 3s, then release serial, stop Camera2/vision, and return to stock charging UI!
                    worker.execute {
                        Thread.sleep(3000)
                        if (!fsm.isRunning()) {
                            if (mcu.isOpen()) mcu.sendCommand("AT+LEDOff", 250L)
                            releaseMcuSerial()
                            mainHandler.post { finish() }
                        }
                    }
                }
            }
        )

        buildCircularHud()
        requestNeededPermissions()

        if (AutoDockMonitorService.isEnabled(this)) {
            startForegroundService(Intent(this, AutoDockMonitorService::class.java))
        }

        power.onChanged = { refreshHud() }
        power.start()

        camera.onYFrame = { yData, w, h, seq ->
            frameCounter = seq
            if (!visionBusy) {
                visionBusy = true
                visionExecutor.execute {
                    try {
                        val t0 = System.nanoTime()
                        val det = detector.detect(yData)
                        lastDetectMs = (System.nanoTime() - t0) / 1_000_000f
                        if (det != null) {
                            latestDet = det
                            latestDetTs = System.currentTimeMillis()
                        } else if (System.currentTimeMillis() - latestDetTs > 350L) {
                            latestDet = null
                        }
                        visionOverlay.updateDetection(latestDet, w, h)
                    } finally {
                        visionBusy = false
                    }
                    if (seq % 5L == 0L) refreshHud()
                }
            }
        }

        worker.execute {
            acquireMcuSerial()
            handleCommandIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            worker.execute { handleCommandIntent(intent) }
        }
    }

    private fun buildCircularHud() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    if (hasCameraPermission()) {
                        camera.start(st)
                    }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    camera.stop()
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        root.addView(textureView)

        visionOverlay = VisionOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(visionOverlay)

        // Subtle scrim for legibility over camera preview
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(44, 72, 44, 34)
            setBackgroundColor(Color.argb(95, 0, 0, 0))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        statusHeader = TextView(this).apply {
            text = "AUTO DOCK · IDLE"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        overlay.addView(statusHeader)

        telemetryText = TextView(this).apply {
            text = "Initializing MCU & Vision..."
            setTextColor(Color.parseColor("#F5F5F7"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 4)
        }
        overlay.addView(telemetryText)

        logTailText = TextView(this).apply {
            text = fsmDetail
            setTextColor(Color.parseColor("#2997FF"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(0, 4, 0, 8)
        }
        overlay.addView(
            logTailText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 14)
        }

        dockBtn = makePillButton("DOCK", "#2997FF") {
            worker.execute {
                if (fsm.isRunning()) {
                    fsm.stop("Stopped by user")
                } else {
                    if (!mcuAcquired) acquireMcuSerial()
                    detector.resetTracker()
                    fsm.start(delaySeconds = 3)
                }
            }
        }
        autoBtn = makePillButton(
            if (AutoDockMonitorService.isEnabled(this)) "AUTO:ON" else "AUTO:OFF",
            if (AutoDockMonitorService.isEnabled(this)) "#30D158" else "#272729"
        ) {
            val next = !AutoDockMonitorService.isEnabled(this)
            AutoDockMonitorService.setEnabled(this, next)
            updateAutoButton()
            postLog(if (next) "Auto-dock ON (<=35% / idle / night)" else "Auto-dock OFF")
        }
        val calBtn = makePillButton("CAL", "#272729") {
            worker.execute {
                if (fsm.isRunning()) {
                    postLog("Stop docking before CAL")
                    return@execute
                }
                if (!mcuAcquired) acquireMcuSerial()
                postLog("Calibrating charging pad fingerprint...")
                val rep = fsm.calibrateStaticPad()
                postLog(rep.lines().firstOrNull { it.startsWith("CLIFFR_AVG") } ?: "CAL_PAD DONE")
                refreshHud()
            }
        }.apply {
            setOnLongClickListener {
                worker.execute { captureFrame("manual") }
                true
            }
        }

        val lpBtn = LinearLayout.LayoutParams(112, 52).apply {
            setMargins(6, 0, 6, 0)
        }
        btnRow.addView(dockBtn, lpBtn)
        btnRow.addView(autoBtn, lpBtn)
        btnRow.addView(calBtn, lpBtn)
        overlay.addView(btnRow)

        root.addView(overlay)
        setContentView(root)
    }

    private fun makePillButton(label: String, hexColor: String, onClick: () -> Unit): Button {
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor(hexColor))
            cornerRadius = 28f
        }
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            background = bg
            isAllCaps = false
            setOnClickListener { onClick() }
        }
    }

    private fun updateDockButton() {
        val active = fsm.isRunning()
        mainHandler.post {
            dockBtn.text = if (active) "STOP" else "DOCK"
            (dockBtn.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (active) "#FF453A" else "#2997FF")
            )
        }
    }

    private fun updateAutoButton() {
        val enabled = AutoDockMonitorService.isEnabled(this)
        mainHandler.post {
            autoBtn.text = if (enabled) "AUTO:ON" else "AUTO:OFF"
            (autoBtn.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (enabled) "#30D158" else "#272729")
            )
        }
    }

    private fun requestNeededPermissions() {
        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    private fun hasCameraPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req == REQ_PERMS && hasCameraPermission() && textureView.isAvailable) {
            camera.start(textureView.surfaceTexture)
        }
    }

    private fun acquireMcuSerial(): Boolean {
        if (mcuAcquired && mcu.isOpen()) return true
        postLog("Acquiring /dev/ttyS5...")
        val bound = handoff.bindAndWait(3000L)
        if (bound) {
            handoff.requestReleaseSerial()
            Thread.sleep(300)
        }
        val opened = mcu.open()
        mcuAcquired = opened
        if (opened) {
            mcu.readVersion()
            mcu.sendCommand("AT+FunCtr,3,1", 500L, expectPayload = true) // Foot servo power ON
            mcu.sendCommand("AT+FunCtr,5,1", 500L, expectPayload = true) // CRITICAL: Foot cliff + ToF sensor power ON!
            Thread.sleep(150)
            mcu.sendCommand("AT+TofSet,1,800", 500L)
            postLog("Ready · Tap DOCK or head to SNAP")
        } else {
            postLog("ERR: Cannot open /dev/ttyS5")
        }
        refreshHud()
        return opened
    }

    private fun releaseMcuSerial() {
        if (fsm.isRunning()) fsm.stop("Releasing MCU")
        if (mcu.isOpen()) mcu.close()
        val bound = handoff.bindAndWait(1500L)
        if (bound) {
            handoff.requestReclaimSerial()
        }
        mcuAcquired = false
        handoff.unbind()
        postLog("Released ttyS5 to LTPMcuService")
    }

    private fun handleCommandIntent(intent: Intent?) {
        val cmd = intent?.getStringExtra("cmd") ?: return
        Log.i(TAG, "Handling intent cmd=$cmd")
        when (cmd) {
            "dock" -> {
                val delay = intent.getIntExtra("delay", 0)
                if (!mcuAcquired) acquireMcuSerial()
                detector.resetTracker()
                fsm.start(delaySeconds = delay)
                updateDockButton()
            }
            "stop" -> {
                fsm.stop("ADB stop")
                updateDockButton()
            }
            "probe" -> runM1Probe()
            "cal_pad" -> {
                if (!mcuAcquired) acquireMcuSerial()
                val rep = fsm.calibrateStaticPad()
                postLog(rep.lines().firstOrNull { it.startsWith("CLIFFR_AVG") } ?: "CAL_PAD DONE")
                refreshHud()
            }
            "bench_gait" -> {
                if (!mcuAcquired) acquireMcuSerial()
                val act = intent.getIntExtra("act", 64)
                val steps = intent.getIntExtra("steps", 2)
                val spd = intent.getIntExtra("spd", 3)
                val rep = fsm.benchSingleGait(act, steps, spd)
                postLog(rep)
                refreshHud()
            }
            "set_cal" -> {
                var p = calStore.load()
                if (intent.hasExtra("climb_act")) p = p.copy(climbActionId = intent.getIntExtra("climb_act", p.climbActionId))
                if (intent.hasExtra("climb_spd")) p = p.copy(climbSpeed = intent.getIntExtra("climb_spd", p.climbSpeed))
                if (intent.hasExtra("pad_th")) p = p.copy(padThreshOverride = intent.getIntExtra("pad_th", p.padThreshOverride))
                if (intent.hasExtra("qi_ms")) p = p.copy(qiHandshakeMs = intent.getIntExtra("qi_ms", p.qiHandshakeMs.toInt()).toLong())
                if (intent.hasExtra("fiag")) p = p.copy(preferHardwareFiAg = intent.getBooleanExtra("fiag", p.preferHardwareFiAg))
                if (intent.hasExtra("ir_center")) p = p.copy(enableIrCenterline = intent.getBooleanExtra("ir_center", p.enableIrCenterline))
                if (intent.hasExtra("turn_crab")) p = p.copy(turn180CrabCompSteps = intent.getIntExtra("turn_crab", p.turn180CrabCompSteps))
                calStore.save(p)
                appendSessionLog("CAL_UPDATED: ${p.summary()}")
                postLog("CAL: ${p.summary()}")
                refreshHud()
            }
            "snap" -> captureFrame(intent.getStringExtra("tag") ?: "adb")
            "at" -> {
                val payload = intent.getStringExtra("payload") ?: return
                if (!mcuAcquired) acquireMcuSerial()
                val expectData = intent.getBooleanExtra("payload_res", true)
                val res = mcu.sendCommand(payload, 1000L, expectPayload = expectData)
                appendSessionLog("AT $payload => ${res ?: "TIMEOUT"}")
                postLog("$payload -> ${res ?: "TIMEOUT"}")
            }
            "move" -> {
                val action = intent.getIntExtra("action", 0)
                val steps = intent.getIntExtra("steps", 1)
                val speed = intent.getIntExtra("speed", 3)
                if (!mcuAcquired) acquireMcuSerial()
                val res = mcu.move(action, steps, speed, 1500L)
                appendSessionLog("MOVE($action,$steps,$speed) => ${res ?: "TIMEOUT"}")
                postLog("MOVE $action,$steps,$speed -> $res")
            }
            "release" -> {
                releaseMcuSerial()
                mainHandler.post { finish() }
            }
        }
    }

    private fun runM1Probe() {
        if (!mcuAcquired && !acquireMcuSerial()) return
        val sb = StringBuilder()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        sb.appendLine("=== PROBE @ $ts ===")
        val cmds = listOf(
            "AT+VerR" to true,
            "AT+FunCtr,3,1" to false,
            "AT+FunCtr,5,1" to false,
            "AT+TofSet,1,800" to false,
            "AT+CLIFFR" to true,
            "AT+AGID" to true,
            "AT+AG,2" to true
        )
        for ((c, expectData) in cmds) {
            val res = mcu.sendCommand(c, 600L, expectPayload = expectData)
            sb.appendLine("$c => ${res ?: "TIMEOUT"}")
            Thread.sleep(60)
        }
        val det = latestDet
        val pwr = power.refreshSysfs()
        sb.appendLine("VISION det=${if (det != null) "HIT x=${String.format("%.3f", det.xNorm)} z=${String.format("%.1f", det.estDistCm)}cm h=${det.height}" else "NONE"} ms=${String.format("%.1f", lastDetectMs)}")
        sb.appendLine("POWER level=${pwr.level}% ${pwr.pluggedName()}(${pwr.plugged}) ac=${pwr.acOnline} ${pwr.currentUa}uA")
        val report = sb.toString()
        Log.i(TAG, report)
        appendSessionLog(report)
        postLog("PROBE OK · vis=${String.format("%.1f", lastDetectMs)}ms")
        refreshHud()
    }

    private fun captureFrame(tag: String) {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTag = tag.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val snap = mcu.snapshot
        val pwr = power.refreshSysfs()
        val det = latestDet
        val cliff = if (mcu.isOpen() && !fsm.isRunning()) mcu.readCliffAdc() else null
        val fname = "${ts}_${safeTag}_ir${snap.irZone}_tof${snap.tofMm}.png"
        val outFile = File(capDir, fname)
        val ok = camera.saveLatestPng(outFile)
        if (ok) {
            snapCounter++
            if (mcu.isOpen() && !fsm.isRunning()) {
                mcu.sendCommand("AT+LEDOn,2", 250L)
                Thread.sleep(180)
                mcu.sendCommand("AT+LEDOff", 250L)
            }
        }
        val visInfo = if (det != null) {
            "HIT(x=${String.format("%.2f", det.xNorm)},z=${String.format("%.1f", det.estDistCm)}cm,h=${det.height})"
        } else "MISS"
        val msg = if (ok) {
            "SNAP #$snapCounter: $fname | vis=$visInfo ir=${snap.irZone} tof=${snap.tofMm} cliff=${cliff?.joinToString(",") ?: "-"} pwr=${pwr.level}% ${pwr.pluggedName()} ac=${pwr.acOnline} ${pwr.currentUa}uA"
        } else {
            "SNAP FAIL: no camera frame"
        }
        Log.i(TAG, msg)
        appendSessionLog(msg)
        postLog(if (ok) "SNAP #$snapCounter ($visInfo)" else msg)
        refreshHud()
    }

    private fun appendSessionLog(text: String) {
        try {
            logDir.mkdirs()
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            File(logDir, "autodock_session.log").appendText("[$ts] $text\n")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write session log", e)
        }
    }

    private fun postLog(msg: String) {
        mainHandler.post { logTailText.text = msg }
    }

    private fun refreshHud() {
        val m = mcu.snapshot
        val p = power.snapshot
        val d = latestDet
        val st = fsm.state
        val visLine = if (d != null) {
            String.format(Locale.US, "VIS:LOCK x=%+.2f z=%.0fcm (%.0fms)", d.xNorm, d.estDistCm, lastDetectMs)
        } else {
            String.format(Locale.US, "VIS:----  (%.0fms)  SNAP:#%d", lastDetectMs, snapCounter)
        }
        val hud = buildString {
            appendLine(visLine)
            appendLine("IR:${m.irZone}  ToF:${m.tofMm}mm  CLIFF:${m.cliffAlert}")
            appendLine("PWR:${p.level}% ${p.pluggedName()} ac=${p.acOnline} ${p.currentUa / 1000}mA")
        }
        mainHandler.post {
            statusHeader.text = "AUTO DOCK · ${st.name}"
            telemetryText.text = hud
            statusHeader.setTextColor(
                when {
                    m.cliffAlert != "OK" || st == DockingState.ABORTED -> Color.parseColor("#FF453A")
                    st == DockingState.DOCKED || p.isCharging -> Color.parseColor("#30D158")
                    d != null -> Color.parseColor("#2997FF")
                    else -> Color.WHITE
                }
            )
        }
    }

    override fun onSnapshotUpdated(snapshot: McuSensorSnapshot) {
        refreshHud()
    }

    override fun onCliffAlert(direction: String, rawLine: String) {
        Log.w(TAG, "CLIFF GUARD: $direction ($rawLine)")
        appendSessionLog("CLIFF_ALERT: $rawLine")
        fsm.notifyCliffInterrupt(direction)
        refreshHud()
    }

    override fun onTouch(touchType: String) {
        if (fsm.isRunning()) {
            // Instant human emergency stop on head tap during docking!
            worker.execute {
                fsm.stop("Head touch E-STOP")
                updateDockButton()
            }
        } else if (touchType == "1") {
            worker.execute { captureFrame("touch") }
        }
    }

    override fun onStart() {
        super.onStart()
        // Re-acquire serial only when user brings AutoDock back to foreground (not during cmd=release finish)
        if (!isFinishing && !mcuAcquired && !fsm.isRunning()) {
            worker.execute {
                if (!isFinishing && !mcuAcquired) acquireMcuSerial()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // CRITICAL: Always return /dev/ttyS5 to stock LTPMcuService the instant AutoDock goes to background
        // (unless actively docking), so stock dancing/walking/pet-mode NEVER loses leg control!
        if (!fsm.isRunning()) {
            worker.execute {
                if (!fsm.isRunning() && (mcuAcquired || mcu.isOpen())) {
                    releaseMcuSerial()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (fsm.isRunning()) fsm.stop("Activity destroyed")
        camera.stop()
        power.stop()
        try {
            if (mcu.isOpen()) mcu.close()
            if (mcuAcquired) {
                handoff.requestReclaimSerial()
                mcuAcquired = false
            }
            handoff.unbind()
        } catch (_: Exception) {
        }
        visionExecutor.shutdownNow()
        worker.shutdownNow()
    }
}
