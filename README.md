# HiLight Dance

Music-reactive fork of [DhananjayBhosale/hilight-studio](https://github.com/DhananjayBhosale/hilight-studio) for the eight-LED HiLight ring on Pixel 11 Pro devices.

[![Android checks](https://github.com/gershee/hilight-dance/actions/workflows/android.yml/badge.svg)](https://github.com/gershee/hilight-dance/actions/workflows/android.yml)
[![Latest release](https://img.shields.io/github/v/release/gershee/hilight-dance?include_prereleases&label=release)](https://github.com/gershee/hilight-dance/releases)
[![License: MIT](https://img.shields.io/badge/license-MIT-2f81f7.svg)](LICENSE)

> [!IMPORTANT]
> Experimental fork supporting the **Pixel 11 Pro, Pixel 11 Pro XL, and Pixel 11 Pro Fold** on Android 17 (API 37). Not affiliated with or endorsed by Google. All Music Mode and reboot-setup code in this fork was written cleanly under the MIT license (no GPL code copied).

## What this fork adds

### Music Mode (up to 30 fps)
Drives the 8-LED HiLight ring in real time from room audio, phone audio, or both:

- **Audio sources**
  - **Mic:** room audio via `AudioRecord` (uses `UNPROCESSED` when available).
  - **Phone audio:** uses `Visualizer(0)` on the output mix, with an `AudioPlaybackCapture` (`MediaProjection`) fallback when `Visualizer` delivers silence.
  - **Both:** follows whichever input is louder after auto-gain with hysteresis.
- **DSP & controls:** 1024-point FFT across 8 log-spaced bands (40 Hz–12 kHz), per-band decaying-peak auto-gain, spectral-flux kick/onset detection, BPM estimation, silence gate, plus **Sensitivity** and **Smoothing** sliders.
- **Dance styles:**
  - **Spectrum:** one LED per pitch band.
  - **Beat:** **Pulse**, **Burst**, **Chase** (tempo-synced comet), and **Ripple** (additive fading beat waves).
- **Color sources:** **Rainbow**, **Single color**, or **Album art** — extracts a 3–5 color palette from the active `MediaSession` cover and rotates it around the ring faster as audio energy rises (with a smooth cross-fade and rainbow fallback when paused or missing art).
- **Shuffle:** shuffle-bag style switching on track changes and sustained energy surges/drops, with configurable minimum dwell and a selectable bag (flashing styles **Pulse** and **Burst** are opt-in with a photosensitivity note).
- **Quick Settings tile:** dedicated **Music** tile to toggle Music Mode on or off.
- **Clean LED release & privacy gate:** releases the ring with three-pass black cleanup on stop, silence, or app kill, and filters out this app's own microphone activity so upstream mic-privacy rules don't self-trigger.

### Survive reboots (non-root)
Android turns off Wireless debugging on every reboot. Under **Setup → Survive reboots**, a one-tap **Grant** button uses Shizuku to grant `WRITE_SECURE_SETTINGS` to both Shizuku and HiLight Dance, then links straight to Shizuku's **Start on boot (non-root)** setting (requires Wi-Fi). After a reboot, HiLight Dance automatically reconnects and restores notification rules, with an opt-in notification to tap and resume Music Mode.

### Plus all upstream HiLight Studio features
- Solid colors and built-in animated patterns across all 8 LEDs
- Per-app, per-contact, and per-chat rules; global or per-notification **face-down only** mode
- Microphone and camera privacy-indicator rules
- Saved presets (import/export), wallpaper-derived colors, and a HiLight Quick Settings tile
- Quiet hours, Do Not Disturb, Battery Saver, and low-battery controls
- Automatic root access when available, with Shizuku and ADB helper fallbacks

<details>
<summary>Upstream UI screenshots (Style, Apps, Setup tabs)</summary>

<table>
<tr>
<td width="33%"><img src="docs/media/screen-style.png" alt="Style tab with presets, patterns, and colour controls"></td>
<td width="33%"><img src="docs/media/screen-apps.png" alt="Apps tab with per-app rules"></td>
<td width="33%"><img src="docs/media/screen-setup.png" alt="Setup tab with access and safety controls"></td>
</tr>
<tr>
<td align="center"><sub><b>Style</b></sub></td>
<td align="center"><sub><b>Apps</b></sub></td>
<td align="center"><sub><b>Setup</b></sub></td>
</tr>
</table>

</details>

## Install

Download the latest debug APK from [GitHub Releases](https://github.com/gershee/hilight-dance/releases) and install it on your Pixel (allow "Install unknown apps" when prompted, or run `adb install -r hilight-dance-debug.apk`).

> [!NOTE]
> HiLight Dance keeps the upstream package ID (`com.hilight.studio`) so Shizuku and ADB helper paths continue to work unchanged. Because signing keys differ, **uninstall upstream HiLight Studio first** (export your presets under Setup beforehand if needed).

### Recommended setup: Shizuku (non-root)
Shizuku is the recommended transport for Music Mode (uses a one-way Binder stream; ADB mode uses a local loopback socket).

1. Install [Shizuku](https://shizuku.rikka.app/) v12+ and start it via **Wireless debugging**.
2. Open **HiLight Dance → Setup**, select **Shizuku** (or **Auto**), and approve the prompt. The status pill should show `Connected · 8 LEDs · Shizuku`.
3. *(Optional, one-time)* On the **Survive reboots** card, tap **Grant**, then tap **Open Shizuku → Settings → Start on boot (non-root)** and turn it **on**.
4. Grant **Notification access** if you want notification rules or **Album art** / **Track-change shuffle**.
5. Open the **Music** tab, pick a source and style, and toggle it on.

### Root & ADB
- **Root:** detected automatically when available; approve the one-time root prompt.
- **ADB helper:** copy the startup command from **Setup → ADB** (must be restarted from this build so the local music frame socket is active). Check `/data/local/tmp/hilight.log` for `connected: 8 HiLight LEDs` and `music stream listening on 127.0.0.1:<port>`.

## Safety limits

The renderer enforces conservative limits on top of upstream's `SafetyGuard`:

- **Music Mode session cap:** 5 minutes by default under the standard 50%-of-10-min duty guard. An explicit two-step opt-in **Long music session** extends the session cap (10–60 min, default 30) and relaxes duty to 90% while keeping the sustained-brightness taper active; the opt-in resets on app restart.
- **Global brightness cap:** configurable (default 70%, 5% floor enforced by the renderer).
- **Auto-stop:** stops automatically after sustained silence (default 20 s), 15 s without an active renderer, at the session limit, or when the master switch turns off.
- **Upstream rules:** ambient patterns default to 30 s (max 5 min), notifications 1 min, quiet hours / Battery Saver / low-battery still pause output.

## Privacy

HiLight Dance has no analytics, accounts, or telemetry.

- **Audio:** Mic and playback audio are processed locally in memory in real time solely to compute frequency bands and beat energy. Audio is never saved, recorded to disk, or sent off the device.
- **Album art & track state:** When Music Mode runs with notification access enabled, it reads the active `MediaSession` track identity and local cover bitmap/URI in memory to extract colors and detect track changes. Nothing is fetched from the network or persisted.
- **Other permissions:** Notification, usage, and update checks behave as in upstream HiLight Studio (optional, local-only except manual update checks against GitHub).

## Build from source

Requirements: JDK 21 and Android SDK platform 37.0.

```bash
git clone https://github.com/gershee/hilight-dance.git
cd hilight-dance
./gradlew :app:testDebugUnitTest :app:build :app:lint
./gradlew :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Project notes & credits

- Forked from [DhananjayBhosale/hilight-studio](https://github.com/DhananjayBhosale/hilight-studio).
- Implementation details, DSP notes, test checklist, and known hardware risks are documented in [NOTES.md](NOTES.md).
- Upstream docs: [Technical details](docs/TECHNICAL.md), [Changelog](CHANGELOG.md), [Code of Conduct](CODE_OF_CONDUCT.md).

## License

[MIT](LICENSE) — same as upstream HiLight Studio.
