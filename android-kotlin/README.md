# Audio-to-Haptics Engine — Android AAR Library

Reusable Android Archive (`.aar`) implementation of the Audio-to-Haptics DSP engine (`v0.4` blueprint), supporting both **Linear Resonant Actuators (LRA)** and **Eccentric Rotating Mass (ERM)** spinner motors (`minSdk = 26`, `minCompileSdk = 33`, `compileSdk = 36`).

## Coordinates & Built Artifacts

| Coordinate / File | Value |
| :--- | :--- |
| Maven Coordinates | `com.audiohaptics:audio-haptics:1.0.1` |
| AAR Archive | `build/outputs/aar/audio-haptics-1.0.1.aar` |
| Sources JAR | `build/outputs/aar/audio-haptics-1.0.1-sources.jar` |
| Maven POM | `build/outputs/aar/audio-haptics-1.0.1.pom` |
| SHA-256 Checksum | `build/outputs/aar/audio-haptics-1.0.1.aar.sha256` |

## Packaging Contents
- `classes.jar` — Compiled `com.audiohaptics` bytecode (`jvmTarget = 17`, includes `META-INF/audio-haptics.kotlin_module`, excludes tests).
- `AndroidManifest.xml` — Declares `VIBRATE`, `RECORD_AUDIO`, and `MODIFY_AUDIO_SETTINGS` permissions with `package="com.audiohaptics"`.
- `proguard.txt` — Consumer R8/ProGuard keep rules (copied from `consumer-rules.pro`).
- `R.txt` — Empty resource table (zero-resource library).
- `META-INF/com/android/build/gradle/aar-metadata.properties` — AGP compatibility metadata (`minCompileSdk=33`).

## Rebuilding the AAR

### Offline (no Maven / network required)
```bash
./build-aar.sh
```
Uses the local Android SDK (`android-36/android.jar`), Kotlin `1.9.22` compiler, and `jar`/`python3` to regenerate the `.aar`, `-sources.jar`, `.pom`, and `.sha256` in `build/outputs/aar/`.

### Via Gradle (Android Studio / online)
```bash
# Build release AAR
gradle assembleRelease

# Publish to ~/.m2/repository for local app testing
gradle publishToMavenLocal
```
Edit `GROUP_ID`, `ARTIFACT_ID`, and `VERSION_NAME` in `gradle.properties` before cutting a new release.

## Consuming the AAR in an Android App

### Option 1: Drop-in local `.aar`
Copy `audio-haptics-1.0.1.aar` into your app's `app/libs/` folder and add:
```kotlin
dependencies {
    implementation(files("libs/audio-haptics-1.0.1.aar"))
    // Required when consuming a raw .aar without POM metadata:
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.22")
}
```

### Option 2: `mavenLocal()`
In `settings.gradle.kts`, enable `mavenLocal()`, then add:
```kotlin
dependencies {
    implementation("com.audiohaptics:audio-haptics:1.0.1")
}
```

## Module Files

| File | Responsibility |
| :--- | :--- |
| `DspEngine.kt` | Double-precision stateful `BiquadFilter` (4th-order Butterworth low-pass `<= 110 Hz`, bandpass `180–1800 Hz`), full-band macro envelope, adaptive onset detection, and Monophonic Priority Arbiter (`CUT_SILENCE > DROP > KICK > BASSLINE > SNARE`). |
| `HapticDriver.kt` | Hardware-aware `VibrationEffect` wrapper with `USAGE_MEDIA` routing, ERM kick-start overdrive (`255` burst), trailing brake gap, ERM cooldown gating (`125–140 ms`), optional LRA primitives (API 30+/31+), and testable `HapticBackend`. |
| `AudioCapture.kt` | Option A (`LiveVisualizerCapture` via Android `Visualizer` API or supplied PCM16 samples) and Option B (`HapticTimelineParser` + pre-triggered `OfflineTimelinePlayer` for `haptics.json` + Media3 `ExoPlayer`). |
| `consumer-rules.pro` | R8/ProGuard keep rules automatically merged into consuming apps. |
| `proguard-rules.pro` | Library-level ProGuard rules referenced by `build.gradle.kts`. |
| `gradle.properties` | AndroidX defaults and Maven publishing coordinates. |
| `build.gradle.kts` | Android Library + `maven-publish` build configuration. |
| `build-aar.sh` | Offline reproducible AAR + sources + POM + SHA-256 packager. |
| `AndroidManifest.xml` | Declares `VIBRATE` and `RECORD_AUDIO` permissions. |
| `test/HapticsEngineTest.kt` | Self-contained JVM test suite covering filters, DSP detection, priority arbitration, ERM/LRA driver behavior, JSON parsing, and offline sync. |

## Usage

### Permissions
- `RECORD_AUDIO` must be requested at runtime before calling `LiveVisualizerCapture.start()`.
- If an alternate source supplies signed PCM16, call `startFromPcm(sampleRateHz)` and pass samples to `processPcm16()`. The demo uses this path for its Android 10+ MediaProjection fallback; applications must implement their own consent and foreground-service flow.
- Playback capture requires user consent and cannot capture audio from apps that disallow capture or mark audio as protected.
- **Offline-only apps** (using only `OfflineTimelinePlayer` + `HapticDriver`) do not need `RECORD_AUDIO` and can strip the merged permission from the app manifest:
  ```xml
  <uses-permission
      android:name="android.permission.RECORD_AUDIO"
      tools:node="remove" />
  ```

### Option A: Live System Audio (`Visualizer` API)
```kotlin
val driver = HapticDriver(context, mode = MotorMode.ERM) // or MotorMode.LRA
val capture = LiveVisualizerCapture(
    driver = driver,
    audioSessionId = 0, // global output mix
    onError = { err -> Log.e("Haptics", "Visualizer error", err) }
)
capture.start()
// On lifecycle exit:
capture.release()
```

If a device's global Visualizer effect is unavailable, the bundled demo asks for MediaProjection consent and supplies captured PCM16 samples to the same DSP engine. This fallback is demo-app integration, not an automatic fallback inside the AAR.

### Option B: Offline Pre-Analysis (`haptics.json` + Media3 `ExoPlayer`)
```kotlin
val driver = HapticDriver(context, mode = MotorMode.ERM)
val timeline = HapticTimelineParser.parseJson(jsonString)
val sync = OfflineTimelinePlayer(
    timeline = timeline,
    driver = driver,
    // Defaults: 50 ms for ERM (40–60 ms negative latency), 10 ms for LRA
    positionProvider = { exoPlayer.currentPosition },
    isPlayingProvider = { exoPlayer.isPlaying }
)
sync.start()
// On Player.Listener.onPositionDiscontinuity:
sync.seekTo(exoPlayer.currentPosition)
// On lifecycle exit:
sync.release()
```

### Notes on ERM Active Braking
Android's public `VibrationEffect` API does not expose negative polarity voltage control to apps. `HapticDriver` sends a trailing zero-amplitude step after ERM pulses and immediately calls `vibrator.cancel()` on `CUT_SILENCE`; HALs with active braking decelerate the eccentric weight automatically on zero-step/cancel.
