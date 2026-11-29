# tv-proximity 開発ルール

- 言語・ビルドは Kotlin / Gradle (Kotlin DSL)。JDK と Gradle は `mise.toml` で固定する。
- ビルド前に `ANDROID_HOME`（既定: `$HOME/Library/Android/sdk`）が設定されていること、または `local.properties`（コミット禁止）に `sdk.dir` が指定されていることを確認する。
- 顔検出はオンデバイス完結（ML Kit Face Detection）。カメラフレームの保存・外部送信を行わない。
- カメラ制御は Camera2 API（`CameraManager` + `ImageReader`）を専用 `HandlerThread` で直接扱い、毎回 `cameraIdList` から動的にカメラ ID を取得する（CameraX のカメラ一覧キャッシュによる USB 抜き差しハングを回避）。
- `AvailabilityCallback.onCameraUnavailable` は自アプリの `openCamera()` でも発火するため、そこで自カメラを閉じない（切断は `CameraDevice.StateCallback.onDisconnected` / `onError` で処理）。
- ローカル LAN テレメトリサーバー（port `8765`）はプライベート IP / ループバックのみ許可し、`AndroidManifest.xml` で ML Kit の DataTransport 外部送信サービスを `tools:node="remove"` で無効化する。
- オーバーレイには必ず `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN` を付与し、裏のアプリ再生・音声・リモコン操作を妨げない。
- 変更後は `./gradlew assembleDebug` でビルド成功を確認する。
