# VirtualNetworkManager.java

## VirtualNetworkManager dùng để
- Quản lý toàn bộ network stack của MJT Box
- Khởi tạo SmartMultiplexer, MinecraftRouter, và các forwarders
- Hỗ trợ hot-reload khi `NetworkConfig` thay đổi

## Các file sử dụng liên quan
- `NetworkConfig.java` — Cấu hình SmartMultiplexer
- `SmartMultiplexer.java` — Router traffic
- `MinecraftRouter.java` — Router Minecraft
- `TcpForwarder.java` — Forwarder TCP

## Import liên quan
```java
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.multiplexer.SmartMultiplexer;
import com.mjt.box.ui.OutputLogger;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `networkConfig` | `NetworkConfig` | Cấu hình network |
| `smartMultiplexer` | `SmartMultiplexer` | Router traffic |
| `multiplexerThread` | `Thread` | Thread SmartMultiplexer |
| `enabled` | `boolean` | Manager đang hoạt động? |

## Constructors

### `VirtualNetworkManager()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị manager

### `VirtualNetworkManager(NetworkConfig config, ServiceManager services)`
- **Chức năng**: Constructor với config và service manager
- **Tham số**: `config`, `services` — Cấu hình và service manager
- **Mục đích**: Khởi tạo từ config

## Methods

### `start()`
- **Chức năng**: Khởi động virtual network
- **Mục đích**: Bật SmartMultiplexer và các router

### `stop()`
- **Chức năng**: Dừng virtual network
- **Mục đích**: Tắt SmartMultiplexer và các router

### `isStarted()`
- **Chức năng**: Kiểm tra manager có đang chạy
- **Mục đích**: Xác định trạng thái

### `getActiveMultiplexerPort()`
- **Chức năng**: Trả về port SmartMultiplexer đang dùng
- **Mục đích**: Lấy port đang lắng nghe

### `isMultiplexerUdpActive()`
- **Chức năng**: Kiểm tra UDP active
- **Mục đích**: Xác định tính năng UDP

### `setConfigTransformer(Function<JsonObject, JsonObject> transformer)`
- **Chức năng**: Đặt hàm transform cho config
- **Tham số**: `transformer` — Hàm transform
- **Mục đích**: Xử lý config trước khi load

### `reloadAllNow()`
- **Chức năng**: Tải lại tất cả thành phần
- **Mục đích**: Hot-reload SmartMultiplexer, MinecraftRouter, forwarders
# VirtualNetworkManager.java
**Purpose**: Coordinates all network components: SmartMultiplexer, MinecraftRouter, port mappings, and TCP/UDP forwarders. Polls `NetworkConfig` for hot-reload.