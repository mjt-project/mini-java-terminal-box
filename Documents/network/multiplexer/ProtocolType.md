# ProtocolType.md

## ProtocolType dùng để
- Enum định nghĩa các protocol được phát hiện bởi MiniAiEngine
- Hỗ trợ SmartMultiplexer định tuyến traffic đúng loại

## Các file sử dụng liên quan
- `MiniAiEngine.java` — Heuristic traffic classifier
- `ProtocolSniffer.java` — Sniffer protocol

## Values

| Tên | Mục đích |
|-----|----------|
| `SSH` | Protocol SSH |
| `SFTP` | Protocol SFTP |
| `FTP` | Protocol FTP |
| `HTTP` | Protocol HTTP |
| `HTTPS` | Protocol HTTPS/TLS |
| `MINECRAFT_JAVA` | Protocol Minecraft Java |
| `MINECRAFT_BEDROCK` | Protocol Minecraft Bedrock |
| `WEBSOCKET` | Protocol Websocket |
| `UNKNOWN` | Protocol chưa xác định |

## Methods

### `valueOf(String name)`
- **Chức năng**: Tạo enum từ string
- **Tham số**: `name` — Tên enum
- **Mục đích**: Lấy enum từ string

### `name()`
- **Chức năng**: Trả về tên enum
- **Mục đích**: Lấy tên

### `toString()`
- **Chức năng**: Trả về chuỗi biểu diễn
- **Mục đích**: Hiển thị enum
# ProtocolType.java
**Purpose**: Enum defining detected protocols: SSH, SFTP, FTP, HTTP, HTTPS, Minecraft Java, Minecraft Bedrock, Websocket, and Unknown.