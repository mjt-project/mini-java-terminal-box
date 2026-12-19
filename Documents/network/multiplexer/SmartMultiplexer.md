# SmartMultiplexer.md

## SmartMultiplexer dùng để
- Router traffic qua một port duy nhất (TCP/UDP)
- Hỗ trợ port forwarding cho SSH, SFTP, FTP, HTTP, Minecraft, Web
- Định tuyến traffic qua SmartPlex endpoint

## Các file sử dụng liên quan
- `VirtualNetworkManager.java` — Manager toàn bộ virtual network
- `NetworkConfig.java` — Cấu hình SmartMultiplexer
- `ProtocolSniffer.java` — Sniffer protocol
- `MiniAiEngine.java` — Heuristic traffic classifier

## Import liên quan
```java
import com.mjt.box.network.multiplexer.MultiplexRule;
import com.mjt.box.network.multiplexer.ProtocolType;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `socketChannel` | `SocketChannel` | Channel socket đang dùng |
| `rules` | `List<MultiplexRule>` | Danh sách quy tắc định tuyến |
| `enabled` | `boolean` | Multiplexer đang hoạt động? |
| `publicPort` | `int` | Port public đang lắng nghe |

## Constructors

### `SmartMultiplexer()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị multiplexer

### `SmartMultiplexer(int publicPort)`
- **Chức năng**: Constructor với public port
- **Tham số**: `publicPort` — Port public lắng nghe
- **Mục đích**: Khởi tạo với port cụ thể

## Methods

### `start()`
- **Chức năng**: Khởi động SmartMultiplexer
- **Mục đích**: Bật multiplexer và bắt đầu lắng nghe

### `stop()`
- **Chức năng**: Dừng SmartMultiplexer
- **Mục đích**: Tắt multiplexer và giải phóng resources

### `isStarted()`
- **Chức năng**: Kiểm tra multiplexer có đang chạy
- **Mục đích**: Xác định trạng thái

### `getActiveMultiplexerPort()`
- **Chức năng**: Trả về port đang lắng nghe
- **Mục đích**: Lấy port đang sử dụng

### `isMultiplexerUdpActive()`
- **Chức năng**: Kiểm tra UDP active
- **Mục đích**: Xác định tính năng UDP

### `routeRequest()`
- **Chức năng**: Định tuyến request đến target
- **Mục đích**: Chuyển tiếp traffic đến service

### `getRules()`
- **Chức năng**: Trả về danh sách quy tắc định tuyến
- **Mục đích**: Lấy tất cả rules

### `isTargetAvailable()`
- **Chức năng**: Kiểm tra target có khả dụng
- **Mục đích**: Xác định tính khả dụng của target