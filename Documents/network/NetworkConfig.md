# NetworkConfig.java

## NetworkConfig dùng để
- Đọc/writes `config/network.json` cho SmartMultiplexer
- Hỗ trợ hot-reload khi config thay đổi
- Cung cấp API để truy xuất cấu hình mạng

## Các file sử dụng liên quan
- `VirtualNetworkManager.java` — Manager toàn bộ network stack
- `SmartMultiplexer.java` — Router traffic qua network config
- `MinecraftRouter.java` — Router Minecraft traffic

## Import liên quan
```java
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Paths;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `CONFIG_FILE` | `String` | Đường dẫn file `config/network.json` |
| `POLLED_INTERVAL_MS` | `long = 3000` | Khoảng thời gian poll hot-reload |
| `lastModifiedTime` | `long` | Thời điểm file cuối cùng được sửa |
| `config` | `JsonObject` | Cấu hình đã load |

## Constructors

### `NetworkConfig()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị load config

## Methods

### `load()`
- **Chức năng**: Đọc và parse `config/network.json`
- **Mục đích**: Tạo instance `NetworkConfig` từ file JSON

### `ensureConfigFile()`
- **Chức năng**: Đảm bảo file config tồn tại
- **Mục đích**: Tạo file nếu thiếu

### `isSmartMultiplexerEnabled()`
- **Chức năng**: Kiểm tra SmartMultiplexer có bật
- **Mục đích**: Xác định tính năng

### `getSmartMultiplexerPort()`
- **Chức năng**: Trả về port SmartMultiplexer
- **Mục đích**: Lấy port lắng nghe

### `getTcpOtherServices()`
- **Chức năng**: Trả về danh sách các service TCP
- **Mục đích**: Lấy endpoints TCP

### `getUdpWebServices()`
- **Chức năng**: Trả về danh sách các service UDP
- **Mục đích**: Lấy endpoints UDP

### `setConfigTransformer(Function<JsonObject, JsonObject> transformer)`
- **Chức năng**: Đặt hàm transform cho config
- **Tham số**: `transformer` — Hàm transform
- **Mục đích**: Xử lý config trước khi load
# NetworkConfig.java
**Purpose**: Reads/writes `config/network.json` (SmartMultiplexer, TCP/UDP routing, port mappings). Detects config changes via polling.