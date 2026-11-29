# Contributing to tv-proximity

Thank you for your interest in contributing to **tv-proximity**!

## Ways to Contribute

- Report bugs or device-specific quirks (Android TV model, Android version, USB webcam model)
- Suggest improvements (e.g., additional target apps, tuning presets, UI improvements)
- Submit pull requests

## Development Setup

1. Install JDK 17 and Android SDK (`compileSdk 35`, `minSdk 26`).
2. Clone the repository and build locally:
   ```sh
   ./gradlew assembleDebug
   ```
3. Test on an Android TV device over ADB when modifying camera, overlay, or foreground-service behavior.

## Pull Request Guidelines

- Keep all face detection strictly on-device — never transmit camera frames or user data to external servers.
- Preserve non-blocking overlay flags (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN`).
- Keep Camera2 / `CameraManager` calls off the main thread.
- Run `./gradlew assembleDebug` and verify a clean build before opening a PR.
