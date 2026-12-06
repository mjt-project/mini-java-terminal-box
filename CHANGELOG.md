# Changelog

Tất cả các thay đổi đáng chú ý của **MJT Box** đều được ghi nhận tại tệp này.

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
- **Smart Multiplexer v4 và FTP Passive**:
  - Tách biệt nhận diện phiên SSH/SFTP với phiên FTP trên Tầng 1, bổ sung giải cứu gói SSH tới chậm và cho phép kết nối lại / đa phiên đồng thời ổn định hơn.
  - Mở bind Passive FTP trên `0.0.0.0` và tắt kiểm tra lệch IP nguồn khi đi qua SmartMultiplexer (đồng thời ghi chú sử dụng SFTP `sftp://` trên FileZilla đối với các máy chủ chỉ mở 1 cổng duy nhất).

---

## [0.1.0] - 2026-11-27

### Added
- **Dual-Mode Single JAR**: Hỗ trợ chạy đồng thời ở chế độ Standalone CLI và Minecraft Server Plugin (`MJTBox` cho Bukkit / CraftBukkit / SpigotMC / Paper / Purpur), kèm tự tránh trùng `server-port`.
- **Rootless Linux Provisioning**: Tự tải PRoot tĩnh và rootfs (`ubuntu-22.04`, `alpine-3.24`, `debian-bullseye`) theo kiến trúc CPU, giải nén nguyên tử và tự dự phòng giải nén `.tar.xz` khi host thiếu `xz`.
- **Startup Commands & Safe Restart**: Hỗ trợ `startup-commands.sh` và xác nhận Có/Không khi chạy `mjt-restart` hoặc `/mjt restart`.
- **Smart Multiplexer v4 + Mini AI + MCPE NetherNet**: Bộ dồn kênh 3 tầng TCP/UDP trên 1 cổng duy nhất hỗ trợ HTTP Path, Minecraft Java và Bedrock.
