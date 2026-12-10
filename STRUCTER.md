# Kiến trúc mã nguồn (Project Structure)

Tài liệu mô tả cấu trúc mã nguồn Java và các thành phần chính trong **MJT Box (`release v0.2.2`)**.

```text
mjt-box/
├── pom.xml                                  # Cấu hình Maven build & Shade Plugin (xuất target/mjt-box-release-<version>.jar)
├── start.sh                                 # Trình khởi chạy Linux Standalone (tự kiểm tra/cài JRE vào .mjt-box/jre/)
├── README.md                                # Tài liệu hướng dẫn sử dụng chính
├── CHANGELOG.md                             # Nhật ký thay đổi theo phiên bản
├── STRUCTER.md                              # Sơ đồ kiến trúc dự án
├── LICENSE                                  # Giấy phép GNU General Public License v3.0 (GPLv3)
├── NOTICE                                   # Ghi nhận bản quyền và thư viện bên thứ ba
└── src/
    ├── main/
    │   ├── resources/
    │   │   ├── app.properties               # Thông tin phiên bản đồng bộ từ Maven
    │   │   ├── distro-registry.json         # Danh sách distro Linux & URL tải theo từng kiến trúc CPU
    │   │   ├── lang/                        # Gói bản dịch song ngữ đi kèm JAR (UTF-8)
    │   │   │   ├── en.properties            # Bản dịch Tiếng Anh mặc định
    │   │   │   └── vi.properties            # Bản dịch Tiếng Việt mặc định
    │   │   └── plugin.yml                   # Khai báo entrypoint & lệnh /mjt cho Bukkit/Spigot/Paper/Purpur
    │   └── java/
    │       ├── org/bukkit/                  # Stub compile-only cho API Bukkit/Paper (được loại khỏi JAR khi đóng gói)
    │       │   ├── Server.java
    │       │   ├── command/
    │       │   └── plugin/
    │       └── com/mjt/box/
    │           ├── ServerMain.java          # Entrypoint Standalone, điều phối vòng đời PRoot & mạng/dịch vụ
    │           ├── paper/
    │           │   └── MjtPaperPlugin.java  # Entrypoint Minecraft Plugin, quản lý /mjt & né đụng cổng server-port
    │           ├── boot/
    │           │   └── HardwareProber.java  # Nhận diện OS host, kiến trúc CPU, Termux/Docker/WSL & khả năng ELF
    │           ├── i18n/
    │           │   └── I18n.java            # Quản lý đa ngôn ngữ (EN/VI), đọc gói chuẩn & ghi đè từ config/lang/
    │           ├── config/
    │           │   ├── ConfigManager.java   # Quản lý mjt.conf
    │           │   ├── MjtPaths.java        # Chuẩn hóa thư mục gốc, .mjt-box/, .mjt-box/roots/ & di chuyển cấu hình cũ
    │           │   └── StartupScriptManager.java # Quản lý startup-commands.sh & cờ restart trong .mjt-box/
    │           ├── registry/
    │           │   ├── DistroManager.java   # Đọc distro-registry.json & lọc bản phân phối theo CPU
    │           │   └── DistroManifest.java  # Mô hình thông tin một bản phân phối Linux
    │           ├── provision/
    │           │   └── DistroProvisioner.java # Cài đặt PRoot (.mjt-box/proot/bin/proot), tải & giải nén rootfs
    │           ├── engine/
    │           │   └── ProotOrchestrator.java # Khởi chạy PRoot, phiên SSH tương tác, PTY đa tầng & prompt shell
    │           ├── service/
    │           │   ├── ServiceType.java     # Định danh SSH, SFTP, FTP cùng cổng chuẩn & fallback
    │           │   ├── ServiceConfig.java   # Mô hình cấu hình dịch vụ & tên hiển thị prompt
    │           │   ├── ServiceConfigManager.java # Tạo, nạp, di chuyển & thống nhất tài khoản trong config/service.conf
    │           │   ├── EmbeddedSshSftpServer.java # Máy chủ SSH + SFTP tích hợp (Apache MINA SSHD) & xử lý Ctrl+C/PTY
    │           │   ├── EmbeddedFtpServer.java # Máy chủ FTP tích hợp (Apache FtpServer)
    │           │   └── ServiceManager.java  # Điều phối vòng đời SSH/SFTP/FTP, Hot-Reload & xuất endpoint SmartPlex
    │           ├── network/
    │           │   ├── VirtualNetworkManager.java # Điều phối port mapping, Minecraft Router & Hot-Reload mạng
    │           │   ├── NetworkConfig.java   # Đọc/ghi & di chuyển config/network.json
    │           │   ├── SimpleJsonParser.java # Bộ phân tích JSON thuần Java (giữ key trùng & comment #)
    │           │   ├── ServiceEndpoint.java # Mô hình điểm đích dịch vụ (parentService, web_main, path)
    │           │   ├── PortMapping.java     # Cấu hình ánh xạ cổng TCP/UDP
    │           │   ├── TcpForwarder.java    # Chuyển tiếp TCP
    │           │   ├── UdpForwarder.java    # Chuyển tiếp UDP
    │           │   ├── MinecraftRouter.java # Định tuyến gói tin Minecraft
    │           │   └── multiplexer/
    │           │       ├── SmartMultiplexer.java # Bộ dồn kênh TCP + UDP 3 tầng (Service → Web → Other)
    │           │       ├── ProtocolSniffer.java # Nhận diện giao thức SSH, FTP, HTTP, TLS, Minecraft
    │           │       ├── ProtocolType.java # Danh sách loại giao thức nhận diện
    │           │       ├── MultiplexRule.java # Quy tắc định tuyến
    │           │       ├── MiniAiEngine.java # Phân loại lưu lượng & chấm điểm Q-Score
    │           │       └── NetherNetHelper.java # Xử lý SDP ICE & relay UDP cho Minecraft Bedrock
    │           └── ui/
    │               ├── ConsoleColors.java   # Hằng số mã màu ANSI
    │               ├── ConsoleMenu.java     # Menu chọn ngôn ngữ (EN/VI) & distro trên console Standalone
    │               └── OutputLogger.java    # Chuẩn hóa log console & Web Panel
    └── test/
        └── java/com/mjt/box/service/
            └── ServiceIntegrationTest.java  # Kiểm thử tích hợp cấu hình, .mjt-box/, SSH/SFTP/FTP & SmartMultiplexer
```
