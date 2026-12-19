# MinecraftRouter.java

## MinecraftRouter dùng để
- Định tuyến kết nối Minecraft (Java/Bedrock) trên port 25565
- Phân tích handshake đầu tiên để phân biệt Minecraft Java và Bedrock
- Chuyển tiếp traffic không phải Minecraft đến SmartMultiplexer

## Các file sử dụng liên quan
- `PaperPortBridge.java` — Bridge Netty trên port 25565
- `NetworkConfig.java` — Đọc/writes `config/network.json`
- `ProtocolSniffer.java` — Phân tích protocol traffic

## Import liên quan
```java
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `protocolVersion` | `int` | Version Minecraft đang hỗ trợ |
| `sniffer` | `ProtocolSniffer` | Sniffer phân tích protocol |
| `enabled` | `boolean` | Router có đang hoạt động? |

## Constructors

### `MinecraftRouter()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị router

### `MinecraftRouter(ChannelHandlerContext ctx)`
- **Chức năng**: Constructor với context
- **Tham số**: `ctx` — Netty channel context
- **Mục đích**: Gắn với Netty pipeline

## Methods

### `route(Packet<?> packet, ChannelHandlerContext ctx)`
- **Chức năng**: Định tuyến packet Minecraft
- **Tham số**: `packet`, `ctx` — Packet và context
- **Mục đích**: Chuyển tiếp packet đến target

### `isJavaPacket(Packet<?> packet)`
- **Chức năng**: Kiểm tra packet thuộc Minecraft Java
- **Tham số**: `packet` — Packet cần kiểm tra
- **Mục đích**: Phân biệt Java vs Bedrock

### `isBedrockPacket(Packet<?> packet)`
- **Chức năng**: Kiểm tra packet thuộc Minecraft Bedrock
- **Tham số**: `packet` — Packet cần kiểm tra
- **Mục đích**: Phân biệt Java vs Bedrock

### `isMinecraftPacket(Packet<?> packet)`
- **Chức năng**: Kiểm tra packet thuộc Minecraft
- **Tham số**: `packet` — Packet cần kiểm tra
- **Mục đích**: Xác định loại packet
# MinecraftRouter.java
**Purpose**: Routes Minecraft (Java/Bedrock) connections on port 25565. Inspects the first handshake and forwards non-Minecraft traffic to SmartMultiplexer.