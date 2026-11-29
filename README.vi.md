<div align="center">

# tv-proximity

**Ứng dụng AI chạy trực tiếp trên Android TV giúp tự động làm tối màn hình khi trẻ ngồi quá gần TV**  
Tự động phủ lớp màn hình đen khi bé tiến quá gần TV — không tạm dừng YouTube, không tắt âm thanh và không chặn điều khiển từ xa.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android CI](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml/badge.svg)](https://github.com/nihei1206/tv-proximity/actions/workflows/android-ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![Kotlin](https://img.shields.io/badge/Kotlin-Camera2%20%2B%20ML%20Kit-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)

[日本語](README.md) | [English](README.en.md) | [中文](README.zh.md) | [한국어](README.ko.md) | [Tiếng Việt](README.vi.md)

<br />

[![Xem video demo](https://img.youtube.com/vi/J_7NcY565uU/hqdefault.jpg)](https://youtu.be/J_7NcY565uU)

*Video demo (âm thanh tiếng Nhật · có phụ đề tiếng Anh / tiếng Hàn / tiếng Việt)*

</div>

---

## Tính năng chính

- **Màn hình đen không làm gián đoạn video**: Sử dụng `TYPE_APPLICATION_OVERLAY` kèm `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN` để YouTube, âm thanh và remote vẫn hoạt động bình thường phía sau.
- **100% nhận diện khuôn mặt trên thiết bị (On-device AI)**: Chạy Google ML Kit Face Detection cục bộ trên TV, không gửi dữ liệu lên cloud. Các thành phần gửi log của Firebase DataTransport cũng đã bị loại bỏ bằng `tools:node="remove"` trong `AndroidManifest.xml`.
- **Siêu nhẹ cho Android TV cấu hình thấp (~51 MB RAM)**: Đã chạy thực tế trên Android TV RAM 1 GB. Dùng Camera2 API + `ImageReader` (`640x480` `YUV_420_888`), xử lý 1 khung hình mỗi `700 ms`.
- **Tự động nhận ID camera USB & phục hồi**: Mỗi lần mở đều đọc `cameraManager.cameraIdList` để chọn đúng camera USB đang cắm, kèm watchdog 12 giây để tự mở lại khi bị treo sau khi TV ngủ dậy.
- **Tối ưu cho phòng khách gia đình**:
  - **Ưu tiên khuôn mặt ở vị trí thấp (trẻ nhỏ)**: Khi có nhiều khuôn mặt, ứng dụng ưu tiên trẻ ngồi thấp phía trước và bỏ qua người lớn đứng phía sau.
  - **Chống kích hoạt nhầm khi đi ngang qua**: Chỉ làm tối sau `1.2 giây` ở quá gần liên tục và mở lại sau `2.5 giây` khi bé lùi ra xa.
  - **Tắt đèn LED webcam khi không xem YouTube**: Chỉ mở camera khi màn hình TV đang bật, YouTube (`youtube.tv` / `tvkids`) đang ở tiền cảnh và video đang phát (tự đóng sau 10 giây khi tạm dừng).
- **Dashboard giám sát nội bộ qua LAN (`:8765`)**: Xem log thời gian thực (SSE), trạng thái hệ thống, chỉnh ngưỡng khoảng cách trực tiếp và bật khung hình debug `640x480` có khung nhận diện khuôn mặt ngay trên trình duyệt điện thoại/PC trong cùng mạng Wi-Fi (khi tắt không tốn tài nguyên mã hóa JPEG).

## Lưu ý về quyền riêng tư & bảo mật

- **Không gửi dữ liệu ra Internet**: Toàn bộ nhận diện chạy trên thiết bị và đã chặn Firebase DataTransport trong manifest.
- **Chỉ dùng trong mạng Wi-Fi gia đình tin cậy**: Máy chủ HTTP nội bộ (`:8765`) chặn mọi IP không thuộc mạng nội bộ/loopback (`403 Forbidden`), nhưng **không yêu cầu mật khẩu trong cùng mạng LAN**. Không sử dụng trên Wi-Fi công cộng hoặc mạng dùng chung.
- **Muốn chế độ ngoại tuyến hoàn toàn?** Gỡ khởi chạy `LocalTelemetryServer` và thêm `tools:node="remove"` cho `INTERNET` và `ACCESS_NETWORK_STATE` trong `AndroidManifest.xml`.
- **Điều khoản thư viện bên thứ ba**: Mã nguồn dự án theo giấy phép MIT; Google ML Kit Face Detection SDK tuân theo điều khoản dịch vụ của Google ML Kit.

## Build & Cài đặt qua Wi-Fi ADB

Yêu cầu JDK 17 và Android SDK (`compileSdk 35`).

```sh
git clone https://github.com/nihei1206/tv-proximity.git
cd tv-proximity

# Tùy chọn nếu dùng mise
mise trust mise.toml && mise install

export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew assembleDebug
```

Thay `<TV_IP>` bằng địa chỉ IP nội bộ của Android TV:

```sh
adb connect <TV_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk

adb shell pm grant com.example.tvproximity android.permission.CAMERA
adb shell appops set com.example.tvproximity SYSTEM_ALERT_WINDOW allow
adb shell appops set com.example.tvproximity GET_USAGE_STATS allow

adb shell am start -n com.example.tvproximity/.MainActivity
```

## Dashboard & Log thời gian thực qua LAN

- **Trình duyệt**: `http://<TV_IP>:8765/` (bật/tắt khung hình debug `640x480` kèm khung mặt, chỉnh `threshold` trực tiếp)
- **Luồng log SSE**: `curl -N http://<TV_IP>:8765/events`
- **Trạng thái JSON**: `curl -s http://<TV_IP>:8765/status | jq .`
- **Tải log gần nhất (NDJSON)**: `curl -s "http://<TV_IP>:8765/logs?format=ndjson" -o proximity-logs.ndjson`

## Khắc phục sự cố

- **Vẫn báo `WAIT_CAMERA_DEVICE` (0 camera) dù đã rút cắm lại webcam**:  
  Trên một số Android TV giá rẻ (như MediaTek external camera HAL), dịch vụ camera của hệ điều hành có thể bị treo sau khi TV bật lại từ chế độ chờ. Chạy `adb reboot` hoặc khởi động lại TV trong phần Cài đặt để khôi phục.

## Prompt cho AI Coding Agent

Nếu muốn dùng AI coding agent để tùy biến theo TV nhà bạn, hãy xem [docs/distribution-prompt.md](docs/distribution-prompt.md).

## License

MIT License — xem chi tiết tại [LICENSE](LICENSE).
