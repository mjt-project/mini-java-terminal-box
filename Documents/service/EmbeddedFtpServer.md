# EmbeddedFtpServer.java

## EmbeddedFtpServer dùng để
- Thực thi dịch vụ FTP nhúng bên trong MJT Box
- Sử dụng Apache FtpServer để xử lý kết nối FTP
- Tích hợp với SmartMultiplexer cho việc định tuyến traffic

## Các file sử dụng liên quan
- `ServerMain.java` — Khởi tạo `ServiceManager` và gọi `serviceManager.start()`
- `ServiceManager.java` — Quản lý lifecycle của server FTP
- `ServiceConfigManager.java` — Đọc/writes file config `ftp.conf`

## Import liên quan
```java
import org.apache.ftpserver.FtpServerConfiguration;
import org.apache.ftpserver.ftppserver.session.FtpSession;
import org.apache.ftpserver.listener.Listener;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `ftpServer` | `FtpServer` | Server Apache FtpServer đang chạy |
| `ftpSession` | `FtpSession` | Session FTP đang chạy |
| `ftpListener` | `Listener` | Listener đang lắng nghe kết nối |

## Constructors

### `EmbeddedFtpServer()`
- **Chức năng**: Constructor khởi tạo server FTP
- **Mục đích**: Chuẩn bị server FTP

### `EmbeddedFtpServer(String configDir)`
- **Chức năng**: Constructor với thư mục config
- **Tham số**: `configDir` — Đường dẫn thư mục config FTP
- **Mục đích**: Đọc config từ thư mục được chỉ định

## Methods

### `start()`
- **Chức năng**: Khởi động server FTP
- **Mục đích**: Bật server và bắt đầu lắng nghe kết nối

### `stop()`
- **Chức năng**: Dừng server FTP
- **Mục đích**: Tắt server và giải phóng resources

### `isRunning()`
- **Chức năng**: Kiểm tra server có đang chạy
- **Mục đích**: Xác định trạng thái server

### `setConfig(FtpServerConfiguration config)`
- **Chức năng**: Đặt cấu hình server FTP
- **Tham số**: `config` — Cấu hình server Apache FtpServer
- **Mục đích**: Cấu hình server FTP

### `setPort(int port)`
- **Chức năng**: Đặt port lắng nghe
- **Tham số**: `port` — Port lắng nghe
- **Mục đích**: Cấu hình port FTP
# EmbeddedFtpServer.java
**Purpose**: Built-in FTP server using Apache FtpServer. Handles data connections, passive mode, and integrates with SmartMultiplexer.