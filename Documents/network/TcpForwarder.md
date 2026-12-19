# TcpForwarder.java

## TcpForwarder dùng để
- Forwarder traffic TCP raw giữa source và target IP/port
- Đọc/viết raw socket cho traffic không phải Minecraft
- Hỗ trợ port forwarding qua SmartMultiplexer

## Các file sử dụng liên quan
- `UdpForwarder.java` — Forwarder UDP tương tự
- `SmartMultiplexer.java` — Router traffic
- `NetworkConfig.java` — Cấu hình port mappings

## Import liên quan
```java
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `socket` | `Socket` | Socket TCP đang dùng |
| `inputStream` | `InputStream` | Stream đọc từ socket |
| `outputStream` | `OutputStream` | Stream ghi vào socket |
| `running` | `boolean` | Forwarder đang chạy? |

## Constructors

### `TcpForwarder()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị forwarder

### `TcpForwarder(String host, int port)`
- **Chức năng**: Constructor với host/port target
- **Tham số**: `host`, `port` — Target IP và port
- **Mục đích**: Kết nối đến target

## Methods

### `start()`
- **Chức năng**: Khởi động forwarder TCP
- **Mục đích**: Kết nối và bắt đầu forward

### `stop()`
- **Chức năng**: Dừng forwarder TCP
- **Mục đích**: Đóng socket và giải phóng resources

### `isRunning()`
- **Chức năng**: Kiểm tra forwarder có đang chạy
- **Mục đích**: Xác định trạng thái

### `read()`
- **Chức năng**: Đọc data từ socket
- **Mục đích**: Forward data từ socket

### `write(byte[] data)`
- **Chức năng**: Ghi data vào socket
- **Tham số**: `data` — Dữ liệu cần ghi
- **Mục đích**: Forward data đến socket
# TcpForwarder.java
**Purpose**: Raw TCP proxy forwarder. Reads/writes raw sockets to forward traffic between source and target IP/port.