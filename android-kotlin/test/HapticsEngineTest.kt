package com.audiohaptics

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

private class RecordingBackend(
    override val hasVibrator: Boolean = true,
    override val hasAmplitudeControl: Boolean = true,
    private val supportedPrimitives: Set<Int> = emptySet()
) : HapticBackend {
    val commands = mutableListOf<VibrationCommand>()

    override fun supportsPrimitive(primitiveId: Int): Boolean = primitiveId in supportedPrimitives

    override fun execute(command: VibrationCommand) {
        commands.add(command)
    }

    fun clear() = commands.clear()
}

private var passed = 0
private var failed = 0

private fun test(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("[PASS] $name")
    } catch (t: Throwable) {
        failed++
        println("[FAIL] $name: ${t.message}")
        t.printStackTrace(System.out)
    }
}

private fun assertTrue(condition: Boolean, message: String) {
    if (!condition) throw AssertionError(message)
}

private fun assertEquals(expected: Any?, actual: Any?, message: String = "") {
    if (expected != actual) {
        throw AssertionError("${if (message.isNotEmpty()) "$message: " else ""}expected=<$expected> actual=<$actual>")
    }
}

private fun assertClose(expected: Float, actual: Float, tol: Float = 1e-3f, message: String = "") {
    if (abs(expected - actual) > tol) {
        throw AssertionError("${if (message.isNotEmpty()) "$message: " else ""}expected=<$expected> actual=<$actual> tol=<$tol>")
    }
}

private fun sineChunk(
    freqHz: Float,
    amplitude: Float,
    sampleRate: Float,
    size: Int,
    phaseOffset: Double = 0.0
): FloatArray {
    val out = FloatArray(size)
    val step = 2.0 * PI * freqHz / sampleRate
    for (i in 0 until size) {
        out[i] = (amplitude * sin(phaseOffset + step * i)).toFloat()
    }
    return out
}

private fun rmsOf(samples: FloatArray): Float {
    var sum = 0.0
    for (s in samples) sum += s * s
    return sqrt(sum / samples.size).toFloat()
}

private fun filterRms(filters: Array<BiquadFilter>, freqHz: Float, sampleRate: Float): Float {
    val total = (sampleRate * 0.2f).toInt()
    val sig = sineChunk(freqHz, 1.0f, sampleRate, total)
    val out = FloatArray(total)
    for (i in 0 until total) {
        var v = sig[i]
        for (f in filters) v = f.process(v)
        out[i] = v
    }
    // Measure steady-state second half.
    return rmsOf(out.copyOfRange(total / 2, total))
}

fun main() {
    val sr48k = 48_000f
    val sr96k = 96_000f
    val chunkSize = 480 // 10 ms at 48 kHz

    test("signed PCM16 normalization maps full-scale samples to the DSP range") {
        val normalized = FloatArray(3)
        val count = normalizeSignedPcm16(
            shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE),
            normalized
        )
        assertEquals(3, count)
        assertClose(-1f, normalized[0])
        assertClose(0f, normalized[1])
        assertClose(Short.MAX_VALUE / 32768f, normalized[2])
        assertEquals(0, normalizeSignedPcm16(shortArrayOf(1), FloatArray(1), length = -1))
    }

    test("BiquadFilter 4th-order low-pass isolates 60 Hz and rejects 1 kHz at 48 kHz") {
        val pass = filterRms(BiquadFilter.butterworthLowPass4(sr48k, 110f), 60f, sr48k)
        val stop = filterRms(BiquadFilter.butterworthLowPass4(sr48k, 110f), 1000f, sr48k)
        assertTrue(pass > 0.65f, "Expected 60 Hz RMS > 0.65, got $pass")
        assertTrue(stop < 0.02f, "Expected 1 kHz RMS < 0.02, got $stop")
    }

    test("BiquadFilter 4th-order low-pass stays numerically stable at 96 kHz") {
        val pass = filterRms(BiquadFilter.butterworthLowPass4(sr96k, 110f), 55f, sr96k)
        val stop = filterRms(BiquadFilter.butterworthLowPass4(sr96k, 110f), 2000f, sr96k)
        assertTrue(pass.isFinite() && pass > 0.65f, "Expected stable 55 Hz RMS > 0.65 at 96 kHz, got $pass")
        assertTrue(stop.isFinite() && stop < 0.01f, "Expected 2 kHz RMS < 0.01 at 96 kHz, got $stop")
    }

    test("BiquadFilter bandpass isolates 180-1800 Hz snare range") {
        val lowStop = filterRms(BiquadFilter.butterworthBandPass(sr48k, 180f, 1800f), 50f, sr48k)
        val midPass = filterRms(BiquadFilter.butterworthBandPass(sr48k, 180f, 1800f), 600f, sr48k)
        val highStop = filterRms(BiquadFilter.butterworthBandPass(sr48k, 180f, 1800f), 8000f, sr48k)
        assertTrue(midPass > 0.65f, "Expected 600 Hz pass RMS > 0.65, got $midPass")
        assertTrue(lowStop < 0.12f, "Expected 50 Hz stop RMS < 0.12, got $lowStop")
        assertTrue(highStop < 0.06f, "Expected 8 kHz stop RMS < 0.06, got $highStop")
    }

    test("DspEngine blueprint convenience constructor detects KICK and enforces ERM cooldown") {
        val engine = DspEngine(sr48k, isErm = true)
        val quiet = sineChunk(60f, 0.03f, sr48k, chunkSize)
        val kick = sineChunk(60f, 0.45f, sr48k, chunkSize)
        var t = 0L
        repeat(15) {
            engine.processChunk(quiet, t)
            t += 10L
        }
        val ev1 = engine.processChunk(kick, t)
        assertEquals(HapticType.KICK, ev1?.type, "First bass transient should emit KICK")

        // Repeated loud chunks push the fast macro envelope up, allowing higher-priority DROP to preempt KICK.
        val ev2 = engine.processChunk(kick, t + 40L)
        assertTrue(
            ev2 == null || ev2.type == HapticType.DROP,
            "Inside KICK cooldown, only higher-priority DROP may preempt; got $ev2"
        )

        // After quiet gap + cooldown, another kick should fire.
        val engine2 = DspEngine(sr48k, DspConfig.forMode(MotorMode.ERM).copy(enableMacro = false))
        t = 0L
        repeat(15) {
            engine2.processChunk(quiet, t)
            t += 10L
        }
        val k1 = engine2.processChunk(kick, t)
        assertEquals(HapticType.KICK, k1?.type, "First kick")
        assertEquals(48L, k1?.durationMs, "ERM kick duration")

        // Feed quiet for 150 ms so moving avg drops and cooldown passes.
        repeat(15) {
            t += 10L
            engine2.processChunk(quiet, t)
        }
        t += 10L
        val k2 = engine2.processChunk(kick, t)
        assertEquals(HapticType.KICK, k2?.type, "Second kick after cooldown")
    }

    test("DspEngine LRA mode emits BASSLINE sustain and ducks it during KICK lockout") {
        val engine = DspEngine(sr48k, DspConfig.forMode(MotorMode.LRA).copy(enableMacro = false))
        val quiet = sineChunk(60f, 0.02f, sr48k, chunkSize)
        val bass = sineChunk(60f, 0.20f, sr48k, chunkSize)
        var t = 0L
        repeat(10) {
            engine.processChunk(quiet, t)
            t += 10L
        }
        val kick = engine.processChunk(bass, t)
        assertEquals(HapticType.KICK, kick?.type, "Initial transient should be KICK")

        // Within 55 ms LRA kick lockout, sustained bassline must be ducked.
        val ducked = engine.processChunk(bass, t + 20L)
        assertEquals(null, ducked, "BASSLINE must be muted during KICK lockout")

        // After sustained bass stabilizes past lockout, BASSLINE should emit.
        var sawBassline = false
        for (step in 1..25) {
            t += 10L
            val ev = engine.processChunk(bass, t)
            if (ev?.type == HapticType.BASSLINE) {
                sawBassline = true
                assertTrue(ev.amplitude in 1..165, "BASSLINE amplitude should be capped, got ${ev.amplitude}")
                break
            }
        }
        assertTrue(sawBassline, "Expected LRA BASSLINE rumble during sustained low-end")
    }

    test("DspEngine detects SNARE backbeat and rejects bass bleed") {
        val engine = DspEngine(sr48k, DspConfig.forMode(MotorMode.LRA).copy(enableMacro = false, enableBassline = false))
        val quiet = FloatArray(chunkSize)
        val snare = sineChunk(600f, 0.35f, sr48k, chunkSize)
        var t = 0L
        repeat(15) {
            engine.processChunk(quiet, t)
            t += 10L
        }
        val ev = engine.processChunk(snare, t)
        assertEquals(HapticType.SNARE, ev?.type, "Expected SNARE on 600 Hz burst")
        assertEquals(14L, ev?.durationMs, "LRA snare duration")

        // Now test heavy bass + modest mid energy: snareToBassMinRatio should prevent SNARE.
        engine.reset()
        t = 0L
        repeat(15) {
            engine.processChunk(quiet, t)
            t += 10L
        }
        val bass = sineChunk(60f, 0.5f, sr48k, chunkSize)
        val mildMid = sineChunk(600f, 0.08f, sr48k, chunkSize)
        val mixed = FloatArray(chunkSize) { bass[it] + mildMid[it] }
        val evMixed = engine.processChunk(mixed, t)
        assertTrue(evMixed?.type != HapticType.SNARE, "Bass-dominated hit must not emit SNARE")
    }

    test("DspEngine emits DROP on macro surge and CUT_SILENCE preempts active lockout") {
        val engine = DspEngine(sr48k, DspConfig.forMode(MotorMode.ERM))
        val bed = sineChunk(220f, 0.10f, sr48k, chunkSize)
        val surge = sineChunk(220f, 0.55f, sr48k, chunkSize)
        val silence = FloatArray(chunkSize)

        var t = 0L
        repeat(20) {
            engine.processChunk(bed, t)
            t += 10L
        }

        // Ramp into a macro surge until DROP fires.
        var drop: HapticEvent? = null
        for (i in 0 until 8) {
            t += 10L
            val ev = engine.processChunk(surge, t)
            if (ev?.type == HapticType.DROP) {
                drop = ev
                break
            }
        }
        assertTrue(drop != null, "Expected DROP event on macro surge")
        assertEquals(90L, drop!!.durationMs, "ERM drop duration")
        assertTrue(drop.amplitude >= 210, "DROP should be high amplitude, got ${drop.amplitude}")

        // Keep loud bed long enough so macro slow avg is clearly above silencePrevFloor.
        repeat(20) {
            t += 10L
            engine.processChunk(surge, t)
        }
        // Trigger a fresh kick right before silence to confirm CUT_SILENCE preempts even inside lockout.
        var cut: HapticEvent? = null
        for (i in 0 until 10) {
            t += 10L
            val ev = engine.processChunk(silence, t)
            if (ev?.type == HapticType.CUT_SILENCE) {
                cut = ev
                break
            }
        }
        assertTrue(cut != null, "Expected CUT_SILENCE on sudden drop-off")
        assertEquals(0, cut!!.amplitude, "CUT_SILENCE amplitude must be 0")
        assertEquals(HapticType.CUT_SILENCE, engine.currentOwner, "CUT_SILENCE must own lockout")

        // Ensure CUT_SILENCE does not repeatedly spam during continuing silence.
        repeat(10) {
            t += 10L
            val extra = engine.processChunk(silence, t)
            assertEquals(null, extra, "Should not repeat CUT_SILENCE during ongoing silence")
        }
    }

    test("HapticDriver ERM applies overdrive waveform, brake gap, cooldown gate, and CUT_SILENCE bypass") {
        val backend = RecordingBackend(hasVibrator = true, hasAmplitudeControl = true)
        val driver = HapticDriver(backend, HapticDriverConfig.forMode(MotorMode.ERM))

        // Kick triggers 20 ms @ 255 overdrive + 28 ms @ 180 sustain + 12 ms @ 0 brake gap.
        val ok1 = driver.trigger(HapticEvent(HapticType.KICK, amplitude = 180, durationMs = 48L), nowMs = 100L)
        assertTrue(ok1, "Kick should fire")
        assertEquals(
            VibrationCommand.Waveform(longArrayOf(20L, 28L, 12L), intArrayOf(255, 180, 0)),
            backend.commands.last()
        )

        // Another kick 60 ms later (< 125 ms ERM cooldown) is gated.
        val gated = driver.trigger(HapticEvent(HapticType.KICK, amplitude = 200, durationMs = 48L), nowMs = 160L)
        assertTrue(!gated, "Second kick inside ERM cooldown should be gated")

        // Higher-priority DROP preempts the kick cooldown immediately.
        val dropOk = driver.trigger(HapticEvent(HapticType.DROP, amplitude = 230, durationMs = 90L), nowMs = 170L)
        assertTrue(dropOk, "DROP should preempt KICK cooldown")
        assertEquals(
            VibrationCommand.Waveform(longArrayOf(28L, 62L, 12L), intArrayOf(255, 230, 0)),
            backend.commands.last()
        )

        // CUT_SILENCE bypasses DROP cooldown immediately and issues Cancel.
        val cutOk = driver.trigger(HapticEvent(HapticType.CUT_SILENCE, amplitude = 0, durationMs = 0L), nowMs = 180L)
        assertTrue(cutOk, "CUT_SILENCE must always fire")
        assertEquals(VibrationCommand.Cancel, backend.commands.last())
    }

    test("HapticDriver LRA uses OneShot and supports optional primitives") {
        val backend = RecordingBackend(
            hasVibrator = true,
            hasAmplitudeControl = true,
            supportedPrimitives = setOf(android.os.VibrationEffect.Composition.PRIMITIVE_TICK)
        )
        val oneShotDriver = HapticDriver(backend, HapticDriverConfig.forMode(MotorMode.LRA))
        oneShotDriver.trigger(HapticEvent(HapticType.KICK, 200, 28L), nowMs = 0L)
        assertEquals(VibrationCommand.OneShot(28L, 200), backend.commands.last())

        val primDriver = HapticDriver(
            backend,
            HapticDriverConfig.forMode(MotorMode.LRA).copy(useLraPrimitives = true)
        )
        primDriver.trigger(HapticEvent(HapticType.SNARE, 128, 14L), nowMs = 50L)
        assertTrue(backend.commands.last() is VibrationCommand.Primitive, "Expected primitive tick")
    }

    test("normalizeUnsignedPcm8 converts unsigned 8-bit PCM to -1..1 floats") {
        val src = byteArrayOf(0, 128.toByte(), 255.toByte())
        val dst = FloatArray(3)
        val count = normalizeUnsignedPcm8(src, dst)
        assertEquals(3, count)
        assertClose(-1.0f, dst[0], 1e-4f, "0 byte")
        assertClose(0.0f, dst[1], 1e-4f, "128 byte")
        assertClose(127f / 128f, dst[2], 1e-4f, "255 byte")
    }

    test("HapticTimelineParser parses wrapped object and raw array JSON formats") {
        val wrapped = """
            {
              "mode": "erm",
              "sample_rate": 96000,
              "duration_s": 12.5,
              "events": [
                { "time_ms": 1500, "type": "KICK", "amplitude": 220, "duration_ms": 48 },
                { "time_s": 0.5, "type": "snare", "intensity": 0.5, "duration_ms": 20 },
                { "timestamp_ms": 2000, "type": "CUT_SILENCE" }
              ]
            }
        """.trimIndent()
        val timeline = HapticTimelineParser.parseJson(wrapped)
        assertEquals(MotorMode.ERM, timeline.mode)
        assertClose(96000f, timeline.sampleRateHz!!, 1f)
        assertEquals(12_500L, timeline.durationMs)
        assertEquals(3, timeline.events.size)
        // Must be sorted chronologically!
        assertEquals(HapticType.SNARE, timeline.events[0].type)
        assertEquals(500L, timeline.events[0].timestampMs)
        assertEquals(128, timeline.events[0].amplitude)
        assertEquals(HapticType.KICK, timeline.events[1].type)
        assertEquals(1500L, timeline.events[1].timestampMs)
        assertEquals(HapticType.CUT_SILENCE, timeline.events[2].type)
        assertEquals(0, timeline.events[2].amplitude)

        val rawArray = """[{"t_ms": 300, "event": "DROP", "amp": 250, "duration": 90}]"""
        val tl2 = HapticTimelineParser.parseJson(rawArray)
        assertEquals(1, tl2.events.size)
        assertEquals(HapticType.DROP, tl2.events[0].type)
    }

    test("OfflineTimelinePlayer pre-triggers ERM by 50 ms, skips stale, cancels on pause, and seeks") {
        val timeline = HapticTimeline(
            events = listOf(
                HapticEvent(HapticType.KICK, 200, 48L, timestampMs = 1000L),
                HapticEvent(HapticType.SNARE, 140, 24L, timestampMs = 1500L),
                HapticEvent(HapticType.DROP, 245, 90L, timestampMs = 2000L)
            )
        )
        val backend = RecordingBackend()
        val driver = HapticDriver(backend, HapticDriverConfig.forMode(MotorMode.ERM))
        val sync = OfflineTimelinePlayer(timeline, driver, preTriggerMs = 50L, maxLateWindowMs = 60L)

        // At 940 ms, effective time is 990 ms (< 1000 ms) -> nothing yet.
        assertEquals(0, sync.update(940L, isPlaying = true).size)

        // At 950 ms, effective time is 1000 ms -> KICK fires 50 ms early!
        val fired1 = sync.update(950L, isPlaying = true)
        assertEquals(listOf(HapticType.KICK), fired1.map { it.type })

        // Pause cancels motor output.
        backend.clear()
        sync.update(960L, isPlaying = false)
        assertEquals(VibrationCommand.Cancel, backend.commands.last())

        // Jump forward past SNARE (1500 ms) directly to 1960 ms (effective 2010 ms) -> only DROP fires.
        val fired2 = sync.update(1960L, isPlaying = true)
        assertEquals(listOf(HapticType.DROP), fired2.map { it.type })

        // Seek backward to 900 ms and confirm KICK fires again at 950 ms.
        sync.seekTo(900L)
        val fired3 = sync.update(950L, isPlaying = true)
        assertEquals(listOf(HapticType.KICK), fired3.map { it.type })
    }

    test("DspEngine AGC tracks low-volume kicks while ignoring noise floor below agcNoiseGate") {
        val engine = DspEngine(sr48k, DspConfig.forMode(MotorMode.ERM).copy(enableMacro = false))
        // Faint hiss / room floor below agcNoiseGate (0.002f) must not trigger or ramp AGC.
        val hiss = sineChunk(60f, 0.0005f, sr48k, chunkSize)
        var t = 0L
        repeat(40) {
            val ev = engine.processChunk(hiss, t)
            assertEquals(null, ev, "Hiss below agcNoiseGate must stay silent")
            t += 10L
        }
        assertClose(1f, engine.currentAgcGain, 0.01f, "AGC must remain frozen below noise gate")

        // Low-volume music (~0.01f bed -> ~0.03f kick, normally below fixed 0.05f ERM kickFloor).
        val quietBed = sineChunk(60f, 0.010f, sr48k, chunkSize)
        val quietKick = sineChunk(60f, 0.032f, sr48k, chunkSize)
        repeat(120) {
            engine.processChunk(quietBed, t)
            t += 10L
        }
        assertTrue(engine.currentAgcGain > 4f, "AGC should boost low-volume bed, got ${engine.currentAgcGain}")
        val ev = engine.processChunk(quietKick, t)
        assertEquals(HapticType.KICK, ev?.type, "Low-volume kick should trigger reliably with AGC")
    }

    test("DspEngine time-aware EMAs track consistent macroSlow across 11.6 ms and 50 ms cadences") {
        val cfg = DspConfig.forMode(MotorMode.ERM).copy(enableAgc = false)
        val fastEngine = DspEngine(sr48k, cfg)
        val slowEngine = DspEngine(sr48k, cfg)
        val bed = sineChunk(100f, 0.12f, sr48k, chunkSize)
        val hit = sineChunk(100f, 0.36f, sr48k, chunkSize)

        // Run 1000 ms of bed at both cadences (~12 ms vs ~50 ms).
        var tFast = 0L
        while (tFast <= 1000L) {
            fastEngine.processChunk(bed, tFast)
            tFast += 12L
        }
        var tSlow = 0L
        while (tSlow <= 1000L) {
            slowEngine.processChunk(bed, tSlow)
            tSlow += 50L
        }
        // Now push 300 ms of elevated signal.
        repeat(25) {
            fastEngine.processChunk(hit, tFast)
            tFast += 12L
        }
        repeat(6) {
            slowEngine.processChunk(hit, tSlow)
            tSlow += 50L
        }
        val mFast = fastEngine.lastMetrics!!.macroSlow
        val mSlow = slowEngine.lastMetrics!!.macroSlow
        assertClose(mSlow, mFast, 0.015f, "macroSlow must match across different chunk cadences")
    }

    test("DspEngine Overload Focus Mode sheds SNARE during dense passages and enforces recovery gap") {
        val cfg = DspConfig.forMode(MotorMode.ERM).copy(
            enableMacro = false,
            enableBassline = false,
            overloadEnterEvents = 3,
            overloadExitEvents = 1,
            overloadWindowMs = 1000L,
            minRecoveryGapMs = 40L
        )
        val engine = DspEngine(sr48k, cfg)
        val quiet = FloatArray(chunkSize)
        val kick = sineChunk(60f, 0.45f, sr48k, chunkSize)
        val snare = sineChunk(600f, 0.45f, sr48k, chunkSize)

        var t = 0L
        var lastEmit = -10_000L
        // Emit 3 rapid alternating hits to enter Focus Mode.
        repeat(3) { idx ->
            repeat(8) {
                engine.processChunk(quiet, t)
                t += 20L
            }
            val ev = engine.processChunk(if (idx % 2 == 0) kick else snare, t)
            if (ev != null) {
                if (lastEmit >= 0) {
                    assertTrue(
                        (t - lastEmit) >= cfg.minRecoveryGapMs,
                        "Expected physical recovery gap between events"
                    )
                }
                lastEmit = t
            }
            t += 20L
        }
        assertTrue(engine.overloadActive, "Expected Focus Mode after hitting overloadEnterEvents")

        // While overloaded, a fresh SNARE must be shed so the motor stays locked on kicks/drops.
        repeat(10) {
            engine.processChunk(quiet, t)
            t += 10L
        }
        val shedSnare = engine.processChunk(snare, t)
        assertEquals(null, shedSnare, "SNARE must be muted while Focus Mode is active")
    }

    println("\nSummary: $passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
