package com.audiohaptics

import android.media.audiofx.Visualizer
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Normalizes Android [Visualizer] unsigned 8-bit PCM bytes (`0..255`) into `-1f..1f` floats
 * without allocating a new array.
 *
 * @return Number of samples written into [dst].
 */
fun normalizeUnsignedPcm8(src: ByteArray, dst: FloatArray): Int {
    val count = minOf(src.size, dst.size)
    for (i in 0 until count) {
        dst[i] = ((src[i].toInt() and 0xFF) - 128) / 128f
    }
    return count
}

/**
 * Normalizes signed 16-bit PCM samples into `-1f..1f` floats without allocating a new array.
 *
 * @return Number of samples written into [dst].
 */
fun normalizeSignedPcm16(src: ShortArray, dst: FloatArray, length: Int = src.size): Int {
    val count = minOf(length.coerceAtLeast(0), src.size, dst.size)
    for (i in 0 until count) {
        dst[i] = src[i] / 32768f
    }
    return count
}

/**
 * Pre-analyzed haptic timeline loaded from `haptics.json` (exported by `haptic_analyzer.py`).
 */
data class HapticTimeline(
    val events: List<HapticEvent>,
    val mode: MotorMode? = null,
    val sampleRateHz: Float? = null,
    val durationMs: Long? = null
)

/**
 * Zero-dependency parser for `haptics.json` files produced by `haptic_analyzer.py`.
 *
 * Supports both:
 * - A top-level JSON array of event objects: `[{ "timestamp_ms": 1200, "type": "KICK", ... }]`
 * - A top-level JSON object wrapping `"events": [...]` with optional `"mode"`, `"sample_rate"`,
 *   and `"duration_ms"` metadata.
 *
 * Uses a self-contained RFC-8259 parser instead of `org.json` so it behaves identically on
 * Android devices and plain JVM unit tests.
 */
object HapticTimelineParser {

    fun parseJson(json: String): HapticTimeline {
        val root = SimpleJsonParser(json).parseValue()
            ?: throw IllegalArgumentException("Empty haptic timeline JSON")

        val mode: MotorMode?
        val sampleRateHz: Float?
        val durationMs: Long?
        val rawEvents: List<*>

        when (root) {
            is List<*> -> {
                mode = null
                sampleRateHz = null
                durationMs = null
                rawEvents = root
            }
            is Map<*, *> -> {
                mode = parseMode(root["mode"] as? String)
                sampleRateHz = (root["sample_rate"] ?: root["sampleRate"])
                    ?.let { (it as? Number)?.toFloat() }
                durationMs = (root["duration_ms"] ?: root["durationMs"])
                    ?.let { (it as? Number)?.toLong() }
                    ?: (root["duration_s"] ?: root["duration"])
                        ?.let { (it as? Number)?.toDouble()?.times(1000.0)?.roundToLong() }
                rawEvents = root["events"] as? List<*>
                    ?: throw IllegalArgumentException("JSON object must contain an 'events' array")
            }
            else -> throw IllegalArgumentException("Expected JSON array or object at root")
        }

        val events = ArrayList<HapticEvent>(rawEvents.size)
        for (entry in rawEvents) {
            val obj = entry as? Map<*, *> ?: continue
            val event = parseEvent(obj) ?: continue
            events.add(event)
        }
        events.sortBy { it.timestampMs }

        return HapticTimeline(
            events = events,
            mode = mode,
            sampleRateHz = sampleRateHz,
            durationMs = durationMs
        )
    }

    private fun parseMode(raw: String?): MotorMode? = when (raw?.trim()?.uppercase()) {
        "ERM" -> MotorMode.ERM
        "LRA" -> MotorMode.LRA
        else -> null
    }

    private fun parseType(raw: String?): HapticType? = when (raw?.trim()?.uppercase()) {
        "CUT_SILENCE", "SILENCE", "CUT" -> HapticType.CUT_SILENCE
        "DROP" -> HapticType.DROP
        "KICK" -> HapticType.KICK
        "BASSLINE", "BASS" -> HapticType.BASSLINE
        "SNARE", "CLAP" -> HapticType.SNARE
        else -> null
    }

    private fun parseEvent(obj: Map<*, *>): HapticEvent? {
        val rawType = (obj["type"] ?: obj["event"] ?: obj["kind"]) as? String
        val type = parseType(rawType) ?: return null

        val timestampMs = when {
            obj["timestamp_ms"] is Number -> (obj["timestamp_ms"] as Number).toLong()
            obj["time_ms"] is Number -> (obj["time_ms"] as Number).toLong()
            obj["timeMs"] is Number -> (obj["timeMs"] as Number).toLong()
            obj["t_ms"] is Number -> (obj["t_ms"] as Number).toLong()
            obj["time_s"] is Number -> ((obj["time_s"] as Number).toDouble() * 1000.0).roundToLong()
            obj["time"] is Number -> ((obj["time"] as Number).toDouble() * 1000.0).roundToLong()
            obj["t"] is Number -> ((obj["t"] as Number).toDouble() * 1000.0).roundToLong()
            else -> return null
        }.coerceAtLeast(0L)

        val amplitude = when {
            type == HapticType.CUT_SILENCE -> 0
            obj["amplitude"] is Number -> (obj["amplitude"] as Number).toInt().coerceIn(0, 255)
            obj["amp"] is Number -> (obj["amp"] as Number).toInt().coerceIn(0, 255)
            obj["intensity"] is Number ->
                ((obj["intensity"] as Number).toFloat().coerceIn(0f, 1f) * 255f).roundToInt()
            else -> 180
        }

        val durationMs = when {
            type == HapticType.CUT_SILENCE -> 0L
            obj["duration_ms"] is Number -> (obj["duration_ms"] as Number).toLong().coerceAtLeast(0L)
            obj["durationMs"] is Number -> (obj["durationMs"] as Number).toLong().coerceAtLeast(0L)
            obj["duration"] is Number -> (obj["duration"] as Number).toLong().coerceAtLeast(0L)
            else -> when (type) {
                HapticType.DROP -> 80L
                HapticType.KICK -> 40L
                HapticType.BASSLINE -> 30L
                HapticType.SNARE -> 20L
                HapticType.CUT_SILENCE -> 0L
            }
        }

        return HapticEvent(
            type = type,
            amplitude = amplitude,
            durationMs = durationMs,
            timestampMs = timestampMs
        )
    }

    /**
     * Minimal RFC-8259 JSON recursive-descent parser.
     */
    private class SimpleJsonParser(private val input: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) return null
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected character '${input[pos]}' at index $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') {
                    throw IllegalArgumentException("Expected string key at index $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (peek() != ':') {
                    throw IllegalArgumentException("Expected ':' at index $pos")
                }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val c = input[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) {
                            throw IllegalArgumentException("Unterminated escape sequence")
                        }
                        when (val esc = input[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) {
                                    throw IllegalArgumentException("Incomplete unicode escape at index $pos")
                                }
                                val code = input.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc' at index $pos")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string literal")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < input.length && input[pos] in '0'..'9') pos++
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val exp = peek()
            if (exp == 'e' || exp == 'E') {
                isFloat = true
                pos++
                val sign = peek()
                if (sign == '+' || sign == '-') pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val token = input.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun <T> expectLiteral(literal: String, value: T): T {
            if (!input.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at index $pos")
            }
            pos += literal.length
            return value
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos] <= ' ') pos++
        }

        private fun peek(): Char? = if (pos < input.length) input[pos] else null
    }
}

/**
 * Provides the current playback position (ms) from a media player such as Media3 `ExoPlayer`.
 */
fun interface PlaybackPositionProvider {
    fun getCurrentPositionMs(): Long
}

/**
 * Live audio DSP pipeline backed by Android's [Visualizer] API or caller-supplied PCM samples.
 *
 * Requires `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, and `VIBRATE` permissions in
 * `AndroidManifest.xml` (and runtime permission grant for `RECORD_AUDIO`). Availability and
 * source-app capture restrictions vary by Android version and device; no root access is required.
 *
 * @param driver Target [HapticDriver] executing arbitrated events.
 * @param dspConfig DSP tuning profile (ERM/LRA mode, snare/macro/bassline toggles).
 * @param audioSessionId Android audio session ID (`0` attaches to the global output mix).
 * @param preferredCaptureSize Requested FFT/waveform capture window size; clamped to device range.
 * @param scalingMode Defaults to [Visualizer.SCALING_MODE_AS_PLAYED] to preserve real dynamics for drops and silence cuts.
 * @param onEvent Optional callback invoked whenever [DspEngine] emits an accepted event.
 * @param onError Optional callback invoked on initialization or runtime [Visualizer] errors.
 */
class LiveVisualizerCapture(
    private val driver: HapticDriver,
    private val dspConfig: DspConfig = DspConfig.forMode(driver.config.mode),
    private val audioSessionId: Int = 0,
    private val preferredCaptureSize: Int = 256,
    private val scalingMode: Int = Visualizer.SCALING_MODE_AS_PLAYED,
    private val onEvent: ((HapticEvent) -> Unit)? = null,
    private val onError: ((Throwable) -> Unit)? = null
) {
    private var visualizer: Visualizer? = null
    private var dspEngine: DspEngine? = null
    private var pcmBuffer: FloatArray = FloatArray(preferredCaptureSize)

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isPaused: Boolean = false
        private set

    /**
     * Current [DspEngine] instance (initialized by [start] or [startFromPcm]).
     */
    val engine: DspEngine?
        get() = dspEngine

    /**
     * Attaches to the audio session and begins real-time waveform capture.
     */
    fun start(): Boolean {
        if (isRunning) {
            isPaused = false
            return true
        }
        return try {
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = preferredCaptureSize.coerceIn(range[0], range[1])
            if (pcmBuffer.size != captureSize) {
                pcmBuffer = FloatArray(captureSize)
            }

            val viz = try {
                Visualizer(audioSessionId)
            } catch (e: RuntimeException) {
                val msg = e.message.orEmpty()
                if (audioSessionId == 0 && msg.contains("-3")) {
                    throw RuntimeException(
                        "Visualizer init failed (ERROR_NO_INIT / -3). Ensure MODIFY_AUDIO_SETTINGS & RECORD_AUDIO are granted, audio is playing, and note some Android 10+ OEM ROMs restrict session 0 capture.",
                        e
                    )
                }
                throw e
            }

            viz.captureSize = captureSize
            try {
                viz.scalingMode = scalingMode
            } catch (_: Throwable) {
                // Keep device default scaling mode if SCALING_MODE_AS_PLAYED is rejected.
            }

            // Android returns Visualizer.getSamplingRate() in milliHertz (mHz).
            val detectedRateHz = viz.samplingRate / 1000f
            val sampleRateHz = if (detectedRateHz > 0f) detectedRateHz else 44_100f
            dspEngine = DspEngine(sampleRateHz, dspConfig)

            val captureRateMhz = max(1, Visualizer.getMaxCaptureRate())
            viz.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (isPaused || waveform == null || waveform.isEmpty()) return
                        val engine = dspEngine ?: return
                        if (pcmBuffer.size < waveform.size) {
                            pcmBuffer = FloatArray(waveform.size)
                        }
                        val count = normalizeUnsignedPcm8(waveform, pcmBuffer)
                        val nowMs = SystemClock.elapsedRealtime()
                        val event = engine.processChunk(pcmBuffer, nowMs, length = count)
                        if (event != null) {
                            driver.trigger(event, nowMs)
                            onEvent?.invoke(event)
                        }
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        // Intentionally unused: time-domain waveform + biquad filters keep latency low.
                    }
                },
                captureRateMhz,
                true,
                false
            )
            viz.enabled = true
            visualizer = viz
            isPaused = false
            isRunning = true
            true
        } catch (t: Throwable) {
            release()
            onError?.invoke(t)
            false
        }
    }

    /**
     * Starts the DSP pipeline for PCM supplied by an alternate source, such as
     * `AudioPlaybackCapture` when the device does not support the global Visualizer effect.
     */
    fun startFromPcm(sampleRateHz: Float): Boolean {
        require(sampleRateHz.isFinite() && sampleRateHz > 0f) {
            "sampleRateHz must be a finite positive value"
        }
        if (isRunning) {
            isPaused = false
            return true
        }
        dspEngine = DspEngine(sampleRateHz, dspConfig)
        isPaused = false
        isRunning = true
        return true
    }

    /**
     * Processes signed 16-bit PCM supplied by an alternate live-audio source.
     */
    fun processPcm16(samples: ShortArray, length: Int = samples.size) {
        if (isPaused || !isRunning) return
        val sampleCount = minOf(length.coerceAtLeast(0), samples.size)
        if (pcmBuffer.size < sampleCount) {
            pcmBuffer = FloatArray(sampleCount)
        }
        val count = normalizeSignedPcm16(samples, pcmBuffer, length)
        if (count == 0) return
        val nowMs = SystemClock.elapsedRealtime()
        val event = dspEngine?.processChunk(pcmBuffer, nowMs, length = count) ?: return
        driver.trigger(event, nowMs)
        onEvent?.invoke(event)
    }

    /**
     * Temporarily suspends haptic processing and cancels any active vibration.
     */
    fun pause() {
        isPaused = true
        driver.cancel()
    }

    /**
     * Resumes haptic processing after [pause] and resets DSP filter memory cleanly.
     */
    fun resume() {
        dspEngine?.reset()
        driver.resetCooldown()
        isPaused = false
    }

    /**
     * Stops capture and cancels ongoing vibration. Call [release] when finished with the session.
     */
    fun stop() {
        isPaused = true
        isRunning = false
        try {
            visualizer?.enabled = false
        } catch (t: Throwable) {
            onError?.invoke(t)
        }
        driver.cancel()
    }

    /**
     * Releases the underlying [Visualizer] native resource and cancels ongoing vibration.
     */
    fun release() {
        isPaused = true
        isRunning = false
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (t: Throwable) {
            onError?.invoke(t)
        } finally {
            visualizer = null
            dspEngine?.reset()
            dspEngine = null
            driver.cancel()
        }
    }
}

/**
 * Option B: Offline pre-analyzed timeline scheduler (`haptics.json` + Media3 `ExoPlayer` sync).
 *
 * Pre-triggers events by [preTriggerMs] (negative latency) so high-inertia ERM spinner motors
 * reach peak wobble right as the beat hits the listener's ears (`40–60 ms` recommended for ERM,
 * `5–15 ms` for LRA).
 *
 * Example wiring with Media3 `ExoPlayer`:
 * ```kotlin
 * val timeline = HapticTimelineParser.parseJson(jsonString)
 * val playerSync = OfflineTimelinePlayer(
 *     timeline = timeline,
 *     driver = hapticDriver,
 *     positionProvider = { exoPlayer.currentPosition },
 *     isPlayingProvider = { exoPlayer.isPlaying }
 * )
 * playerSync.start()
 * ```
 */
class OfflineTimelinePlayer(
    val timeline: HapticTimeline,
    private val driver: HapticDriver,
    private val preTriggerMs: Long = defaultPreTriggerMs(driver.config.mode),
    private val maxLateWindowMs: Long = 60L,
    private val seekThresholdMs: Long = 250L,
    private val pollIntervalMs: Long = 5L,
    private val positionProvider: PlaybackPositionProvider = PlaybackPositionProvider { 0L },
    private val isPlayingProvider: () -> Boolean = { true },
    private val onEvent: ((HapticEvent) -> Unit)? = null
) {
    private val events = timeline.events
    private var cursor = 0
    private var lastPositionMs = Long.MIN_VALUE
    private var wasPlaying = false

    private var executor: ScheduledExecutorService? = null
    private var pollTask: ScheduledFuture<*>? = null

    /**
     * Starts background timeline polling at [pollIntervalMs] cadence.
     */
    @Synchronized
    fun start() {
        if (pollTask != null) return
        val exec = executor ?: Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "AudioHaptics-TimelineSync").apply { isDaemon = true }
        }.also { executor = it }

        pollTask = exec.scheduleAtFixedRate(
            {
                val posMs = positionProvider.getCurrentPositionMs()
                val playing = isPlayingProvider()
                update(playbackPositionMs = posMs, isPlaying = playing)
            },
            0L,
            max(1L, pollIntervalMs),
            TimeUnit.MILLISECONDS
        )
    }

    /**
     * Stops polling and cancels any active motor output.
     */
    @Synchronized
    fun stop() {
        pollTask?.cancel(false)
        pollTask = null
        wasPlaying = false
        driver.cancel()
    }

    /**
     * Shuts down the polling thread and releases resources.
     */
    @Synchronized
    fun release() {
        stop()
        executor?.shutdownNow()
        executor = null
    }

    /**
     * Re-indexes the timeline cursor for a new playback position (e.g., on `Player.Listener.onPositionDiscontinuity`).
     */
    @Synchronized
    fun seekTo(playbackPositionMs: Long) {
        driver.cancel()
        cursor = findFirstEventAtOrAfter(playbackPositionMs)
        lastPositionMs = playbackPositionMs
    }

    /**
     * Advances timeline synchronization for a single playback tick.
     * Exposed publicly for deterministic JVM tests and custom frame loops.
     *
     * @return List of events dispatched during this tick.
     */
    @Synchronized
    fun update(
        playbackPositionMs: Long,
        isPlaying: Boolean = true,
        clockNowMs: Long = playbackPositionMs
    ): List<HapticEvent> {
        if (!isPlaying) {
            if (wasPlaying) {
                driver.cancel()
                wasPlaying = false
            }
            lastPositionMs = playbackPositionMs
            return emptyList()
        }

        // Handle backward seeks or large forward jumps automatically.
        if (lastPositionMs != Long.MIN_VALUE &&
            (playbackPositionMs < lastPositionMs - 20L ||
                playbackPositionMs > lastPositionMs + seekThresholdMs)
        ) {
            seekTo(playbackPositionMs)
        }
        wasPlaying = true
        lastPositionMs = playbackPositionMs

        if (events.isEmpty() || cursor >= events.size) return emptyList()

        val effectiveTimeMs = playbackPositionMs + preTriggerMs
        val earliestValidMs = effectiveTimeMs - maxLateWindowMs

        // Fast-forward past stale events missed during a stall.
        while (cursor < events.size && events[cursor].timestampMs < earliestValidMs) {
            cursor++
        }

        // Collect all due events within this tick window.
        val due = ArrayList<HapticEvent>(2)
        while (cursor < events.size && events[cursor].timestampMs <= effectiveTimeMs) {
            due.add(events[cursor])
            cursor++
        }
        if (due.isEmpty()) return emptyList()

        // If multiple events fall in a single polling tick, prioritize CUT_SILENCE or highest priority.
        val winner = due.maxByOrNull { it.type.priority } ?: return emptyList()
        val triggered = driver.trigger(winner, nowMs = clockNowMs)
        return if (triggered) {
            onEvent?.invoke(winner)
            listOf(winner)
        } else {
            emptyList()
        }
    }

    private fun findFirstEventAtOrAfter(targetMs: Long): Int {
        var lo = 0
        var hi = events.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (events[mid].timestampMs < targetMs) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    companion object {
        /**
         * Blueprint negative-latency defaults: `50 ms` for ERM (40–60 ms), `10 ms` for LRA (5–15 ms).
         */
        fun defaultPreTriggerMs(mode: MotorMode): Long = when (mode) {
            MotorMode.ERM -> 50L
            MotorMode.LRA -> 10L
        }
    }
}
