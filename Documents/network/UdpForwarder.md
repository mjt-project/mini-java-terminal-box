# UdpForwarder.java

## UdpForwarder dùng để
- Forwarder traffic UDP raw giữa source và target IP/port
- Hỗ trợ traffic UDP (Bedrock, web services) qua SmartMultiplexer

## Các file sử dụng liên quan
- `TcpForwarder.java` — Forwarder TCP tương tự
- `SmartMultiplexer.java` — Router traffic

## Import liên quan
```java
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `socket` | `DatagramSocket` | Socket UDP đang dùng |
| `targetAddress` | `InetSocketAddress` | Target address UDP |
| `running` | `boolean` | Forwarder đang chạy? |

## Constructors

### `UdpForwarder(String host, int port)`
- **Chức năng**: Constructor với host/port target
- **Tham số**: `host`, `port` — Target IP và port
- **Mục đích**: Kết nối đến target

## Methods

### `start()`
- **Chức năng**: Khởi động forwarder UDP
- **Mục đích**: Bắt đầu lắng nghe và forward

### `stop()`
- **Chức năng**: Dừng forwarder UDP
- **Mục đích**: Đóng socket và giải phóng resources

### `isRunning()`
- **Chức năng**: Kiểm tra forwarder có đang chạy
- **Mục đích**: Xác định trạng thái

### `receive()`
- **Chức năng**: Nhận data từ socket
- **Mục đích**: Forward data từ socket

### `send(byte[] data, InetSocketAddress sender)`
- **Chức năng**: Gửi data đến socket
- **Tham số**: `data`, `sender` — Dữ liệu và address gửi
- **Mục đích**: Forward data đến target
# UdpForwarder.java
**Purpose**: Raw UDP proxy forwarder. Similar to TcpForwarder but for UDP datagrams (e.g., Bedrock, some web services).