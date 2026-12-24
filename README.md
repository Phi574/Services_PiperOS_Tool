# PiperOS Services

## ⬇️ Tải bản mới nhất

### [**Tải PiperOS Services bản mới nhất**](https://github.com/Phi574/Services_PiperOS_Tool/releases/latest)

PiperOS gồm **3 ứng dụng phải cài đủ**: **Tool** (ứng dụng chính) + **SDK** (lớp trung gian) + **Services** (dịch vụ nền, repo này). Cài theo thứ tự **SDK → Services → Tool**, cài đè lên bản cũ và **không gỡ ứng dụng cũ**.

| Thứ tự cài | Ứng dụng | Tải bản mới nhất |
|---|---|---|
| 1 | PiperOS SDK | [Tải SDK](https://github.com/Phi574/SDK_PiperOS_Tool/releases/latest) |
| 2 | PiperOS Services | [Tải Services](https://github.com/Phi574/Services_PiperOS_Tool/releases/latest) |
| 3 | PiperOS Tool | [Tải Tool](https://github.com/Phi574/PiperOSTool-Android/releases/latest) |

**Bản mới nhất: Services 1.0.7** (versionCode 107), đi kèm PiperOS Tool 4.0.6 và SDK 1.0.7. Yêu cầu **Android 11 trở lên**. Đã có PiperOS trên máy thì cập nhật ngay trong app (**PiperOS Tool → Cài đặt → Cập nhật**) là dễ nhất — app tự cài đủ cả ba theo đúng thứ tự.

Trong mục **Assets** của trang phát hành, file cần cài là `.apk`; file `.apk.idsig` là chữ ký V4 đi kèm và `.apk.sha256` để kiểm tra tính nguyên vẹn, không cần bấm cài.

## Services là gì?

PiperOS Services là dịch vụ nền đi kèm PiperOS Tool, nhận yêu cầu từ Tool qua SDK (kiến trúc **Tool → SDK → Services**). Đây là nơi chạy engine **Âm thanh Turbo / BUFF LOA XIAOMI**, lõi **Trợ lý điện thoại** và các tác vụ hệ thống đã được xác thực.

- Services không có biểu tượng ở màn hình chính; bảng điều khiển Material 3 Expressive (trạng thái kết nối, quyền, nhật ký tiến trình) mở từ **PiperOS Tool → Cài đặt**.
- Services API 3; hỗ trợ Android 11 (API 30) trở lên, target Android 17 QPR2 (API 37.2).
- PiperOS Tool 4.0.6 yêu cầu Services **1.0.7 trở lên**.
- Âm thanh Turbo dùng hiệu ứng âm thanh đầu ra công khai của Android khi thiết bị hỗ trợ; phần tinh chỉnh hãng ngoài là mô phỏng EQ và được ghi rõ trong app.

## Ba repository liên kết

- [PiperOS Tool Android](https://github.com/Phi574/PiperOSTool-Android) — ứng dụng chính, giữ tài khoản/quyền và là host dịch vụ tin cậy.
- [PiperOS SDK](https://github.com/Phi574/SDK_PiperOS_Tool) — thư viện AAR client và APK runtime của SDK.
- [PiperOS Services](https://github.com/Phi574/Services_PiperOS_Tool) — repo này: APK dịch vụ nền đi kèm.

SDK bind tới package này bằng intent tường minh và kiểm tra danh tính ký của Services. Các thao tác nhạy cảm chỉ được chấp nhận từ lineage chứng chỉ PiperOS Tool tin cậy. Services chuyển công việc đã được phê duyệt về PiperOS Tool, nơi giữ dữ liệu tài khoản và quyền Android.

## Build

- Release APK: `gradlew :services-app:assembleRelease`
- Ký APK bằng lineage riêng của Services (v1/v2/v3/v3.1/v3.2), script kiểm chứng và xuất chữ ký V4 `.idsig`: `scripts\sign-release.ps1 -ApkPath services-app\build\outputs\apk\release\services-app-release.apk`

Services dùng danh tính ký riêng, tách khỏi PiperOS Tool và SDK. Signing properties, keystore, chứng chỉ và lineage nằm ngoài Git tại `%USERPROFILE%\.android\PiperOS\Services\`. Khi phát hành, đăng APK kèm đúng `.idsig` của nó; không trộn sidecar của các bản build khác nhau.
