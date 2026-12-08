<div align="center">

# tv-proximity

**Android TV 向け オンデバイス AI 近づきすぎ防止・画面暗転アプリ**  
子どもがテレビに近づきすぎたら、裏の YouTube 再生・音声・リモコン操作を一切止めずに画面だけ真っ黒に暗転します。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android CI](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml/badge.svg)](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![Kotlin](https://img.shields.io/badge/Kotlin-Camera2%20%2B%20ML%20Kit-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)

[日本語](README.md) | [English](README.en.md) | [中文](README.zh.md) | [한국어](README.ko.md) | [Tiếng Việt](README.vi.md)

<br />

[![デモ動画を見る](https://img.youtube.com/vi/J_7NcY565uU/hqdefault.jpg)](https://youtu.be/J_7NcY565uU)

*デモ動画（日本語音声・英語 / 韓国語 / ベトナム語字幕付き）*

</div>

---

## 主な特徴

- **再生を止めない黒オーバーレイ**: `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN` により、裏の YouTube 映像・音声・リモコン操作を一切妨げずに画面だけ暗転します。
- **オンデバイス AI 完結**: Google ML Kit Face Detection を端末内で実行。ML Kit 同梱の Firebase DataTransport 外部ログ送信コンポーネントも `AndroidManifest.xml` で `tools:node="remove"` 済みです。
- **低スペック TV 向け超軽量設計（約 51 MB）**: メモリ 1 GB の AQUA Android TV で実測約 51 MB。Camera2 API + `ImageReader`（`640x480` `YUV_420_888`）を 700 ms 間隔に間引いて解析します。
- **USB カメラ ID の動的取得＆自動復旧**: 起動のたびに `cameraManager.cameraIdList` からその時刺さっているカメラ ID を動的に選び、12 秒フレーム途絶ウォッチドッグでハング時も自動再接続します。
- **リビング運用向けの工夫**:
  - **背の低い顔優先**: 複数の顔が映った場合、画面下側（子ども）を優先して判定し、後ろに立つ大人を無視します。
  - **横切り防止デバウンス**: `1.2 秒` 連続で近いときだけ暗転し、離れてから `2.5 秒` 連続で未検知なら解除します。
  - **待機中は Web カメラ LED 消灯**: 画面 ON かつ YouTube（`youtube.tv` / `tvkids`）前面かつ再生中のみカメラを開きます（一時停止後 10 秒で解放）。
- **ローカル LAN 監視ダッシュボード（`:8765`）**: 同じ Wi-Fi の PC / スマホのブラウザからリアルタイムログ（SSE）・状態確認・閾値ライブ調整・オンデマンド `640x480` デバッグ映像（顔枠＋`ratio`）を確認可能（通常時は JPEG 生成ゼロ負荷）。

## 仕組み

```mermaid
flowchart LR
    Cam["USB Webカメラ (Camera2 動的ID)"] -->|"640x480 YUV @ 700ms"| MLKit["Google ML Kit 顔検出 (オンデバイス)"]
    MLKit -->|"画面下側の顔横幅比率"| Logic["デバウンス (1.2秒で暗転 / 2.5秒で解除)"]
    Logic -->|"ratio >= threshold"| Overlay["全画面黒オーバーレイ (再生・操作を妨げない)"]
    Logic -->|"メトリクス & オンデマンドJPEG"| LAN["LAN限定 HTTP/SSE ダッシュボード (:8765)"]
```

## プライバシーとセキュリティの注意

- **外部送信ゼロ**: 顔検出はオンデバイス完結で、Firebase DataTransport もマニフェストで無効化しています。
- **自宅の信頼できるプライベート Wi-Fi 専用**: ローカル HTTP ダッシュボード（`:8765`）はプライベート IP / ループバック以外を `403` で拒否しますが、**同一 LAN 内からのアクセスには認証がありません**。公衆 Wi-Fi や共有ネットワークでは使用しないでください。
- **完全オフライン版にしたい場合**: `LocalTelemetryServer` の起動を外し、`AndroidManifest.xml` で `INTERNET` / `ACCESS_NETWORK_STATE` に `tools:node="remove"` を付けると OS レベルで一切の通信を遮断できます。
- **依存ライブラリ**: 本リポジトリのソースコードは MIT ライセンスですが、Google ML Kit Face Detection SDK の利用は Google の利用規約に従います。

## ビルド & Wi-Fi ADB デプロイ

JDK 17 と Android SDK（`compileSdk 35`）が必要です。

```sh
git clone https://github.com/nihei1206/tv-proximity.git
cd tv-proximity

# mise 利用時（任意）
mise trust mise.toml && mise install

export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew assembleDebug
```

`<TV_IP>` をテレビの IP アドレスに置き換えてインストールします：

```sh
adb connect <TV_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk

adb shell pm grant com.example.tvproximity android.permission.CAMERA
adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
adb shell appops set com.example.tvproximity GET_USAGE_STATS allow

adb shell am start -n com.example.tvproximity/.MainActivity
```

## ローカル LAN リアルタイムログ & 診断ダッシュボード

- **ブラウザ UI**: `http://<TV_IP>:8765/`（「デバッグ映像: ON」で `640x480` 映像＋顔枠表示、閾値ライブ変更）
- **SSE リアルタイムログ**: `curl -N http://<TV_IP>:8765/events | tee proximity-live.log`
- **診断状態 JSON**: `curl -s http://<TV_IP>:8765/status | jq .`
- **直近ログ（NDJSON）**: `curl -s "http://<TV_IP>:8765/logs?format=ndjson" -o proximity-logs.ndjson`

## 常時稼働 Mac / サーバーからの自動復旧＆イベントトリガー

常時稼働している Mac / Linux サーバーから [scripts/tv-watchdog.mjs](scripts/tv-watchdog.mjs) を動かしておくと、以下を自動化できます：

- `http://<TV_IP>:8765/status` を定期監視し、状態変化・カメラ 0 台・暗転イベントを JSONL ログへ記録
- Android TV の外部カメラ Lazy HAL が 0 台でフリーズした場合、**YouTube 非視聴時（画面 OFF やスクリーンセーバー中）のみ** 自動で `adb reboot` を実行して自己修復
- 環境変数 `TV_ON_EVENT_CMD` を設定すると、イベント発生時（`camera_zero_detected`, `auto_reboot_triggered`, `camera_recovered`, `blackout_started` 等）に任意の通知スクリプトや Webhook を実行可能

```sh
TV_IP=<TV_IP> node scripts/tv-watchdog.mjs
```

## トラブルシューティング

- **`WAIT_CAMERA_DEVICE`（カメラ 0 台）のまま USB 抜き差しでも戻らない場合**:  
  低スペック Android TV（MediaTek 外部カメラ HAL 等）ではスリープ復帰や接触不良の連続で OS 側のカメラサービスが固まることがあります。`adb reboot` または TV の設定から再起動すると復帰します。

## AI エージェント向け再現プロンプト

AI コーディングエージェントで自宅向けにカスタマイズしたい場合は [docs/distribution-prompt.md](docs/distribution-prompt.md) を参照してください。

## License

MIT License — 詳細は [LICENSE](LICENSE) を参照してください。

## 運営・連絡先

- 運営元: [MOIO Studio](https://tnihei.com/moio-studio/)
- 連絡先: support@tnihei.com
