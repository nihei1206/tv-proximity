<div align="center">

# tv-proximity

**On-device AI proximity blackout app for Android TV**  
Automatically blacks out the TV screen when your child sits too close — without pausing YouTube, cutting audio, or blocking the remote.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android CI](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml/badge.svg)](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![Kotlin](https://img.shields.io/badge/Kotlin-Camera2%20%2B%20ML%20Kit-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)

[日本語](README.md) | [English](README.en.md) | [中文](README.zh.md) | [한국어](README.ko.md) | [Tiếng Việt](README.vi.md)

<br />

[![Watch the Demo Video](https://img.youtube.com/vi/J_7NcY565uU/hqdefault.jpg)](https://youtu.be/J_7NcY565uU)

*Demo video (Japanese audio with English / Korean / Vietnamese subtitles)*

</div>

---

## Why This Exists

Telling kids to "step back from the TV" ten times a day is exhausting — and pausing the video or switching screens usually ends in tears.

**tv-proximity** plugs into any spare USB webcam on an Android TV (tested on a budget **1 GB RAM** AQUA Android TV) and drops a non-interactive full-screen black overlay on top of YouTube whenever a child gets too close. As soon as they step back, the screen returns automatically.

## Features

- **Non-disruptive blackout overlay**: Uses `TYPE_APPLICATION_OVERLAY` with `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN` so background playback, audio, and remote control never stop.
- **100% on-device face detection**: Runs Google ML Kit Face Detection locally on the TV with no cloud uploads. Firebase DataTransport components are stripped via `tools:node="remove"` in `AndroidManifest.xml`.
- **Lightweight (~51 MB RAM on a 1 GB Android TV)**: Uses Camera2 API + `ImageReader` (`640x480` `YUV_420_888`), throttled to 1 frame every `700 ms`.
- **Dynamic USB camera recovery**: Queries `CameraManager.cameraIdList` dynamically on each open and includes a 12-second stall watchdog to handle standby wakeups and changing USB camera IDs.
- **Living-room smarts**:
  - **Lower-face priority**: Prioritizes faces positioned lower in the frame (kids) and ignores taller adults standing behind.
  - **Walk-past debounce**: Requires `1.2 s` continuous proximity to black out and `2.5 s` clear to release.
  - **Webcam LED off when idle**: Only opens the camera when the TV screen is ON, YouTube (`youtube.tv` / `tvkids`) is in the foreground, and media is actively playing (10 s grace period on pause).
- **LAN-only live dashboard (`:8765`)**: Inspect permissions, camera state, real-time SSE logs, tune thresholds live, and toggle an on-demand `640x480` debug preview with face boxes from any browser on your home Wi-Fi (zero JPEG encoding overhead when closed).

## How It Works

```mermaid
flowchart LR
    Cam["USB Webcam (Camera2 Dynamic ID)"] -->|"640x480 YUV @ 700ms"| MLKit["Google ML Kit Face Detection (On-Device)"]
    MLKit -->|"Lower-face width ratio"| Logic["Debounce (1.2s enter / 2.5s release)"]
    Logic -->|"ratio >= threshold"| Overlay["Full-Screen Black Overlay (Non-blocking)"]
    Logic -->|"Metrics & On-demand JPEG"| LAN["LAN-Only HTTP/SSE Dashboard (:8765)"]
```

## Quick Start

### Prerequisites

- Android TV with **USB Debugging** enabled (`Settings -> Device Preferences -> About -> click Build 7 times -> Developer options -> USB debugging`)
- Any UVC-compatible USB webcam plugged into the TV
- A PC (macOS / Linux / Windows) on the **same local Wi-Fi network**, with JDK 17, Android SDK (`compileSdk 35`), and `adb`

### 1. Build

```sh
git clone https://github.com/nihei1206/tv-proximity.git
cd tv-proximity

# Optional: if you use mise (https://mise.jdx.dev)
mise trust mise.toml && mise install

export ANDROID_HOME="$HOME/Library/Android/sdk" # adjust for your OS
./gradlew assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

### 2. Sideload & Grant Permissions via Wi-Fi ADB

Replace `<TV_IP>` with your Android TV's local IP address:

```sh
adb connect <TV_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk

adb shell pm grant com.example.tvproximity android.permission.CAMERA
adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
adb shell appops set com.example.tvproximity GET_USAGE_STATS allow

adb shell am start -n com.example.tvproximity/.MainActivity
```

### 3. Open the Live Dashboard & Tune

Open `http://<TV_IP>:8765/` in a browser on the same Wi-Fi network:

- **Dashboard UI**: `http://<TV_IP>:8765/` (toggle debug preview with face boxes, adjust `threshold`, test with `YouTube-only` / `Playback-only` off)
- **Live SSE log stream**: `curl -N http://<TV_IP>:8765/events`
- **Status snapshot JSON**: `curl -s http://<TV_IP>:8765/status | jq .`
- **Download recent logs (NDJSON)**: `curl -s "http://<TV_IP>:8765/logs?format=ndjson" -o proximity-logs.ndjson`

You can also override the threshold via ADB intent extra:

```sh
adb shell am start -n com.example.tvproximity/.MainActivity --ef threshold 0.08
```

## Privacy & Security

- **No outbound internet traffic**: All face detection runs on-device, and ML Kit's Firebase DataTransport upload components are stripped in `AndroidManifest.xml`.
- **Trusted home Wi-Fi only**: The built-in HTTP server (`:8765`) rejects non-private / non-loopback IPs with `403 Forbidden`, but **does not require authentication on the same LAN**. Do not use on public or untrusted shared networks.
- **Want strict 100% offline mode?** Remove `LocalTelemetryServer` startup and add `tools:node="remove"` to `INTERNET` and `ACCESS_NETWORK_STATE` in `AndroidManifest.xml`.
- **Third-party terms**: This repository is licensed under MIT, while Google ML Kit Face Detection is subject to the Google ML Kit Terms of Service.

## Troubleshooting

- **Camera stays at `WAIT_CAMERA_DEVICE` (`Number of camera devices: 0`) even after replugging the webcam**:  
  Some budget Android TVs (e.g., MediaTek external camera HAL) can freeze after standby or repeated USB disconnects. Run `adb reboot` (or restart the TV from Settings) to reset the OS camera HAL.
- **No face detected / threshold feels off**:  
  Optimal face-width ratio (`0.05`–`0.08`) depends on room distance, camera FOV, and child height. Open `http://<TV_IP>:8765/`, enable the debug preview, and tune the threshold live.

## AI Coding Agent Prompt

Want an AI coding agent (Claude Code, Cursor, Orca, Antigravity, etc.) to customize this for your own TV or add apps like Netflix? See [docs/distribution-prompt.md](docs/distribution-prompt.md).

## Contributing

Contributions, bug reports, and device compatibility notes are welcome! Please see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

MIT License — see [LICENSE](LICENSE) for details.

## Maintainer & Contact

- Operator: [MOIO Studio](https://tnihei.com/moio-studio/)
- Contact: support@tnihei.com
