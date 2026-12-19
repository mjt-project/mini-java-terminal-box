# ServiceManager.java

## ServiceManager dùng để
- Quản lý lifecycle các dịch vụ nhúng: SSH, SFTP, FTP
- Khởi động/dừng các service theo yêu cầu
- Hỗ trợ hot-reload khi config thay đổi

## Các file sử dụng liên quan
- `ServerMain.java` — Tạo `ServiceManager` và gọi `start()`/`stop()`
- `EmbeddedSshSftpServer.java` — Instance server SSH/SFTP
- `EmbeddedFtpServer.java` — Instance server FTP

## Import liên quan
```java
import com.mjt.box.service.ServiceType;
import org.apache.sshd.server.Sshd;
import org.apache.ftpserver.FtpServer;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `sshServer` | `Sshd` | Server SSH đang chạy |
| `sftpServer` | `Sshd` | Server SFTP đang chạy |
| `ftpServer` | `FtpServer` | Server FTP đang chạy |
| `services` | `Map<ServiceType, Service>` | Map các service đang chạy |

## Constructors

### `ServiceManager()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị quản lý các service

## Methods

### `start()`
- **Chức năng**: Khởi động tất cả service (SSH, SFTP, FTP)
- **Mục đích**: Bật tất cả service theo config

### `stop()`
- **Chức năng**: Dừng tất cả service
- **Mục đích**: Tắt tất cả service

### `isRunning(ServiceType type)`
- **Chức năng**: Kiểm tra service có đang chạy
- **Tham số**: `type` — Loại service (SSH, SFTP, FTP)
- **Mục đích**: Xác định trạng thái service

### `getStatusSummaries()`
- **Chức năng**: Trả về danh sách tóm tắt trạng thái
- **Mục đích**: Lấy thông tin trạng thái cho display

### `reload()`
- **Chức năng**: Tải lại config các service
- **Mục đích**: Hot-reload config SSH/SFTP/FTP

### `setConfigDir(String configDir)`
- **Chức năng**: Đặt thư mục config
- **Tham số**: `configDir` — Đường dẫn thư mục config
- **Mục đích**: Cấu hình nơi lưu config
# ServiceManager.md
**Purpose**: Coordinates the lifecycle of built-in services (SSH, SFTP, FTP). Starts/stops them on demand and supports hot-reload.