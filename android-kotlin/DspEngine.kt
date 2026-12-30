package com.audiohaptics

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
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
    val lockUntilMs: Long,
    val agcGain: Float = 1f,
    val rawFullRms: Float = fullRms,
    val overloadActive: Boolean = false,
    val recentEventsPerSec: Float = 0f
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
    val silenceLockoutMs: Long = 80L,
    // Automatic Gain Control (AGC) for low-volume playback
    val enableAgc: Boolean = true,
    val agcTargetRms: Float = 0.20f,
    val agcNoiseGate: Float = 0.002f,
    val agcMaxGain: Float = 12f,
    val agcAttackTauMs: Float = 15f,
    val agcReleaseTauMs: Float = 650f,
    // Time-aware envelope smoothing constants (independent of chunk cadence)
    val shortTauMs: Float = 250f,
    val macroFastAttackTauMs: Float = 110f,
    val macroFastReleaseTauMs: Float = 22f,
    val macroSlowTauMs: Float = 1800f,
    // Overload / Focus Governor (sheds secondary hits when actuator saturates)
    val enableOverloadGovernor: Boolean = true,
    val overloadWindowMs: Long = 1000L,
    val overloadEnterEvents: Int = if (mode == MotorMode.ERM) 5 else 9,
    val overloadExitEvents: Int = if (mode == MotorMode.ERM) 3 else 6,
    val minRecoveryGapMs: Long = if (mode == MotorMode.ERM) 35L else 12L
) {
    init {
        require(bassCutoffHz > 0f) { "bassCutoffHz must be positive" }
        require(snareLowHz > 0f && snareHighHz > snareLowHz) { "Invalid snare bandpass range" }
        require(shortHistorySize > 0) { "shortHistorySize must be positive" }
        require(macroFastWindowSize > 0 && macroSlowWindowSize >= macroFastWindowSize) {
            "macroSlowWindowSize must be >= macroFastWindowSize > 0"
        }
        require(macroWarmupChunks > 0) { "macroWarmupChunks must be positive" }
        require(agcTargetRms > 0f && agcMaxGain >= 1f) { "Invalid AGC target/gain bounds" }
        require(
            shortTauMs > 0f &&
                macroFastAttackTauMs > 0f &&
                macroFastReleaseTauMs > 0f &&
                macroSlowTauMs >= macroFastAttackTauMs
        ) {
            "Invalid EMA time constants"
        }
        require(overloadWindowMs > 0L && overloadExitEvents <= overloadEnterEvents) {
            "Invalid overload governor bounds"
        }
        require(minRecoveryGapMs >= 0L) { "minRecoveryGapMs must be non-negative" }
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
 * Allocation-free exponential moving average parameterized by real-time constant [tauMs].
 * Behaves consistently whether chunks arrive every ~11.6 ms (AudioPlaybackCapture)
 * or ~50 ms (Visualizer API).
 */
private class TimeAwareEma(
    private val attackTauMs: Float,
    private val releaseTauMs: Float = attackTauMs
) {
    var value: Float = 0f
        private set
    var count: Int = 0
        private set

    fun add(sample: Float, dtMs: Float) {
        if (count == 0) {
            value = sample
        } else {
            val tau = if (sample >= value) attackTauMs else releaseTauMs
            val alpha = (1.0 - exp(-dtMs.toDouble() / tau.toDouble())).coerceIn(0.0, 1.0)
            value = (value + alpha * (sample - value)).toFloat()
        }
        count++
    }

    fun reset() {
        value = 0f
        count = 0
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

    private val bassHistory = TimeAwareEma(config.shortTauMs)
    private val snareHistory = TimeAwareEma(config.shortTauMs)
    private val macroFastHistory = TimeAwareEma(
        attackTauMs = config.macroFastAttackTauMs,
        releaseTauMs = config.macroFastReleaseTauMs
    )
    private val macroSlowHistory = TimeAwareEma(config.macroSlowTauMs)

    private var lastProcessedMs = Long.MIN_VALUE
    private var lastKickMs = -10_000L
    private var lastBasslineMs = -10_000L
    private var lastSnareMs = -10_000L
    private var lastDropMs = -10_000L
    private var lastSilenceMs = -10_000L
    private var motorFreeAtMs = -10_000L

    private var silenceArmed = false

    private val emittedTimestamps = ArrayDeque<Long>()

    /**
     * Current bounded Automatic Gain Control multiplier (`1f..agcMaxGain`).
     */
    var currentAgcGain: Float = 1f
        private set

    /**
     * True when the engine is in Focus Mode due to high event density, shedding secondary
     * textures (`SNARE`, `BASSLINE`) to keep the actuator locked on the primary beat.
     */
    var overloadActive: Boolean = false
        private set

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
     * @return The winning [HapticEvent], or `null` if gated by thresholds, cooldowns, recovery gap, or arbitration lockout.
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
        val rawDtMs = if (lastProcessedMs == Long.MIN_VALUE) {
            16f
        } else {
            (nowMs - lastProcessedMs).toFloat()
        }
        // Long stall/pause: reset fast envelope so returning audio doesn't glitch macro triggers.
        if (lastProcessedMs != Long.MIN_VALUE && rawDtMs > 500f) {
            macroFastHistory.reset()
        }
        val dtMs = rawDtMs.coerceIn(1f, 250f)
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
        val rawBassRms = sqrt(bassSumSq * invLen).toFloat()
        val rawSnareRms = if (config.enableSnare) sqrt(snareSumSq * invLen).toFloat() else 0f
        val rawFullRms = sqrt(fullSumSq * invLen).toFloat()

        // Apply bounded AGC uniformly across bands so low-volume music clears actuator floors
        // while digital silence / faint noise below agcNoiseGate stays untouched.
        val agcGain = updateAgc(rawFullRms, dtMs)
        val bassRms = rawBassRms * agcGain
        val snareRms = rawSnareRms * agcGain
        val fullRms = rawFullRms * agcGain

        // Track raw RMS in envelopes so AGC gain changes never create artificial transient ratios
        // on steady quiet audio; snapshot prior values before pushing this chunk.
        val prevRawBassAvg = bassHistory.value
        val prevBassCount = bassHistory.count
        val prevRawSnareAvg = snareHistory.value
        val prevSnareCount = snareHistory.count
        val prevRawMacroSlowAvg = macroSlowHistory.value
        val prevMacroSlowCount = macroSlowHistory.count

        bassHistory.add(rawBassRms, dtMs)
        if (config.enableSnare) {
            snareHistory.add(rawSnareRms, dtMs)
        }
        macroFastHistory.add(rawFullRms, dtMs)
        macroSlowHistory.add(rawFullRms, dtMs)

        val rawMacroFastAvg = macroFastHistory.value
        val macroFastAvg = rawMacroFastAvg * agcGain
        val macroSlowAvg = macroSlowHistory.value * agcGain

        // Rearm silence detection whenever audio clearly plays above the silence floor.
        if (fullRms > config.silencePrevFloor) {
            silenceArmed = true
        }

        // Prune expired timestamps and update Focus / Overload mode with hysteresis.
        updateOverloadState(nowMs)

        // Select the single highest-priority candidate emitted by this chunk.
        val candidate = evaluateCandidates(
            nowMs = nowMs,
            rawBassRms = rawBassRms,
            bassRms = bassRms,
            prevRawBassAvg = prevRawBassAvg,
            prevBassCount = prevBassCount,
            rawSnareRms = rawSnareRms,
            snareRms = snareRms,
            prevRawSnareAvg = prevRawSnareAvg,
            prevSnareCount = prevSnareCount,
            rawMacroFastAvg = rawMacroFastAvg,
            macroFastAvg = macroFastAvg,
            prevRawMacroSlowAvg = prevRawMacroSlowAvg,
            prevMacroSlowAvg = prevRawMacroSlowAvg * agcGain,
            prevMacroSlowCount = prevMacroSlowCount
        )

        val accepted = candidate?.let { arbitrate(it, nowMs) }
        val eventsPerSec = (emittedTimestamps.size * 1000f) / config.overloadWindowMs.toFloat()

        lastMetrics = DspMetrics(
            bassRms = bassRms,
            snareRms = snareRms,
            fullRms = fullRms,
            macroFast = macroFastAvg,
            macroSlow = macroSlowAvg,
            currentOwner = currentOwner,
            lockUntilMs = lockUntilMs,
            agcGain = agcGain,
            rawFullRms = rawFullRms,
            overloadActive = overloadActive,
            recentEventsPerSec = eventsPerSec
        )

        return accepted
    }

    /**
     * Clears filter memory, rolling averages, AGC state, cooldown timers, and arbitration lock state.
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
        motorFreeAtMs = -10_000L
        silenceArmed = false
        emittedTimestamps.clear()
        currentAgcGain = 1f
        overloadActive = false
        currentOwner = null
        lockUntilMs = -10_000L
        lastMetrics = null
    }

    private fun updateAgc(rawFullRms: Float, dtMs: Float): Float {
        if (!config.enableAgc) {
            currentAgcGain = 1f
            return 1f
        }
        // Freeze gain below noise gate so silence and hiss are never amplified into false beats.
        if (rawFullRms < config.agcNoiseGate) {
            return currentAgcGain
        }
        val desiredGain = (config.agcTargetRms / rawFullRms).coerceIn(1f, config.agcMaxGain)
        val tauMs = if (desiredGain < currentAgcGain) config.agcAttackTauMs else config.agcReleaseTauMs
        val alpha = (1.0 - exp(-dtMs.toDouble() / tauMs.toDouble())).coerceIn(0.0, 1.0)
        var nextGain = (currentAgcGain + alpha * (desiredGain - currentAgcGain)).toFloat()
        if (rawFullRms > config.agcTargetRms) {
            nextGain = minOf(nextGain, (config.agcTargetRms * 1.25f) / rawFullRms)
        }
        currentAgcGain = nextGain.coerceIn(1f, config.agcMaxGain)
        return currentAgcGain
    }

    private fun updateOverloadState(nowMs: Long) {
        if (!config.enableOverloadGovernor) {
            emittedTimestamps.clear()
            overloadActive = false
            return
        }
        val cutoff = nowMs - config.overloadWindowMs
        while (emittedTimestamps.isNotEmpty() && emittedTimestamps.first() < cutoff) {
            emittedTimestamps.removeFirst()
        }
        if (!overloadActive && emittedTimestamps.size >= config.overloadEnterEvents) {
            overloadActive = true
        } else if (overloadActive && emittedTimestamps.size <= config.overloadExitEvents) {
            overloadActive = false
        }
    }

    private fun evaluateCandidates(
        nowMs: Long,
        rawBassRms: Float,
        bassRms: Float,
        prevRawBassAvg: Float,
        prevBassCount: Int,
        rawSnareRms: Float,
        snareRms: Float,
        prevRawSnareAvg: Float,
        prevSnareCount: Int,
        rawMacroFastAvg: Float,
        macroFastAvg: Float,
        prevRawMacroSlowAvg: Float,
        prevMacroSlowAvg: Float,
        prevMacroSlowCount: Int
    ): HapticEvent? {
        // Priority 4 (Highest): CUT_SILENCE — sudden macro drop-off after active audio.
        if (config.enableMacro &&
            silenceArmed &&
            prevMacroSlowCount >= config.macroWarmupChunks &&
            prevMacroSlowAvg > config.silencePrevFloor &&
            macroFastAvg < config.silenceFloor &&
            rawMacroFastAvg < prevRawMacroSlowAvg * config.silenceDropRatio &&
            (nowMs - lastSilenceMs) >= config.silenceCooldownMs
        ) {
            return HapticEvent(
                type = HapticType.CUT_SILENCE,
                amplitude = 0,
                durationMs = 0L,
                timestampMs = nowMs
            )
        }

        // Priority 3: DROP — full-band sustained macro surge.
        if (config.enableMacro &&
            prevMacroSlowCount >= config.macroWarmupChunks &&
            prevMacroSlowAvg > config.dropBaselineFloor &&
            macroFastAvg > config.dropFloor &&
            rawMacroFastAvg > prevRawMacroSlowAvg * config.dropRatio &&
            (nowMs - lastDropMs) >= config.dropCooldownMs
        ) {
            val intensity = (macroFastAvg / config.dropGainRef).coerceIn(0f, 1f)
            val amp = (intensity * 255f).roundToInt().coerceIn(config.dropMinAmplitude, 255)
            return HapticEvent(
                type = HapticType.DROP,
                amplitude = amp,
                durationMs = config.dropDurationMs,
                timestampMs = nowMs
            )
        }

        // Respect physical motor recovery gap for non-preempting rhythmic hits.
        if (config.enableOverloadGovernor && nowMs < motorFreeAtMs) {
            return null
        }

        // Priority 2: KICK — low-pass (<= 110 Hz) transient anchor.
        if (prevBassCount > 0 &&
            bassRms > config.kickFloor &&
            rawBassRms > prevRawBassAvg * config.kickRatio &&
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

        // Focus Mode: during busy passages, shed secondary textures so the motor holds the beat.
        if (overloadActive) {
            return null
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
            rawSnareRms > prevRawSnareAvg * config.snareRatio &&
            rawSnareRms > rawBassRms * config.snareToBassMinRatio &&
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

        if (candidate.type == HapticType.CUT_SILENCE) {
            motorFreeAtMs = -10_000L
        } else {
            motorFreeAtMs = nowMs + candidate.durationMs + config.minRecoveryGapMs
            if (config.enableOverloadGovernor) {
                emittedTimestamps.addLast(nowMs)
                if (!overloadActive && emittedTimestamps.size >= config.overloadEnterEvents) {
                    overloadActive = true
                }
            }
        }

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
