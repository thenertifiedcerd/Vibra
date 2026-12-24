package com.audiohaptics

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Musical haptic event types ordered by monophonic arbitration priority.
 * Higher [priority] always preempts lower priority during active lockouts.
 */
enum class HapticType(val priority: Int) {
    CUT_SILENCE(4),
    DROP(3),
    KICK(2),
    BASSLINE(1),
    SNARE(0)
}

/**
 * Target actuator hardware profile.
 * - [LRA]: Linear Resonant Actuator (fast ~5–15 ms response, supports smooth bassline rumble).
 * - [ERM]: Eccentric Rotating Mass "spinner" (slow 40–100 ms spin-up, needs wider cooldowns).
 */
enum class MotorMode {
    LRA,
    ERM
}

/**
 * Arbitrated tactile command emitted by [DspEngine] or loaded from offline JSON timelines.
 *
 * @param type Event category and priority level.
 * @param amplitude Normalized Android vibration amplitude in `0..255` (`0` for [HapticType.CUT_SILENCE]).
 * @param durationMs Target pulse duration in milliseconds (`0` for [HapticType.CUT_SILENCE]).
 * @param timestampMs Monotonic chunk timestamp or track playback position in milliseconds.
 */
data class HapticEvent(
    val type: HapticType,
    val amplitude: Int,
    val durationMs: Long,
    val timestampMs: Long = 0L
)

/**
 * Diagnostic snapshot of the most recently processed audio chunk.
 */
data class DspMetrics(
    val bassRms: Float,
    val snareRms: Float,
    val fullRms: Float,
    val macroFast: Float,
    val macroSlow: Float,
    val currentOwner: HapticType?,
    val lockUntilMs: Long
)

/**
 * Tunable parameters for [DspEngine]. Use [forMode] for blueprint-tuned ERM/LRA defaults.
 */
data class DspConfig(
    val mode: MotorMode = MotorMode.ERM,
    val enableSnare: Boolean = true,
    val enableMacro: Boolean = true,
    val enableBassline: Boolean = mode == MotorMode.LRA,
    val bassCutoffHz: Float = 110f,
    val snareLowHz: Float = 180f,
    val snareHighHz: Float = 1800f,
    val shortHistorySize: Int = 40,
    val macroFastWindowSize: Int = 6,
    val macroSlowWindowSize: Int = 90,
    val macroWarmupChunks: Int = 12,
    // Kick (<= 110 Hz transient)
    val kickFloor: Float = if (mode == MotorMode.ERM) 0.05f else 0.035f,
    val kickRatio: Float = if (mode == MotorMode.ERM) 1.38f else 1.30f,
    val kickCooldownMs: Long = if (mode == MotorMode.ERM) 125L else 50L,
    val kickDurationMs: Long = if (mode == MotorMode.ERM) 48L else 28L,
    val kickLockoutMs: Long = if (mode == MotorMode.ERM) 95L else 55L,
    val kickGainRef: Float = 0.35f,
    // Bassline (<= 110 Hz sustain)
    val basslineFloor: Float = if (mode == MotorMode.ERM) 0.10f else 0.055f,
    val basslineCooldownMs: Long = if (mode == MotorMode.ERM) 110L else 45L,
    val basslineDurationMs: Long = if (mode == MotorMode.ERM) 35L else 30L,
    val basslineLockoutMs: Long = 20L,
    val basslineGainRef: Float = 0.45f,
    val basslineMaxAmplitude: Int = 165,
    // Snare (180–1800 Hz backbeat tick)
    val snareFloor: Float = if (mode == MotorMode.ERM) 0.06f else 0.045f,
    val snareRatio: Float = if (mode == MotorMode.ERM) 1.65f else 1.50f,
    val snareToBassMinRatio: Float = 0.65f,
    val snareCooldownMs: Long = if (mode == MotorMode.ERM) 140L else 90L,
    val snareDurationMs: Long = if (mode == MotorMode.ERM) 24L else 14L,
    val snareLockoutMs: Long = 20L,
    val snareGainRef: Float = 0.35f,
    val snareMaxAmplitude: Int = 155,
    // Macro Drop (full-band surge)
    val dropBaselineFloor: Float = 0.025f,
    val dropFloor: Float = if (mode == MotorMode.ERM) 0.12f else 0.09f,
    val dropRatio: Float = if (mode == MotorMode.ERM) 1.75f else 1.60f,
    val dropCooldownMs: Long = if (mode == MotorMode.ERM) 700L else 500L,
    val dropDurationMs: Long = if (mode == MotorMode.ERM) 90L else 65L,
    val dropLockoutMs: Long = if (mode == MotorMode.ERM) 140L else 90L,
    val dropGainRef: Float = 0.35f,
    val dropMinAmplitude: Int = 210,
    // Macro Cut Silence (full-band sudden drop-off)
    val silencePrevFloor: Float = 0.06f,
    val silenceFloor: Float = 0.015f,
    val silenceDropRatio: Float = 0.25f,
    val silenceCooldownMs: Long = 250L,
    val silenceLockoutMs: Long = 80L
) {
    init {
        require(bassCutoffHz > 0f) { "bassCutoffHz must be positive" }
        require(snareLowHz > 0f && snareHighHz > snareLowHz) { "Invalid snare bandpass range" }
        require(shortHistorySize > 0) { "shortHistorySize must be positive" }
        require(macroFastWindowSize > 0 && macroSlowWindowSize >= macroFastWindowSize) {
            "macroSlowWindowSize must be >= macroFastWindowSize > 0"
        }
        require(macroWarmupChunks > 0) { "macroWarmupChunks must be positive" }
    }

    companion object {
        fun forMode(mode: MotorMode): DspConfig = DspConfig(mode = mode)
    }
}

/**
 * Stateful Direct Form I biquad IIR filter using double-precision internal state
 * for numerical stability at low cutoffs and high lossless sample rates (e.g., 96/192 kHz).
 */
class BiquadFilter(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    fun process(x: Float): Float {
        val xd = x.toDouble()
        val y = b0 * xd + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = xd
        y2 = y1
        y1 = y
        return y.toFloat()
    }

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    companion object {
        private const val BUTTERWORTH_Q = 0.7071067811865476
        private const val BUTTERWORTH_4_Q1 = 0.541196100146197
        private const val BUTTERWORTH_4_Q2 = 1.3065629648763766

        private fun clampCutoff(sampleRate: Float, cutoffHz: Float): Double {
            require(sampleRate > 0f) { "sampleRate must be positive, got $sampleRate" }
            require(cutoffHz > 0f) { "cutoffHz must be positive, got $cutoffHz" }
            val maxCutoff = sampleRate * 0.45
            return cutoffHz.toDouble().coerceIn(1.0, maxCutoff)
        }

        fun lowPass(
            sampleRate: Float,
            cutoffHz: Float,
            q: Float = BUTTERWORTH_Q.toFloat()
        ): BiquadFilter {
            require(q > 0f) { "q must be positive, got $q" }
            val clamped = clampCutoff(sampleRate, cutoffHz)
            val w0 = 2.0 * PI * clamped / sampleRate.toDouble()
            val alpha = sin(w0) / (2.0 * q.toDouble())
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            return BiquadFilter(
                b0 = ((1.0 - cosW0) / 2.0) / a0,
                b1 = (1.0 - cosW0) / a0,
                b2 = ((1.0 - cosW0) / 2.0) / a0,
                a1 = (-2.0 * cosW0) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        fun highPass(
            sampleRate: Float,
            cutoffHz: Float,
            q: Float = BUTTERWORTH_Q.toFloat()
        ): BiquadFilter {
            require(q > 0f) { "q must be positive, got $q" }
            val clamped = clampCutoff(sampleRate, cutoffHz)
            val w0 = 2.0 * PI * clamped / sampleRate.toDouble()
            val alpha = sin(w0) / (2.0 * q.toDouble())
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            return BiquadFilter(
                b0 = ((1.0 + cosW0) / 2.0) / a0,
                b1 = -(1.0 + cosW0) / a0,
                b2 = ((1.0 + cosW0) / 2.0) / a0,
                a1 = (-2.0 * cosW0) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        /**
         * Constant 0 dB peak-gain RBJ bandpass filter.
         */
        fun bandPass(
            sampleRate: Float,
            centerHz: Float,
            q: Float
        ): BiquadFilter {
            require(q > 0f) { "q must be positive, got $q" }
            val clamped = clampCutoff(sampleRate, centerHz)
            val w0 = 2.0 * PI * clamped / sampleRate.toDouble()
            val alpha = sin(w0) / (2.0 * q.toDouble())
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            return BiquadFilter(
                b0 = alpha / a0,
                b1 = 0.0,
                b2 = -alpha / a0,
                a1 = (-2.0 * cosW0) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        /**
         * 4th-order Butterworth low-pass cascade (-24 dB/oct rolloff) to cleanly isolate bass/sub energy.
         */
        fun butterworthLowPass4(sampleRate: Float, cutoffHz: Float): Array<BiquadFilter> {
            return arrayOf(
                lowPass(sampleRate, cutoffHz, BUTTERWORTH_4_Q1.toFloat()),
                lowPass(sampleRate, cutoffHz, BUTTERWORTH_4_Q2.toFloat())
            )
        }

        /**
         * Cascaded 2nd-order Butterworth HPF + LPF bandpass for a flat mid-band passband.
         */
        fun butterworthBandPass(
            sampleRate: Float,
            lowHz: Float,
            highHz: Float
        ): Array<BiquadFilter> {
            return arrayOf(
                highPass(sampleRate, lowHz, BUTTERWORTH_Q.toFloat()),
                lowPass(sampleRate, highHz, BUTTERWORTH_Q.toFloat())
            )
        }
    }
}

/**
 * Allocation-free O(1) sliding-window moving average backed by a circular buffer.
 */
private class RollingAverage(private val capacity: Int) {
    private val buffer = FloatArray(capacity)
    private var index = 0
    private var sum = 0.0
    var count: Int = 0
        private set

    val average: Float
        get() = if (count == 0) 0f else (sum / count).toFloat()

    fun add(value: Float) {
        if (count < capacity) {
            buffer[index] = value
            sum += value
            count++
        } else {
            sum -= buffer[index]
            buffer[index] = value
            sum += value
        }
        index = (index + 1) % capacity
    }

    fun reset() {
        buffer.fill(0f)
        index = 0
        count = 0
        sum = 0.0
    }
}

/**
 * Stateful audio-to-haptics DSP engine implementing:
 * 1. Multi-band filtering: Low-pass <= 110 Hz (4th-order), Bandpass 180–1800 Hz, and full-band macro envelope.
 * 2. Adaptive moving-average transient detection for `KICK`, `SNARE`, `BASSLINE`, `DROP`, and `CUT_SILENCE`.
 * 3. Winner-takes-all Monophonic Priority Arbiter with mode-aware lockout timers.
 */
class DspEngine(
    val sampleRate: Float,
    val config: DspConfig = DspConfig.forMode(MotorMode.ERM)
) {
    /**
     * Convenience constructor matching the design blueprint reference snippet.
     */
    constructor(sampleRate: Float, isErm: Boolean) : this(
        sampleRate = sampleRate,
        config = DspConfig.forMode(if (isErm) MotorMode.ERM else MotorMode.LRA)
    )

    private val bassFilters = BiquadFilter.butterworthLowPass4(sampleRate, config.bassCutoffHz)
    private val snareFilters = BiquadFilter.butterworthBandPass(
        sampleRate,
        config.snareLowHz,
        config.snareHighHz
    )

    private val bassHistory = RollingAverage(config.shortHistorySize)
    private val snareHistory = RollingAverage(config.shortHistorySize)
    private val macroFastHistory = RollingAverage(config.macroFastWindowSize)
    private val macroSlowHistory = RollingAverage(config.macroSlowWindowSize)

    private var lastProcessedMs = Long.MIN_VALUE
    private var lastKickMs = -10_000L
    private var lastBasslineMs = -10_000L
    private var lastSnareMs = -10_000L
    private var lastDropMs = -10_000L
    private var lastSilenceMs = -10_000L

    private var silenceArmed = false

    /**
     * Currently owning haptic event type inside the active arbitration lockout window.
     */
    var currentOwner: HapticType? = null
        private set

    /**
     * Monotonic timestamp (ms) until which equal-or-lower priority events are blocked.
     */
    var lockUntilMs: Long = -10_000L
        private set

    /**
     * Diagnostics from the most recently processed chunk.
     */
    var lastMetrics: DspMetrics? = null
        private set

    /**
     * Process a mono normalized PCM chunk (values nominally in `-1f..1f`).
     *
     * @param samples Input PCM buffer.
     * @param nowMs Monotonic timestamp in milliseconds. If less than the previous timestamp, state is reset.
     * @param length Number of valid samples to read from [samples] (supports reused buffers).
     * @return The winning [HapticEvent], or `null` if gated by thresholds, cooldowns, or arbitration lockout.
     */
    fun processChunk(
        samples: FloatArray,
        nowMs: Long,
        length: Int = samples.size
    ): HapticEvent? {
        require(length in 0..samples.size) { "length $length out of bounds for size ${samples.size}" }
        if (length == 0) return null

        if (lastProcessedMs != Long.MIN_VALUE && nowMs < lastProcessedMs) {
            reset()
        }
        lastProcessedMs = nowMs

        var bassSumSq = 0.0
        var snareSumSq = 0.0
        var fullSumSq = 0.0

        for (i in 0 until length) {
            val s = samples[i]
            val sd = s.toDouble()
            fullSumSq += sd * sd

            var b = s
            for (filter in bassFilters) {
                b = filter.process(b)
            }
            val bd = b.toDouble()
            bassSumSq += bd * bd

            if (config.enableSnare) {
                var sn = s
                for (filter in snareFilters) {
                    sn = filter.process(sn)
                }
                val snd = sn.toDouble()
                snareSumSq += snd * snd
            }
        }

        val invLen = 1.0 / length
        val bassRms = sqrt(bassSumSq * invLen).toFloat()
        val snareRms = if (config.enableSnare) sqrt(snareSumSq * invLen).toFloat() else 0f
        val fullRms = sqrt(fullSumSq * invLen).toFloat()

        // Snapshot prior averages before pushing this chunk so spikes don't dilute their own ratio.
        val prevBassAvg = bassHistory.average
        val prevBassCount = bassHistory.count
        val prevSnareAvg = snareHistory.average
        val prevSnareCount = snareHistory.count
        val prevMacroSlowAvg = macroSlowHistory.average
        val prevMacroSlowCount = macroSlowHistory.count

        bassHistory.add(bassRms)
        if (config.enableSnare) {
            snareHistory.add(snareRms)
        }
        macroFastHistory.add(fullRms)
        macroSlowHistory.add(fullRms)

        val macroFastAvg = macroFastHistory.average

        // Rearm silence detection whenever audio clearly plays above the silence floor.
        if (fullRms > config.silencePrevFloor) {
            silenceArmed = true
        }

        // Select the single highest-priority candidate emitted by this chunk.
        val candidate = evaluateCandidates(
            nowMs = nowMs,
            bassRms = bassRms,
            prevBassAvg = prevBassAvg,
            prevBassCount = prevBassCount,
            snareRms = snareRms,
            prevSnareAvg = prevSnareAvg,
            prevSnareCount = prevSnareCount,
            fullRms = fullRms,
            macroFastAvg = macroFastAvg,
            prevMacroSlowAvg = prevMacroSlowAvg,
            prevMacroSlowCount = prevMacroSlowCount
        )

        val accepted = candidate?.let { arbitrate(it, nowMs) }

        lastMetrics = DspMetrics(
            bassRms = bassRms,
            snareRms = snareRms,
            fullRms = fullRms,
            macroFast = macroFastAvg,
            macroSlow = macroSlowHistory.average,
            currentOwner = currentOwner,
            lockUntilMs = lockUntilMs
        )

        return accepted
    }

    /**
     * Clears filter memory, rolling averages, cooldown timers, and arbitration lock state.
     * Call on track change or seek.
     */
    fun reset() {
        bassFilters.forEach { it.reset() }
        snareFilters.forEach { it.reset() }
        bassHistory.reset()
        snareHistory.reset()
        macroFastHistory.reset()
        macroSlowHistory.reset()
        lastProcessedMs = Long.MIN_VALUE
        lastKickMs = -10_000L
        lastBasslineMs = -10_000L
        lastSnareMs = -10_000L
        lastDropMs = -10_000L
        lastSilenceMs = -10_000L
        silenceArmed = false
        currentOwner = null
        lockUntilMs = -10_000L
        lastMetrics = null
    }

    private fun evaluateCandidates(
        nowMs: Long,
        bassRms: Float,
        prevBassAvg: Float,
        prevBassCount: Int,
        snareRms: Float,
        prevSnareAvg: Float,
        prevSnareCount: Int,
        fullRms: Float,
        macroFastAvg: Float,
        prevMacroSlowAvg: Float,
        prevMacroSlowCount: Int
    ): HapticEvent? {
        // Priority 4 (Highest): CUT_SILENCE — sudden macro drop-off after active audio.
        if (config.enableMacro &&
            silenceArmed &&
            prevMacroSlowCount >= config.macroWarmupChunks &&
            prevMacroSlowAvg > config.silencePrevFloor &&
            macroFastAvg < config.silenceFloor &&
            macroFastAvg < prevMacroSlowAvg * config.silenceDropRatio &&
            (nowMs - lastSilenceMs) >= config.silenceCooldownMs
        ) {
            return HapticEvent(
                type = HapticType.CUT_SILENCE,
                amplitude = 0,
                durationMs = 0L,
                timestampMs = nowMs
            )
        }

        // Priority 3: DROP — full-band macro surge.
        if (config.enableMacro &&
            prevMacroSlowCount >= config.macroWarmupChunks &&
            prevMacroSlowAvg > config.dropBaselineFloor &&
            fullRms > config.dropFloor &&
            macroFastAvg > prevMacroSlowAvg * config.dropRatio &&
            (nowMs - lastDropMs) >= config.dropCooldownMs
        ) {
            val intensity = (fullRms / config.dropGainRef).coerceIn(0f, 1f)
            val amp = (intensity * 255f).roundToInt().coerceIn(config.dropMinAmplitude, 255)
            return HapticEvent(
                type = HapticType.DROP,
                amplitude = amp,
                durationMs = config.dropDurationMs,
                timestampMs = nowMs
            )
        }

        // Priority 2: KICK — low-pass (<= 110 Hz) transient anchor.
        if (prevBassCount > 0 &&
            bassRms > config.kickFloor &&
            bassRms > prevBassAvg * config.kickRatio &&
            (nowMs - lastKickMs) >= config.kickCooldownMs
        ) {
            val intensity = (bassRms / config.kickGainRef).coerceIn(0f, 1f)
            val amp = max(1, (intensity * 255f).roundToInt())
            return HapticEvent(
                type = HapticType.KICK,
                amplitude = amp,
                durationMs = config.kickDurationMs,
                timestampMs = nowMs
            )
        }

        // Priority 1: BASSLINE — low-pass sustained rumble (muted during active lockouts).
        if (config.enableBassline &&
            nowMs >= lockUntilMs &&
            bassRms > config.basslineFloor &&
            (nowMs - lastBasslineMs) >= config.basslineCooldownMs
        ) {
            val intensity = (bassRms / config.basslineGainRef).coerceIn(0f, 1f)
            val amp = max(1, (intensity * config.basslineMaxAmplitude).roundToInt())
                .coerceAtMost(config.basslineMaxAmplitude)
            return HapticEvent(
                type = HapticType.BASSLINE,
                amplitude = amp,
                durationMs = config.basslineDurationMs,
                timestampMs = nowMs
            )
        }

        // Priority 0 (Lowest): SNARE — strictly gated 180–1800 Hz backbeat tick.
        if (config.enableSnare &&
            prevSnareCount > 0 &&
            snareRms > config.snareFloor &&
            snareRms > prevSnareAvg * config.snareRatio &&
            snareRms > bassRms * config.snareToBassMinRatio &&
            (nowMs - lastSnareMs) >= config.snareCooldownMs
        ) {
            val intensity = (snareRms / config.snareGainRef).coerceIn(0f, 1f)
            val amp = max(1, (intensity * config.snareMaxAmplitude).roundToInt())
                .coerceAtMost(config.snareMaxAmplitude)
            return HapticEvent(
                type = HapticType.SNARE,
                amplitude = amp,
                durationMs = config.snareDurationMs,
                timestampMs = nowMs
            )
        }

        return null
    }

    private fun arbitrate(candidate: HapticEvent, nowMs: Long): HapticEvent? {
        val ownerPrio = currentOwner?.priority ?: -1
        if (nowMs < lockUntilMs && candidate.type.priority <= ownerPrio) {
            return null
        }

        currentOwner = candidate.type
        lockUntilMs = nowMs + lockoutMsFor(candidate.type)

        when (candidate.type) {
            HapticType.CUT_SILENCE -> {
                lastSilenceMs = nowMs
                silenceArmed = false
            }
            HapticType.DROP -> {
                lastDropMs = nowMs
                silenceArmed = true
            }
            HapticType.KICK -> {
                lastKickMs = nowMs
                silenceArmed = true
            }
            HapticType.BASSLINE -> {
                lastBasslineMs = nowMs
                silenceArmed = true
            }
            HapticType.SNARE -> {
                lastSnareMs = nowMs
                silenceArmed = true
            }
        }

        return candidate
    }

    private fun lockoutMsFor(type: HapticType): Long = when (type) {
        HapticType.CUT_SILENCE -> config.silenceLockoutMs
        HapticType.DROP -> config.dropLockoutMs
        HapticType.KICK -> config.kickLockoutMs
        HapticType.BASSLINE -> config.basslineLockoutMs
        HapticType.SNARE -> config.snareLockoutMs
    }
}
