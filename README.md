# LPTube Car — Sport Red Edition

Ứng dụng giải trí âm thanh & video siêu nhẹ chuyên dụng cho **Màn hình Android trên ô tô** (hỗ trợ đầy đủ từ **Android 6.0 API 23** cấu hình thấp RAM 1–2 GB đến **Android 15**):

- **Nghe nhạc & xem video Offline từ cổng USB / Bộ nhớ xe:** Quét tự động `MP3, M4A, FLAC, WAV, MP4, MKV` trên cả bộ nhớ trong và USB cắm hộc xe (`/storage/udisk*`, USB OTG), tự cập nhật khi cắm/rút USB.
- **Kết nối & Đăng nhập Google cho YouTube bằng Mã QR:** Quét QR bằng điện thoại trong 5 giây (không cần CH Play / Google Play Services trên đầu xe) để đồng bộ **Đề xuất riêng, Kênh đăng ký, Playlist cá nhân & Lịch sử xem**, đồng thời chống chặn SIM 4G trên ô tô.
- **Chế độ `Chỉ Nhạc` (Audio-Only) tiết kiệm 85% Data 4G & mát đầu xe:** Gạt 1 chạm để chỉ tải luồng âm thanh `M4A 128kbps` cho YouTube hoặc tắt bộ giải mã hình ảnh đối với file `MP4`.
- **Tải Nhạc & Video YouTube về Bộ Nhớ Xe nghe/xem Offline:** Nút **Tải về** ngay trên từng kết quả YouTube và trên khung đang phát (chọn 1 chạm: *Nhạc M4A*, *Video MP4 360p* hoặc *Video MP4 720p HD* tự động ghép hình H.264 + tiếng AAC bằng `MediaMuxer` gốc, lưu thẳng vào mục **Đã tải** trong *USB & Máy*).
- **Tối ưu thực chiến cho tài xế ô tô:**
  - Giao diện **Sport Red Ambient Cockpit** nền tối OLED chống chói ban đêm, nút bấm lớn dễ chạm khi lái, thanh tua sóng âm `Waveform` và ánh sáng nền tự đổi theo ảnh bìa bài hát (`0% GPU Shader`).
  - Hỗ trợ **Chia đôi màn hình 50/50 với Bản đồ** (*VietMap / Google Maps / Navitel*) không bị dừng hình khi chạm sang cửa sổ bản đồ.
  - Tự động **hạ nhỏ âm lượng nhạc xuống 25% (Audio Ducking)** khi Bản đồ đọc cảnh báo tốc độ, tự nâng lại 100% sau khi đọc xong.
  - Nhận đầy đủ **Phím bấm Vô lăng (SWC)** (*Qua bài, Lùi bài, Phát/Tạm dừng*) và **Tự động phát tiếp khi đề nổ máy xe**.

---

## Cách Tự Động Build File `.APK` Qua GitHub Actions

Dự án đã tích hợp sẵn workflow [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) tự động biên dịch lõi Rust (`liblptube_core.so` với NDK API 23) và ký số (v1 + v2 Signature cho Android 6.0+) trên máy chủ GitHub mà không cần cài Android Studio vào máy tính.

### Bước 1: Đẩy mã nguồn lên GitHub
Mở PowerShell tại thư mục dự án và chạy:

```powershell
git init
git add .
git commit -m "Initial release: LPTube Car Sport Red"
git branch -M main
git remote add origin https://github.com/<TEN_GITHUB_CUA_BAN>/LPTube-Car.git
git push -u origin main
```

### Bước 2: Tải file `.apk` cài lên màn hình ô tô
1. Mở trang GitHub repository của bạn → vào tab **Actions**.
2. Bấm vào lượt chạy **Build LPTube Car APK** vừa hoàn tất (dấu tích xanh).
3. Cuộn xuống mục **Artifacts** → tải gói **`LPTube-Car-APK`** (bên trong gồm 3 file):
   - **`LPTube-Car-universal.apk`** *(Khuyên dùng)*: Cài được cho mọi loại màn hình Android ô tô (cả chip 32-bit lẫn 64-bit).
   - **`LPTube-Car-armeabi-v7a-android6.apk`**: Bản siêu gọn (~6 MB) tối ưu riêng cho đầu Android 6.0 / 8.1 chip 32-bit RAM 1–2 GB.
   - **`LPTube-Car-arm64-v8a.apk`**: Bản siêu gọn (~7 MB) tối ưu riêng cho đầu Android 10+ chip 64-bit đời mới.
4. Chép file `.apk` vào USB, cắm vào cổng USB của màn hình ô tô và mở *Quản lý File* trên xe để cài đặt.
