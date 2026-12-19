## CLI Tools

### `isCliCommandLine(String line)`
- **Chức năng chính**: Kiểm tra dòng lệnh có phải là lệnh `mjtbox` không
- **Tham số**: `line` — Dòng lệnh đã nhập
- **Mục đích**: Xác định người dùng đang gọi `mjtbox`

### `matchesCliSubject(String token)`
- **Chức năng chính**: Kiểm tra subject khớp với `mjtbox` / `mjt-box` / `cli-prefix`
- **Tham số**: `token` — Subject đầu tiên của dòng lệnh
- **Mục đích**: Xác định subject của lệnh

### `getRuntimeHooks()`
- **Chức năng chính**: Trả về `ACTIVE_HOOKS`
- **Tham số**: Không có
- **Mục đích**: Lấy singleton hooks để đăng ký callback
## SetupPlan

### `SetupPlan` khởi tạo
```java
private SetupPlan(boolean readyToExecute, DistroManifest manifest, boolean reinstall,
                  CliResult immediateResult)
```
- **Chức năng chính**: Constructor kế hoạch thiết lập
- **Tham số**:
  - `readyToExecute` — Có thể thực thi ngay
  - `manifest` — Manifest phân phối đang chọn
  - `reinstall` — Cài đặt lại?
  - `immediateResult` — Kết quả ngay lập tức
- **Mục đích**: Đóng gói trạng thái thiết lập

### `isReadyToExecute()`
- **Chức năng**: Trả về `readyToExecute`
- **Mục đích**: Kiểm tra có thể thực thi ngay

### `getManifest()`
- **Chức năng**: Trả về `manifest`
- **Mục đích**: Lấy manifest phân phối

### `isReinstall()`
- **Chức năng**: Trả về `reinstall`
- **Mục đích**: Kiểm tra có phải cài lại

### `getImmediateResult()`
- **Chức năng**: Trả về `immediateResult`
- **Mục đích**: Lấy kết quả ngay lập tức
## RuntimeHooks

### `RuntimeHooks` khởi tạo
- **Chức năng chính**: Singleton `ACTIVE_HOOKS = new RuntimeHooks()`
- **Mục đích**: Giao diện để đăng ký callback cho sự kiện runtime

### `getActiveRootfs()` / `getActiveShell()`
- **Chức năng chính**: Trả về rootfs/shell đang chạy
- **Mục đích**: Cho code khác biết container đang chạy ở đâu

### `setServices(ServiceManager, VirtualNetworkManager)`
- **Chức năng chính**: Gán service manager và network manager
- **Mục đích**: Khi `getServiceManager()` được gọi, trả về service manager đã đăng ký

### `setOrchestrator(ProotOrchestrator, String rootfs, String shell)`
- **Chức năng chính**: Gán orchestrator PRoot và thông tin đang chạy
- **Mục đích**: Cho phép code khác biết container đang chạy ở đâu

### `setCallbacks(Consumer<Boolean>, Runnable)`
- **Chức năng chính**: Gán callback cho restart và stop
- **Mục đích**: Phản ứng khi container được restart hoặc stop

### `getServiceManager()` / `getNetworkManager()` / `getOrchestrator()`
- **Chức năng chính**: Trả về service/network/orchestrator đang chạy
- **Mục đích**: Lấy các thành phần đang chạy

### `getActiveRootfs()` / `getActiveShell()`
- **Chức năng chính**: Trả về `activeRootfs` hoặc `activeShell`
- **Mục đích**: Lấy thông tin rootfs/shell đang chạy
# MjtCliEngine.java
**Purpose**: CLI command executor and IPC bridge between the host and PRoot/SSH sessions. Handles `/mjtbox` commands.