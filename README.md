# Vibra

Audio-to-Haptics Engine for Android — real-time and offline music-to-tactile DSP tuned for both **Linear Resonant Actuators (LRA)** and **Eccentric Rotating Mass (ERM)** spinner motors.

## Highlights
- **Monophonic Priority Arbitration:** `CUT_SILENCE (4) > DROP (3) > KICK (2) > BASSLINE (1) > SNARE (0)` with mode-aware lockout timers to eliminate multi-source stutter.
- **Hardware-Aware Driver:** ERM kick-start overdrive (`255` onset burst), trailing brake gap, and `125–140 ms` cooldown gating; crisp `OneShot` and optional API 30+/31+ primitives for LRA.
- **Dual Integration Modes:**
  - **Option A — Live System Audio:** Android `Visualizer` API (`RECORD_AUDIO` + `VIBRATE`), with a MediaProjection playback-capture fallback in the demo app when the device cannot initialize `Visualizer(0)`.
  - **Option B — Offline Pre-Analysis:** Zero-dependency `haptics.json` parser + pre-triggered `OfflineTimelinePlayer` (`50 ms` ERM / `10 ms` LRA negative latency).
- **Double-Precision DSP:** Stateful 4th-order Butterworth low-pass (`<= 110 Hz`) and cascaded bandpass (`180–1800 Hz`), numerically stable up to `96/192 kHz`.

## Repository Layout

| Path | Description |
| :--- | :--- |
| `android-kotlin/` | Reusable Android AAR library (`com.audiohaptics:audio-haptics:1.0.0`), Gradle `maven-publish` config, offline `build-aar.sh`, and JVM unit tests. |
| `android-demo/` | Sideloadable demo APK app (`com.audiohaptics.demo`) with ERM/LRA switcher, live DSP meters, embedded 120 BPM JSON demo loop, and manual pulse tester. |
| `audio_haptics_project.md` | Design document & project blueprint (`v0.4`). |

The demo's playback-capture fallback requires Android 10+ and explicit system consent. It can capture only audio from apps that allow playback capture; protected or excluded audio remains unavailable.

## Downloads (`v1.0.0` Release)
Grab the latest packaged artifacts from the [v1.0.0 GitHub Release](https://github.com/thenertifiedcerd/Vibra/releases/tag/v1.0.0):
- `audio-haptics-1.0.0.aar` (+ `-sources.jar`, `.pom`, `.sha256`)
- `audio-haptics-demo-1.0.0.apk` (+ `.sha256`, debug-signed for sideloading)

## Build Offline
```bash
# 1. Build reusable AAR library + sources JAR + POM
cd android-kotlin && ./build-aar.sh

# 2. Build signed demo APK consuming the AAR
cd ../android-demo && ./build-apk.sh
```
