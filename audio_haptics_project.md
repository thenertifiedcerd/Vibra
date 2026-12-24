# Audio-to-Haptics Engine: Design Document & Project Blueprint

## 1. Project Overview
This project outlines a real-time and offline digital signal processing (DSP) engine that converts music playback into synchronized tactile feedback. It is specifically tuned to handle both modern **Linear Resonant Actuators (LRAs)** and older **Eccentric Rotating Mass (ERM)** "spinner" motors by focusing on high-impact, low-frequency musical elements rather than trying to reproduce the full audio spectrum.

### Core Objectives
* **Lossless Hi-Fi Ingestion:** Preserve original sample rates and bit-depth precision across `.flac`, `.m4a`, `.alac`, `.aac`, `.opus`, `.ogg`, and `.wav` via `ffprobe` + streaming `ffmpeg` pipes (no downsampling or temp WAV files).
* **Low Latency:** Keep audio-to-haptic desync under 15–20 ms (or compensate via pre-triggering/audio buffering on mobile).
* **Hardware-Aware Mapping:** Abstract the DSP output into distinct haptic events (`CUT_SILENCE`, `DROP`, `KICK`, `BASSLINE`, `SNARE`) so the hardware driver can tailor pulses for either crisp LRAs or high-inertia ERMs.
* **Monophonic Focus (No Multi-Source Confusion):** Enforce a strict priority hierarchy and lockout timer so overlapping basslines, kicks, and snares never make the motor stutter.

---

## 2. Hardware Considerations: LRA vs. ERM

| Feature | LRA (Linear Resonant Actuator) | ERM (Eccentric Rotating Mass) |
| :--- | :--- | :--- |
| **Mechanism** | Voice coil + magnet + spring oscillating on one axis | DC motor spinning an off-balance weight |
| **Response Time** | Fast (~5–15 ms) | Slow spin-up (40–100 ms) and coast-down |
| **Frequency/Amplitude** | Independent (locked to resonant frequency) | Coupled (higher voltage = faster & stronger) |
| **Ideal Use Case** | Sharp taps, crisp kicks, textured swells | Heavy bass thumps, macro drops, 808 decays |

### ERM Compensation Techniques
When targeting older spinner motors, the driver layer applies:
1. **Overdrive (Kick-starting):** Blast 100% voltage for 15–30 ms on transient onset to overcome static friction and inertia.
2. **Active Braking:** Briefly reverse polarity or short motor terminals after a pulse to stop the weight from coasting into the next beat.
3. **Cooldown Gating:** Enforce a 125–140 ms dead zone after a major hit so rapid notes don't blur into a continuous hum.

---

## 3. Musical Element Hierarchy & Monophonic Arbitration

Because human skin is most sensitive to vibrations between **50 Hz and 300 Hz**—and a phone motor can physically only perform **one** action at a time—incoming audio is filtered and arbitrated using a winner-takes-all priority lock:

| Priority | Event Type | Band / Source | Arbitration Lockout | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| **4 (Highest)** | `CUT_SILENCE` | Full-band macro drop-off | 80 ms | Kills motor dead on sudden silence for contrast |
| **3** | `DROP` | Full-band macro surge | 140 ms (ERM) / 90 ms (LRA) | Big rhythmic impacts & chorus entries |
| **2** | `KICK` | Low-pass ($\le 110\text{ Hz}$) transient | 95 ms (ERM) / 55 ms (LRA) | Core rhythmic anchor; ducks bassline & snare |
| **1** | `BASSLINE` | Low-pass ($\le 110\text{ Hz}$) sustain | 20 ms | Smooth rumble on LRAs (muted during kicks) |
| **0 (Lowest)** | `SNARE` | Bandpass ($180\text{–}1800\text{ Hz}$) | 20 ms | Secondary backbeat *tick* (strictly gated) |

* **Skipped Elements:** Hi-hats, shakers, rapid drum rolls, busy melodic leads, and vocals.
* **Why Arbitration Matters:** Prevents competing basslines or overlapping kick/sub combinations from fighting for the actuator and causing stuttering or double-triggers.

---

## 4. DSP & Ingestion Pipeline

```text
[Lossless / Compressed Audio File]
       │
       ▼
[ffprobe] ──► Native Sample Rate (e.g., 44.1 / 48 / 96 kHz)
       │
       ▼
[ffmpeg stream (f32le, mono, pipe:1)]
       │
       ├──► [Low-Pass: 110 Hz]        ──► [RMS + Moving Avg] ──► KICK / BASSLINE
       ├──► [Bandpass: 180Hz–1.8kHz]  ──► [RMS + Moving Avg] ──► SNARE
       └──► [Full-Band Slow Window]   ──► [Macro Envelope]   ──► DROP / CUT_SILENCE
                                                │
                                                ▼
                               [Monophonic Priority Arbiter]
                               (Winner-Takes-All + Lockout)
                                                │
                                                ▼
                               [JSON Export / Matplotlib Plot / Hardware Driver]
```

---

## 5. Project Structure

```text
audio-haptics-engine/
├── audio_haptics_project.md   # Design doc, Python & Kotlin architecture blueprint
├── haptic_analyzer.py         # Hi-fi FFmpeg streamer, DSP engine, Priority Arbiter & Plotter
└── android-kotlin/            # Mobile port (Kotlin)
    ├── AudioCapture.kt        # Visualizer API (live) or ExoPlayer sync (offline JSON)
    ├── DspEngine.kt           # Biquad filters + Monophonic Priority Arbiter
    └── HapticDriver.kt        # VibrationEffect wrapper for ERM vs. LRA
```

---

## 6. CLI Usage (`haptic_analyzer.py`)

```bash
# Dependencies
pip install numpy scipy matplotlib

# Analyze any lossless/compressed track in ERM (spinner) mode and plot the whole song
python haptic_analyzer.py track.flac --mode erm --plot

# Analyze in LRA mode, save JSON haptic timeline, and save the plot image
python haptic_analyzer.py track.m4a --mode lra -o haptics.json --plot-file haptics.png

# Strictly bass kicks & basslines (no snares, no macro drops)
python haptic_analyzer.py track.opus --no-snare --no-macro --plot
```

---

## 7. Android / Kotlin Implementation Guide

On Android, the Python `AudioHapticsEngine` ports directly to lightweight Kotlin classes with near-zero CPU overhead. Two integration modes are supported:

### Option A: Live System Audio (`Visualizer` API)
Works with any music app (Spotify, YouTube Music, local players) without root.
* Attach `android.media.audiofx.Visualizer(0)` to the global output mix.
* Requires `RECORD_AUDIO` and `VIBRATE` permissions in `AndroidManifest.xml`.
* Incoming bytes are unsigned 8-bit PCM (`0..255`); normalize via `((b.toInt() and 0xFF) - 128) / 128f`.

### Option B: Offline Pre-Analysis (`haptics.json` + `Media3 / ExoPlayer`)
Best for **hi-fi audio** (zero resampling) and **ERM spinner motors**:
* Generate `haptics.json` using `haptic_analyzer.py`.
* Play the track normally in `ExoPlayer` and schedule each event **40–60 ms early** (negative latency) so an ERM's spinning weight reaches peak wobble right as the beat hits the listener's ears.

### Core Kotlin Reference

#### 1. `DspEngine.kt` (Stateful Biquad + Monophonic Arbiter)
```kotlin
import kotlin.math.*

enum class HapticType(val priority: Int) {
    CUT_SILENCE(4),
    DROP(3),
    KICK(2),
    BASSLINE(1),
    SNARE(0)
}

data class HapticEvent(
    val type: HapticType,
    val amplitude: Int,
    val durationMs: Long
)

class BiquadFilter(
    private val b0: Float, private val b1: Float, private val b2: Float,
    private val a1: Float, private val a2: Float
) {
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x
        y2 = y1; y1 = y
        return y
    }

    companion object {
        fun lowPass(sampleRate: Float, cutoffHz: Float, q: Float = 0.707f): BiquadFilter {
            val w0 = (2.0 * PI * cutoffHz / sampleRate).toFloat()
            val alpha = sin(w0) / (2f * q)
            val cosW0 = cos(w0)
            val a0 = 1f + alpha
            return BiquadFilter(
                b0 = ((1f - cosW0) / 2f) / a0,
                b1 = (1f - cosW0) / a0,
                b2 = ((1f - cosW0) / 2f) / a0,
                a1 = (-2f * cosW0) / a0,
                a2 = (1f - alpha) / a0
            )
        }
    }
}

class DspEngine(sampleRate: Float, private val isErm: Boolean = true) {
    private val bassFilter = BiquadFilter.lowPass(sampleRate, 110f)
    private val bassHistory = ArrayDeque<Float>(40)
    private var lastKickMs = -1000L
    private var lockUntilMs = -1000L
    private var currentOwner: HapticType? = null

    fun processChunk(samples: FloatArray, nowMs: Long): HapticEvent? {
        var sumSq = 0f
        for (s in samples) {
            val f = bassFilter.process(s)
            sumSq += f * f
        }
        val rms = sqrt(sumSq / samples.size)
        if (bassHistory.size >= 40) bassHistory.removeFirst()
        bassHistory.addLast(rms)
        val avg = bassHistory.sum() / bassHistory.size

        val kickFloor = if (isErm) 0.05f else 0.035f
        val kickRatio = if (isErm) 1.38f else 1.30f
        val kickCooldown = if (isErm) 125L else 50L

        val candidate = if (rms > kickFloor && rms > avg * kickRatio && (nowMs - lastKickMs) >= kickCooldown) {
            lastKickMs = nowMs
            val intensity = (rms / 0.35f).coerceIn(0f, 1f)
            HapticEvent(
                type = HapticType.KICK,
                amplitude = max(1, (intensity * 255).toInt()),
                durationMs = if (isErm) 48L else 28L
            )
        } else null

        candidate ?: return null

        val ownerPrio = currentOwner?.priority ?: -1
        if (nowMs < lockUntilMs && candidate.type.priority <= ownerPrio) return null

        currentOwner = candidate.type
        lockUntilMs = nowMs + when (candidate.type) {
            HapticType.DROP -> if (isErm) 140L else 90L
            HapticType.KICK -> if (isErm) 95L else 55L
            HapticType.CUT_SILENCE -> 80L
            else -> 20L
        }
        return candidate
    }
}
```

#### 2. `HapticDriver.kt` (`VibrationEffect` Wrapper)
```kotlin
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

class HapticDriver(context: Context) {
    private val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

    fun trigger(event: HapticEvent) {
        if (event.type == HapticType.CUT_SILENCE || event.amplitude <= 0) {
            vibrator.cancel()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(event.durationMs, event.amplitude))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(event.durationMs)
        }
    }
}
```

---

## 8. Changelog
* **v0.4 (Current):**
  * Added **Android / Kotlin Implementation Guide** (`DspEngine.kt` with stateful `BiquadFilter` + monophonic arbiter, `HapticDriver.kt` using `VibrationEffect`, and `Visualizer` vs. `ExoPlayer` integration notes).
* **v0.3:**
  * Added **Monophonic Priority Arbitration** (`CUT_SILENCE > DROP > KICK > BASSLINE > SNARE`) with mode-aware lockout timers to eliminate multi-source/competing-bassline stutter.
  * Added **Whole-Song Matplotlib Timeline Visualizer** (`--plot` / `--plot-file`) showing color-coded stems across the full track.
* **v0.2:**
  * Replaced WAV-only loader with native hi-fi **`ffprobe` + streaming `ffmpeg` pipe** (`f32le` mono at original sample rate) to support `.flac`, `.m4a`, `.alac`, `.aac`, `.opus`, `.ogg`, and `.mp3` without temp files.
* **v0.1:**
  * Initial `AudioHapticsEngine` prototype with stateful Butterworth filters (`sosfilt`), adaptive moving-average onset detection, snare/clap band, macro drop/silence tracking, and ERM/LRA profiles.