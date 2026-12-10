# MJT Box

[![Version](https://img.shields.io/badge/version-release%20v0.2.2-blue.svg)](CHANGELOG.md)
[![Status](https://img.shields.io/badge/status-active%20development-yellow.svg)](#trạng-thái-phát-triển)
[![Java](https://img.shields.io/badge/Java-11%2B-orange.svg)](#yêu-cầu-hệ-thống)
[![Mode](https://img.shields.io/badge/mode-Standalone%20%7C%20Paper%20Plugin-success.svg)](#cài-đặt-và-khởi-chạy)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

**MJT Box** là nền tảng điều phối hệ thống (Orchestrator) viết bằng Java 11+, đóng gói thành một tệp JAR duy nhất tích hợp sẵn **PRoot Linux Sandbox**, **Smart Multiplexer (HTTP/TCP/UDP/Minecraft)** và bộ dịch vụ **SSH / SFTP / FTP**. Hỗ trợ chạy **độc lập (Standalone)** hoặc nhúng trực tiếp như một **Plugin cho Bukkit / Paper / Spigot / Purpur** trên máy chủ tự quản.

> [!CAUTION]
> **Miễn trừ trách nhiệm & Cảnh báo Điều khoản Hosting (GPLv3):**
> - **Dễ bị khóa tài khoản (ban) trên Shared Hosting Minecraft:** Nhiều nhà cung cấp hosting Minecraft / bảng điều khiển thuê ngoài **nghiêm cấm** chạy shell Linux tùy ý (PRoot), máy chủ SSH/SFTP/FTP nhúng, web server hoặc dồn kênh đa giao thức trên cổng game. Người dùng **phải tự kiểm tra và tuân thủ Điều khoản Dịch vụ (ToS / AUP)** của nhà cung cấp hạ tầng trước khi sử dụng.
> - **Phạm vi hợp pháp:** Dự án chỉ dành cho **VPS riêng, máy chủ vật lý tự quản, container/homelab cá nhân hoặc môi trường thử nghiệm thuộc quyền kiểm soát hợp pháp của bạn**. Nghiêm cấm sử dụng để vượt giới hạn hợp đồng, lạm dụng tài nguyên hoặc thực hiện hành vi trái pháp luật tùy theo quy định từng quốc gia.
> - **Theo Điều 15, 16 và 17 của GNU GPLv3:** Phần mềm được cung cấp nguyên trạng (**"AS IS"**) không có bất kỳ bảo đảm nào; tác giả và cộng tác viên **không chịu trách nhiệm** đối với mọi thiệt hại, mất dữ liệu, việc bị nhà cung cấp dịch vụ đình chỉ/ban tài khoản hay trách nhiệm pháp lý phát sinh do người dùng tự ý triển khai (xem chi tiết tại mục [Miễn trừ trách nhiệm & Mục đích sử dụng](#miễn-trừ-trách-nhiệm--mục-đích-sử-dụng-gplv3)).

> [!WARNING]
> **Dự án đang trong giai đoạn phát triển tích cực (Early / Active Development).**
> Phần mềm có thể chưa ổn định trên một số môi trường đặc thù và cấu trúc cấu hình hoặc hành vi tính năng có thể tiếp tục được điều chỉnh giữa các phiên bản. Nếu phát hiện lỗi hoặc sự cố, vui lòng gửi báo cáo chi tiết tại mục [Báo lỗi & Đóng góp](#báo-lỗi--đóng-góp).

---

## Miễn trừ trách nhiệm & Mục đích sử dụng (GPLv3)

**MJT Box** được phát hành theo giấy phép **GNU General Public License v3.0 ([LICENSE](LICENSE))**. Khi tải về, biên dịch hoặc vận hành dự án này, bạn đồng ý với các nguyên tắc sau:

1. **Không bảo hành (GPLv3 — Section 15 — Disclaimer of Warranty):**
   Phần mềm được cung cấp nguyên trạng (*"AS IS"*), không kèm theo bất kỳ bảo đảm rõ ràng hay ngụ ý nào về tính ổn định, bảo mật, khả năng thương mại hay mức độ phù hợp cho một mục đích cụ thể. Toàn bộ rủi ro về chất lượng và vận hành do người dùng tự chịu.
2. **Giới hạn trách nhiệm (GPLv3 — Sections 16 & 17 — Limitation of Liability):**
   Trong mọi trường hợp (trừ khi luật bắt buộc quy định khác), tác giả, chủ sở hữu bản quyền và các cộng tác viên **không chịu trách nhiệm** đối với bất kỳ thiệt hại trực tiếp, gián tiếp, ngẫu nhiên hay hệ quả nào phát sinh từ việc sử dụng hoặc không thể sử dụng phần mềm — bao gồm nhưng không giới hạn ở: mất dữ liệu, gián đoạn máy chủ, bị khóa tài khoản dịch vụ (ban), hoặc tranh chấp với bên thứ ba.
3. **Tuân thủ Điều khoản Dịch vụ (ToS) của Nhà cung cấp Hosting & Game Panel:**
   - **Không dùng để lách giới hạn thuê bao:** Chức năng `PRoot`, nhúng `SSH/SFTP/FTP`, `Smart Multiplexer` hay chạy dịch vụ phụ chỉ hợp lệ khi bạn sở hữu hoặc có quyền quản trị hệ thống đối với **VPS, Dedicated Server, Homelab hoặc Docker/NAT Container tự quản**.
   - **Rủi ro trên Shared Minecraft Hosting:** Rất nhiều nhà cung cấp hosting Minecraft cấm tuyệt đối việc mở tiến trình Linux nền, shell từ xa hoặc nhận kết nối ngoài giao thức Minecraft trên cổng được cấp. Nếu bạn cố tình cài đặt trên hệ thống cấm các hành vi này, tài khoản của bạn có thể bị khóa hoặc chấm dứt hợp đồng ngay lập tức — **tác giả không chịu trách nhiệm và không hỗ trợ vượt qua rào cản bảo mật hay ToS của bất kỳ đơn vị hosting nào**.
4. **Tuân thủ pháp luật địa phương:**
   Người dùng phải tự đảm bảo việc vận hành máy chủ, mã hóa kết nối, lưu trữ dữ liệu và chuyển tiếp cổng tuân thủ đầy đủ quy định pháp luật tại quốc gia/khu vực của mình. Nghiêm cấm lợi dụng mã nguồn cho mục đích xâm nhập trái phép, phát tán mã độc, tấn công mạng hoặc dịch vụ trung gian trái phép.
5. **Khuyến nghị bảo mật khi triển khai:**
   - Nếu chạy dưới dạng Plugin trên máy chủ công cộng mà **không cần** điều khiển từ xa hoặc shell, hãy đặt `ssh-enable=false`, `sftp-enable=false`, `ftp-enable=false` trong `config/service.conf` và giới hạn `bind_address` về `127.0.0.1` trong `config/network.json`.
   - Luôn đổi mật khẩu tự sinh mặc định, ưu tiên dùng khóa SSH (`authorized-keys-file`), không chia sẻ tệp `config/service.conf` công khai.

---

## Trạng thái phát triển

- **Nền tảng hỗ trợ chính**: Hiện tại **Linux** (Linux thuần, Docker/Panel, WSL, Termux) là nhánh hỗ trợ chính và hoạt động ổn định nhất. **Windows và macOS hiện chưa được hỗ trợ chính thức** *(trên Windows, vui lòng chạy thông qua **WSL**)*.
- **Tính ổn định**: Các tính năng cốt lõi (`PRoot`, `SSH/SFTP/FTP`, `Smart Multiplexer`) đang được hoàn thiện và thử nghiệm liên tục; có thể phát sinh lỗi không mong muốn trên một số hệ điều hành/panel giới hạn quyền.
- **Khả năng thay đổi**: Định dạng tệp cấu hình (`config/network.json`, `config/service.conf`) và cơ chế định tuyến có thể thay đổi ở các bản phát hành kế tiếp *(dù hệ thống luôn cố gắng hỗ trợ tự động di chuyển cấu hình cũ)*.
- **Khuyến nghị sử dụng**:
  - Sao lưu định kỳ dữ liệu quan trọng, `config/` và `.mjt-box/roots/` trước khi nâng cấp phiên bản mới.
  - Cân nhắc kỹ và kiểm thử trước khi dùng cho hệ thống **Production** quan trọng.
  - Đổi mật khẩu mặc định trong `config/service.conf` ngay sau lần khởi chạy đầu tiên.

---

## Yêu cầu hệ thống

| Thành phần | Yêu cầu | Ghi chú |
|---|---|---|
| **Java Runtime** | Java **11+** *(khuyên dùng 17+)* | Hoặc chạy `./start.sh` trên Linux để tự tải Portable JRE |
| **Build từ mã nguồn** | Maven **3.8+** | JDK 11 trở lên |
| **Hệ điều hành hỗ trợ** | **Linux** *(Native, Docker/Panel, WSL, Termux)* | Nhánh hỗ trợ chính, hoạt động đầy đủ (`PRoot` + Mạng ảo + `SSH/SFTP/FTP`). **Windows** & **macOS** hiện **chưa hỗ trợ** *(trên Windows hãy dùng qua WSL)* |

---

## Cài đặt và Khởi chạy

### 1. Build từ mã nguồn

```bash
mvn clean test package
```

Tệp shaded JAR hoàn chỉnh được xuất tại:

```text
target/mjt-box-release-0.2.2.jar
```

> Có thể đổi tên thành `server.jar` nếu chạy trên môi trường container tự quản yêu cầu tên tệp cố định.

### 2. Chạy ở chế độ Standalone

**Trên Linux / WSL / Termux:**

```bash
chmod +x start.sh
./start.sh nogui
```

**Hoặc chạy trực tiếp bằng Java:**

```bash
java -jar target/mjt-box-release-0.2.2.jar nogui
```

> Tùy chọn bỏ qua menu chọn ngôn ngữ khi khởi động: thêm `--lang=en` hoặc `--lang=vi` (hoặc đặt `language=en|vi` trong `mjt.conf`).

Khi khởi chạy lần đầu, MJT Box hỏi chọn ngôn ngữ (`1. English` / `2. Tiếng Việt`), tự sinh `mjt.conf`, `startup-commands.sh`, thư mục `config/` (`service.conf`, `network.json`, `lang/en.properties`, `lang/vi.properties`) và thư mục runtime `.mjt-box/`.

### 3. Chế độ Minecraft Paper Plugin
1. Chép `target/mjt-box-release-0.2.2.jar` vào thư mục `plugins/` và khởi động server.
2. Thư mục dữ liệu plugin nằm tại `plugins/MJTBox/` (hoặc thư mục dữ liệu plugin tương ứng theo cấu hình máy chủ Paper/Spigot của bạn).
3. Các lệnh quản trị (quyền `mjt.admin`, mặc định OP):
   - `/mjt status` — xem trạng thái mạng ảo, PRoot và đường dẫn `startup-commands.sh`
   - `/mjt setup [ubuntu-22.04|alpine-3.24|debian-bullseye]` — tải và khởi tạo PRoot Linux
   - `/mjt exec <lệnh>` / `/mjt log [số dòng]` — chạy lệnh shell và xem log PRoot
   - `/mjt restart` → `/mjt confirm` hoặc `/mjt cancel` — xác nhận Có/Không trước khi khởi động lại PRoot
   - `/mjt reload` / `/mjt lang <en|vi>` / `/mjt stop-os` — nạp lại cấu hình / đổi ngôn ngữ hiển thị / dừng container PRoot

---

## Kết nối SSH và SFTP

Mật khẩu tự sinh lần đầu được lưu trong `config/service.conf` (tài khoản mặc định: `username=mjt`).

### Kết nối Terminal qua SSH

```bash
ssh mjt@<ip-hoac-ten-mien> -p <cong-smartplex>
```

- Thư mục mặc định khi đăng nhập SSH là thư mục khởi chạy MJT Box (`/workspace`, gắn làm `HOME` = `~`).
- Dấu nhắc mặc định có dạng `mjt@mjt-box:~$ ` (có thể đổi tên máy chủ hiển thị qua `hostname=` trong `config/service.conf`).
- Nhấn `Ctrl+C` để dừng tiến trình đang chạy và gõ `exit` để thoát phiên SSH.

### Kết nối SFTP (SFTP / FTP)

- **Khuyên dùng SFTP (phù hợp với VPS/Container tự quản phía sau NAT chỉ mở 1 cổng công khai)**:
  - **Host**: `sftp://<ip-hoac-ten-mien>` *(hoặc chọn **Protocol**: `SFTP - SSH File Transfer Protocol`)*
  - **Port**: cổng SmartPlex (hoặc `sftp-port` nếu tắt định tuyến SmartPlex)
  - **Username / Password**: lấy từ `config/service.conf`
- **FTP truyền thống (`ftp://`)**: cần mở thêm dải cổng Passive (`21200-21250`, chỉnh bằng `ftp-passive-ports`) trên tường lửa/NAT. Trên môi trường chỉ mở **1 cổng duy nhất**, kết nối `PASV`/`MLSD` của FTP sẽ timeout do cổng dữ liệu bị tường lửa chặn — hãy dùng **SFTP** trên cùng cổng đó.

---

## Cấu hình

Tất cả tệp cấu hình đều được tự động tạo khi khởi chạy và hỗ trợ Hot-Reload.

### 1. `config/service.conf` — Dịch vụ SSH / SFTP / FTP

| Khóa cấu hình | Mặc định | Mô tả |
|---|---|---|
| `ssh-enable`, `sftp-enable`, `ftp-enable` | `true` | Bật/tắt từng dịch vụ tương ứng |
| `username`, `password` | `mjt` / *tự sinh* | Tài khoản thống nhất dùng chung cho cả SSH, SFTP và FTP |
| `smart-multiplexer-route` | `true` | Điều phối qua cổng chung Smart Multiplexer (`false` = mở trực tiếp theo `ip`/`port`) |
| `ip` | `127.0.0.1` | Địa chỉ bind nội bộ cho các dịch vụ |
| `hostname` | *(trống)* | Tên hiển thị sau `@` trên prompt SSH (để trống hoặc `auto` = `mjt-box`) |
| `max-sessions` | `0` | Giới hạn số phiên đồng thời (`0` = không giới hạn) |
| `ssh-port`, `sftp-port`, `ftp-port` | `auto` | `auto` (ưu tiên cổng chuẩn `22`/`21`, tự fallback `2222`/`2121`) hoặc số cổng cụ thể |
| `ssh-shell-mode` | `auto` | `auto` (PRoot nếu sẵn sàng), `proot`, hoặc `host` |
| `sftp-root-dir`, `ftp-root-dir` | `auto` | `auto` (thư mục khởi chạy), `rootfs`, hoặc đường dẫn tùy chỉnh |
| `ftp-passive-ports` | `auto` | Dải cổng dữ liệu Passive FTP (mặc định `21200-21250`) |

> Hỗ trợ tự động di chuyển cấu hình cũ từ `config/server.conf` hoặc thư mục `config/service/` sang `config/service.conf`.

### 2. `mjt.conf` — Hệ thống và PRoot

| Khóa cấu hình | Mặc định | Mô tả |
|---|---|---|
| `language` | `ask` | Ngôn ngữ giao diện (`ask` = hỏi `1. English` / `2. Tiếng Việt` khi khởi động, `en`, `vi`) |
| `auto-boot-os` | *(trống)* | ID distro tự khởi chạy không qua menu (`alpine-3.24`, `ubuntu-22.04`, `debian-bullseye`) |
| `debian-frontend-noninteractive` | `true` | Chạy `apt` ở chế độ không tương tác cho Ubuntu/Debian |
| `force-architecture` | `auto` | Ghi đè kiến trúc CPU (`auto`, `x86_64`, `aarch64`, `armv7`, `armhf`, `x86`) |
| `proot-seccomp` | `auto` | Bật/tắt PRoot seccomp (`auto`, `true`, `false`) |

### 3. `config/network.json` — Mạng ảo và Smart Multiplexer

Điều khiển `smart_multiplexer` (`enabled`, `listen_port`, `public_host`, `public_port`, `ssh_check_timeout_ms`, `web_check_timeout_ms`), `ai_assistant`, nhóm định tuyến `tcp` (`web_port`, `minecraft_pc`, ...) và `udp` (`minecraft_pe`, ...), cùng chuyển tiếp cổng `port_mappings`. *(Các tệp cũ như `network-config.json` hoặc mục `service` trong JSON được tự động chuẩn hóa và tách sang `config/service.conf`.)*

#### Định tuyến Website trong `tcp` (Nhóm dịch vụ web, `web_main` & `404`)

Smart Multiplexer hỗ trợ khai báo dịch vụ web trực tiếp trong khối `"tcp"` (lồng nhóm như `"web_a"` → `"sub_weba"`, `"about"`, hoặc khai báo phẳng như `"vscode"` — đồng thời vẫn tương thích khối `"web_port"` cũ) và cho phép đặt trùng tên `sub_web` để gom các đường dẫn/cổng dùng chung một tên URL:

```text
http://<host>:<port>/<tên_dịch_vụ>/<tên_sub_web>[/<path_cấu_hình>]
http://<host>:<port>/<tên_dịch_vụ_phẳng>[/<path_cấu_hình>]
```

| Trường | Mô tả |
|---|---|
| `enabled` | `true` / `false` — bật hoặc tắt dịch vụ cha / `sub_web` (nếu tắt sẽ trả về `404`) |
| `web_main` | `true` — trang chính của nhóm dịch vụ web (duy nhất trong nhóm; truy cập `/web_a/` sẽ chuyển hướng `302` sang `/web_a/<tên_web_main>`) |
| `type`, `ip`, `listen_port` | Giao thức `"tcp"`, IP nội bộ (mặc định `127.0.0.1`), cổng backend hoặc `"auto"` (tự lấy theo cổng của `web_main=true`) |
| `path` | Đường dẫn con của `sub_web` trên backend (vd: `"/"`, `"/about"`, hoặc `"/404"`) |

**Ví dụ cấu hình `tcp`:**

```json
"tcp": {
  "web_a": {
    "sub_weba": {
      "enabled": true,
      "web_main": true,
      "type": "tcp",
      "ip": "127.0.0.1",
      "listen_port": 8081,
      "path": "/"
    },
    "sub_weba": {
      "enabled": true,
      "type": "tcp",
      "ip": "127.0.0.1",
      "listen_port": 8081,
      "path": "/about"
    },
    "sub_weba": {
      "enabled": true,
      "type": "tcp",
      "ip": "127.0.0.1",
      "listen_port": 8083,
      "path": "/about"
    },
    "about": {
      "enabled": true,
      "web_main": false,
      "type": "tcp",
      "listen_port": "auto",
      "path": "/"
    }
  },
  "vscode": {
    "enabled": true,
    "web_main": false,
    "type": "tcp",
    "ip": "127.0.0.1",
    "listen_port": 3000,
    "path": "/"
  }
}
```

**Quy tắc ánh xạ URL & Xử lý `404`:**
- `http://<host>:<port>/web_a/` → chuyển hướng `302 Found` về `/web_a/sub_weba` (mục đang đặt `web_main=true`).
- `http://<host>:<port>/web_a/sub_weba` → định tuyến tới `sub_weba` (`127.0.0.1:8081`, path `/`).
- `http://<host>:<port>/web_a/sub_weba/about` → định tuyến tới mục `sub_weba` khớp `path="/about"` (thử `8081` hoặc `8083` theo trạng thái `enabled`).
- `http://<host>:<port>/web_a/about` → định tuyến tới `"about"` (`listen_port: "auto"` kế thừa cổng `8081` của `web_main`).
- `http://<host>:<port>/vscode/` → định tuyến trực tiếp tới `"vscode"` (`127.0.0.1:3000`, hỗ trợ WebSocket).
- **Trả về `HTTP 404 Not Found`** ngay lập tức khi: truy cập gốc `/`, truy cập đường dẫn `/404` (hoặc cấu hình `"path": "/404"`), hoặc dịch vụ cha / `sub_web` tương ứng đang đặt `"enabled": false`. Nếu dịch vụ đang `enabled=true` nhưng backend chưa chạy sẽ trả về `502 Bad Gateway`.

---

## Cấu trúc thư mục vận hành

Khi chạy MJT Box, các tệp hệ thống và runtime được tổ chức gọn gàng tại thư mục làm việc:

```text
<workspace>/
├── mjt.conf                      # Cấu hình hệ thống PRoot
├── startup-commands.sh           # Kịch bản chạy tự động trong PRoot khi khởi động
├── config/
│   ├── service.conf              # Cấu hình SSH / SFTP / FTP thống nhất
│   ├── network.json              # Cấu hình Smart Multiplexer & TCP/UDP mapping
│   ├── lang/                     # Thư mục bản dịch (có thể tùy chỉnh trực tiếp)
│   │   ├── en.properties         # Gói ngôn ngữ Tiếng Anh (UTF-8)
│   │   └── vi.properties         # Gói ngôn ngữ Tiếng Việt (UTF-8)
│   └── .keys/ssh_host_key.ser    # Khóa SSH Host Key được lưu cố định
└── .mjt-box/                     # Toàn bộ runtime & trạng thái MJT Box
    ├── profile                   # Ghi nhận distro & shell đang kích hoạt
    ├── proot-version             # Phiên bản/kiến trúc PRoot hiện tại
    ├── proot-tmp/                # Thư mục tạm PROOT_TMP_DIR
    ├── restart-request           # Cờ yêu cầu khởi động lại từ lệnh mjt-restart
    ├── jre/                      # Portable JRE (khi cài qua start.sh)
    ├── proot/bin/proot           # Nhị phân PRoot
    └── roots/<distro>-fs/        # Hệ thống tệp gốc Linux (vd: ubuntu-22.04-fs, alpine-3.24-fs)
```

---

## Lệnh quản trị Plugin

Quyền yêu cầu: `mjt.admin` (mặc định `OP`).

| Lệnh | Mô tả |
|---|---|
| `/mjt status` | Xem trạng thái mạng ảo, cổng SmartPlex, dịch vụ SSH/SFTP/FTP và PRoot |
| `/mjt setup [distro]` | Tải và thiết lập PRoot Linux (`ubuntu-22.04`, `alpine-3.24`, `debian-bullseye`) |
| `/mjt boot [distro]` | Khởi chạy PRoot Linux nền |
| `/mjt exec <lệnh>` | Gửi lệnh vào shell PRoot đang chạy |
| `/mjt log [số_dòng]` | Xem các dòng log gần nhất từ PRoot |
| `/mjt restart` | Yêu cầu khởi động lại PRoot (xác nhận bằng `/mjt confirm` hoặc `/mjt cancel`) |
| `/mjt reload` | Nạp lại cấu hình `mjt.conf`, `startup-commands.sh`, `config/service.conf`, `config/network.json` |
| `/mjt lang <en\|vi>` | Chuyển đổi ngôn ngữ hiển thị giữa Tiếng Anh (`en`) và Tiếng Việt (`vi`) |
| `/mjt stop-os` | Dừng tiến trình PRoot Linux đang chạy |

---

## Báo lỗi & Đóng góp

Nếu gặp lỗi trong quá trình cài đặt, vận hành hoặc muốn đóng góp ý tưởng cải thiện dự án, vui lòng mở một báo cáo tại **[GitHub Issues](https://github.com/mjt-project/mjt-box/issues)** và cung cấp đầy đủ thông tin sau để được hỗ trợ nhanh nhất:

1. **Phiên bản & Chế độ chạy**: Phiên bản MJT Box đang dùng (vd: `release v0.2.2`) và chế độ `Standalone` hay `Paper/Spigot Plugin`.
2. **Thông tin môi trường**: Hệ điều hành máy chủ (Linux, Docker/Panel, Termux, WSL, Windows), kiến trúc CPU (`x86_64`, `aarch64`...), distro PRoot đang chạy và phiên bản Java (`java -version`).
3. **Các bước tái hiện lỗi**: Câu lệnh đã nhập, đường dẫn URL đã truy cập hoặc thao tác cụ thể gây ra lỗi.
4. **Nhật ký lỗi (Logs)**: Toàn bộ thông báo lỗi / stack trace trên console, kết quả `/mjt status` hoặc `/mjt log` (nếu có).
5. **Tệp cấu hình liên quan**: Nội dung `mjt.conf`, `config/service.conf`, `config/network.json`.

> [!CAUTION]
> **Bảo mật thông tin trước khi báo lỗi:** Tuyệt đối **che hoặc xóa `password`**, khóa SSH (`.keys/`), địa chỉ/token API nhạy cảm trong tệp cấu hình và log trước khi đăng tải công khai lên GitHub Issues.

Mọi phản hồi, báo lỗi và Pull Request đóng góp mã nguồn đều rất đáng trân trọng để giúp **MJT Box** ổn định và hoàn thiện hơn.

---

## Tài liệu liên quan

- [STRUCTER.md](STRUCTER.md) — Sơ đồ kiến trúc mã nguồn Java và các module trong dự án.
- [CHANGELOG.md](CHANGELOG.md) — Nhật ký thay đổi theo từng phiên bản.

---

## Ghi nhận và Giấy phép

MJT Box là công cụ điều phối độc lập. Ở chế độ runtime, phần mềm có thể tải động các thành phần mã nguồn mở từ nguồn phát hành chính thức của tác giả tương ứng và không phân phối lại các nhị phân đó trong mã nguồn:

| Thành phần | Giấy phép | Nguồn chính thức |
|---|---|---|
| PRoot | GPL-2.0 | https://github.com/proot-me/proot |
| BusyBox | GPL-2.0 | https://busybox.net/ |
| Eclipse Temurin JRE | GPL-2.0 (Classpath Exception) | https://adoptium.net/ |
| Alpine Linux Mini RootFS | MIT | https://alpinelinux.org/downloads/ |
| Ubuntu 22.04 Base RootFS | Ubuntu / Canonical Licensing | https://ubuntu.com/download/server |
| Debian Minimal RootFS | Debian Free Software Guidelines (DFSG) | https://www.debian.org/ |
| Apache MINA SSHD & FtpServer | Apache-2.0 | https://mina.apache.org/ |
| SLF4J | MIT | https://www.slf4j.org/ |

Mã nguồn của **MJT Box** được phát hành theo giấy phép **GNU General Public License v3.0 (GPLv3)** — xem toàn văn tại [LICENSE](LICENSE) và ghi nhận thư viện bên thứ ba tại [NOTICE](NOTICE). Việc phân phối các thư viện `Apache-2.0` và `MIT` bên trong dự án GPLv3 tuân thủ quy định tương thích giấy phép của FSF và kèm đầy đủ thông báo bản quyền gốc.
