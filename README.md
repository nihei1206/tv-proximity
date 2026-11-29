# tv-proximity

Android TV（メモリ 1GB 程度の低スペック機想定）向けの **「近づきすぎ防止・画面暗転」** アプリ。  
USB Web カメラで子どもがテレビに近づきすぎたことをオンデバイス AI（Google ML Kit）で検知し、裏で再生中の YouTube の映像・音声・リモコン操作を止めずに全画面の黒オーバーレイで暗転します。

> **English summary**: A lightweight Android TV sideloaded app (Kotlin / Camera2 / on-device Google ML Kit) that detects when a child sits too close to the TV via a USB webcam and drops a full-screen black overlay **without pausing YouTube, cutting audio, or blocking remote controls**.
>
> Demo video (Japanese audio with English subtitles): https://youtu.be/J_7NcY565uU

## 主な仕様 / Features

- パッケージ名: `com.example.tvproximity`
- バックグラウンド監視: `ProximityMonitorService`（`LifecycleService` + `foregroundServiceType="camera"`）
- 自動起動: `BootReceiver`（`BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `MY_PACKAGE_REPLACED` で自動開始）
- 稼働条件: **TV 画面 ON** かつ **YouTube（`com.google.android.youtube.tv` / `tvkids`）が前面** かつ **動画再生中** のみカメラを開く（スタンバイ・別アプリ・停止後 10 秒で即カメラ解放し Web カメラ LED を消灯）
- カメラ取得: Camera2 API 直接制御（`ImageReader` `YUV_420_888` `640x480`、専用 `HandlerThread` 上で毎回 `cameraIdList` から動的にカメラ ID を選択、約 700ms 間隔で間引き処理、12 秒フレーム途絶ウォッチドッグ付き）
- 顔検出: Google ML Kit Face Detection（`PERFORMANCE_MODE_FAST`、`minFaceSize=0.03f`、モデル同梱オンデバイス完結）
- 距離判定: 複数顔がある場合は画面下側（背の低い視聴者）を優先し、顔のバウンディングボックス横幅が映像横幅の `6%` (`0.06f`) 以上を `1.2秒` 継続で暗転（横切り防止）
- デバウンス: 離れてから `2.5秒` 連続で未検知の場合に暗転解除
- ローカル LAN 監視ダッシュボード（ポート `8765`）: リアルタイムログ（SSE）、診断状態 JSON、閾値ライブ調整、オンデマンド `640x480` デバッグ映像（顔枠＋`ratio` 付き）をブラウザから確認可能（通常時は JPEG 生成ゼロ負荷）

## プライバシーとセキュリティの注意 / Privacy & Security Notes

- **外部送信ゼロ**: 顔検出はすべてオンデバイスで完結します。ML Kit 同梱の Firebase DataTransport コンポーネントも `AndroidManifest.xml` で `tools:node="remove"` して外部ログ送信を無効化しています。
- **自宅の信頼できるプライベート Wi-Fi 専用**: 内蔵のローカル HTTP ダッシュボード（ポート `8765`）はプライベート IP / ループバック以外からの接続を `403` で拒否しますが、**同一 LAN 内からのアクセスには認証がありません**。公衆 Wi-Fi や共有ネットワークでは使用しないでください。
- **完全オフライン版にしたい場合**: ダッシュボード機能が不要な場合は `AndroidManifest.xml` の `INTERNET` / `ACCESS_NETWORK_STATE` に `tools:node="remove"` を付け、`LocalTelemetryServer` の起動を外せば OS レベルで一切の通信を遮断できます。
- **依存ライブラリについて**: 本リポジトリのソースコードは MIT ライセンスですが、依存する Google ML Kit Face Detection SDK の利用は Google の利用規約に従います。

## セットアップ & ビルド（macOS / Linux / Windows）

JDK 17 と Android SDK（`compileSdk 35`）が必要です。

```sh
mise trust mise.toml
mise install
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew assembleDebug
```

生成物: `app/build/outputs/apk/debug/app-debug.apk`

## ローカル Wi-Fi ADB デプロイ

`<TV_IP>` をテレビの IP アドレスに置き換えて実行します。

```sh
export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"

# 1. TVへ接続（初回はTV画面でUSBデバッグ許可ダイアログを承認）
adb connect <TV_IP>:5555
adb devices

# 2. APKインストール
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 3. 権限付与
adb shell pm grant com.example.tvproximity android.permission.CAMERA
adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
adb shell appops set com.example.tvproximity GET_USAGE_STATS allow

# 4. 起動
adb shell am start -n com.example.tvproximity/.MainActivity

# 5. 動作確認ログ
adb logcat -s TvProximity:D AndroidRuntime:E
```

### 閾値チューニング用オプション（任意）

起動時の Intent extra（またはダッシュボードの `POST /config`）で閾値を変更できます。

```sh
# 閾値を 0.08 に変更して起動
adb shell am start -n com.example.tvproximity/.MainActivity --ef threshold 0.08
```

## ローカル LAN リアルタイムログ & 診断ダッシュボード

サービス稼働中、TV 側でポート `8765` のローカル HTTP サーバーが起動します。

- **ライブダッシュボード（ブラウザ）**: `http://<TV_IP>:8765/`
  - 権限状態（CAMERA / OVERLAY / USAGE_STATS）、前面アプリ、再生判定、カメラ状態、`ratio`、エラーをリアルタイム表示
  - **デバッグ映像（顔枠＋`ratio` 付き）**: ダッシュボード上の「デバッグ映像: ON」にした間だけ `640x480` の最新フレームと顔のバウンディングボックスをブラウザ上に表示（TV 画面には一切デバッグ小窓を出しません）
  - 閾値・YouTube 限定 ON/OFF・再生中限定 ON/OFF をブラウザからライブ変更可能
- **リアルタイム SSE ストリーム**:
  ```sh
  curl -N http://<TV_IP>:8765/events | tee proximity-live.log
  ```
- **現在の診断状態 JSON**:
  ```sh
  curl -s http://<TV_IP>:8765/status | jq .
  ```
- **直近ログ（最大 500 件）の保存**:
  ```sh
  curl -s "http://<TV_IP>:8765/logs?format=ndjson" -o proximity-logs.ndjson
  ```

## AI エージェント向け再現プロンプト

自宅環境に合わせて AI コーディングエージェントでカスタマイズしたい場合は [docs/distribution-prompt.md](docs/distribution-prompt.md) を参照してください。

## License

MIT License — see [LICENSE](LICENSE) for details.
