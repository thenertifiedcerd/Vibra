package com.audiohaptics

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Hardware-profile tuning for [HapticDriver].
 */
data class HapticDriverConfig(
    val mode: MotorMode = MotorMode.ERM,
    /**
     * ERM kick-start overdrive: drives 100% amplitude (255) on transient onset to overcome
     * static friction and rotational inertia before settling at the target amplitude.
     */
    val enableErmOverdrive: Boolean = mode == MotorMode.ERM,
    val ermKickOverdriveMs: Long = 20L,
    val ermDropOverdriveMs: Long = 28L,
    /**
     * Trailing zero-amplitude step appended after ERM pulses so HALs with active braking
     * decelerate the motor immediately after the pulse.
     *
     * Note: Android's public [VibrationEffect] API does not expose raw reverse-polarity voltage
     * control; true active braking is performed by the device kernel/HAL on zero-step or cancel.
     */
    val ermBrakeGapMs: Long = 12L,
    /**
     * Hardware-level dead zone after a major ERM impact (`125–140 ms` per blueprint) so rapid
     * notes from live or offline sources never blur into a continuous hum.
     */
    val ermKickCooldownMs: Long = 125L,
    val ermDropCooldownMs: Long = 140L,
    /**
     * Opt-in LRA hardware primitives (`PRIMITIVE_THUD`, `PRIMITIVE_TICK`, `PRIMITIVE_CLICK`)
     * on API 30+/31+ devices that report support via [Vibrator.areAllPrimitivesSupported].
     */
    val useLraPrimitives: Boolean = false,
    /**
     * Optional pre-gain multiplier applied to non-silence event amplitudes.
     */
    val amplitudeScale: Float = 1.0f
) {
    init {
        require(ermKickOverdriveMs >= 0L && ermDropOverdriveMs >= 0L) {
            "Overdrive durations must be non-negative"
        }
        require(ermBrakeGapMs >= 0L) { "ermBrakeGapMs must be non-negative" }
        require(ermKickCooldownMs >= 0L && ermDropCooldownMs >= 0L) {
            "Cooldowns must be non-negative"
        }
        require(amplitudeScale >= 0f) { "amplitudeScale must be non-negative" }
    }

    companion object {
        fun forMode(mode: MotorMode): HapticDriverConfig = HapticDriverConfig(mode = mode)
    }
}

/**
 * Abstract pulse command produced by [HapticDriver] and executed by [HapticBackend].
 * Exposed to make hardware mapping directly unit-testable without an Android device.
 */
sealed class VibrationCommand {
    data object Cancel : VibrationCommand()

    data class OneShot(
        val durationMs: Long,
        val amplitude: Int
    ) : VibrationCommand()

    data class Waveform(
        val timings: LongArray,
        val amplitudes: IntArray
    ) : VibrationCommand() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Waveform) return false
            return timings.contentEquals(other.timings) && amplitudes.contentEquals(other.amplitudes)
        }

        override fun hashCode(): Int {
            var result = timings.contentHashCode()
            result = 31 * result + amplitudes.contentHashCode()
            return result
        }
    }

    data class Primitive(
        val primitiveId: Int,
        val scale: Float
    ) : VibrationCommand()
}

/**
 * Minimal abstraction over Android's [Vibrator] service for testing and platform decoupling.
 */
interface HapticBackend {
    val hasVibrator: Boolean
    val hasAmplitudeControl: Boolean
    fun supportsPrimitive(primitiveId: Int): Boolean
    fun execute(command: VibrationCommand)
}

/**
 * Production [HapticBackend] backed by Android's [Vibrator] / [VibratorManager] APIs.
 * Tags playback with `USAGE_MEDIA` so haptics route alongside audio rather than notifications.
 */
class AndroidHapticBackend(context: Context) : HapticBackend {
    private val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

    private val primitiveCache = mutableMapOf<Int, Boolean>()

    private val legacyAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()
    }

    override val hasVibrator: Boolean
        get() = vibrator.hasVibrator()

    override val hasAmplitudeControl: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.hasAmplitudeControl()
        } else {
            false
        }

    override fun supportsPrimitive(primitiveId: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            (primitiveId == VibrationEffect.Composition.PRIMITIVE_THUD ||
                primitiveId == VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
        ) {
            return false
        }
        return primitiveCache.getOrPut(primitiveId) {
            vibrator.areAllPrimitivesSupported(primitiveId)
        }
    }

    override fun execute(command: VibrationCommand) {
        if (!hasVibrator) return
        when (command) {
            is VibrationCommand.Cancel -> vibrator.cancel()
            is VibrationCommand.OneShot -> vibrateOneShot(command.durationMs, command.amplitude)
            is VibrationCommand.Waveform -> vibrateWaveform(command.timings, command.amplitudes)
            is VibrationCommand.Primitive -> vibratePrimitive(command.primitiveId, command.scale)
        }
    }

    private fun vibrateOneShot(durationMs: Long, amplitude: Int) {
        if (durationMs <= 0L || amplitude <= 0) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val effect = VibrationEffect.createOneShot(
                durationMs,
                if (hasAmplitudeControl) amplitude.coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE
            )
            dispatchEffect(effect)
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }

    private fun vibrateWaveform(timings: LongArray, amplitudes: IntArray) {
        if (timings.isEmpty() || timings.size != amplitudes.size) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val normalizedAmps = if (hasAmplitudeControl) {
                IntArray(amplitudes.size) { amplitudes[it].coerceIn(0, 255) }
            } else {
                IntArray(amplitudes.size) { if (amplitudes[it] > 0) VibrationEffect.DEFAULT_AMPLITUDE else 0 }
            }
            dispatchEffect(VibrationEffect.createWaveform(timings, normalizedAmps, -1))
        } else {
            val totalMs = timings.indices
                .filter { amplitudes[it] > 0 }
                .sumOf { timings[it] }
            if (totalMs > 0L) {
                @Suppress("DEPRECATION")
                vibrator.vibrate(totalMs)
            }
        }
    }

    private fun vibratePrimitive(primitiveId: Int, scale: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(primitiveId, scale.coerceIn(0f, 1f))
                .compose()
            dispatchEffect(effect)
        }
    }

    private fun dispatchEffect(effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_MEDIA)
                .build()
            vibrator.vibrate(effect, attrs)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, legacyAudioAttributes)
        }
    }
}

/**
 * Hardware-aware `VibrationEffect` wrapper supporting both ERM spinner motors
 * (overdrive kick-starting, trailing brake gap, cooldown gating) and crisp LRAs.
 */
class HapticDriver(
    private val backend: HapticBackend,
    val config: HapticDriverConfig = HapticDriverConfig.forMode(MotorMode.ERM)
) {
    /**
     * Standard Android constructor matching the blueprint reference signature.
     */
    constructor(
        context: Context,
        mode: MotorMode = MotorMode.ERM,
        config: HapticDriverConfig = HapticDriverConfig.forMode(mode)
    ) : this(
        backend = AndroidHapticBackend(context),
        config = config
    )

    @Volatile
    var isEnabled: Boolean = true

    private var cooldownUntilMs = Long.MIN_VALUE
    private var lastMajorPriority = -1

    /**
     * Triggers a tactile response using the current monotonic uptime clock.
     */
    fun trigger(event: HapticEvent) {
        trigger(event, SystemClock.elapsedRealtime())
    }

    /**
     * Triggers a tactile response using an explicit monotonic timestamp (ms).
     *
     * @return `true` if a command was dispatched to the backend, `false` if disabled or cooldown-gated.
     */
    fun trigger(event: HapticEvent, nowMs: Long): Boolean {
        if (!isEnabled || !backend.hasVibrator) return false

        // CUT_SILENCE (or zero amplitude) always preempts and cancels immediately.
        if (event.type == HapticType.CUT_SILENCE || event.amplitude <= 0 || event.durationMs <= 0L) {
            backend.execute(VibrationCommand.Cancel)
            cooldownUntilMs = Long.MIN_VALUE
            lastMajorPriority = -1
            return true
        }

        val scaledAmplitude = (event.amplitude * config.amplitudeScale).toInt().coerceIn(0, 255)
        if (scaledAmplitude <= 0) {
            backend.execute(VibrationCommand.Cancel)
            return true
        }

        // Hardware-level ERM cooldown gate prevents overlapping impacts from blurring into a hum.
        if (config.mode == MotorMode.ERM) {
            if (nowMs < cooldownUntilMs && event.type.priority <= lastMajorPriority) {
                return false
            }
            when (event.type) {
                HapticType.DROP -> {
                    cooldownUntilMs = nowMs + config.ermDropCooldownMs
                    lastMajorPriority = event.type.priority
                }
                HapticType.KICK -> {
                    cooldownUntilMs = nowMs + config.ermKickCooldownMs
                    lastMajorPriority = event.type.priority
                }
                else -> Unit
            }
        }

        val command = buildCommand(event.type, scaledAmplitude, event.durationMs)
        backend.execute(command)
        return true
    }

    /**
     * Immediately stops any active vibration and clears hardware cooldown state.
     */
    fun cancel() {
        cooldownUntilMs = Long.MIN_VALUE
        lastMajorPriority = -1
        if (backend.hasVibrator) {
            backend.execute(VibrationCommand.Cancel)
        }
    }

    /**
     * Resets ERM cooldown tracking without cancelling an active pulse (e.g., on track seek).
     */
    fun resetCooldown() {
        cooldownUntilMs = Long.MIN_VALUE
        lastMajorPriority = -1
    }

    private fun buildCommand(
        type: HapticType,
        amplitude: Int,
        durationMs: Long
    ): VibrationCommand {
        if (config.mode == MotorMode.LRA) {
            if (config.useLraPrimitives) {
                val primitiveId = primitiveFor(type)
                if (primitiveId != null && backend.supportsPrimitive(primitiveId)) {
                    return VibrationCommand.Primitive(
                        primitiveId = primitiveId,
                        scale = (amplitude / 255f).coerceIn(0.05f, 1f)
                    )
                }
            }
            return VibrationCommand.OneShot(durationMs = durationMs, amplitude = amplitude)
        }

        // ERM mode: apply kick-start overdrive on major transients + optional trailing brake gap.
        val isMajorTransient = type == HapticType.KICK || type == HapticType.DROP
        if (isMajorTransient && config.enableErmOverdrive && backend.hasAmplitudeControl) {
            val overdriveMs = when (type) {
                HapticType.DROP -> config.ermDropOverdriveMs
                HapticType.KICK -> config.ermKickOverdriveMs
                else -> 0L
            }.coerceAtMost(durationMs)

            val sustainMs = (durationMs - overdriveMs).coerceAtLeast(0L)
            val timingsList = ArrayList<Long>(3)
            val ampsList = ArrayList<Int>(3)

            if (overdriveMs > 0L) {
                timingsList.add(overdriveMs)
                ampsList.add(255)
            }
            if (sustainMs > 0L) {
                timingsList.add(sustainMs)
                ampsList.add(amplitude)
            }
            if (config.ermBrakeGapMs > 0L) {
                timingsList.add(config.ermBrakeGapMs)
                ampsList.add(0)
            }

            if (timingsList.isNotEmpty()) {
                return VibrationCommand.Waveform(
                    timings = timingsList.toLongArray(),
                    amplitudes = ampsList.toIntArray()
                )
            }
        }

        if (config.ermBrakeGapMs > 0L && backend.hasAmplitudeControl) {
            return VibrationCommand.Waveform(
                timings = longArrayOf(durationMs, config.ermBrakeGapMs),
                amplitudes = intArrayOf(amplitude, 0)
            )
        }

        return VibrationCommand.OneShot(durationMs = durationMs, amplitude = amplitude)
    }

    private fun primitiveFor(type: HapticType): Int? {
        return when (type) {
            HapticType.DROP -> when {
                backend.supportsPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD) ->
                    VibrationEffect.Composition.PRIMITIVE_THUD
                backend.supportsPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK) ->
                    VibrationEffect.Composition.PRIMITIVE_CLICK
                else -> null
            }
            HapticType.KICK -> when {
                backend.supportsPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK) ->
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                backend.supportsPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK) ->
                    VibrationEffect.Composition.PRIMITIVE_CLICK
                else -> null
            }
            HapticType.SNARE -> when {
                backend.supportsPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK) ->
                    VibrationEffect.Composition.PRIMITIVE_TICK
                else -> null
            }
            HapticType.BASSLINE, HapticType.CUT_SILENCE -> null
        }
    }
}
