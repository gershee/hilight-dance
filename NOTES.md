# HiLight Dance — Music Mode fork of HiLight Studio

Fork of DhananjayBhosale/hilight-studio (MIT) at upstream `d9cf449` (1.0.19-rc.1).
Branch `music-mode`. Version `1.0.19-dance.10` (versionCode 31). App label "HiLight Dance".
All Music Mode code is new and written for this fork; nothing was copied from the GPL-3.0
projects (HilightLink, hilight-plus).

## What was built

Music Mode drives the Pixel 11 Pro back ring (8 RGB LEDs) from audio:

- **Sources**: Mic (room audio, `AudioRecord`, UNPROCESSED source when the device offers it),
  Phone audio (`Visualizer` on session 0 first; `AudioPlaybackCapture` via MediaProjection
  consent when the Visualizer delivers nothing while media plays, or when the user prefers it),
  Both (follows whichever is louder after auto-gain, 1 s hysteresis; a silent input always
  yields). The live source is shown on the Music tab and the tile subtitle.
- **DSP** (`core/MusicAnalyzer.java`, pure Java): Hann + radix-2 FFT (1024/512 hop @ 44.1 kHz),
  8 log-spaced bands 40 Hz–12 kHz, log compression, per-band auto-gain against a 4 s decaying
  peak (with a floor so hiss is not amplified), Sensitivity (gain) and Smoothing (asymmetric
  attack/release), silence gate, onset detection = half-wave spectral flux on 40–180 Hz against
  an adaptive mean + 1.5·σ threshold over ~1 s with a 250 ms refractory, tempo = median of the
  last 8 inter-onset intervals.
- **Styles** (`core/MusicStyles.java`): Spectrum (one LED per band, rainbow or one colour),
  Pulse (whole ring flash + decay, bass glow), Burst (outward burst from a rotating origin),
  Chase (comet at tempo, one lap per two beats, jumps on beats), Ripple (each beat spawns a
  fading wave, additive, Chroma-style). Rainbow vs single colour for all.
- **Colour source** (1.0.19-dance.2; Music tab → Colours): Rainbow / Single colour / Album art,
  applies to every style above. Album art = Hue-Sync-style: the cover palette is a circular
  gradient whose phase advances with audio energy (about 0.02 cycles/s in quiet to 0.47
  cycles/s at full energy), so the colours travel around the ring faster as the music gets
  louder. A palette change cross-fades over 1.2 s. With no palette (nothing playing, no or
  grey/black/white art, notification access missing) it falls back to a drifting rainbow.
  Palette: `core/AlbumPalette.java` (own code, no androidx.palette): 48x48 reduction, pixels with
  alpha>=128, S>=0.25, V>=0.2, 12 hue bins weighted by S·V, up to 4 bins at least 60° apart and
  at least 8 % of the strongest, circular-mean hue, boosted to S>=0.75, V=1 for the LEDs; one-
  or two-hue covers are topped up to 3 colours with ±28° neighbours so something still moves.
  Track source: `MusicMedia.kt` watches `MediaSessionManager.getActiveSessions` using the
  existing `NotificationTrigger` listener component, so it needs the notification-access switch
  the app already asks for (no new permission). Only while a music session runs; reads the
  track tags (identity only) and the cover bitmap (or a local `content:`/`file:` art URI, never
  the network); nothing is stored. Picks the session that is playing; paused/none → rainbow.
- **Shuffle** (Music tab → Shuffle styles): `core/MusicShuffle.java`. Switches style on (1) track
  change (MediaSession track key changes; art arriving late for the same track is not a change),
  (2) a sustained energy surge or drop = phrase boundary: fast EMA (1.5 s) vs slow EMA (12 s) of
  mean band level, surge when fast > 1.35·slow + 0.04, drop when fast < 0.65·slow − 0.04, held
  for 1.5 s, 6 s warm-up, 4 s re-arm lockout, silence ignored. Shuffle bag: every style once per
  cycle in random order, never the same style twice in a row (also across the refill), minimum
  dwell (default 8 s, 4–60 s in the UI); an event inside the dwell is held and fires the moment
  it elapses. Bag is user-selectable (never empty); default bag is Spectrum, Chase, Ripple —
  Pulse and Burst (the flashing ones) must be ticked on purpose, and the photosensitivity note
  shows whenever the bag can reach them. Shuffle off → the chosen style, shuffle state reset.
- **Transport**: frames are computed in the app (which holds RECORD_AUDIO) and pushed at
  ≤30 Hz (33 ms). Shizuku: new one-way binder call `pushMusicFrame(int[])`. adb/root helper:
  new token-authenticated loopback socket (127.0.0.1, ephemeral port, random 128-bit token
  published in the helper status file inside the app's private external dir).
- **Renderer side** (`Engine.java`): ambient `{"mode":"music"}` shows the latest streamed
  frame through the existing SafetyGuard + dim + a brightness cap from the document. A stream
  with no frame for 750 ms is "dead": dark + full three-pass black cleanup. Short dark troughs
  in a live stream release the session the same way upstream pulse/blink troughs do. Leaving
  music without a new arm closes the window so the normal look cannot inherit it.
- **Quick Settings tile** "Music" (separate from the upstream HiLight tile).
- **Safety (updated in 1.0.19-dance.5 / 1.0.19-dance.6)**: new installs default to **Long music session (60 min)**
  under the 90 % duty guard with sustained-light taper. An explicit **Always on (no time limit)**
  opt-in (single confirmation warning) removes the timer while capping brightness at 40 %
  (user-adjustable down to 10 %, floor 5 % enforced by `Engine.java`) and keeping duty/stale-frame
  guards and a `PowerManager` thermal guard (`THERMAL_STATUS_MODERATE` -> dims to 50 % of cap;
  `THERMAL_STATUS_SEVERE`+ -> stops Music Mode with a clear notification). In 1.0.19-dance.6,
  **Stop after silence** is a toggle (`silenceStop`, default on, old prefs without the key → on)
  shown right under Always-on; turning it off hides the timeout slider and keeps the session running
  through quiet songs and pauses while the ring settles to black, and it defaults to off the first
  time Always-on is enabled (unless explicitly set by the user). Once silent and dark, the service
  loop drops to 5 fps (200 ms, well under `Engine.MUSIC_STALE_MS`) until audio returns.
- **Shizuku disconnect resilience & diagnostics (1.0.19-dance.5)**: every Shizuku/binder call is
  guarded against `DeadObjectException` / `RemoteException` / `IllegalStateException` / `SecurityException`;
  manager binder death releases LEDs off the main thread, cleanly stops active Music Mode, and
  degrades UI to "Shizuku stopped — tap to reconnect". `MusicService` and `ForegroundWatcher` guard
  service callbacks and `onTimeout`. **Setup → Testing and diagnostics → Copy debug log** copies
  the last 300 lines of `AppLog` (music, thermal, and Shizuku events; no personal data).
- **Audio route & silence-freeze recovery (1.0.19-dance.7 / 1.0.19-dance.8 / 1.0.19-dance.9, see `ROOTCAUSE.md`)**:
  - `MusicService` registers an `AudioDeviceCallback` (filtered to real user output sinks: speaker, wired, BT A2DP/LE/SCO, USB, HDMI, dock; ignoring `TYPE_REMOTE_SUBMIX`, `TYPE_TELEPHONY`, `TYPE_BUS`) with a 1 s debounce and 3 s minimum interval between route rebuilds, plus an `AudioPlaybackCallback` + `getActivePlaybackConfigurations()` / `getAudioDevicesForAttributes(USAGE_MEDIA)` diagnostics.
  - `PcmCapture` tracks `readFailed` / `isAlive` and `lastDataMs`; dead `AudioRecord` read threads (`read < 0` / `ERROR_DEAD_OBJECT`) are restarted automatically.
  - Stale captures (no callbacks/PCM for > 1.5 s) decay to silence via `MusicAnalyzer.pushSilence`; `VisualizerCapture` ignores 1-LSB noise below `VISUALIZER_SILENCE_RMS`; phone audio is gated to silence only when both `isMusicActive` and active `USAGE_MEDIA`/`GAME`/`UNKNOWN` playback configurations are inactive for >= 3 s (calling `analyzer.reset()` at most once per silence period).
  - Deaf-visualizer escalation: if `isMusicActive` is true with an active `USAGE_MEDIA` playback configuration and `Visualizer(0)` stays truly ~0 RMS (`<= 0.00005`) for > 8 s after 2 rebuilds, `MusicService` escalates to `AudioPlaybackCapture` (if `MediaProjection` is held), automatic `MIC` fallback only when `source == BOTH` and `RECORD_AUDIO` is granted (keeping `VisualizerCapture` running alongside and closing/releasing the mic + dropping `FOREGROUND_SERVICE_TYPE_MICROPHONE` within 3 s of media stopping, on Visualizer recovery, on route change, on session stop, or at a 30-min cap), or a capture-consent notification (`music_capture`). `source == PHONE` never opens the microphone (guarded at `PcmCapture.createMicAudioRecord`), and `MusicService` drops to `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` (or `MEDIA_PROJECTION`) whenever the mic is closed. Android's `Visualizer` API itself requires the `RECORD_AUDIO` permission to read the global output mix, even though it does not open the microphone. All thermal, 0.4 brightness cap, privacy, and Shizuku guards remain active.
- **Privacy rule gate**: every state document carries `selfPackage`; the renderer drops this
  app's own mic/camera app-op activity before privacy rules see it, so Music Mode never trips
  a "microphone in use" rule.

## File map

Core (shared by app, Shizuku service and adb/root helper):
- `core/src/com/hilight/core/MusicAnalyzer.java` — NEW, DSP
- `core/src/com/hilight/core/MusicStyles.java` — NEW, frame styles (dance.2: colour modes,
  `setPalette`, cross-fade)
- `core/src/com/hilight/core/AlbumPalette.java` — NEW (dance.2), palette extraction + gradient
- `core/src/com/hilight/core/MusicShuffle.java` — NEW (dance.2), style shuffle
- `core/src/com/hilight/core/MusicFrameServer.java` — NEW, loopback server + client codec
- `core/src/com/hilight/core/Engine.java` — music frame path, long-session guard, window close
  on leaving music, privacy self-filter, status fields (`musicFramesReceived`,
  `musicFrameAgeMs`, `musicLongSession`)
- `core/src/com/hilight/core/AdbHelper.java` — starts the music socket, publishes
  `musicPort`/`musicToken`/`musicStreamFrames` in helper_status.json, stops it on shutdown
- `core/src/com/hilight/core/Renderer.java` — `music` mode renders nothing on its own

App:
- `app/src/main/aidl/.../IHiLightService.aidl` — `oneway void pushMusicFrame(in int[]) = 5`
- `HiLightUserService.java` — implements it
- `Music.kt` — NEW: settings, enums, limits, live state
- `MusicCapture.kt` — NEW: mic / playback-capture (`PcmCapture`) and `VisualizerCapture`
- `MusicService.kt` — NEW: FGS (specialUse|microphone|mediaProjection), 30 fps loop, stop rules, logging
  (dance.2: starts `MusicMedia`, runs shuffle, feeds the palette to the styles)
- `MusicMedia.kt` — NEW (dance.2): MediaSession watcher + `MusicTrackState` / `MusicTrackKey`
- `MusicLaunchActivity.kt` — NEW: invisible trampoline (permission, capture consent, FGS start)
- `MusicLink.kt` — NEW: socket client with rate-limited reconnect
- `MusicTile.kt` — NEW: QS tile
- `MusicScreen.kt` — NEW: Music tab (live ring, level bars, all controls)
- `Preview.kt` — `MusicPreview` demo (same core MusicStyles code as the LEDs)
- `Store.kt` — music state, start/stop, frame routing, document override, arm-once rule
- `Bridge.kt` — `ambientOverride` / `selfPackage` in the state doc, music endpoint parsing
- `Backends.kt` — `ShizukuBackend.pushMusicFrame`
- `MainActivity.kt` — Music tab, `OPEN_MUSIC` intent action
- `AndroidManifest.xml` — RECORD_AUDIO, MODIFY_AUDIO_SETTINGS, FGS specialUse/microphone/mediaProjection,
  MusicService, MusicLaunchActivity, MusicTile
- `res/values/strings_music.xml` — NEW (English only), `strings.xml` app name
- `app/build.gradle.kts` — version bump

Tests (new): `EngineMusicTest` (13), `MusicAnalyzerTest` (14), `MusicStylesTest` (7),
`MusicFrameServerTest` (5), `MusicSettingsTest` (17), `MusicRecoveryTest` (19), and for dance.2
`AlbumPaletteTest` (7), `MusicShuffleTest` (7), `MusicStylesPaletteTest` (7), `MusicTrackStateTest` (8).
Verification (`1.0.19-dance.9`): `./gradlew :app:testDebugUnitTest :app:build :app:lint` →
`BUILD SUCCESSFUL`, 55 test suites / 533 tests passed (0 failures, 0 errors, 0 skipped),
0 lint errors (72 pre-existing warnings, 0 in new/modified code).
Settings: `rainbow` boolean replaced by `colorSource` (old prefs migrate: rainbow=false →
Single colour); new `shuffle`, `shuffleStyles`, `shuffleDwellSec`. Strings in `strings_music.xml`.

## Install

APK: `dist/hilight-dance-debug.apk` (debug-signed).

The package id is unchanged (`com.hilight.studio`) because the adb/root helper paths, the
Shizuku process name and the setup commands are all keyed to it. Consequences:
- If upstream HiLight Studio is installed, **uninstall it first** (signatures differ, so the
  update is refused). Its settings are lost; export rules first (Setup → backup) if wanted.
- Only one of the two can be installed at a time.

```
adb install -r dist/hilight-dance-debug.apk
```
or copy the APK to the phone and open it (allow "install unknown apps" for your file manager).

### Pairing: Shizuku (recommended for Music Mode)
1. Install Shizuku, start it via Wireless debugging (Settings → Developer options → Wireless
   debugging; Shizuku → Pairing, then Start).
2. Open HiLight Dance → Setup → choose Shizuku (or Auto) → approve the Shizuku prompt.
3. The top pill should read "Connected · 8 LEDs · Shizuku".

### Survive reboots (one-time setup on the phone, non-root)
Wireless debugging turns off on every reboot, so Shizuku stops. Shizuku can re-enable Wireless
debugging and start itself on boot if it holds `WRITE_SECURE_SETTINGS`. HiLight Dance can grant
that permission via Shizuku in one tap:
1. Make sure Shizuku is running and connected (top pill: "Connected · 8 LEDs · Shizuku").
2. Open HiLight Dance → Setup → **Survive reboots** card → tap **Grant** (grants
   `WRITE_SECURE_SETTINGS` to both `moe.shizuku.privileged.api` and `com.hilight.studio`).
3. Tap **Open Shizuku** → Shizuku **Settings** → **Start on boot (non-root)** → turn it **on**.
4. Note: Shizuku's non-root Start on boot requires Wi-Fi; if the phone boots on mobile data,
   Shizuku starts as soon as Wi-Fi connects.
5. Once Shizuku comes back after a reboot, HiLight Dance automatically reconnects and restores
   normal notification-light rules. Music Mode stays off by default; if you enable **Offer to
   resume Music Mode after a restart** in the Survive reboots card, HiLight posts a notification
   to tap and resume (Android forbids starting microphone capture from the background).

### Pairing: adb helper (computer or on-device wireless adb)
Run the command shown in Setup (unchanged from upstream). The helper now also opens the music
socket; its log is `/data/local/tmp/hilight.log` and should contain
`music stream listening on 127.0.0.1:<port>`. A helper started from an older APK will not have
the socket; restart it from this build.

## How to test (first things first)

Logs: `adb logcat -s HiLightMusic HiLightCore HiLightStore`. The service logs a line every 5 s:
`fps=30 feed=MIC link=shizuku ok=150/150 silent=false bpm=... levels=...`.

1. **Shizuku + Mic + Spectrum first.** Music tab → Source Mic → Style Spectrum → toggle on →
   grant the mic permission. Play music in the room. Expect the ring to light per band, and
   `link=shizuku ok=N/N` in the log. Clap/talk near the phone to see high bands move.
2. **Stop cleanly.** Toggle off, use the notification "Stop", and the QS tile. Each time the ring
   must go dark within ~1 s and `HiLightCore` must log "released HiLight to the system".
   Also try: kill the app from Recents / `adb shell am force-stop com.hilight.studio` while
   lit → the ring must go dark within ~1 s (stale-stream cleanup in the renderer).
3. **Silence auto-stop.** Set "Stop after silence" to 5 s, stop the music, wait → session ends,
   status shows "Stopped: silence".
4. **Beat styles.** Pulse, Burst, Chase, Ripple with a song with a clear kick. Check the BPM on
   the Music tab is plausible (needs 3+ beats). If beats are missed, raise Sensitivity.
5. **Phone audio.** Source Phone audio, play from YouTube Music/Spotify on the phone.
   Status line shows "Phone audio (visualizer)". If the ring stays dark and the tab says the
   visualizer delivers nothing, tap "Allow phone-audio capture" (screen-capture consent) →
   status shows "Phone audio (capture)". Some apps block capture (they just contribute silence).
6. **Both.** Play phone audio, then talk/clap: it should follow the louder source.
7. **Tile.** Add the "Music" tile (QS edit). Tap on → panel collapses, Music starts; tap off.
8. **Long session.** Enable "Long music session" (two confirmations), pick 10 min, check it
   auto-stops at 10 min ("session time limit reached").
9. **adb helper** (if wanted): start the helper from Setup, select ADB transport, start Music
   Mode, check the log shows `music stream: connected` and `link=socket`.
10. **Privacy rule gate**: if you have a "microphone in use" privacy rule, it must NOT fire for
    Music Mode, but should still fire for another app (e.g. Recorder).
11. **Album art colours.** Setup: notification access on (Music tab → Colours → Album art shows
    "needs notification access" with a button if it is off). Play a track with a colourful cover
    in Spotify / YouTube Music, start Music Mode (any style, mic or phone audio), Colours →
    Album art. Expect the swatches under the selector to match the cover and the ring to use only
    those hues, moving faster when loud. Log line gains `art=<n>` (palette size) and
    `track=<serial>`. Pause → ring falls back to rainbow; resume → cover colours cross-fade in.
    Grey/black-and-white cover or a podcast with no art → rainbow.
12. **Shuffle.** Turn on Shuffle styles, keep the default bag, play a song with a clear
    verse/chorus structure. Log shows `style -> chase (surge)` etc.; a skipped track logs
    `(track)`. Never two identical styles in a row and never faster than the dwell. Tick Pulse /
    Burst only if flashing is OK for you.

## Known risks / unverified (no hardware here)

- **Nothing was run on a device.** Everything is unit-tested on the JVM (DSP on synthetic
  signals, frame styles, renderer music path against the fake LightsBackend, socket protocol,
  settings/state doc), but capture, binder and LED behaviour on the Pixel 11 Pro are untested.
- **Visualizer(0) on Android 17**: deprecated for the global mix; may throw, return zeros, or
  need privileges. Handled: failure or 4 s of zeros while `isMusicActive()` → offer/auto-use
  playback capture. Playback capture needs consent every session and is blocked by apps that
  set `allowAudioPlaybackCapture=false`.
- **ADB/root streaming**: the loopback TCP socket between an app and a shell-uid server is
  expected to be allowed by SELinux (shell can `nc -l`; apps can connect to localhost) but is
  unverified on Android 17. If it fails, the tab says "no-stream"/"failed"; use Shizuku.
- **Session churn**: dark troughs (Pulse/Burst between beats) close and reopen the LightsService
  session, same as upstream's pulse/blink. If this flickers or lags on hardware, the fix is to
  hold the session through short troughs in `Engine` (one-line policy change).
- **Tile start** uses an invisible activity (panel collapses) because Android blocks starting
  microphone capture from the background. If Android still withholds the mic (pure zeros),
  the tab shows a warning; start from the app instead.
- **Safety numbers** (5 min default, 30/60 min long session, 90 % duty, 750 ms stale) are
  conservative guesses; there is no published thermal/LED guidance for this array.
- Strings are English only (Japanese UI falls back to English for Music Mode).
- Package id unchanged → cannot coexist with upstream HiLight Studio.
- **Album art / track change (dance.2, untested on device)**: depends on Android 17 still
  letting a notification listener call `MediaSessionManager.getActiveSessions` (it does through
  Android 16) and on the player putting a bitmap (or a `content:` URI) in the session metadata;
  apps that only ship a network art URL give no palette → rainbow. Art often arrives a moment
  after the title; the palette updates when it does (no track-change event for that). Some
  players publish several sessions; the first one that is PLAYING wins.
- **Shuffle thresholds** (1.35x / 0.65x, 1.5 s hold, 8 s dwell) are tuned on synthetic energy
  curves only; if it switches too often/rarely on real songs they are constants at the top of
  `MusicShuffle.java`. Style switches are hard cuts (state of the old style is reset, no fade).

## Spotify / phone-audio capture investigation (1.0.19-dance.5)

Audited every audio, media-session, notification, and foreground-service path to explain why
Spotify could pause or stop when leaving focus:

1. **Audio focus — clean (zero requests):** Neither `app` nor `core` calls
   `AudioManager.requestAudioFocus` or `abandonAudioFocusRequest`. HiLight Dance only queries
   `AudioManager.isMusicActive` and `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED`.
2. **MediaSession / transport controls — clean (read-only):** `MusicMedia` reads
   `MediaSessionManager.getActiveSessions` and registers `MediaController.Callback` only for
   `metadata` / `playbackState` / `sessionDestroyed`. It never reads `transportControls`, never
   calls `pause()`/`stop()`, and never dispatches media-key events.
3. **NotificationListener — clean:** `NotificationTrigger` ignores all ongoing notifications
   (`if (info.isOngoing) return`, which covers Spotify's playback notification) and never cancels
   or modifies another app's notifications. (We also added `"music"`, `"music_resume"`, and
   `"music_thermal"` to `isOwnStatusNotification` so HiLight's own Music Mode notifications never
   trip catch-all rules.)
4. **Hazards found and fixed in capture & lifecycle:**
   - **`Visualizer(0)` native callback mutation (`MusicCapture.kt`):** `VisualizerCapture`
     previously called `setScalingMode(...)` and toggled `target.enabled = false / true`
     synchronously inside `OnDataCaptureListener.onFftDataCapture` (the native AudioEffect
     callback thread on global output mix session 0). Mutating an active session-0 Visualizer
     from its own callback thread risks audio-pipeline stalls or glitches in `audioserver`. Fixed
     by setting a volatile flag inside `onFftDataCapture` and applying the switch off-thread on
     the `MusicService` loop via `pollMaintenance()`.
   - **`MediaProjection` single-app default (`MusicLaunchActivity.kt`):** `createScreenCaptureIntent()`
     had no `MediaProjectionConfig`, which on Android 14–17 defaults the consent sheet to sharing a
     single app rather than the entire screen. Switching away from Spotify under single-app
     projection tears down or pauses the projection. Fixed by passing
     `MediaProjectionConfig.createConfigForDefaultDisplay()`.
   - **`MediaProjection.Callback.onStop()` cleanup (`MusicService.kt`):** Previously `onStop()` only
     cleared `projection = null`, leaving the dead `AudioPlaybackCapture` `AudioRecord` open and
     retaining `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`. Fixed by also resetting
     `configuredSource = null` (so the loop stops the dead capture and falls back to `Visualizer`)
     and downgrading `startForeground` to `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
   - **Unnecessary translucent-activity launch (`Store.kt` / `MusicLaunchActivity.kt`):** Tapping
     the in-app Music toggle always launched `MusicLaunchActivity` (with `taskAffinity=""`),
     causing a transient window-focus change even when `RECORD_AUDIO` was already granted and no
     projection consent was needed. Fixed by starting `MusicService` directly from a visible
     `Activity` when no permission/consent dialog is required.
5. **External platform note (cannot be bypassed by an unprivileged app):** Attaching
   `Visualizer(0)` to the global output mix disables hardware DSP audio offload while active, and
   Android/Spotify battery optimization ("Restricted" background usage on Spotify) can still pause
   Spotify independently when it leaves foreground.

## Battery: deep idle (1.0.19-dance.10)

Applies only when `alwaysOn && !silenceStop` (`deepIdleEnabled`). Everyone else keeps the old path.
State machine: `MusicDeepIdle` (pure logic, `MusicIdle.kt`); wiring is in `MusicService.runLoop`.

- **Enter**: 3 min (`MusicLimits.DEEP_IDLE_AFTER_MS`) of continuous silence, with no media playback
  signal (Phone/Both) and not in mic-fallback. Pushes one all-black frame, then no frames at all; the
  renderer's `MUSIC_STALE_MS` (750 ms) rule does the black cleanup and releases the LED session.
- **Released**: Visualizer / playback-capture `AudioRecord`, the 5 fps loop, FFT, watchdog, deaf-visualizer
  tracking, 5 s log/publish. **Kept**: foreground service (Always-on survives), `MediaProjection` token
  (no consent dialog on wake), MediaSession watcher, AudioPlaybackCallback, thermal guard.
  No `WakeLock` anywhere in the app.
- **Wake** (`signalIdleWake` -> semaphore the loop sleeps on): AudioPlaybackCallback with a media/game/unknown
  config, MediaSession PLAYING, 2 s `isMusicActive` poll as safety net (Phone, Both), mic level gate
  (Mic, Both). A source/prefer-playback change or leaving Always-on also wakes. On wake the phone input is
  rebuilt from the kept projection, a live mic is not reopened, and 30 fps resumes.
- **Mic**: Mic and Both keep `AudioRecord(MIC)` open but gated (`PcmCapture.enterIdleSniff`: 2048-sample
  reads, RMS only, wake after 2 consecutive chunks >= 0.004). Chosen over a timed open/close sniff because
  without a wakelock a timer does not fire while the CPU is suspended, and each open would flash the mic
  indicator. FGS type stays `microphone` for those sources while idle; Phone audio never has it.
- **Phone-only**: nothing but callbacks. The mic is never opened (dance.9 guard unchanged).
- **Logs**: `deep idle: entered ...` / `deep idle: wake (reason) ...` under tag `HiLightMusic`.
- **Unverified on device** (no phone attached when built): real wake latency, whether releasing the
  session-0 Visualizer lets the audio HAL sleep, AudioPlaybackCallback delivery with the screen off.

## Build

JDK 21 + Android SDK platform 37.0 / build-tools 36.1.0 (local toolchain used:
`~/projects/.toolchain`, see `env.sh`).

```
source ~/projects/.toolchain/env.sh
./gradlew :app:testDebugUnitTest :app:build :app:lint
cp app/build/outputs/apk/debug/app-debug.apk dist/hilight-dance-debug.apk
```
