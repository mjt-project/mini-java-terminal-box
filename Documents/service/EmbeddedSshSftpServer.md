# EmbeddedSshSftpServer.java

## EmbeddedSshSftpServer dùng để
- Thực thi dịch vụ SSH và SFTP nhúng bên trong MJT Box
- Sử dụng Apache MINA SSHD để xử lý kết nối, xác thực, PTY sessions
- Tích hợp với SmartMultiplexer cho việc định tuyến traffic

## Các file sử dụng liên quan
- `ServerMain.java` — Khởi tạo `ServiceManager` và gọi `serviceManager.start()`
- `ServiceManager.java` — Quản lý lifecycle của server SSH/SFTP
- `ServiceConfigManager.java` — Đọc/writes các file config `sshd.conf`, `sftp.conf`

## Import liên quan
```java
import org.apache.sshd.common.channel.Channel;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `sshdSubsystemFactory` | `SftpSubsystemFactory` | Factory tạo subsystem SFTP |
| `sshdServer` | `Sshd` | Server Apache MINA SSHD đang chạy |
| `sftpSubsystem` | `SftpSubsystem` | Subsystem SFTP đang chạy |

## Constructors

### `EmbeddedSshSftpServer()`
- **Chức năng**: Constructor khởi tạo server
- **Mục đích**: Chuẩn bị server SSH/SFTP

### `EmbeddedSshSftpServer(String configDir)`
- **Chức năng**: Constructor với thư mục config
- **Tham số**: `configDir` — Đường dẫn thư mục config
- **Mục đích**: Đọc config từ thư mục được chỉ định

## Methods

### `start()`
- **Chức năng**: Khởi động server SSH/SFTP
- **Mục đích**: Bật server và bắt đầu lắng nghe kết nối

### `stop()`
- **Chức năng**: Dừng server SSH/SFTP
- **Mục đích**: Tắt server và giải phóng resources

### `isRunning()`
- **Chức năng**: Kiểm tra server có đang chạy
- **Mục đích**: Xác định trạng thái server

### `handleChannel(Channel channel)`
- **Chức năng**: Xử lý channel SSH
- **Tham số**: `channel` — Channel đang xử lý
- **Mục đích**: Định tuyến channel đến subsystem SFTP

### `executeCommand(Session session, String command)`
- **Chức năng**: Thực thi lệnh trong shell
- **Tham số**: `session`, `command` — Session SSH và lệnh cần chạy
- **Mục đích**: Chạy lệnh và trả về kết quả

### `setSubsystemFactory(SftpSubsystemFactory factory)`
- **Chức năng**: Đặt factory subsystem SFTP
- **Tham số**: `factory` — Factory tạo subsystem
- **Mục đích**: Cấu hình subsystem SFTP
# EmbeddedSshSftpServer.java
**Purpose**: Built-in SSH + SFTP server using Apache MINA SSHD. Handles PTY sessions, Ctrl+C, and integrates with SmartMultiplexer.