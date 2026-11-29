<div align="center">

# tv-proximity

**Android TV용 온디바이스 AI TV 시청 거리 감지 · 화면 암전 앱**  
아이가 TV에 너무 가까이 다가가면 YouTube 재생·소리·리모컨 조작을 멈추지 않고 화면만 자동으로 검게 가려줍니다.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android CI](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml/badge.svg)](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![Kotlin](https://img.shields.io/badge/Kotlin-Camera2%20%2B%20ML%20Kit-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)

[日本語](README.md) | [English](README.en.md) | [中文](README.zh.md) | [한국어](README.ko.md) | [Tiếng Việt](README.vi.md)

<br />

[![데모 영상 보기](https://img.youtube.com/vi/J_7NcY565uU/hqdefault.jpg)](https://youtu.be/J_7NcY565uU)

*데모 영상 (일본어 음성 · 영어 / 한국어 / 베트남어 자막 지원)*

</div>

---

## 주요 기능

- **재생을 방해하지 않는 블랙 오버레이**: `TYPE_APPLICATION_OVERLAY`와 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN`을 사용해 YouTube 영상·소리·리모컨 조작을 전혀 멈추지 않고 화면만 검게 덮습니다.
- **100% 온디바이스 얼굴 감지**: Google ML Kit Face Detection을 TV 기기 내부에서만 실행합니다. ML Kit에 포함된 Firebase DataTransport 외부 전송 컴포넌트도 `AndroidManifest.xml`에서 `tools:node="remove"`로 차단했습니다.
- **저사양 TV용 초경량 설계 (약 51 MB)**: RAM 1 GB 보급형 Android TV 실측 약 51 MB. Camera2 API + `ImageReader` (`640x480` `YUV_420_888`)를 700 ms 간격으로 분석합니다.
- **USB 카메라 ID 동적 감지 및 자동 복구**: 실행할 때마다 `cameraManager.cameraIdList`에서 현재 연결된 카메라 ID를 동적으로 선택하며, 12초 프레임 중단 워치독으로 대기 모드 복귀나 재연결에도 대응합니다.
- **거실 환경 맞춤 기능**:
  - **낮은 위치 얼굴 우선**: 여러 얼굴이 감지되면 화면 아래쪽(키가 작은 아이)을 우선 판정하고 뒤에 서 있는 어른은 무시합니다.
  - **지나감 방지 디바운스**: `1.2초` 연속 가까울 때만 암전하고, 멀어진 뒤 `2.5초` 연속 미감지 시 해제합니다.
  - **대기 중 웹캠 LED 꺼짐**: TV 화면 ON + YouTube(`youtube.tv` / `tvkids`) 실행 + 재생 중일 때만 카메라를 엽니다(일시정지 후 10초 뒤 해제).
- **로컬 LAN 실시간 대시보드 (`:8765`)**: 같은 Wi-Fi의 PC/스마트폰 브라우저에서 실시간 로그(SSE), 상태 JSON, 임계값 실시간 변경, 온디맨드 `640x480` 디버그 영상(얼굴 박스 + `ratio`)을 확인할 수 있습니다(평소에는 JPEG 인코딩 부하 없음).

## 개인정보 및 보안 안내

- **외부 전송 없음**: 모든 얼굴 감지는 온디바이스로 동작하며 Firebase DataTransport 외부 업로드도 매니페스트에서 제거했습니다.
- **신뢰할 수 있는 집 Wi-Fi 전용**: 내장 HTTP 대시보드(`:8765`)는 사설 IP / 루프백 외의 접속을 `403`으로 차단하지만, **같은 LAN 내에서는 별도 인증이 없습니다**. 공용 Wi-Fi나 공유 네트워크에서는 사용하지 마세요.
- **완전 오프라인 모드를 원할 경우**: `LocalTelemetryServer` 실행을 제거하고 `AndroidManifest.xml`에서 `INTERNET` / `ACCESS_NETWORK_STATE`에 `tools:node="remove"`를 추가하면 OS 레벨에서 모든 통신을 차단할 수 있습니다.
- **서드파티 라이선스**: 본 저장소 코드는 MIT 라이선스이며, Google ML Kit Face Detection SDK는 Google ML Kit 이용약관을 따릅니다.

## 빌드 및 Wi-Fi ADB 설치

JDK 17과 Android SDK (`compileSdk 35`)가 필요합니다.

```sh
git clone https://github.com/nihei1206/tv-proximity.git
cd tv-proximity

# mise 사용 시 (선택)
mise trust mise.toml && mise install

export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew assembleDebug
```

`<TV_IP>`를 Android TV의 로컬 IP로 바꿔 설치합니다:

```sh
adb connect <TV_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk

adb shell pm grant com.example.tvproximity android.permission.CAMERA
adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
adb shell appops set com.example.tvproximity GET_USAGE_STATS allow

adb shell am start -n com.example.tvproximity/.MainActivity
```

## 로컬 LAN 대시보드 & 실시간 로그

- **브라우저 대시보드**: `http://<TV_IP>:8765/` (`640x480` 디버그 영상 + 얼굴 박스 토글, `threshold` 실시간 조정)
- **SSE 실시간 로그**: `curl -N http://<TV_IP>:8765/events`
- **상태 JSON**: `curl -s http://<TV_IP>:8765/status | jq .`
- **최근 로그 저장 (NDJSON)**: `curl -s "http://<TV_IP>:8765/logs?format=ndjson" -o proximity-logs.ndjson`

## 문제 해결

- **USB 카메라를 다시 꽂아도 `WAIT_CAMERA_DEVICE` (카메라 0대)가 유지될 때**:  
  일부 저사양 Android TV(MediaTek 외부 카메라 HAL 등)에서는 대기 모드 복귀나 잦은 USB 재연결 후 OS 카메라 서비스가 멈출 수 있습니다. `adb reboot` 또는 TV 설정에서 재부팅하면 복구됩니다.

## AI 에이전트용 재현 프롬프트

AI 코딩 에이전트로 집 환경에 맞게 커스터마이징하려면 [docs/distribution-prompt.md](docs/distribution-prompt.md)를 참고하세요.

## License

MIT License — 자세한 내용은 [LICENSE](LICENSE)를 참고하세요.
