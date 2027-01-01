# SmartText AutoClick

Ứng dụng Android quét nội dung màn hình bằng **MediaProjection API**, nhận diện chữ tiếng Việt / tiếng Anh bằng **Google ML Kit Text Recognition**, đối chiếu từ khóa mục tiêu (`EXACT`, `CONTAINS`, `FUZZY`) và tự động nhấn thông qua **AccessibilityService**.

## Cấu trúc dự án

Cấu trúc thư mục nằm phẳng ở gốc repository (không bị lồng thêm thư mục rỗng):

```text
SmartTextAutoClick/
├── .github/workflows/build.yml   # Tự động test & build APK trên GitHub Actions
├── .gitignore
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/
│   └── wrapper/
│       └── gradle-wrapper.properties
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/vn/smarttext/
│       │   │   ├── CaptureService.kt
│       │   │   ├── ClickService.kt
│       │   │   ├── Config.kt
│       │   │   ├── MainActivity.kt
│       │   │   └── Matcher.kt
│       │   └── res/
│       │       ├── drawable/
│       │       ├── mipmap-anydpi-v26/
│       │       ├── values/strings.xml
│       │       └── xml/accessibility.xml
│       └── test/java/vn/smarttext/MatcherTest.kt
└── README.md
```

## Tải lên GitHub và lấy file APK cài đặt

1. Tạo một repository mới trên GitHub (ví dụ `SmartTextAutoClick`).
2. Giải nén file ZIP và đẩy toàn bộ **các file/thư mục bên trong** lên nhánh `main` (đảm bảo `build.gradle.kts`, `settings.gradle.kts`, `app/`, `gradle/`, `.github/` nằm ngay ở thư mục gốc của repo):
   ```bash
   git init
   git add .
   git commit -m "Initial commit SmartText AutoClick"
   git branch -M main
   git remote add origin https://github.com/<ten-cua-ban>/SmartTextAutoClick.git
   git push -u origin main
   ```
3. Mở tab **Actions** trên GitHub -> chọn workflow **Build Android APK** vừa chạy.
4. Khi chạy xong (dấu tích xanh), cuộn xuống mục **Artifacts** -> tải **`SmartTextAutoClick-debug-apk`**, giải nén để lấy file `app-debug.apk` và cài lên điện thoại Android (Android 8.0 / API 26 trở lên).

> Lưu ý: Nếu repository chưa có `gradle-wrapper.jar` khi chạy trên máy local, GitHub Actions vẫn tự tải Gradle 8.9 và build bình thường thông qua `gradle/actions/setup-gradle@v4`.

## Build cục bộ bằng Android Studio

1. Mở thư mục gốc (chứa `settings.gradle.kts`) bằng **Android Studio** (JDK 17, Android SDK 35).
2. Chờ Gradle Sync hoàn tất.
3. Chạy unit test: `gradle testDebugUnitTest` (hoặc chạy trực tiếp `MatcherTest` trong Android Studio).
4. Cài đặt lên máy thật: bật **USB debugging** -> bấm **Run**, hoặc chọn **Build > Build APK(s)**.

## Cách sử dụng

1. Mở **SmartText AutoClick** -> thêm các từ khóa mục tiêu (ví dụ: `Đăng nhập`, `Tiếp tục`, `Xác nhận`).
2. Chọn chế độ khớp (`EXACT`, `CONTAINS`, `FUZZY`), chu kỳ quét, độ trễ và ngưỡng tương đồng.
3. Bấm **BẬT TRỢ NĂNG** -> cấp quyền cho *SmartText AutoClick* trong cài đặt Trợ năng của Android.
4. Quay lại ứng dụng -> bấm **BẮT ĐẦU** -> đồng ý cho phép chụp màn hình.
5. Chuyển sang ứng dụng cần thao tác. Nút đỏ **■ DỪNG** sẽ nổi bên cạnh phải màn hình để dừng khẩn cấp bất kỳ lúc nào.

## Giới hạn Android và an toàn

- **Cấp quyền mỗi phiên**: Android yêu cầu xác nhận lại quyền chụp màn hình (`MediaProjection`) cho mỗi lần bắt đầu quét mới.
- **Màn hình bảo mật (`FLAG_SECURE`)**: Ứng dụng ngân hàng, màn hình nhập mật khẩu hoặc nội dung bản quyền có thể bị chụp thành màn hình đen.
- **Android 13+ (Restricted Settings)**: Khi cài APK từ bên ngoài CH Play, Android có thể khóa công tắc Trợ năng. Vào **Cài đặt > Ứng dụng > SmartText AutoClick > biểu tượng ⋮ > Cho phép cài đặt bị hạn chế**.
- **Bảo vệ nhạy cảm**: Ứng dụng từ chối nhấn trên trường mật khẩu (`isPassword`), chính ứng dụng SmartText, cùng các gói/từ khóa liên quan đến thanh toán, cài đặt hệ thống và quyền ứng dụng. Tuy nhiên, bộ lọc dựa trên tên gói và từ khóa không đảm bảo chặn được 100% mọi màn hình nhạy cảm.
- **Chính sách Google Play**: Google Play kiểm soát rất chặt việc sử dụng `AccessibilityService`.
