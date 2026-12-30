package com.audiohaptics.demo

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.audiohaptics.AndroidHapticBackend
import com.audiohaptics.DspConfig
import com.audiohaptics.HapticDriver
import com.audiohaptics.HapticDriverConfig
import com.audiohaptics.HapticEvent
import com.audiohaptics.HapticTimelineParser
import com.audiohaptics.HapticType
import com.audiohaptics.LiveVisualizerCapture
import com.audiohaptics.MotorMode
import com.audiohaptics.OfflineTimelinePlayer
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val eventLogLines = ArrayDeque<String>(MAX_LOG_LINES)

    private lateinit var backend: AndroidHapticBackend
    private lateinit var driver: HapticDriver
    private var liveCapture: LiveVisualizerCapture? = null
    private var offlinePlayer: OfflineTimelinePlayer? = null
    private var playbackCaptureService: PlaybackCaptureService? = null
    private var playbackCaptureServiceBound = false
    private var requestingPlaybackCapture = false
    private var pendingProjectionResult: Pair<Int, Intent>? = null

    private var currentMode: MotorMode = MotorMode.ERM
    private var enableSnare: Boolean = true
    private var enableMacro: Boolean = true
    private var enableBassline: Boolean = false
    private var useLraPrimitives: Boolean = false
    private var amplitudeScale: Float = 1.0f

    private var isLiveActive: Boolean = false
    private var isDemoPlaying: Boolean = false
    private var demoStartRealtimeMs: Long = 0L

    // UI references
    private lateinit var capabilityBadge: TextView
    private lateinit var ermBtn: Button
    private lateinit var lraBtn: Button
    private lateinit var liveToggleBtn: Button
    private lateinit var liveStatusText: TextView
    private lateinit var lastEventPill: TextView
    private lateinit var bassBar: ProgressBar
    private lateinit var snareBar: ProgressBar
    private lateinit var fullBar: ProgressBar
    private lateinit var snareSwitch: Switch
    private lateinit var macroSwitch: Switch
    private lateinit var basslineSwitch: Switch
    private lateinit var primitivesSwitch: Switch
    private lateinit var gainLabel: TextView
    private lateinit var demoToggleBtn: Button
    private lateinit var demoStatusText: TextView
    private lateinit var logText: TextView

    private val playbackCaptureConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            playbackCaptureService = (binder as? PlaybackCaptureService.LocalBinder)?.service
            startPlaybackCaptureWhenReady()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playbackCaptureService = null
            playbackCaptureServiceBound = false
            if (isLiveActive) {
                failPlaybackCapture("Playback-capture service disconnected")
            }
        }
    }

    private val uiTicker = object : Runnable {
        override fun run() {
            val engine = liveCapture?.engine
            if (isLiveActive && engine != null) {
                val m = engine.lastMetrics
                if (m != null) {
                    bassBar.progress = (m.bassRms * 250f).roundToInt().coerceIn(0, 100)
                    snareBar.progress = (m.snareRms * 250f).roundToInt().coerceIn(0, 100)
                    fullBar.progress = (m.fullRms * 250f).roundToInt().coerceIn(0, 100)
                    val modeTag = if (m.overloadActive) "FOCUS (busy)" else "TRACKING"
                    liveStatusText.text = String.format(
                        Locale.US,
                        "%s  •  AGC %.1fx  •  %.1f ev/s",
                        modeTag,
                        m.agcGain,
                        m.recentEventsPerSec
                    )
                }
            } else {
                bassBar.progress = (bassBar.progress * 0.75f).toInt()
                snareBar.progress = (snareBar.progress * 0.75f).toInt()
                fullBar.progress = (fullBar.progress * 0.75f).toInt()
            }

            if (isDemoPlaying) {
                val elapsed = (SystemClock.elapsedRealtime() - demoStartRealtimeMs) % DEMO_LOOP_MS
                demoStatusText.text = String.format(Locale.US, "Playing 120 BPM JSON loop (%.1fs / 4.0s)", elapsed / 1000f)
            }

            mainHandler.postDelayed(this, 33L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        backend = AndroidHapticBackend(this)
        rebuildDriver()

        setContentView(buildUi())
        updateModeButtons()
        updateCapabilityBadge()
        mainHandler.post(uiTicker)
    }

    override fun onPause() {
        super.onPause()
        if (isLiveActive) {
            stopLiveCapture()
        }
        if (isDemoPlaying) {
            stopDemoPattern()
        }
        driver.cancel()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(uiTicker)
        liveCapture?.release()
        liveCapture = null
        playbackCaptureService?.stopCapture()
        playbackCaptureService = null
        if (playbackCaptureServiceBound) {
            unbindService(playbackCaptureConnection)
            playbackCaptureServiceBound = false
        }
        stopService(Intent(this, PlaybackCaptureService::class.java))
        offlinePlayer?.release()
        offlinePlayer = null
        driver.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startLiveCaptureInternal()
            } else {
                liveStatusText.text = "RECORD_AUDIO permission denied — use Manual Tester or Demo Loop"
            }
        }
    }

    @Deprecated("Use the activity result API when the demo is migrated to ActivityResult contracts")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PLAYBACK_CAPTURE) return

        requestingPlaybackCapture = false
        if (resultCode != RESULT_OK || data == null) {
            liveStatusText.text = "Playback capture permission denied — use Manual Tester or Demo Loop"
            return
        }
        pendingProjectionResult = resultCode to data
        val serviceIntent = Intent(this, PlaybackCaptureService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            playbackCaptureServiceBound = bindService(
                serviceIntent,
                playbackCaptureConnection,
                Context.BIND_AUTO_CREATE
            )
            if (!playbackCaptureServiceBound) {
                failPlaybackCapture("Could not bind the playback-capture service")
            }
        } catch (t: Exception) {
            failPlaybackCapture(t.message ?: "Could not start playback capture")
        }
    }

    private fun rebuildDriver() {
        driver = HapticDriver(
            backend = backend,
            config = HapticDriverConfig.forMode(currentMode).copy(
                useLraPrimitives = useLraPrimitives && currentMode == MotorMode.LRA,
                amplitudeScale = amplitudeScale
            )
        )
    }

    private fun buildDspConfig(): DspConfig = DspConfig.forMode(currentMode).copy(
        enableSnare = enableSnare,
        enableMacro = enableMacro,
        enableBassline = enableBassline
    )

    private fun switchMode(mode: MotorMode) {
        if (currentMode == mode) return
        val wasLive = isLiveActive
        val wasDemo = isDemoPlaying
        if (wasLive) stopLiveCapture()
        if (wasDemo) stopDemoPattern()

        currentMode = mode
        enableBassline = (mode == MotorMode.LRA)
        basslineSwitch.isChecked = enableBassline
        primitivesSwitch.isEnabled = (mode == MotorMode.LRA)
        if (mode == MotorMode.ERM) {
            primitivesSwitch.isChecked = false
            useLraPrimitives = false
        }

        rebuildDriver()
        updateModeButtons()
        logMessage("Switched profile -> ${mode.name}")

        if (wasLive) startLiveCaptureInternal()
        if (wasDemo) startDemoPattern()
    }

    private fun restartActivePipelines() {
        val wasLive = isLiveActive
        val wasDemo = isDemoPlaying
        if (wasLive) stopLiveCapture()
        if (wasDemo) stopDemoPattern()
        rebuildDriver()
        if (wasLive) startLiveCaptureInternal()
        if (wasDemo) startDemoPattern()
    }

    private fun toggleLiveCapture() {
        if (isLiveActive) {
            stopLiveCapture()
            return
        }
        if (isDemoPlaying) {
            stopDemoPattern()
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        startLiveCaptureInternal()
    }

    private fun startLiveCaptureInternal() {
        liveCapture?.release()
        val capture = LiveVisualizerCapture(
            driver = driver,
            dspConfig = buildDspConfig(),
            audioSessionId = 0,
            preferredCaptureSize = 256,
            onEvent = { event ->
                mainHandler.post { recordEvent(event) }
            },
            onError = { err ->
                mainHandler.post {
                    if (requestingPlaybackCapture) {
                        logMessage("Visualizer unavailable: ${err.message ?: err::class.java.simpleName}")
                        return@post
                    }
                    isLiveActive = false
                    liveToggleBtn.text = "START LIVE CAPTURE"
                    liveToggleBtn.background = roundedBg(COL_ACCENT_INDIGO, 12)
                    liveStatusText.text = "Error: ${err.message ?: err::class.java.simpleName}"
                    logMessage("ERR ${err::class.java.simpleName}: ${err.message}")
                }
            }
        )
        val started = capture.start()
        liveCapture = capture
        if (started) {
            isLiveActive = true
            liveToggleBtn.text = "STOP LIVE CAPTURE"
            liveToggleBtn.background = roundedBg(COL_DROP, 12)
            val rate = capture.engine?.sampleRate?.roundToInt() ?: 44100
            liveStatusText.text = "Listening to system audio mix (${rate} Hz)"
            logMessage("Live capture started @ ${rate} Hz (${currentMode.name})")
        } else {
            requestPlaybackCapture()
        }
    }

    private fun requestPlaybackCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            liveStatusText.text =
                "Visualizer unavailable; playback capture requires Android 10+ — use Demo Loop"
            return
        }
        requestingPlaybackCapture = true
        liveStatusText.text = "Visualizer unavailable — requesting playback-capture permission"
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(
                manager.createScreenCaptureIntent(),
                REQ_PLAYBACK_CAPTURE
            )
        } catch (t: Exception) {
            requestingPlaybackCapture = false
            failPlaybackCapture(t.message ?: "Could not request playback capture")
        }
    }

    private fun startPlaybackCaptureWhenReady() {
        val result = pendingProjectionResult ?: return
        val service = playbackCaptureService ?: return
        val capture = liveCapture ?: run {
            failPlaybackCapture("Live DSP pipeline is no longer available")
            return
        }
        try {
            capture.startFromPcm(PlaybackCaptureService.SAMPLE_RATE_HZ.toFloat())
            service.startCapture(
                resultCode = result.first,
                resultData = result.second,
                onSamples = { samples, count -> capture.processPcm16(samples, count) },
                onError = { error ->
                    mainHandler.post {
                        failPlaybackCapture(error.message ?: "Playback capture stopped")
                    }
                }
            )
            pendingProjectionResult = null
            isLiveActive = true
            liveToggleBtn.text = "STOP LIVE CAPTURE"
            liveToggleBtn.background = roundedBg(COL_DROP, 12)
            liveStatusText.text = "Listening to capturable media audio (44,100 Hz)"
            logMessage("Playback capture started @ 44100 Hz (${currentMode.name})")
        } catch (t: Exception) {
            failPlaybackCapture(t.message ?: "Could not initialize playback capture")
        }
    }

    private fun failPlaybackCapture(message: String) {
        stopLiveCapture()
        liveStatusText.text = "Error: $message — use Manual Tester or Demo Loop"
        logMessage("ERR Playback capture: $message")
    }

    private fun stopLiveCapture() {
        requestingPlaybackCapture = false
        pendingProjectionResult = null
        liveCapture?.release()
        liveCapture = null
        playbackCaptureService?.stopCapture()
        playbackCaptureService = null
        if (playbackCaptureServiceBound) {
            unbindService(playbackCaptureConnection)
            playbackCaptureServiceBound = false
        }
        stopService(Intent(this, PlaybackCaptureService::class.java))
        isLiveActive = false
        liveToggleBtn.text = "START LIVE CAPTURE"
        liveToggleBtn.background = roundedBg(COL_ACCENT_INDIGO, 12)
        liveStatusText.text = "Idle — play music in any app and tap Start"
    }

    private fun toggleDemoPattern() {
        if (isDemoPlaying) {
            stopDemoPattern()
        } else {
            if (isLiveActive) stopLiveCapture()
            startDemoPattern()
        }
    }

    private fun startDemoPattern() {
        offlinePlayer?.release()
        val timeline = HapticTimelineParser.parseJson(DEMO_BEAT_JSON)
        val preTrigger = OfflineTimelinePlayer.defaultPreTriggerMs(currentMode)
        demoStartRealtimeMs = SystemClock.elapsedRealtime()

        val player = OfflineTimelinePlayer(
            timeline = timeline,
            driver = driver,
            preTriggerMs = preTrigger,
            pollIntervalMs = 5L,
            positionProvider = {
                (SystemClock.elapsedRealtime() - demoStartRealtimeMs) % DEMO_LOOP_MS
            },
            isPlayingProvider = { isDemoPlaying },
            onEvent = { event ->
                mainHandler.post { recordEvent(event) }
            }
        )
        offlinePlayer = player
        isDemoPlaying = true
        player.start()

        demoToggleBtn.text = "STOP DEMO LOOP"
        demoToggleBtn.background = roundedBg(COL_DROP, 12)
        demoStatusText.text = "Running OfflineTimelinePlayer (pre-trigger ${preTrigger} ms)"
        logMessage("Offline JSON loop started (pre-trigger ${preTrigger} ms)")
    }

    private fun stopDemoPattern() {
        isDemoPlaying = false
        offlinePlayer?.release()
        offlinePlayer = null
        demoToggleBtn.text = "PLAY 120 BPM JSON LOOP"
        demoToggleBtn.background = roundedBg(COL_SURFACE_ALT, 12, strokeColor = COL_BORDER)
        demoStatusText.text = "Tests OfflineTimelinePlayer + HapticTimelineParser (no mic needed)"
    }

    private fun fireManualEvent(type: HapticType) {
        val event = when (type) {
            HapticType.CUT_SILENCE -> HapticEvent(type, amplitude = 0, durationMs = 0L)
            HapticType.DROP -> HapticEvent(type, amplitude = 250, durationMs = if (currentMode == MotorMode.ERM) 90L else 65L)
            HapticType.KICK -> HapticEvent(type, amplitude = 220, durationMs = if (currentMode == MotorMode.ERM) 48L else 28L)
            HapticType.BASSLINE -> HapticEvent(type, amplitude = 145, durationMs = if (currentMode == MotorMode.ERM) 60L else 40L)
            HapticType.SNARE -> HapticEvent(type, amplitude = 150, durationMs = if (currentMode == MotorMode.ERM) 24L else 14L)
        }
        val fired = driver.trigger(event, SystemClock.elapsedRealtime())
        if (fired) {
            recordEvent(event)
        } else {
            logMessage("GATED ${type.name} (ERM cooldown active)")
        }
    }

    private fun recordEvent(event: HapticEvent) {
        val color = colorForType(event.type)
        lastEventPill.text = if (event.type == HapticType.CUT_SILENCE) {
            "CUT_SILENCE"
        } else {
            "${event.type.name}  •  amp ${event.amplitude}  •  ${event.durationMs}ms"
        }
        lastEventPill.background = roundedBg(color, 10)
        lastEventPill.setTextColor(if (event.type == HapticType.SNARE || event.type == HapticType.KICK) 0xFF090D16.toInt() else Color.WHITE)

        val tSec = (SystemClock.elapsedRealtime() % 100_000L) / 1000f
        val line = String.format(
            Locale.US,
            "%06.2fs  %-11s  amp=%3d  %3dms",
            tSec,
            event.type.name,
            event.amplitude,
            event.durationMs
        )
        logMessage(line)
    }

    private fun logMessage(line: String) {
        if (eventLogLines.size >= MAX_LOG_LINES) {
            eventLogLines.removeFirst()
        }
        eventLogLines.addLast(line)
        logText.text = eventLogLines.reversed().joinToString("\n")
    }

    private fun updateCapabilityBadge() {
        val vib = if (backend.hasVibrator) "Vibrator OK" else "No Vibrator"
        val amp = if (backend.hasAmplitudeControl) "Amp Ctrl" else "Fixed Amp"
        capabilityBadge.text = "$vib  •  $amp  •  ${currentMode.name}"
    }

    private fun updateModeButtons() {
        val isErm = currentMode == MotorMode.ERM
        ermBtn.background = roundedBg(if (isErm) COL_ACCENT_CYAN else COL_SURFACE_ALT, 10)
        ermBtn.setTextColor(if (isErm) 0xFF090D16.toInt() else COL_TEXT_MUTED)
        lraBtn.background = roundedBg(if (!isErm) COL_ACCENT_CYAN else COL_SURFACE_ALT, 10)
        lraBtn.setTextColor(if (!isErm) 0xFF090D16.toInt() else COL_TEXT_MUTED)
        updateCapabilityBadge()
    }

    private fun buildUi(): View {
        val root = ScrollView(this).apply {
            setBackgroundColor(COL_BG)
            isFillViewport = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, dp(24), pad, dp(32))
        }

        // Edge-to-edge safe system bar padding on API 30+ (Android 15 compatible).
        content.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(dp(16) + bars.left, dp(16) + bars.top, dp(16) + bars.right, dp(24) + bars.bottom)
            }
            insets
        }

        // Header
        val title = TextView(this).apply {
            text = "Audio Haptics"
            setTextColor(COL_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "audio-haptics-1.0.2.aar  •  Monophonic DSP Engine"
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        capabilityBadge = TextView(this).apply {
            setTextColor(COL_ACCENT_CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = roundedBg(0xFF0F2537.toInt(), 8, strokeColor = 0xFF164E63.toInt())
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(14)
            }
        }
        content.addView(title)
        content.addView(subtitle)
        content.addView(capabilityBadge)

        // Card 1: Motor Profile
        val modeCard = makeCard("MOTOR PROFILE")
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap().apply { bottomMargin = dp(10) }
        }
        ermBtn = Button(this).apply {
            text = "ERM (SPINNER)"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            setOnClickListener { switchMode(MotorMode.ERM) }
        }
        lraBtn = Button(this).apply {
            text = "LRA (LINEAR)"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(6) }
            setOnClickListener { switchMode(MotorMode.LRA) }
        }
        modeRow.addView(ermBtn)
        modeRow.addView(lraBtn)
        modeCard.addView(modeRow)

        gainLabel = TextView(this).apply {
            text = "Strength: 100%"
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val gainSeek = SeekBar(this).apply {
            max = 125 // 25..150%
            progress = 75
            progressTintList = ColorStateList.valueOf(COL_ACCENT_CYAN)
            thumbTintList = ColorStateList.valueOf(COL_ACCENT_CYAN)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val pct = 25 + progress
                    amplitudeScale = pct / 100f
                    gainLabel.text = "Strength: $pct%"
                    if (fromUser) rebuildDriver()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    if (isLiveActive || isDemoPlaying) restartActivePipelines()
                }
            })
        }
        modeCard.addView(gainLabel)
        modeCard.addView(gainSeek)
        content.addView(modeCard)

        // Card 2: Live Audio Capture (Option A)
        val liveCard = makeCard("LIVE SYSTEM AUDIO  •  VISUALIZER API")
        liveStatusText = TextView(this).apply {
            text = "Idle — play music in any app and tap Start"
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = matchWrap().apply { bottomMargin = dp(10) }
        }
        liveToggleBtn = Button(this).apply {
            text = "START LIVE CAPTURE"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(COL_ACCENT_INDIGO, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(12)
            }
            setOnClickListener { toggleLiveCapture() }
        }
        lastEventPill = TextView(this).apply {
            text = "NO EVENT YET"
            gravity = Gravity.CENTER
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            background = roundedBg(COL_SURFACE_ALT, 10, strokeColor = COL_BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = matchWrap().apply { bottomMargin = dp(12) }
        }
        liveCard.addView(liveStatusText)
        liveCard.addView(liveToggleBtn)
        liveCard.addView(lastEventPill)

        bassBar = makeMeterRow(liveCard, "BASS  ≤110 Hz", COL_ACCENT_CYAN)
        snareBar = makeMeterRow(liveCard, "SNARE 180–1.8k", COL_SNARE)
        fullBar = makeMeterRow(liveCard, "FULL  MACRO", COL_DROP)

        snareSwitch = makeToggleRow(liveCard, "Enable Snare Ticks", enableSnare) {
            enableSnare = it
            if (isLiveActive) restartActivePipelines()
        }
        macroSwitch = makeToggleRow(liveCard, "Enable Macro Drop / Cut Silence", enableMacro) {
            enableMacro = it
            if (isLiveActive) restartActivePipelines()
        }
        basslineSwitch = makeToggleRow(liveCard, "Enable Sustained Bassline", enableBassline) {
            enableBassline = it
            if (isLiveActive) restartActivePipelines()
        }
        primitivesSwitch = makeToggleRow(liveCard, "Use LRA Primitives (API 30+)", useLraPrimitives) {
            useLraPrimitives = it
            restartActivePipelines()
        }.apply { isEnabled = false }
        content.addView(liveCard)

        // Card 3: Offline Timeline Demo (Option B)
        val demoCard = makeCard("OFFLINE JSON TIMELINE  •  DEMO LOOP")
        demoStatusText = TextView(this).apply {
            text = "Tests OfflineTimelinePlayer + HapticTimelineParser (no mic needed)"
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = matchWrap().apply { bottomMargin = dp(10) }
        }
        demoToggleBtn = Button(this).apply {
            text = "PLAY 120 BPM JSON LOOP"
            setTextColor(COL_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(COL_SURFACE_ALT, 12, strokeColor = COL_BORDER)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
            setOnClickListener { toggleDemoPattern() }
        }
        demoCard.addView(demoStatusText)
        demoCard.addView(demoToggleBtn)
        content.addView(demoCard)

        // Card 4: Manual Pulse Tester
        val testerCard = makeCard("MANUAL PULSE TESTER")
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap().apply { bottomMargin = dp(8) }
        }
        row1.addView(makePulseButton("DROP", HapticType.DROP, COL_DROP, Color.WHITE, 1f, dp(4)))
        row1.addView(makePulseButton("KICK", HapticType.KICK, COL_ACCENT_CYAN, 0xFF090D16.toInt(), 1f, dp(4)))
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap()
        }
        row2.addView(makePulseButton("BASS", HapticType.BASSLINE, COL_BASS, Color.WHITE, 1f, dp(4)))
        row2.addView(makePulseButton("SNARE", HapticType.SNARE, COL_SNARE, 0xFF090D16.toInt(), 1f, dp(4)))
        row2.addView(makePulseButton("CUT", HapticType.CUT_SILENCE, 0xFF334155.toInt(), Color.WHITE, 1f, dp(4)))
        testerCard.addView(row1)
        testerCard.addView(row2)
        content.addView(testerCard)

        // Card 5: Event Log
        val logCard = makeCard("EVENT LOG")
        logText = TextView(this).apply {
            text = "Waiting for events..."
            setTextColor(0xFFCBD5E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1.15f)
        }
        logCard.addView(logText)
        content.addView(logCard)

        root.addView(content)
        return root
    }

    private fun makeCard(header: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COL_SURFACE, 16, strokeColor = COL_BORDER)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = matchWrap().apply { bottomMargin = dp(12) }
        }
        val label = TextView(this).apply {
            text = header
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = matchWrap().apply { bottomMargin = dp(8) }
        }
        card.addView(label)
        return card
    }

    private fun makeMeterRow(parent: LinearLayout, title: String, color: Int): ProgressBar {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrap().apply { bottomMargin = dp(6) }
        }
        val label = TextView(this).apply {
            text = title
            setTextColor(COL_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(dp(106), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(color)
            progressBackgroundTintList = ColorStateList.valueOf(COL_SURFACE_ALT)
            layoutParams = LinearLayout.LayoutParams(0, dp(8), 1f)
        }
        row.addView(label)
        row.addView(bar)
        parent.addView(row)
        return bar
    }

    private fun makeToggleRow(
        parent: LinearLayout,
        label: String,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): Switch {
        val states = arrayOf(
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_checked),
            intArrayOf()
        )
        val thumbColors = ColorStateList(
            states,
            intArrayOf(0xFF475569.toInt(), COL_ACCENT_CYAN, 0xFF94A3B8.toInt())
        )
        val trackColors = ColorStateList(
            states,
            intArrayOf(0xFF1E293B.toInt(), 0xFF164E63.toInt(), 0xFF334155.toInt())
        )
        val sw = Switch(this).apply {
            text = label
            isChecked = initial
            setTextColor(COL_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            thumbTintList = thumbColors
            trackTintList = trackColors
            layoutParams = matchWrap().apply { topMargin = dp(4) }
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        parent.addView(sw)
        return sw
    }

    private fun makePulseButton(
        label: String,
        type: HapticType,
        bgColor: Int,
        textColor: Int,
        weight: Float,
        margin: Int
    ): Button = Button(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        background = roundedBg(bgColor, 10)
        layoutParams = LinearLayout.LayoutParams(0, dp(46), weight).apply {
            setMargins(margin, 0, margin, 0)
        }
        setOnClickListener { fireManualEvent(type) }
    }

    private fun colorForType(type: HapticType): Int = when (type) {
        HapticType.DROP -> COL_DROP
        HapticType.KICK -> COL_ACCENT_CYAN
        HapticType.BASSLINE -> COL_BASS
        HapticType.SNARE -> COL_SNARE
        HapticType.CUT_SILENCE -> 0xFF475569.toInt()
    }

    private fun roundedBg(
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(dp(1), strokeColor)
        }
    }

    private fun matchWrap(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()

    companion object {
        private const val REQ_RECORD_AUDIO = 1001
        private const val REQ_PLAYBACK_CAPTURE = 1002
        private const val MAX_LOG_LINES = 8
        private const val DEMO_LOOP_MS = 4000L

        private const val COL_BG = 0xFF0B0F17.toInt()
        private const val COL_SURFACE = 0xFF131A26.toInt()
        private const val COL_SURFACE_ALT = 0xFF1E293B.toInt()
        private const val COL_BORDER = 0xFF283548.toInt()
        private const val COL_TEXT = 0xFFF1F5F9.toInt()
        private const val COL_TEXT_MUTED = 0xFF94A3B8.toInt()
        private const val COL_ACCENT_INDIGO = 0xFF6366F1.toInt()
        private const val COL_ACCENT_CYAN = 0xFF22D3EE.toInt()
        private const val COL_DROP = 0xFFF43F5E.toInt()
        private const val COL_BASS = 0xFFA78BFA.toInt()
        private const val COL_SNARE = 0xFFFBBF24.toInt()

        /**
         * Embedded 120 BPM 4-second beat pattern showcasing all 5 haptic event types
         * via HapticTimelineParser + OfflineTimelinePlayer.
         */
        private val DEMO_BEAT_JSON = """
            {
              "mode": "erm",
              "duration_ms": 4000,
              "events": [
                { "time_ms": 0,    "type": "DROP",        "amplitude": 250, "duration_ms": 90 },
                { "time_ms": 250,  "type": "BASSLINE",    "amplitude": 135, "duration_ms": 40 },
                { "time_ms": 500,  "type": "SNARE",       "amplitude": 150, "duration_ms": 22 },
                { "time_ms": 750,  "type": "BASSLINE",    "amplitude": 135, "duration_ms": 40 },
                { "time_ms": 1000, "type": "KICK",        "amplitude": 225, "duration_ms": 48 },
                { "time_ms": 1500, "type": "SNARE",       "amplitude": 150, "duration_ms": 22 },
                { "time_ms": 2000, "type": "KICK",        "amplitude": 225, "duration_ms": 48 },
                { "time_ms": 2250, "type": "BASSLINE",    "amplitude": 135, "duration_ms": 40 },
                { "time_ms": 2500, "type": "SNARE",       "amplitude": 155, "duration_ms": 24 },
                { "time_ms": 3000, "type": "KICK",        "amplitude": 235, "duration_ms": 50 },
                { "time_ms": 3350, "type": "CUT_SILENCE" },
                { "time_ms": 3750, "type": "KICK",        "amplitude": 195, "duration_ms": 42 }
              ]
            }
        """.trimIndent()
    }
}
