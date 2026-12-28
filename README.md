# LPTube Car — Ứng Dụng Giải Trí Nhạc & Video Cho Màn Hình Android Ô Tô

Ứng dụng nghe nhạc & xem video siêu nhẹ chuyên dụng cho **màn hình Android trên ô tô**, tương thích toàn diện từ **Android 6.0 (API 23)** cấu hình thấp RAM 1–2 GB đến **Android 15 (API 35)**, với lõi mạng **Rust TLS (`rustls`)** chống lỗi chứng chỉ cũ trên đầu xe đời thấp.

---

## 📥 Tải File APK Mới Nhất (Cài Trực Tiếp Lên Màn Hình Ô Tô)

> Các liên kết dưới đây luôn tự động trỏ tới **phiên bản phát hành mới nhất** trên GitHub Releases:

| Phiên bản APK | Phù hợp với thiết bị | Dung lượng | Tải ngay |
| :--- | :--- | :---: | :---: |
| **Universal (Khuyên dùng)** | Cài được cho **mọi màn hình Android ô tô** (32-bit, 64-bit, Intel) | ~9.2 MB | [⬇️ Tải `LPTube-Car-universal.apk`](https://github.com/yamitnb/LPTube-Car/releases/latest/download/LPTube-Car-universal.apk) |
| **ARM64 (`arm64-v8a`)** | Đầu Android 64-bit đời mới (Zestech, OledPro, Teyes, Gotech, UIS7862...) | ~5.4 MB | [⬇️ Tải `LPTube-Car-arm64-v8a.apk`](https://github.com/yamitnb/LPTube-Car/releases/latest/download/LPTube-Car-arm64-v8a.apk) |
| **ARM32 (`armeabi-v7a`)** | Đầu Android 6.0 – 9.0 chip 32-bit cấu hình nhẹ RAM 1–2 GB | ~5.0 MB | [⬇️ Tải `LPTube-Car-armeabi-v7a-android6.apk`](https://github.com/yamitnb/LPTube-Car/releases/latest/download/LPTube-Car-armeabi-v7a-android6.apk) |
| **Intel x86_64** | Đầu Android Intel / Giả lập 64-bit | ~5.4 MB | [⬇️ Tải `LPTube-Car-x86_64-intel-car.apk`](https://github.com/yamitnb/LPTube-Car/releases/latest/download/LPTube-Car-x86_64-intel-car.apk) |
| **Intel x86** | Đầu Android Intel 32-bit | ~5.3 MB | [⬇️ Tải `LPTube-Car-x86-intel-car.apk`](https://github.com/yamitnb/LPTube-Car/releases/latest/download/LPTube-Car-x86-intel-car.apk) |

👉 Xem toàn bộ lịch sử phiên bản & ghi chú cập nhật tại: **[GitHub Releases](https://github.com/yamitnb/LPTube-Car/releases)**

---

## ✨ Tính Năng Nổi Bật

- **🔄 Cập nhật trực tiếp trong ứng dụng (Update In-App):** Tự kiểm tra phiên bản mới từ GitHub Releases qua Rust TLS (chạy tốt cả Android 6), tự chọn đúng file APK nhẹ nhất theo chip đầu xe (~5 MB), tải ngay trong app có thanh `%` tiến trình và bấm **Cài Đặt Ngay** để nâng cấp đè mà không mất tài khoản hay danh sách nhạc.
- **🎯 Chế độ độc lập 1 tính năng tại một thời điểm:** Dùng **USB & Bộ Nhớ** sẽ tự tắt YouTube & Bluetooth; dùng **YouTube** tự tắt Bộ nhớ & Bluetooth; dùng **Bluetooth** tự dừng hẳn Bộ nhớ & YouTube đồng thời nhả hoàn toàn `AudioFocus` để nhạc từ điện thoại phát mượt mà không bị ngắt.
- **💾 Nghe nhạc & xem video Offline (USB / Bộ nhớ xe):** Quét tự động `MP3, M4A, FLAC, WAV, OGG, OPUS, MP4, MKV, AVI, MOV` trên cả bộ nhớ trong lẫn USB OTG, có trình duyệt chọn thư mục trực tiếp trong app và hiển thị ảnh bìa gốc của bài nhạc (mặc định logo LP nếu bài không có ảnh).
- **▶️ YouTube + Đăng nhập Google bằng Mã QR:** Quét QR bằng điện thoại trong 5 giây (không cần CH Play) để đồng bộ **Dành cho bạn, Kênh đăng ký, Video đã thích, Lịch sử xem & Playlist**; hỗ trợ chế độ **Chỉ Nhạc (Audio-Only)** tiết kiệm 85% 4G, **Toàn màn hình Video 100% + Zoom 2 ngón (1.0x–2.5x)** và **Tải nhạc/video về bộ nhớ xem Offline** (`M4A / 360p / 720p`).
- **📱 Nhạc Bluetooth từ điện thoại:** Hiển thị danh sách điện thoại đã ghép nối, kết nối âm thanh A2DP, điều khiển qua bài/dừng phát và **xóa/hủy ghép nối thiết bị Bluetooth** trực tiếp khỏi danh sách.
- **🚘 Tối ưu thực chiến cho màn hình ô tô:** Giao diện sáng theo bộ nhận diện thương hiệu **LP**, tự thích ứng mọi tỉ lệ màn hình (`800×480` → `1024×600` → `1280×720` → `1920×720` → `2K QLED`), hỗ trợ **Chia đôi màn hình 50/50 với Bản đồ**, **Audio Ducking 25%** khi bản đồ đọc chỉ dẫn và đầy đủ **Phím bấm Vô lăng (SWC)**.

---

## ⚙️ Tự Động Build & Ký APK Qua GitHub Actions

Workflow [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) tự động biên dịch lõi Rust (`liblptube_core.so`, NDK API 23 cho 4 kiến trúc CPU), chạy kiểm thử, ký số APK (v1 + v2 cho Android 6–15) và phát hành bản Release mỗi khi đẩy tag `v*`.
