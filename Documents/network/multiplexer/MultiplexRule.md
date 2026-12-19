# MultiplexRule.md

## MultiplexRule dùng để
- Định nghĩa quy tắc định tuyến cho SmartMultiplexer
- Mô tả service, loại rule, target endpoint, và priority

## Các file sử dụng liên quan
- `SmartMultiplexer.java` — Router traffic qua rules
- `ServiceEndpoint.java` — Target endpoint

## Import liên quan
```java
import java.util.List;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.stream.Collectors;
```

## Fields / Constants

| Tên | Kiểu | Mục đích |
|-----|------|----------|
| `name` | `String` | Tên service rule |
| `ruleType` | `RuleType` | Loại rule |
| `target` | `ServiceEndpoint` | Target endpoint |
| `priority` | `int` | Priority định tuyến |
| `enabled` | `boolean` | Rule có đang active? |

## Constructors

### `MultiplexRule(String name, RuleType ruleType, ServiceEndpoint target)`
- **Chức năng**: Constructor với name, rule type, và target
- **Tham số**: `name`, `ruleType`, `target` — Các thông tin rule
- **Mục đích**: Tạo rule mới

## Methods

### `getName()`
- **Chức năng**: Trả về tên service
- **Mục đích**: Lấy tên rule

### `getRuleType()`
- **Chức năng**: Trả về loại rule
- **Mục đích**: Lấy loại rule

### `getTarget()`
- **Chức năng**: Trả về target endpoint
- **Mục đích**: Lấy target

### `getPriority()`
- **Chức năng**: Trả về priority
- **Mục đích**: Lấy priority

### `setPriority(int priority)`
- **Chức năng**: Đặt priority
- **Tham số**: `priority` — Priority mới
- **Mục đích**: Cập nhật priority

### `compareTo(MultiplexRule other)`
- **Chức năng**: So sánh hai rules
- **Tham số**: `other` — Rule khác
- **Mục đích**: Sắp xếp theo priority
# MultiplexRule.java
**Purpose**: Data model for routing rules: service name, rule type (web, minecraft, tcp, udp), target endpoint, and priority.