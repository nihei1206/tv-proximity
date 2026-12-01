# 配布用プロンプト / AGENTS.md（コピペ用・実機トラブル対策済み完全版）

> **使い方**:
> 1. PC（Mac / Windows）と Android TV（Smart TV）を **同じ Wi-Fi ネットワーク** に繋ぐ
> 2. Android TV の「設定 → デバイス情報 → ビルド番号を7回連打 → 開発者向けオプション → USB デバッグ」を **ON** にする
> 3. 余っている USB Web カメラを Android TV の USB ポートに挿す
> 4. 下のプロンプトをそのまま **Orca / Claude Code / Cursor / Antigravity** などの AI コーディングエージェントに貼り付けて実行する
> 5. **ご自宅の環境・好みに合わせて AI と相談しながらカスタマイズ**:
>    - **通信ポリシー**: 既定は **完全オフライン（`INTERNET` 権限ゼロ）** ですが、「ローカル LAN だけ許可して PC / スマホのブラウザからリアルタイムログやデバッグ映像を見られるダッシュボードも作って」と AI に伝えれば、外部送信ゼロのまま LAN 限定の監視ダッシュボード付きにできます。
>    - **画質・閾値**: 解像度（`320x240` または `640x480`）、顔の割合（閾値 `0.05`〜`0.07` 等）、対象アプリ（YouTube のみ / Netflix 追加など）は部屋の広さや端末スペックに合わせて AI と相談しながら調整してください。

---

```markdown
# 指示: Android TV用「近づきすぎ防止・画面暗転アプリ」の作成とWi-Fiデプロイ

## ゴール
Android TV（メモリ1GB程度の低スペック機想定）に USB Web カメラを接続し、子供の顔がテレビに近づきすぎたら **裏で再生中の YouTube の映像・音声・リモコン操作を一切止めずに画面だけを真っ黒に暗転させる** 個人用 Android アプリをゼロから作成し、同じローカル Wi-Fi 経由の ADB で実機インストール・権限付与・動作確認まで行ってください。

## 前提・環境
- 開発PCとターゲットの Android TV は **同じ Wi-Fi ネットワーク** に接続済み
- パッケージ名: `com.example.tvproximity`
- 言語 / ビルド: Kotlin / Gradle (Kotlin DSL)
- ターゲット TV の IP アドレス: 未指定の場合はローカル Wi-Fi の ARP / ポート `5555` スキャンまたは mDNS（`_androidtvremote2._tcp` 等）から自動探索し、見つからなければユーザーに確認する

## ユーザーとの進め方（重要・最初に希望を確認）
実装前に、またはデバッグ調整の段階で以下の希望をユーザーに確認し、好みに合わせて構成を選んでください：
1. **プライバシー / デバッグ方式の選択**
   - **A. 完全オフラインモード（既定）**: `INTERNET` / `ACCESS_NETWORK_STATE` 権限を APK から完全削除し、OS レベルで一切の通信を不可にする。調整時は TV 右上のデバッグ小窓（`--ez debug_hud true`）と ADB logcat を使う。
   - **B. ローカル LAN 監視ダッシュボードモード（希望者向け）**: 自宅 Wi-Fi（LAN）内からのアクセス限定で軽量 HTTP サーバー（ポート `8765`）を内蔵し、PC / スマホのブラウザからリアルタイムログ・ステータス確認・閾値ライブ変更・オンデマンドのデバッグ映像（顔枠＋`ratio`）を見られるようにする。TV 画面にはデバッグ小窓を出さない。
2. **解析解像度**: 低スペック重視なら `320x240`、遠距離の検出精度重視なら `640x480`（メモリ約 51MB 程度で動作）。
3. **閾値・対象アプリ**: 家の環境・カメラ画角・子供の体格で最適値が変わるため、まずはデバッグ表示で `ratio` を見ながら閾値（`0.05`〜`0.07` 等）を微調整し、完了後に本番運用へ切り替える。

## 機能要件
1. **バックグラウンド監視 (`ProximityMonitorService`) & Camera2 動的カメラ ID 取得（重要）**
   - `LifecycleService` を継承した Foreground Service（`foregroundServiceType="camera"`）として動作する。
   - **CameraX は使わず Camera2 API（`CameraManager` + `ImageReader(YUV_420_888)`）を直接制御する**。CameraX（`ProcessCameraProvider`）は初回起動時のカメラ一覧をキャッシュする癖があり、Android TV のスリープ復帰や USB カメラ抜き差しで ID が変わったとき・0 台になったときに `OPENING` のままハングしやすいため。
   - 監視開始のたびに `cameraManager.cameraIdList` をライブ取得し、**その瞬間に刺さっているカメラ ID（`firstOrNull()`）を動的に選んで開く**（カメラ ID を固定しない）。
   - `StreamConfigurationMap.getOutputSizes(ImageFormat.YUV_420_888)` から指定解像度（`320x240` または `640x480`）に最も近いサイズを選択し、`ImageReader` から取得したフレームを **Google ML Kit Face Detection**（`com.google.mlkit:face-detection`、モデル同梱版、`PERFORMANCE_MODE_FAST`、`minFaceSize = 0.03f`）へ直接渡して端末内完結（Edge AI）で顔検出を行う。
   - **実機ハマりポイント対策（必須）**:
     - Camera2 の全操作（`cameraIdList`、`registerAvailabilityCallback`、`openCamera`、`createCaptureSession`、`ImageReader`）は **専用の `HandlerThread`（バックグラウンド）で実行し、メインスレッドを絶対にブロックしない**（低スペック TV ではスリープ復帰直後に `cameraserver` が遅延することがある）。
     - **`AvailabilityCallback.onCameraUnavailable` で自カメラを閉じてはいけない**: Android OS は **自分自身が `openCamera()` した瞬間にも `onCameraUnavailable` を発火する** ため、ここで閉じると「開く→即閉じる」の無限ループになる。本当の切断・エラーは `CameraDevice.StateCallback.onDisconnected` / `onError` で処理してクリーンアップ・再接続する。
     - **0 台待機 & フレーム途絶ウォッチドッグ**: `cameraIdList` が空のときは `WAIT_CAMERA_DEVICE` として待機し、`onCameraAvailable` または 2 秒ポーリングで復帰を検知したら自動で開き直す。また、カメラを開いてから 12 秒以上フレームが来ない場合も自動で `close` → 動的再オープンを試みる。
     - **Android 11+ `BootReceiver` の `CAMERA_DISABLED`（`error=3`）対策（必須）**: Android 11 以降では `BootReceiver` からバックグラウンドでカメラ FGS を直接起動すると `allowWhileInUsePermissionInFgs=false` となり `CAMERA_DISABLED by policy` でカメラが開けない。`SYSTEM_ALERT_WINDOW` 許可時は `BootReceiver` から透明 `MainActivity`（`FLAG_ACTIVITY_NEW_TASK`）経由で起動し、さらに実行中に `CAMERA_DISABLED` / `error=3` を検知した場合もクールダウン付きで透明 `MainActivity` を起動して自動復旧する。
2. **低スペック TV 向けの負荷対策**
   - 解析解像度は `320x240` または `640x480` に制限する。
   - 毎フレーム解析せず **700ms に 1 回** に間引いて ML Kit へ渡す（それ以外のフレームは即座に `image.close()` する）。
3. **家庭向けの距離判定・暗転オーバーレイ**
   - **複数顔対応（背の低い顔優先）**: 複数の顔が映った場合、画面下側（一番下の顔から縦 15% 以内）にいる顔を監視対象とし、高い位置にいる立っている大人などは無視する。
   - 監視対象の顔バウンディングボックス横幅が映像横幅の **5%〜6%（初期値 `0.06f`）以上** になったら「近すぎ」と判定する。再ビルドせずに調整できるよう Intent extra（`--ef threshold 0.06`）や LAN ダッシュボード（モード B 時）でライブ変更可能にする。
   - `WindowManager` に `TYPE_APPLICATION_OVERLAY` で全画面の真っ黒な `View` を追加し、**`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN`** を必ず付与して裏の再生・音声・リモコン操作を妨げない。
   - **デバウンス**: 親が前を一瞬横切っただけの誤爆を防ぐため、近すぎが **1.2 秒** 連続したら暗転し、離れてから **2.5 秒** 連続で未検知なら暗転を解除する。
4. **プライバシー & デバッグ機能（ユーザーの選択に応じて実装）**
   - **モード A（完全オフライン・既定）**:
     - カメラフレームの保存や外部送信は一切行わない。
     - `AndroidManifest.xml` で `tools:node="remove"` を使い、`android.permission.INTERNET` と `android.permission.ACCESS_NETWORK_STATE` を APK から強制削除して OS レベルで外部通信不可にする。
     - 起動時 Intent extra `--ez debug_hud true` のときだけ、TV 右上に解析フレーム映像＋顔枠＋`ratio` を小窓表示する（通常起動 `false` では一切描画・変換しない）。
   - **モード B（ローカル LAN 監視ダッシュボード・希望時）**:
     - TV 画面右上のデバッグ小窓は出さず、代わりに TV 内に軽量な `ServerSocket` ベースの **ローカル HTTP サーバー（ポート `8765`）** を内蔵する。
     - **LAN 限定ガード**: 接続元 `InetAddress` がプライベート IP（RFC1918 / ULA）またはループバック以外なら `403 Forbidden` で即切断する。
     - `GET /`（ブラウザダッシュボード：家族向けの簡易操作モード［言語切替・状態表示・再起動して直すボタン・カメラ確認・距離プリセット］をメインにし、詳細ステータス・SSE ログ・NDJSON 保存・カメラ再認識は `Dev` ボタンで折りたたむ）、`GET /events`（SSE リアルタイムログ、有界キューで非同期配信しカメラ処理スレッドをブロックしない）、`GET /status`（診断 JSON）、`GET /logs`（直近 500 件 / `?format=ndjson`）、`POST /config`（`threshold` / `youtubeOnly` / `requirePlayback` / `action=reconnect_camera|restart_service|reevaluate` のライブ反映）、`GET /debug/frame.jpg`（オンデマンド最新フレーム JPEG）。
     - **オンデマンド映像配信**: ダッシュボードで「デバッグ映像: ON」にしている間（直近数秒以内に `/debug/frame.jpg` がリクエストされた間）だけオンメモリで JPEG 生成し、ブラウザの `<canvas>` に顔枠＋`ratio` を重ねて表示する。通常時は JPEG 生成ゼロ負荷・ディスク保存なし。
     - **ML Kit 外部テレメトリ遮断（必須）**: `INTERNET` 権限を有効にすると ML Kit 同梱の Firebase DataTransport が裏で `firebaselogging.googleapis.com` へログ送信しようとするため、`AndroidManifest.xml` で以下を `tools:node="remove"` して外部送信を完全に無効化する：
       - `com.google.android.datatransport.runtime.backends.TransportBackendDiscovery`
       - `com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService`
       - `com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver`
5. **待機中のカメラ LED 点灯防止 & 自動起動**
   - **画面 ON（`PowerManager.isInteractive`）** かつ **YouTube（`com.google.android.youtube.tv` / `tvkids`）が前面（`UsageStatsManager`）** かつ **メディア再生中（`AudioManager`）** のときだけカメラを開く。
   - スタンバイ（`ACTION_SCREEN_OFF`）や別アプリへ移動した瞬間に即カメラを閉じ、YouTube 内で一時停止・終了した場合は 10 秒猶予後にカメラを解放して Web カメラ LED を消灯する。
   - `BootReceiver`（`BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `MY_PACKAGE_REPLACED`）で TV 再起動時も自動起動する。
   - `MainActivity`: 起動したら `ProximityMonitorService` を開始して即 `finish()` する。`camera` / `leanback` / `touchscreen` はすべて `required="false"` とし、`LAUNCHER` と `LEANBACK_LAUNCHER` を宣言する。

## ビルド〜ローカル Wi-Fi ADB デプロイ & 実機検証手順（エージェントが実行）
1. プロジェクト一式（Gradle Wrapper 含む）を作成し、`./gradlew assembleDebug` でビルド成功を確認する。
2. ローカル Wi-Fi 経由で TV に接続し、インストール・権限付与・起動を行う（初回接続時は TV 画面で許可ダイアログが出るのでユーザーに承認を促す）：
   ```sh
   adb connect <TV_IP>:5555
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb shell pm grant com.example.tvproximity android.permission.CAMERA
   adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
   adb shell appops set com.example.tvproximity GET_USAGE_STATS allow
   adb shell am start -n com.example.tvproximity/.MainActivity
   ```
3. 動作確認を行う：
   - **モード A の場合**: `adb shell dumpsys package com.example.tvproximity | grep android.permission.` で `INTERNET` 権限がゼロであることと、`adb logcat -s TvProximity:D AndroidRuntime:E` で顔検出 `ratio` が出ていることを確認する。
   - **モード B の場合**: `curl -s http://<TV_IP>:8765/status` と `curl -s "http://<TV_IP>:8765/logs?format=ndjson&limit=20"` で権限・カメラ ID・顔検出ログが正常に動いていることを確認し、`adb logcat` で Firebase DataTransport が無効化（`Transport backend 'cct' is not registered`）されていることを確認する。ホーム画面にいる場合は一時的に `POST /config` で `{"youtubeOnly":false,"requirePlayback":false}` にして顔検出と `/debug/frame.jpg` を検証し、確認後に `true` へ戻す。
4. **もし `/dev/video0` はあるのに `dumpsys media.camera` が `Number of camera devices: 0` のまま USB 抜き差しでも戻らない場合**: Android TV の外部カメラ HAL（MediaTek External Camera Provider 等）がスリープ復帰や接触不良の連続で固まっているため、ユーザーに確認のうえ `adb reboot` で TV を再起動し、再起動後にカメラ認識・顔検出ログの復帰を確認する。
```
