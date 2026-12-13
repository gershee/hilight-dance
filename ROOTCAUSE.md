# Root Cause Analysis — HiLight Dance 1.0.19-dance.6 Field Bugs

**Target:** `com.hilight.studio` on Pixel 11 Pro (Android 17), branch `music-mode` (`50c84e3`, `1.0.19-dance.6`), Music Mode with **Always on (no time limit)** ON and **Stop after silence** OFF.

> **Honesty / Evidence Scope:** No device logcat or in-app *Copy debug log* output from the reporter's Pixel 11 Pro was available for this investigation. Accordingly, code-level defects and missing recovery paths are **CONFIRMED** from source inspection and JVM reproduction tests, while the exact Android 17 / Pixel 11 Pro HAL trigger that occurred on the phone during the car ride and 3-hour idle window remains **UNPROVEN-on-device**.

---

## Bug 1 — Bluetooth route change: ring stops reacting until Music Mode is toggled off/on

**Scenario:** Music Mode was running; later the phone connected to car Bluetooth, music played through the car, and the ring did not react. Toggling Music Mode off/on fixed it immediately.

**Overall Verdict:** **CONFIRMED** (missing route-change handling, missing projection-less input watchdog, and missing dead-`AudioRecord` restart in code); specific Android 17 audio-route trigger on device is **LIKELY / UNPROVEN-on-device**.

### Lead-by-lead evaluation

1. **No `AudioDeviceCallback` / audio route-change handling anywhere in the app — CONFIRMED**
   - `MusicService.kt` (`app/src/main/java/com/hilight/studio/MusicService.kt:206-216`) only calls `configureInputs(settings)` when `configuredSource != settings.source` or `configuredPreferPlayback != settings.preferPlaybackCapture`.
   - No `AudioManager.AudioDeviceCallback` or `AudioPlaybackCallback` is registered anywhere in the repository (`MusicService.kt` only queries `getSystemService(AudioManager::class.java)` at line 199 for `audio?.isMusicActive`).
   - When output routes from speaker/earpiece to car Bluetooth (A2DP / LE Audio), nothing triggers an input rebuild. Toggling Music Mode off/on destroys and recreates `MusicService`, building fresh capture objects bound to the active BT route.

2. **`visualizerSilent` only triggers recovery when `projection != null` — CONFIRMED**
   - `MusicService.kt:224-232`:
     ```kotlin
     val vis = phone as? VisualizerCapture
     val visualizerSilent = vis != null && audio?.isMusicActive == true &&
         frameStart - maxOf(vis.lastSignalMs, vis.startedMs) > VISUALIZER_SILENT_MS
     if (visualizerSilent && projection != null) {
         AppLog.i(TAG, "visualizer silent while media plays; switching to playback capture")
         visualizerFailed = true
         configuredSource = null
         continue
     }
     ```
   - When `projection == null` (the normal consent-free Phone Audio path using `Visualizer(0)`, or Both mode without screen-capture consent), `visualizerSilent` only sets a UI flag in `MusicLive` (`MusicService.kt:318`) and **never** rebuilds `Visualizer(0)`.

3. **`Visualizer(0)` on session 0 delivers no/flat data after output moves to A2DP/Bluetooth — LIKELY / UNPROVEN-on-device**
   - `MusicCapture.kt:208-275`: `VisualizerCapture.start()` opens `Visualizer(0)` on the global output mix once and leaves it attached indefinitely.
   - On Android devices, moving playback to Bluetooth A2DP (often a different HAL output thread or hardware/BT offload path) can leave an existing session-0 `Visualizer` stalled or returning zeros/flat frames while a freshly created `Visualizer(0)` after the BT route is active attaches to the new mix. Cannot be verified on hardware here without device logs (`UNPROVEN-on-device`).

4. **`PcmCapture.readLoop` exits permanently on `read() < 0` (e.g. `ERROR_DEAD_OBJECT` on route change) and is never restarted — CONFIRMED**
   - `MusicCapture.kt:98-102`:
     ```kotlin
     if (n < 0) {
         // ERROR_DEAD_OBJECT etc.: the input is gone; the service notices via lastSignalMs.
         AppLog.w(TAG, "$feed: read returned $n, stopping this input")
         break
     }
     ```
   - When `readLoop` breaks on `n < 0`, `running` remains `true` (`MusicCapture.kt:81`, cleared only in `stop()` at line 112), and `MusicService.kt` never checks whether the capture thread is alive.
   - `MusicService.kt:233-235` (`micBlocked`) and `MusicService.kt:247-249` (`playbackBlocked`) only set UI warning booleans in `MusicLive` (lines 319-320). Furthermore, `configureInputs` (`MusicService.kt:365-368`) checks `if (wantMic && mic == null)`, so even if `configureInputs` were called on a source change, a dead non-null `mic` would not be replaced.

5. **Stale `current` reference in `pickInput` for `MusicSource.BOTH` — CONFIRMED (contributing code defect)**
   - `MusicService.kt:242, 408-433`: `pickInput(settings.source, current)` passes the previous `current` capture reference across `configureInputs()` calls. When `configureInputs()` stops `phone` and creates a new instance (`MusicService.kt:369-370`), `current` is not cleared, so `cur === m` is `false` and `other` resolves to `m` (or `cur` stays pointing to the stopped `phone` object if `otherWins` is false).

6. **`MusicAnalyzer` auto-gain / silence state stuck after long silence — REJECTED**
   - `MusicAnalyzer.java:482-517`: During silence, `peaks[b]` decays to `MIN_PEAK = 0.08` (line 489) and `floors[b]` decays toward `0.0` (line 493). As soon as non-silent audio arrives, `contrast = (e - floors[b]) / Math.max(1e-6, peaks[b] - floors[b])` responds immediately. `clockMs` is a `double` (line 196), which has 53 bits of significand precision and does not lose sub-millisecond resolution over hours/days.

---

## Bug 2 — Ring lit static/frozen rainbow after ~3 hours of silence

**Scenario:** ~3 hours after playback stopped, nothing was playing, yet the ring was lit **rainbow, frozen/static**. Toggling Music Mode off/on turned it off. Expected: dark when silent (at 5 fps idle pacing).

**Overall Verdict:** **CONFIRMED** (two distinct code paths produce a non-black static rainbow frame indefinitely during silence; reproduced in JVM tests); which specific trigger occurred on the reporter's phone is **LIKELY / UNPROVEN-on-device**.

### Ranked Causes

#### Rank 1 (CONFIRMED in code / LIKELY primary): Frozen `MusicAnalyzer` snapshot when callbacks/PCM stop arriving
- `MusicAnalyzer.java:12, 357-374`: `MusicAnalyzer` is purely push-driven ("time advances solely from the analysis step size rather than the wall clock"). `snapshot()` (lines 357-374) simply returns the last computed `levels[]`, `loudness`, and `silent` flag.
- If the active input stops invoking `pushVisualizerFft` (e.g., `Visualizer(0)` suspends callbacks when the audio HAL idles or after BT disconnects) or `PcmCapture.readLoop` exits on `read() < 0` mid-audio, `MusicAnalyzer` receives **zero** further frames.
- Because no silent frames are pushed, `silent` remains `false` and `levels[]` stay frozen at their last non-zero values forever.
- Meanwhile, `MusicMedia.kt:46, 55` clears `track.palette = null` when playback stops/pauses or sessions disappear. In `MusicStyles.java:453-462` + `AlbumPalette.java:200-202`, `COLOR_PALETTE` with `null` palette falls back to rainbow (`Renderer.hsv(frac * 360.0, 1.0f, 1.0f)`), and `COLOR_RAINBOW` is already rainbow.
- For `SPECTRUM` (the default style, `MusicStyles.java:357-364`), `snap.silent == false` with frozen `levels[]` produces the exact same static rainbow frame on every tick of `MusicService.runLoop()`.
- Because `MusicService` keeps pushing that non-black frame at 30 fps (`MusicService.kt:270`, `musicFramePeriodMs(isSilent = false, frame)` at `Music.kt:375`), `Engine.isMusicStreamFresh()` (`Engine.java:642-649`) stays `true`, `Engine.MUSIC_STALE_MS` (750 ms, `Engine.java:70`) never fires, and `MusicService`'s 5 fps idle pacing never engages.
- Toggling Music Mode off/on transitions `Engine` out of `mode: "music"` (`Engine.java:278-280, 323-328`), driving `blankAndRelease` and turning the ring off.

#### Rank 2 (CONFIRMED in code / LIKELY contributing or alternative): `Visualizer` `SCALING_MODE_NORMALIZED` + DC/Nyquist in `magRms` + AGC floor cap saturating idle noise
- `MusicCapture.kt:245-257, 284-309`: After 1.5 s of quiet callbacks while `isMusicActive == true`, `VisualizerCapture` permanently switches from `SCALING_MODE_AS_PLAYED` to `SCALING_MODE_NORMALIZED` (and never switches back). In `NORMALIZED` mode, Android scales even tiny idle noise/dither/quantisation up toward full byte range `[-128, 127]`.
- Two amplifying bugs in `MusicAnalyzer.java`:
  1. **DC and Nyquist bins included in `magRms` (`MusicAnalyzer.java:346-351`):** `VisualizerCapture` explicitly skips DC/Nyquist at `MusicCapture.kt:236` ("an idle mix can carry a DC offset"), yet `MusicAnalyzer.pushVisualizerFft` sums `k = 0 .. bins - 1`, including `visualizerMags[0]` (DC) and `visualizerMags[half]` (Nyquist). A DC-only idle mix with `|fft[0]| >= 28` gives `magRms >= 0.0006` (`VISUALIZER_SILENCE_RMS`, `MusicAnalyzer.java:34`), keeping `snap.silent = false` indefinitely.
  2. **AGC floor cap saturates steady idle noise (`MusicAnalyzer.java:499-512`):** For any steady low-level noise with compressed magnitude `e > MIN_PEAK (0.08)`, `peaks[b]` settles to `e`, `floors[b]` rises until clamped at `floorCap = 0.80 * peaks[b]`, and `contrast = (e - 0.80 * e) / (0.20 * e) = 1.0`, driving every band `levels[b]` to static `1.0` (full-ring static rainbow in `SPECTRUM`).
- Additionally, `MusicService.kt` had no `!audio.isMusicActive` silence gate for phone inputs: even when Android reported nothing was playing for hours, phone capture continued treating Visualizer noise as live music.

#### Rank 3 (CONFIRMED explanatory factor): Rainbow palette fallback when track stops
- `MusicMedia.kt:46, 55`, `AlbumPalette.java:200-202`: When playback pauses or ends, `MusicTrackState` sets `palette = null`, so `COLOR_PALETTE` (Album Art mode) falls back to rainbow. This explains why the stuck light is **rainbow** even if the user selected Album Art colours, though it requires Rank 1 or Rank 2 to stay lit instead of fading to black.

#### Rank 4 (UNPROVEN-on-device): Pixel 11 Pro hardware latch across `transientDarkAndRelease`
- `Engine.java:574-589`, `LightsBackend.java:392-407`: While `MusicService` keeps sending all-black frames at 5 fps (`Music.kt:374-378`), `isMusicStreamFresh` stays `true`, so `Engine` uses single-pass `transientDarkAndRelease` (`closeTransientDarkSession`) rather than the three-pass `blankAndRelease` cycle. If the ring had already faded to black and then latched on a hardware transition, that would be a separate hardware issue (`UNPROVEN-on-device`), but the reporter's observation of a **rainbow** ring (not a leftover single beat/dim colour) matches Ranks 1–3 directly.

#### Rejected lead: Style floor brightness during silence
- **REJECTED** (`MusicStyles.java:257-265, 357-447`):
  - `renderSpectrum` (line 361): `brightness = snap.silent ? 0.0 : clamp01Safe(snap.level(b))` -> `0` on silence.
  - `renderPulse` (lines 367-368): `bassGlow = snap.silent ? 0.0 : ...`; `pulseEnv` decays with `TAU = 180 ms` to `0.0` below `ENV_FLOOR = 1e-4`.
  - `renderBurst` (lines 374-384): expires after `BURST_EXPIRE_MS = 1200 ms` -> `BLACK`.
  - `renderChase` (lines 257-262, 399-411): `activeEnv` decays with `TAU = 180 ms` to `0.0` below `ENV_FLOOR = 1e-4` when `snap.silent == true`.
  - `renderRipple` (lines 413-446): `baseBright = snap.silent ? 0.0 : ...`; waves expire after `RIPPLE_EXPIRE_MS = 1400 ms`.
  - Verified by `MusicStylesTest.allStylesDecayToBlackAfterTwoSecondsOfSilence` (for `COLOR_RAINBOW`) and extended in `dance.7` across all styles × all color modes.
