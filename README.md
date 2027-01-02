# SmartText AutoClick (v2.0.0)

Ứng dụng Android quét màn hình độ trễ thấp bằng **MediaProjection API**, nhận diện chữ tiếng Việt / tiếng Anh bằng **Google ML Kit Text Recognition**, đối chiếu thông minh (`EXACT`, `CONTAINS`, `FUZZY`), và tự động nhấn có kiểm chứng qua **AccessibilityService**.

## Các nâng cấp chính (v2.0)

1. **Cấu hình trực tiếp thời gian thực (`ConfigStore` + `StateFlow`)**
   - Mọi thay đổi về từ khóa, chế độ khớp, ngưỡng, vùng quét, độ trễ và preset được áp dụng **ngay lập tức** khi dịch vụ đang chạy mà không cần dừng/bắt đầu lại.
   - Ghi đĩa DataStore được debounce (250 ms) để kéo thanh trượt mượt mà.
2. **Pipeline bất đồng bộ độ trễ thấp (`CaptureService` + `FrameBuffer`)**
   - Tách riêng luồng nhận khung hình (`HandlerThread("SmartTextCapture")`) và luồng xử lý OCR/khớp chữ/nhấn (`SmartTextPipeline`), không bao giờ chặn luồng giao diện chính.
   - Băm chữ ký khung hình trực tiếp trên `ByteBuffer` thay vì gọi `Bitmap.getPixel()` qua JNI.
   - Tái sử dụng bộ đệm `Bitmap` và `ImageReader`/`VirtualDisplay`, xử lý xoay màn hình và đổi độ phân giải qua `DisplayListener`.
   - Cơ chế single-flight OCR + chỉ xử lý khung hình mới nhất (`acquireLatestImage`), loại bỏ hoàn toàn hàng đợi OCR cũ.
3. **Quét vùng thông minh (`CoordinateMapper` + Overlay chọn vùng)**
   - Hỗ trợ quét toàn màn hình hoặc nhiều vùng mục tiêu tùy chọn.
   - Có thể **kéo chọn vùng trực tiếp trên màn hình** qua Accessibility Overlay (không cần thêm quyền `SYSTEM_ALERT_WINDOW`).
   - Vùng quét được lưu theo tọa độ chuẩn hóa `[0..1]`, tự động thích nghi khi đổi độ phân giải/xoay màn hình và quy đổi chính xác về tọa độ vật lý.
4. **So khớp nâng cao (`Matcher.kt`)**
   - Regex biên dịch sẵn + `TargetCache` không chuẩn hóa lặp lại từ khóa mỗi khung hình.
   - Bộ đệm Levenshtein `EditDistanceBuffer` không cấp phát mảng theo từng dòng và có cắt sớm theo ngưỡng.
   - `CONTAINS` tìm đoạn từ **nhỏ nhất** (hỗ trợ cả phần tử OCR bị tách/dính).
   - `FUZZY` quét theo cửa sổ từ trượt bên trong câu dài (không chỉ so toàn bộ dòng), hỗ trợ Unicode NFC tiếng Việt, ưu tiên khớp chính xác và cân nhắc độ tin cậy OCR.
   - Loại bỏ trùng lặp bằng IoU và từ chối tự động khi nhiều ứng viên có điểm quá sát nhau.
5. **Thực thi nhấn đáng tin cậy (`ClickService.kt`)**
   - Ưu tiên `AccessibilityNodeInfo.ACTION_CLICK` trên node khả dụng nhỏ nhất; dự phòng bằng cử chỉ nhấn nhanh (35 ms) có chờ `GestureResultCallback` xác thực hoàn tất/hủy.
   - Kiểm tra khóa một thao tác nhấn tại một thời điểm, kiểm tra vùng nhạy cảm/mật khẩu giao cắt, kiểm tra đổi ứng dụng và kiểm tra khung hình tươi ngay trước khi nhấn.
   - Tái chế `AccessibilityNodeInfo` an toàn trên Android < 14 để tránh rò rỉ bộ nhớ.
6. **Đo lường hiệu năng thực tế (`PerformanceProfiler.kt`)**
   - Dùng `SystemClock.elapsedRealtimeNanos()` đo từng công đoạn: Chụp màn hình, Chuẩn bị ảnh, OCR, So khớp chữ, Kiểm tra tọa độ, Thực thi nhấn, và Tổng Nhận diện → Nhấn.
   - Hiển thị giá trị thực đo (`gần nhất / TB / min / max`), công đoạn chậm nhất, số lần nhấn thành công, từ chối, khung hình nhận / xử lý / bỏ qua / rơi.

## Cấu trúc dự án

```text
SmartTextAutoClick/
├── .github/workflows/build.yml
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/vn/smarttext/
│       │   │   ├── CaptureService.kt       # Pipeline chụp màn hình, OCR single-flight, adaptive scheduler
│       │   │   ├── ClickService.kt         # AccessibilityService, kiểm chứng nhấn, nút dừng, overlay chọn vùng
│       │   │   ├── Config.kt               # Config, ScanPreset, ConfigStore (StateFlow), Live
│       │   │   ├── CoordinateMapper.kt     # ScanRegion, PixelRect, quy đổi tọa độ OCR <-> màn hình
│       │   │   ├── FrameBuffer.kt          # Tái sử dụng Bitmap & băm ByteBuffer trực tiếp
│       │   │   ├── MainActivity.kt         # Giao diện Compose tím-trắng, telemetry trực tiếp, cài đặt vùng/tốc độ
│       │   │   ├── Matcher.kt              # TargetCache, EditDistanceBuffer, EXACT/CONTAINS/FUZZY, Gate
│       │   │   └── PerformanceProfiler.kt  # Đo lường đơn điệu min/avg/max/total cho từng công đoạn
│       │   └── res/
│       │       ├── drawable/
│       │       ├── mipmap-anydpi-v26/
│       │       ├── values/strings.xml
│       │       └── xml/accessibility.xml
│       └── test/java/vn/smarttext/
│           ├── MatcherTest.kt
│           └── PipelineComponentsTest.kt
└── README.md
```

## Build cục bộ bằng Android Studio / Gradle

Yêu cầu: **JDK 17+**, **Gradle 8.9+**, **Android SDK 35**.

1. Chạy unit test:
   ```bash
   gradle testDebugUnitTest
   ```
2. Build APK debug:
   ```bash
   gradle assembleDebug
   ```
   APK xuất ra tại: `app/build/outputs/apk/debug/app-debug.apk`.

> Lưu ý: Nếu máy chưa có `gradle-wrapper.jar`, workflow GitHub Actions tại `.github/workflows/build.yml` tự tải Gradle 8.9, chạy toàn bộ unit test và đóng gói APK debug.

## Thiết lập thời gian khuyến nghị

- **Chu kỳ quét**: `50–5000 ms` (mặc định `200 ms`). Đây là lịch hẹn kiểm tra khung hình, **không phải** thời gian OCR cam kết — hãy xem mục *Hiệu năng thời gian thực* trong app để biết số đo thật trên thiết bị của bạn.
- **Trễ trước khi nhấn**: `0–3000 ms` (mặc định `0 ms`).
- **Giãn cách mỗi từ khóa**: `0–10000 ms` (mặc định `300 ms`). Có thể đặt riêng cho từng từ khóa qua nút **Riêng**.
- **Preset**: `Siêu nhanh` (80 ms, adaptive, scale 75%), `Nhanh` (150 ms, adaptive, scale 85%), `Cân bằng` (200 ms, adaptive, scale 100%), `Chính xác cao` (400 ms, cố định, scale 100%), `Tùy chỉnh`.

## An toàn và giới hạn Android

- **Cấp quyền mỗi phiên**: Android yêu cầu xác nhận lại `MediaProjection` cho mỗi lần bắt đầu quét.
- **Màn hình bảo mật (`FLAG_SECURE`)**: Ứng dụng ngân hàng / mật khẩu / DRM có thể chụp ra màn hình đen.
- **Android 13+ (Restricted Settings)**: Khi cài APK ngoài CH Play, vào *Cài đặt > Ứng dụng > SmartText AutoClick > ⋮ > Cho phép cài đặt bị hạn chế*.
- **Bảo vệ nhạy cảm**: Ứng dụng chặn tự động nhấn trên trường mật khẩu (`isPassword`), chính ứng dụng SmartText, cùng các gói/từ khóa thanh toán và cài đặt hệ thống.
