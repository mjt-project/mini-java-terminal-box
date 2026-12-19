# MiniAiEngine.md

## MiniAiEngine dùng để
- Phân loại traffic qua heuristic và Q-Score
- Hỗ trợ SmartMultiplexer định tuyến traffic đúng loại
- Phân biệt SSH, FTP, HTTP, TLS, Minecraft Java/Bedrock

## Các file sử dụng liên quan
- `SmartMultiplexer.java` — Router traffic qua mini ai engine
- `ProtocolSniffer.java` — Sniffer traffic

## Import liên quan
```java
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.UUID;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `engine` | `Engine` | Heuristic engine |
| `classifier` | `Classifier` | Traffic classifier |
| `qScoreThreshold` | `double` | Ngưỡng Q-Score cho phân loại |

## Constructors

### `MiniAiEngine()`
- **Chức năng**: Constructor khởi tạo
- **Mục đích**: Chuẩn bị engine

## Methods

### `classify(List<byte[]> packets)`
- **Chức năng**: Phân loại traffic qua packets
- **Tham số**: `packets` — Dữ liệu packets
- **Mục đích**: Trả về loại traffic

### `getQScore()`
- **Chức năng**: Trả về Q-Score của engine
- **Mục đích**: Lấy điểm phân loại

### `reset()`
- **Chức năng**: Reset engine
- **Mục đích**: Chuẩn bị cho phân tích mới
# MiniAiEngine.java
**Purpose**: Traffic classifier and Q-Score heuristic engine. Analyzes packet headers to guess the protocol (SSH, FTP, HTTP, TLS, Minecraft).