# NetherNetHelper.md

## NetherNetHelper dùng để
- Hỗ trợ SDP/ICE inspection cho Minecraft Bedrock
- Relay UDP traffic cho Bedrock connections
- Phân tích packets NetherNet protocol

## Các file sử dụng liên quan
- `MiniAiEngine.java` — Heuristic classifier
- `SmartMultiplexer.java` — Router traffic

## Import liên quan
```java
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `sdpParser` | `SdpParser` | Parser SDP/ICE |
| `relayEnabled` | `boolean` | Relay đang hoạt động? |

## Constructors

### `NetherNetHelper()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị helper

## Methods

### `parseSdp(String sdpContent)`
- **Chức năng**: Parse string SDP/ICE
- **Tham số**: `sdpContent` — Nội dung SDP
- **Mục đích**: Trả về parsed SDP

### `relayData(List<byte[]> packets)`
- **Chức năng**: Relay data qua UDP
- **Tham số**: `packets` — Dữ liệu packets
- **Mục đích**: Chuyển tiếp traffic

### `isNetherNetPacket(byte[] data)`
- **Chức năng**: Kiểm tra packet thuộc NetherNet
- **Tham số**: `data` — Dữ liệu packet
- **Mục đích**: Xác định loại packet
# NetherNetHelper.java
**Purpose**: SDP/ICE inspection and UDP relay helper for Minecraft Bedrock Edition connections.