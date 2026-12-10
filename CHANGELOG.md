# Changelog

Tất cả các thay đổi đáng chú ý của **MJT Box** đều được ghi nhận tại tệp này.

---

## [release v0.2.2] - 2026-12-08

### Added
- **Hỗ trợ song ngữ Anh / Việt toàn hệ thống (`I18n`, `src/main/resources/lang/`, `config/lang/`)**:
  - Chuyển đổi toàn bộ log console, banner, menu chọn distro, tệp cấu hình tự sinh (`mjt.conf`, `startup-commands.sh`, `config/service.conf`), thông báo dịch vụ `SSH/SFTP/FTP`, `SmartMultiplexer` (`HTTP 404/502`), `MinecraftRouter`, `MiniAiEngine`, `NetherNetHelper` và lệnh Paper `/mjt` sang cơ chế khóa dịch `I18n.t(...)`.
  - Bổ sung lời nhắc chọn ngôn ngữ khi khởi động (`Please select a language / Vui lòng chọn ngôn ngữ`: `1. English` / `2. Tiếng Việt`) qua `ConsoleMenu.selectLanguage()`, hỗ trợ tham số `--lang=en|vi`, khóa `language=ask|en|vi` trong `mjt.conf` và lệnh `/mjt lang <en|vi>` trong Paper Plugin.
  - Tổ chức riêng gói bản dịch `src/main/resources/lang/{en,vi}.properties` trong mã nguồn và tự động xuất ra `config/lang/{en,vi}.properties` để quản lý hoặc chỉnh sửa bản dịch trực tiếp mà không bị ghi đè.

### Changed
- **Giấy phép GPLv3, Miễn trừ trách nhiệm & Tuân thủ Hosting (`LICENSE`, `NOTICE`, `README.md`, `.gitignore`)**:
  - Đồng bộ tệp `LICENSE` sang toàn văn **GNU General Public License v3.0 (GPLv3)** khớp với trang gốc dự án và bổ sung tệp `NOTICE` ghi nhận bản quyền các thư viện Apache-2.0 / MIT / upstream.
  - Bổ sung mục **Miễn trừ trách nhiệm & Mục đích sử dụng hợp pháp (GPLv3)** trong `README.md`, cảnh báo rõ rủi ro vi phạm Điều khoản Dịch vụ (ToS / ban tài khoản) nếu tự ý triển khai trên Shared Hosting Minecraft không cho phép, và trung lập hóa các ví dụ tên nhà cung cấp/panel.
  - Bổ sung chú thích clean-room compile-only stub cho toàn bộ tệp dưới `src/main/java/org/bukkit/` và cập nhật `.gitignore` để loại trừ `.mjt-box/`, `config/`, `mjt.conf`, `startup-commands.sh`, `*.tar.xz` và thư mục test nội bộ.
- **Giao diện khởi động chuyên nghiệp (`OutputLogger`, `ServerMain`, `SmartMultiplexer`, `ServiceManager`, `MjtPaperPlugin`)**:
  - Định dạng lại toàn bộ màn hình khởi động theo từng khối chức năng có chiều rộng thống nhất (`Banner` → `Dịch vụ tích hợp` → `Mạng ảo & Smart Multiplexer` dạng cây phân tầng → `Tổng quan hệ thống sẵn sàng`).
  - Tinh gọn thông điệp khởi chạy/dừng PRoot trong `ProotOrchestrator` và căn cột trạng thái cho lệnh `/mjt status` trong `MjtPaperPlugin`.
  - Dọn khung lặp trong `ConsoleMenu` khi chọn distro cài đặt lần đầu.
- **Đóng gói & Nhãn phát hành (`release v0.2.2`)**:
  - Chuẩn hóa nhãn phiên bản hiển thị thành `release v0.2.2` (`app.properties` & `DistroManager.getMjtBoxReleaseLabel()`) và xuất tệp shaded JAR tại `target/mjt-box-release-0.2.2.jar`.
  - Cập nhật `start.sh` để tự nhận diện cả `mjt-box-release-*.jar` lẫn `mjt-box_*.jar`.

---

## [0.2.1] - 2026-12-07

### Added
- **Định tuyến nhóm dịch vụ Web phân cấp trong `tcp` (`SmartMultiplexer` & `NetworkConfig`)**:
  - Hỗ trợ khai báo nhóm dịch vụ web trực tiếp trong khối `tcp` (ví dụ `web_a` chứa `sub_weba`, `about`), dịch vụ web phẳng (như `vscode`), và tương thích khối `web_port` cũ.
  - Hỗ trợ giữ nguyên các khóa `sub_web` / dịch vụ trùng tên theo đúng thứ tự khai báo qua `JsonObjectNode` và bỏ qua comment `#` trong `SimpleJsonParser` để nhóm các backend/đường dẫn dùng chung URL.
  - Hỗ trợ cờ `web_main=true` làm trang chính của mỗi nhóm dịch vụ web (tự chuyển hướng `302 Found` từ `/web_a/` sang `/web_a/sub_weba`) và giải quyết `"listen_port": "auto"` theo cổng của `web_main`; loại bỏ hoàn toàn các trường `group` / `group_member` dư thừa (nhóm được xác định trực tiếp qua tên dịch vụ).
- **Kiểm thử tích hợp (`ServiceIntegrationTest`)**: Bổ sung kịch bản kiểm thử định tuyến tên dịch vụ (`web_home`, `web_about`, `vscode`), nhóm phân cấp (`web_a`/`sub_weba`/`about`), khóa trùng tên, `#` comment, chuyển hướng `Location:`, cô lập lỗi `502` và phản hồi `404`.

### Changed
- **Quy tắc ánh xạ URL & xử lý `HTTP 404 Not Found` / `502 Bad Gateway`**:
  - Chuẩn hóa đường dẫn truy cập dạng `http://<host>:<port>/<tên_dịch_vụ>/<sub_web>[/<path>]` và dịch vụ phẳng `/<tên_dịch_vụ>[/<path>]`.
  - Luôn trả về trực tiếp `HTTP/1.1 404 Not Found` khi truy cập gốc `/`, đường dẫn `/404`, cấu hình `"path": "/404"`, hoặc khi dịch vụ cha / `sub_web` đang đặt `"enabled": false`.
  - Viết lại header `Location: /...` kèm tiền tố dịch vụ khi backend redirect nội bộ, cô lập kết nối HTTP (`Connection: close`) giữa các dịch vụ web khác nhau (giữ nguyên WebSocket cho `vscode`) và trả về `502 Bad Gateway` khi dịch vụ bật nhưng backend chưa phản hồi.
- Cập nhật tên tệp phát hành Maven/Shade tương ứng lên `target/mjt-box_0.2.1.jar`.
- Chuẩn hóa log và tên hiển thị hệ thống thành `Smart Multiplexer` (bỏ hậu tố `v4` và `[PrimaryMux]`).

---

## [0.2.0] - 2026-12-07

### Added
- **Built-in SSH / SFTP / FTP Server**: Nhúng sẵn Apache MINA SSHD (`2.14.0`) và Apache FtpServer (`1.2.1`) vào tệp shaded JAR `mjt-box_0.2.0.jar`, tự khởi chạy cùng MJT Box mà không cần cài dịch vụ thủ công trong Linux.
- **Tệp cấu hình thống nhất `config/service.conf` và `config/network.json`**:
  - Tách phần dịch vụ khỏi `config/network.json` sang `config/service.conf` với 3 cờ `ssh-enable`, `sftp-enable`, `ftp-enable`.
  - Thống nhất một cặp `username` và `password` duy nhất dùng chung cho cả SSH, SFTP và FTP, kèm tùy chọn `hostname=` trên dấu nhắc SSH.
  - Tự động di chuyển và chuẩn hóa cấu hình cũ (`network-config.json`, `config/server.conf`, `config/service/*`) sang bố cục mới.
- **Thư mục runtime `.mjt-box/`**: Gom toàn bộ dữ liệu runtime/trạng thái về `.mjt-box/` (`.mjt-box/proot/bin/proot`, `.mjt-box/roots/<distro>-fs`, `.mjt-box/profile`, `.mjt-box/proot-version`, `.mjt-box/proot-tmp`, `.mjt-box/restart-request`, `.mjt-box/jre/`) kèm cơ chế tự di chuyển dữ liệu cũ.
- **Bộ kiểm thử tích hợp (`ServiceIntegrationTest`)**: Kiểm thử khởi tạo/di chuyển cấu hình, đa phiên đồng thời SSH/SFTP/FTP qua SmartMultiplexer, lịch sử mũi tên, `Ctrl+C` và dấu nhắc lệnh.

### Changed
- **SSH Terminal và PTY đa tầng**:
  - Hỗ trợ cấp phát PTY thật theo thứ tự `guest-python3` → `host-python3` (bọc ngoài PRoot cho các rootfs tối giản như Alpine) → `script` → `pipe` fallback.
  - Chuẩn hóa dấu nhắc mặc định thành `<username>@mjt-box:<cwd>$ ` (hoặc `>`) với thư mục gốc khởi chạy của MJT Box (`/workspace`) làm `HOME`.
  - Xử lý tín hiệu ngắt `Ctrl+C` (`SIGINT` cho tiến trình con), xóa màn hình `Ctrl+L` và lịch sử lệnh bằng phím mũi tên trên cả chế độ PTY thật và chế độ dự phòng Pipe.
- **Smart Multiplexer (SSH/SFTP & FTP Passive)**:
  - Tách biệt nhận diện phiên SSH/SFTP với phiên FTP trên Tầng 1, bổ sung giải cứu gói SSH tới chậm và cho phép kết nối lại / đa phiên đồng thời ổn định hơn.
  - Mở bind Passive FTP trên `0.0.0.0` và tắt kiểm tra lệch IP nguồn khi đi qua SmartMultiplexer (đồng thời ghi chú sử dụng SFTP `sftp://` trên FileZilla đối với các máy chủ chỉ mở 1 cổng duy nhất).

---

## [0.1.0] - 2026-11-27

### Added
- **Dual-Mode Single JAR**: Hỗ trợ chạy đồng thời ở chế độ Standalone CLI và Minecraft Server Plugin (`MJTBox` cho Bukkit / CraftBukkit / SpigotMC / Paper / Purpur), kèm tự tránh trùng `server-port`.
- **Rootless Linux Provisioning**: Tự tải PRoot tĩnh và rootfs (`ubuntu-22.04`, `alpine-3.24`, `debian-bullseye`) theo kiến trúc CPU, giải nén nguyên tử và tự dự phòng giải nén `.tar.xz` khi host thiếu `xz`.
- **Startup Commands & Safe Restart**: Hỗ trợ `startup-commands.sh` và xác nhận Có/Không khi chạy `mjt-restart` hoặc `/mjt restart`.
- **Smart Multiplexer + Mini AI + MCPE NetherNet**: Bộ dồn kênh 3 tầng TCP/UDP trên 1 cổng duy nhất hỗ trợ HTTP Path, Minecraft Java và Bedrock.
