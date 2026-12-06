# MJT Box

[![Version](https://img.shields.io/badge/version-0.2.0-blue.svg)](CHANGELOG.md)
[![Java](https://img.shields.io/badge/Java-11%2B-orange.svg)](#yêu-cầu-hệ-thống)
[![Mode](https://img.shields.io/badge/mode-Standalone%20%7C%20Paper%20Plugin-success.svg)](#cài-đặt-và-khởi-chạy)
[![License](https://img.shields.io/badge/license-Apache%202.0-green.svg)](LICENSE)

> **Multi-Protocol Java Tunnel, Built-in SSH/SFTP/FTP & Rootless Linux Sandbox** — đóng gói gọn trong một tệp JAR duy nhất cho cả **Standalone CLI** và **Minecraft Server Plugin** (Bukkit / SpigotMC / Paper / Purpur).

MJT Box biến một runtime Java thông thường hoặc máy chủ Minecraft thành môi trường Linux không cần quyền `root` (thông qua **PRoot**), đi kèm **SSH / SFTP / FTP tích hợp sẵn** và **Smart Port Multiplexer v4** cho phép gộp nhiều giao thức TCP/UDP trên cùng một cổng duy nhất.

---

## Mục lục

- [Tính năng chính](#tính-năng-chính)
- [Yêu cầu hệ thống](#yêu-cầu-hệ-thống)
- [Cài đặt và Khởi chạy](#cài-đặt-và-khởi-chạy)
- [Kết nối SSH và FileZilla](#kết-nối-ssh-và-filezilla)
- [Cấu hình](#cấu-hình)
- [Cấu trúc thư mục vận hành](#cấu-trúc-thư-mục-vận-hành)
- [Lệnh quản trị Plugin](#lệnh-quản-trị-plugin)
- [Tài liệu liên quan](#tài-liệu-liên-quan)
- [Ghi nhận và Giấy phép](#ghi-nhận-và-giấy-phép)

---

## Tính năng chính

- **Dual-Mode Single JAR (`mjt-box_0.2.0.jar`)**
  - **Standalone**: chạy trực tiếp qua `java -jar` hoặc `./start.sh` (tự cài Temurin JRE 21 vào `.mjt-box/jre/` nếu hệ thống chưa có Java).
  - **Minecraft Plugin (`MJTBox`)**: tương thích **Bukkit / CraftBukkit / SpigotMC / Paper / Purpur** (không hỗ trợ Folia). Tự động tránh trùng `server-port` của Minecraft và cô lập dependency bên trong shaded JAR.
- **Rootless Linux Sandbox (PRoot)**
  - Tự tải nhị phân PRoot phù hợp CPU (`x86_64`, `aarch64`, `armv7`, `armhf`, `x86`) và cấp phát hệ điều hành (`alpine-3.24`, `ubuntu-22.04`, `debian-bullseye`) với kiểm tra toàn vẹn và tự phục hồi khi giải nén lỗi.
  - Hỗ trợ `startup-commands.sh` chạy tự động khi khởi động và yêu cầu xác nhận Có/Không khi dùng `mjt-restart` hoặc `/mjt restart`.
- **Built-in SSH / SFTP / FTP Server (Zero Manual Setup)**
  - Nhúng sẵn **Apache MINA SSHD** (SSH + SFTP) và **Apache FtpServer** (FTP) ngay trong JAR — không cần tự cài `openssh-server` hay mở thêm port thủ công bên trong Linux.
  - Thống nhất **1 cặp `username` / `password` duy nhất** trong `config/service.conf` cho cả SSH, SFTP và FTP; hỗ trợ đa phiên đồng thời (`max-sessions=0`) và Hot-Reload sau mỗi `3` giây.
  - Tự động cấp phát PTY đa tầng (`guest-python3` → `host-python3` → `script` → `pipe` fallback), hỗ trợ ngắt lệnh `Ctrl+C`, lịch sử mũi tên Lên/Xuống và dấu nhắc mặc định `<user>@mjt-box:~$` ngay tại thư mục khởi chạy (`/workspace`).
- **Smart Port Multiplexer v4 (TCP + UDP 1 cổng)**
  - Tự nhận diện lưu lượng theo 3 tầng:
    1. **Tầng 1**: SSH / SFTP (`SSH-2.0-`) và FTP (`config/service.conf`).
    2. **Tầng 2**: HTTP/Web định tuyến theo path dài nhất / nhóm / fallback (`config/network.json`).
    3. **Tầng 3**: Minecraft Java, Minecraft Bedrock (RakNet + `NetherNet` SDP ICE) và các dịch vụ TCP/UDP khác với Round-Robin và Mini AI Q-Score.

---

## Yêu cầu hệ thống

| Thành phần | Yêu cầu | Ghi chú |
|---|---|---|
| **Java Runtime** | Java **11+** | Hoặc chạy `./start.sh` trên Linux để tự tải JRE |
| **Build từ mã nguồn** | Maven **3.8+** | JDK 11 trở lên |
| **Môi trường PRoot Linux** | Linux (Native, Docker/Panel, Termux, WSL) | Trên Windows/macOS, hệ thống chạy Mạng ảo + SSH/SFTP/FTP qua shell máy chủ (`host`) |

---

## Cài đặt và Khởi chạy

### 1. Build từ mã nguồn

```bash
mvn clean test package
```

Tệp JAR hoàn chỉnh duy nhất được xuất tại:

```text
target/mjt-box_0.2.0.jar
```

### 2. Chạy ở chế độ Standalone

**Trên Linux / Termux / macOS:**

```bash
chmod +x start.sh
./start.sh nogui
```

**Hoặc chạy trực tiếp bằng Java (Windows / Linux / macOS):**

```bash
java -jar mjt-box_0.2.0.jar nogui
```

Lần đầu khởi chạy, MJT Box tự sinh đầy đủ `mjt.conf`, `startup-commands.sh`, `config/service.conf`, `config/network.json` và thư mục runtime `.mjt-box/`.

### 3. Cài đặt làm Plugin Minecraft (Paper / Purpur / Spigot / Bukkit)

1. Chép `target/mjt-box_0.2.0.jar` vào thư mục `plugins/` của server Minecraft.
2. Khởi động server — thư mục dữ liệu plugin nằm tại `plugins/MJTBox/` (hoặc `plugins/data/patchbukkit/paper-runtime/plugins/MJTBox/` trên PatchBukkit).
3. Nếu Smart Multiplexer trùng `server-port` trong `server.properties`, MJT Box sẽ tự dời cổng Multiplexer để không xung đột với server game.

---

## Kết nối SSH và FileZilla

Mật khẩu tự sinh lần đầu được lưu trong `config/service.conf` (tài khoản mặc định: `username=mjt`).

### Kết nối Terminal qua SSH

```bash
ssh mjt@<ip-hoac-ten-mien> -p <cong-smartplex>
```

- Thư mục mặc định khi đăng nhập SSH là thư mục khởi chạy MJT Box (`/workspace`, gắn làm `HOME` = `~`).
- Dấu nhắc mặc định có dạng `mjt@mjt-box:~$ ` (có thể đổi tên máy chủ hiển thị qua `hostname=` trong `config/service.conf`).
- Nhấn `Ctrl+C` để dừng tiến trình đang chạy và gõ `exit` để thoát phiên SSH.

### Kết nối FileZilla (SFTP / FTP)

- **Khuyên dùng SFTP (chạy được trên máy chủ chỉ mở 1 cổng như Pterodactyl / NAT Panel)**:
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
| `auto-boot-os` | *(trống)* | ID distro tự khởi chạy không qua menu (`alpine-3.24`, `ubuntu-22.04`, `debian-bullseye`) |
| `debian-frontend-noninteractive` | `true` | Chạy `apt` ở chế độ không tương tác cho Ubuntu/Debian |
| `force-architecture` | `auto` | Ghi đè kiến trúc CPU (`auto`, `x86_64`, `aarch64`, `armv7`, `armhf`, `x86`) |
| `proot-seccomp` | `auto` | Bật/tắt PRoot seccomp (`auto`, `true`, `false`) |

### 3. `config/network.json` — Mạng ảo và Smart Multiplexer

Điều khiển `smart_multiplexer` (`enabled`, `listen_port`, `public_host`, `public_port`, `ssh_check_timeout_ms`, `web_check_timeout_ms`), `ai_assistant`, nhóm định tuyến `tcp` (`web_port`, `minecraft_pc`, `minecraft_pe`, ...) và `udp`, cùng chuyển tiếp cổng `port_mappings`. *(Mục `service` cũ trong JSON được tự động tách sang `config/service.conf`.)*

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
| `/mjt stop-os` | Dừng tiến trình PRoot Linux đang chạy |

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
| Alpine Linux Mini RootFS | MIT | https://alpinelinux.org/downloads/ |
| Ubuntu 22.04 Base RootFS | Ubuntu / Canonical Licensing | https://ubuntu.com/download/server |
| Debian Minimal RootFS | Debian Free Software Guidelines (DFSG) | https://www.debian.org/ |
| Apache MINA SSHD & FtpServer | Apache-2.0 | https://mina.apache.org/ |

Mã nguồn của **MJT Box** được phát hành theo giấy phép **Apache License 2.0** — xem chi tiết tại [LICENSE](LICENSE).
