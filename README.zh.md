<div align="center">

# tv-proximity

**面向 Android TV 的端侧 AI 防贴屏 · 自动黑屏应用**  
当孩子离电视太近时，自动覆盖全屏黑色遮罩——不暂停 YouTube 播放、不中断声音，也不影响遥控器操作。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android CI](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml/badge.svg)](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![Kotlin](https://img.shields.io/badge/Kotlin-Camera2%20%2B%20ML%20Kit-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)

[日本語](README.md) | [English](README.en.md) | [中文](README.zh.md) | [한국어](README.ko.md) | [Tiếng Việt](README.vi.md)

<br />

[![观看演示视频](https://img.youtube.com/vi/J_7NcY565uU/hqdefault.jpg)](https://youtu.be/J_7NcY565uU)

*演示视频（日语原声 · 支持英语 / 韩语 / 越南语字幕）*

</div>

---

## 主要特性

- **不打断播放的黑色遮罩**：使用 `TYPE_APPLICATION_OVERLAY` 搭配 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN`，在不暂停 YouTube 视频、不切断声音、不拦截遥控器操作的前提下仅覆盖黑屏。
- **100% 端侧人脸检测（On-device AI）**：在电视本地运行 Google ML Kit Face Detection，不向云端上传任何画面。同时在 `AndroidManifest.xml` 中通过 `tools:node="remove"` 移除了 Firebase DataTransport 的后台日志上传组件。
- **面向低配电视的超轻量设计（约 51 MB 内存）**：在 1 GB 内存的入门级 Android TV 上实测约 51 MB。采用 Camera2 API + `ImageReader`（`640x480` `YUV_420_888`），每 `700 ms` 抽帧分析一次。
- **动态 USB 摄像头 ID 与自动恢复**：每次打开摄像头时动态读取 `cameraManager.cameraIdList` 选择当前接入的 USB 摄像头 ID，并内置 12 秒帧中断看门狗，应对待机唤醒与摄像头重连。
- **针对家庭客厅场景优化**：
  - **低位人脸优先（儿童优先）**：检测到多张人脸时优先判定画面下方（个子较矮的孩子），忽略站在后方的大人。
  - **防路过误触防抖**：持续过近 `1.2 秒` 才黑屏，退后连续 `2.5 秒` 未触发才恢复。
  - **待机时熄灭摄像头指示灯**：仅在电视亮屏、YouTube（`youtube.tv` / `tvkids`）位于前台且正在播放视频时打开摄像头（暂停 10 秒后自动释放）。
- **局域网实时监控面板（`:8765`）**：在同一家庭 Wi-Fi 下的手机或电脑浏览器中查看实时 SSE 日志、状态 JSON、在线调节距离阈值，并可按需开启 `640x480` 调试画面（含人脸框与 `ratio`；关闭时零 JPEG 编码开销）。

## 隐私与安全说明

- **零外部数据上传**：人脸检测完全在本地运行，并已在 Manifest 中禁用 Firebase DataTransport。
- **仅限可信家庭 Wi-Fi 使用**：内置 HTTP 监控面板（`:8765`）会拒绝非私有 IP / 非本机回环的访问（返回 `403 Forbidden`），但**同一局域网内无需密码认证**。请勿在公共 Wi-Fi 或共享网络中使用。
- **如需严格完全离线版本**：移除 `LocalTelemetryServer` 启动代码，并在 `AndroidManifest.xml` 中为 `INTERNET` 与 `ACCESS_NETWORK_STATE` 添加 `tools:node="remove"` 即可在系统层面完全禁用网络权限。
- **第三方许可**：本仓库代码采用 MIT 协议开源；依赖的 Google ML Kit Face Detection SDK 需遵守 Google ML Kit 服务条款。

## 构建与 Wi-Fi ADB 安装

需要 JDK 17 与 Android SDK（`compileSdk 35`）。

```sh
git clone https://github.com/nihei1206/tv-proximity.git
cd tv-proximity

# 可选：如果使用 mise
mise trust mise.toml && mise install

export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew assembleDebug
```

将 `<TV_IP>` 替换为 Android TV 的局域网 IP：

```sh
adb connect <TV_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk

adb shell pm grant com.example.tvproximity android.permission.CAMERA
adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
adb shell appops set com.example.tvproximity GET_USAGE_STATS allow

adb shell am start -n com.example.tvproximity/.MainActivity
```

## 局域网实时监控面板与日志

- **浏览器面板**：`http://<TV_IP>:8765/`（可开关 `640x480` 人脸框调试画面、实时调整 `threshold`）
- **SSE 实时日志流**：`curl -N http://<TV_IP>:8765/events`
- **当前状态 JSON**：`curl -s http://<TV_IP>:8765/status | jq .`
- **导出最近日志（NDJSON）**：`curl -s "http://<TV_IP>:8765/logs?format=ndjson" -o proximity-logs.ndjson`

## 故障排查

- **重新插拔 USB 摄像头后仍显示 `WAIT_CAMERA_DEVICE`（0 个摄像头）**：  
  部分入门级 Android TV（如 MediaTek 外置摄像头 HAL）在待机唤醒或反复断连后可能出现系统摄像头服务卡死。执行 `adb reboot` 或在电视设置中重启电视即可恢复。

## AI 编程助手复现提示词

如需使用 AI 编程助手按自家电视环境进行定制，请参考 [docs/distribution-prompt.md](docs/distribution-prompt.md)。

## License

MIT License — 详见 [LICENSE](LICENSE)。
