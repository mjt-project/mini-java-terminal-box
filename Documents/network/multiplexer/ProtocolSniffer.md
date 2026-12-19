# ProtocolSniffer.md

## ProtocolSniffer dùng để
- Phân tích traffic network để xác định protocol
- Hỗ trợ SmartMultiplexer định tuyến traffic đúng loại
- Phân biệt SSH, FTP, HTTP, TLS, Minecraft Java/Bedrock

## Các file sử dụng liên quan
- `SmartMultiplexer.java` — Router traffic qua sniffer
- `MinecraftRouter.java` — Router Minecraft traffic

## Import liên quan
```java
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.nio.ByteBuffer;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `protocol` | `ProtocolType` | Protocol đã phát hiện |
| `buffer` | `ByteBuffer` | Buffer dữ liệu đang phân tích |
| `isSniffing` | `boolean` | Đang sniffing? |

## Constructors

### `ProtocolSniffer()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị sniffer

## Methods

### `protocolType()`
- **Chức năng**: Trả về protocol đã phát hiện
- **Mục đích**: Lấy kết quả phân tích

### `isSniffing()`
- **Chức năng**: Kiểm tra sniffer đang hoạt động
- **Mục đích**: Xác định trạng thái

### `decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out)`
- **Chức năng**: Decode và phân tích traffic
- **Tham số**: `ctx`, `in`, `out` — Netty context, input, output
- **Mục đích**: Phân tích packet và xác định protocol

### `isMinecraftPacket(ByteBuffer data)`
- **Chức năng**: Kiểm tra packet thuộc Minecraft
- **Tham số**: `data` — Dữ liệu packet
- **Mục đích**: Xác định loại Minecraft packet
# ProtocolSniffer.java
**Purpose**: Detects the protocol of incoming connections (SSH, FTP, HTTP, TLS, Minecraft) by inspecting the first packets.