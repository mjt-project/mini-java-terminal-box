# MJT Box

[![Version](https://img.shields.io/badge/version-beta%20v0.3.0-blue.svg)](CHANGELOG.md)
[![Status](https://img.shields.io/badge/status-active%20development-yellow.svg)](#development-status)
[![Java](https://img.shields.io/badge/Java-11%2B-orange.svg)](#system-requirements)
[![Mode](https://img.shields.io/badge/mode-Standalone%20%7C%20Paper%20Plugin-success.svg)](#installation-and-startup)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

**MJT Box** is a Java 11+ system orchestrator packaged as a single executable JAR with an integrated **PRoot Linux Sandbox**, **Smart Multiplexer (HTTP/TCP/UDP/Minecraft)**, and built-in **SSH / SFTP / FTP** servers. It supports running in **Standalone mode** or embedded directly as a **Bukkit / Paper / Spigot / Purpur plugin** on self-managed servers.

> [!CAUTION]
> **Disclaimer & Hosting Terms of Service Notice (GPLv3):**
> - **Account Suspension / Ban Risk on Shared Minecraft Hosting:** Many commercial Minecraft hosting providers and managed game panels **strictly prohibit** running arbitrary Linux shells (PRoot), embedded SSH/SFTP/FTP servers, web servers, or multi-protocol multiplexing on the game port. Users **must independently review and comply with the Terms of Service (ToS / AUP)** of their infrastructure provider before deploying this software.
> - **Permitted Scope:** This project is intended strictly for **self-managed VPS instances, dedicated servers, personal containers/homelabs, or authorized test environments under your lawful control**. Use to circumvent hosting quotas, abuse shared resources, or conduct unlawful activities under any jurisdiction is strictly prohibited.
> - **Per GNU GPLv3 Sections 15, 16, and 17:** This software is provided **"AS IS"** without warranty of any kind; the authors and contributors assume **no liability** for damages, data loss, provider account suspension/termination, or legal consequences arising from user deployment (see [Disclaimer & Acceptable Use (GPLv3)](#disclaimer--acceptable-use-gplv3)).

> [!WARNING]
> **Active / Early Development:**
> Behavior, stability on restricted environments, and configuration layouts may evolve across releases. If you encounter issues, please submit a detailed report under [Reporting Issues & Contributing](#reporting-issues--contributing).

---

## Disclaimer & Acceptable Use (GPLv3)

**MJT Box** is licensed under the **GNU General Public License v3.0 ([LICENSE](LICENSE))**. By downloading, compiling, or running this project, you acknowledge and agree to the following:

1. **Disclaimer of Warranty (GPLv3 — Section 15):**
   The software is provided *"AS IS"*, without any express or implied warranties of stability, security, merchantability, or fitness for a particular purpose. The entire risk as to quality and performance rests with you.
2. **Limitation of Liability (GPLv3 — Sections 16 & 17):**
   In no event (unless required by applicable law) shall the authors, copyright holders, or contributors be liable for any direct, indirect, incidental, special, or consequential damages arising out of the use or inability to use the software — including but not limited to data loss, server downtime, hosting account suspension/termination, or third-party disputes.
3. **Compliance with Hosting & Game Panel Terms of Service:**
   - **No Plan Circumvention:** Features such as `PRoot`, embedded `SSH/SFTP/FTP`, `Smart Multiplexer`, and auxiliary service routing are intended solely for **VPS instances, dedicated servers, homelabs, or self-hosted Docker/NAT containers** that you own or have explicit administrative authorization to operate.
   - **Shared Minecraft Hosting Risk:** Most shared Minecraft hosts forbid background Linux processes, remote shells, or accepting non-Minecraft traffic on assigned game ports. Deploying MJT Box where prohibited can result in immediate service termination — **the authors accept no responsibility and will not assist in bypassing any provider security control or ToS restriction**.
4. **Local Law Compliance:**
   You are solely responsible for ensuring that server operation, encrypted tunnels, data storage, and port forwarding comply with all applicable local, national, and international laws. Using this source code for unauthorized access, malware distribution, network attacks, or unauthorized relaying is strictly forbidden.
5. **Deployment Security Recommendations:**
   - When running as a Plugin on a public server where remote shell or file services are **not required**, set `ssh=false`, `sftp=false`, and `ftp=false` in `config/service/account.conf` and restrict `bind_address` to `127.0.0.1` in `config/network.json`.
   - Always replace the auto-generated default password immediately, prefer SSH public-key authentication (`authorized-keys-file`), and never share `config/service/account.conf` or `config/service/` credentials publicly.

---

## Development Status

- **Primary Supported Platform:** **Linux** (native Linux, Docker/panels, WSL, Termux) is currently the primary supported branch and runs with full stability. **Windows and macOS are not natively supported yet** *(on Windows, please run via **WSL**)*.
- **Stability:** Core subsystems (`PRoot`, `SSH/SFTP/FTP`, `Smart Multiplexer`) are actively tested and refined; unexpected issues may still occur on highly restricted OS images or panels.
- **Compatibility:** Configuration schemas (`config/network.json`, `config/general.conf`, `config/proot-config.conf`, `config/service/`) and routing behavior may evolve in upcoming releases *(automatic migration from legacy config layouts is maintained whenever possible)*.
- **Best Practices:**
  - Back up important data, `config/`, and `.mjt-box/roots/` regularly before upgrading.
  - Evaluate and test thoroughly before relying on MJT Box in critical **production** environments.
  - Change the auto-generated password in `config/service/account.conf` right after first startup.

---

## System Requirements

| Component | Requirement | Notes |
|---|---|---|
| **Java Runtime** | Java **11+** *(17+ recommended)* | Or run `./start.sh` on Linux to auto-download a Portable JRE |
| **Minecraft Server (Plugin Mode)** | **Minecraft Java 1.14+** (`api-version: 1.14`) | Bukkit / CraftBukkit / Spigot / Paper / Purpur running on **Java 11+** *(Folia not supported)* |
| **Build from Source** | Maven **3.8+** | JDK 11 or newer |
| **Supported OS** | **Linux** *(Native, Docker/Panel, WSL, Termux)* | Primary branch with full feature support (`PRoot` + Virtual Network + `SSH/SFTP/FTP`). Native **Windows** & **macOS** are **not supported yet** *(use WSL on Windows)* |

---

## Installation and Startup

### 1. Build from Source

```bash
mvn clean test package
```

The shaded fat JAR is produced at:

```text
target/mjt-box-beta-0.3.0.jar
```

> You may rename this JAR (for example to `server.jar`) if your self-managed container panel expects a fixed filename.

### 2. Run in Standalone Mode

**On Linux / WSL / Termux:**

```bash
chmod +x start.sh
./start.sh nogui
```

**Or invoke Java directly:**

```bash
java -jar target/mjt-box-beta-0.3.0.jar nogui
```

> Optional: skip the startup language prompt by passing `--lang=en` or `--lang=vi` (or setting `language=en` / `language=vi` in `mjt.conf`).

On first launch, MJT Box prompts **once** for interface language selection (`en` / `vi`), saves your selection to `config/general.conf` (subsequent launches skip the prompt — edit `config/general.conf` or run `mjtbox lang` to change anytime), generates `startup-commands.sh`, the `config/` directory (`general.conf`, `proot-config.conf`, `service/account.conf`, `service/sshd.conf`, `service/sftp.conf`, `service/ftp.conf`, `network.json`, `lang/en.properties`, `lang/vi.properties`), removes obsolete `config/service.conf` / `config/server.conf` files, and initializes `.mjt-box/`.

### CLI Commands (`mjtbox`)

Standardized CLI commands prefixed with `mjtbox` work consistently **during startup** (both as JAR launch arguments and at interactive startup prompts), **inside a running PRoot / SSH session**, and in **Paper/Spigot (`/mjtbox`)**:

```bash
java -jar target/mjt-box-beta-0.3.0.jar mjtbox help
java -jar target/mjt-box-beta-0.3.0.jar mjtbox proot check
```

| Command | Description |
|---|---|
| `mjtbox help` / `version` | Show CLI command reference or MJT Box / Java / host / PRoot versions |
| `mjtbox status` | Inspect language, PRoot version/channel, SSH/SFTP/FTP, and SmartPlex status |
| `mjtbox setup [distro\|number] [--yes]` | Check rootfs: prompt & install PRoot + rootfs on first run, or confirm clean wipe & reinstall of PRoot + rootfs only (checking latest PRoot update) |
| `mjtbox access <show\|add\|remove>` | View, authorize, or revoke players in `config/minecraft-player-access.json` allowed to run `/mjtbox` in-game |
| `mjtbox reload` | Reload `config/general.conf`, `config/proot-config.conf`, `startup-commands.sh`, `config/service/`, `config/minecraft-player-access.json`, and `config/network.json` |
| `mjtbox restart [--yes\|-y]` | Restart PRoot and re-run `startup-commands.sh` (skips confirmation with `--yes`) |
| `mjtbox stop` | Stop the active PRoot session cleanly |
| `mjtbox lang <en\|vi\|ask>` | Switch display language in `config/general.conf` (or reset to `ask`) |
| `mjtbox setting [list\|get\|set]` | View or update any setting (e.g., `mjtbox setting set language en`, `mjtbox setting set account.ftp true`) with instant Hot-Reload |
| `mjtbox proot status \| check \| update [ver] [--force]` | Inspect PRoot settings, check latest upstream release (GitHub priority), and upgrade binary |
| `mjtbox proot channel <stable\|beta\|dev\|nightly>` | Switch release channel in `config/proot-config.conf` |
| `mjtbox proot version <auto\|latest\|5.5.0>` | Track newest release or pin an explicit PRoot version |
| `mjtbox proot source <github\|auto\|gitlab\|alpine\|custom>` | Choose download source (`github` prioritized by default) |
| `mjtbox proot backend <auto\|proot\|userns\|rootless\|host>` | Configure execution backend (`PRoot -> UserNS -> LD_PRELOAD -> Host`) |
| `mjtbox proot custom-url <url\|none>` | Set or clear `custom-download-url` (GitHub URLs recommended when available) |

### 3. Run as a Minecraft Plugin (Minecraft 1.14+ / Java 11+)

1. Copy `target/mjt-box-beta-0.3.0.jar` into your **Minecraft 1.14+** server's `plugins/` folder (running on **Java 11+**, Bukkit / Spigot / Paper / Purpur) and start the server.
2. Plugin data is stored under `plugins/MJTBox/` (or the configured data folder for your Paper/Spigot server).
3. **Port-25565 Netty Bridge (`PaperPortBridge`, enabled via `share_paper_port=true`):** PaperMC retains ownership of `server-port` (e.g., `25565`) while MJT Box inspects incoming first packets zero-copy and transparently relays non-Minecraft protocols (`SSH`, `SFTP`, `HTTP`, `TLS`, etc.) over `127.0.0.1` to the internal Smart Multiplexer without needing a second open host port. Loaded at `POSTWORLD` with `softdepend` (`ViaVersion`, `ViaBackwards`, `ViaRewind`, `ProtocolLib`, `Geyser-Spigot`) so cross-version protocol hooks initialize cleanly before MJT Box attaches. *(Note: on Minecraft 26.3+, upgrade ViaVersion to `5.12.0+` / `5.12.3+`, since ViaVersion `5.11.x` throws `Server version has not been loaded yet` and blocks multi-version joins.)* In Plugin mode, `minecraft_pc` and `minecraft_pe` in `config/network.json` default to `enabled=false` unless explicitly enabled with `"enabled": true`.
4. **Player Access Whitelist (`config/minecraft-player-access.json`):** Only console/RCON callers and explicitly whitelisted players matching player name + optional UUID + optional IP in `config/minecraft-player-access.json` (plus OP / `mjtbox.admin`) may run `/mjtbox` or view `/mjtbox` tab completions; normal players—and even unlisted OPs—are denied.
5. Administrative commands (permission: `mjtbox.admin`, default `OP` + whitelist entry in `config/minecraft-player-access.json`):
   - `/mjtbox status` — inspect virtual network, Port-25565 bridge, SmartPlex, PRoot status, and `startup-commands.sh` path
   - `/mjtbox access <add <player_name|uuid|ip> | remove <player_name|uuid|ip> | show>` — manage authorized in-game players (online players auto-resolve live UUID & IP when added via Paper)
   - `/mjtbox setup [distro|number] [confirm|cancel]` — check existing rootfs (first run selects & downloads; repeat run confirms wiping PRoot + rootfs only, checks PRoot update, and reinstalls)
   - `/mjtbox exec <command>` / `/mjtbox log [lines]` — run a shell command or view PRoot output logs
   - `/mjtbox restart` -> `/mjtbox confirm` or `/mjtbox cancel` — confirm Yes/No before restarting PRoot
   - `/mjtbox reload` / `/mjtbox lang <en|vi>` / `/mjtbox stop-os` — reload configuration / switch UI language / stop the PRoot container

---

## Connecting via SSH and SFTP

Login credentials (including the auto-generated initial password) and the 3 service switches (`ssh=true`, `sftp=true`, `ftp=false`) are stored in `config/service/account.conf` (default account: `username=mjt`).

### SSH Terminal Connection

```bash
ssh mjt@<host-or-ip> -p <smartplex-port>
```

- The default SSH working directory is the MJT Box workspace root (`/workspace`, mapped as `HOME` = `~`).
- The default shell prompt looks like `mjt@mjt-box:~$ ` (customize via `Hostname=` in `config/service/sshd.conf`).
- Press `Ctrl+C` to interrupt the foreground process and type `exit` to close the SSH session.

### File Transfer (SFTP / FTP)

- **Recommended: SFTP (ideal for VPS/containers behind NAT exposing only 1 public port)**:
  - **Host**: `sftp://<host-or-ip>` *(or select **Protocol**: `SFTP - SSH File Transfer Protocol`)*
  - **Port**: the SmartPlex port (or `sftp-port` if SmartPlex routing is disabled)
  - **Username / Password**: configured in `config/service/account.conf`
- **Legacy FTP (`ftp://`)**: requires opening the passive port range (`21200-21250`, configurable via `ftp-passive-ports`) through your firewall/NAT. Behind a single-port NAT setup, `PASV`/`MLSD` data connections will time out because passive data ports are blocked — use **SFTP** over the single SmartPlex port instead.

---

## Configuration

All configuration files are generated automatically at startup and support **Hot-Reload** (changes take effect automatically within ~3 seconds).

### 1. `config/service/` (`account.conf`, `sshd.conf`, `sftp.conf`, `ftp.conf`) — SSH / SFTP / FTP Services

> All built-in SSH, SFTP, and FTP configuration lives cleanly inside `config/service/` with automatic Hot-Reload (obsolete `config/service.conf*` and `config/server.conf*` files are migrated automatically and deleted).

- **`config/service/account.conf`** — Service Switches & User Accounts:
  - Top-level service switches (`ssh=true`, `sftp=true`, `ftp=false`), primary account (`username=mjt`, `password=...`, `allow-ssh`, `allow-sftp`, `allow-ftp`, `read-only`, `root-dir`, `authorized-keys-file`, `shell-mode`), plus multi-user entries via `user.<name>.*` (includes a commented `user.root.*` template ready to uncomment).
- **`config/service/sshd.conf`** — Network Binding, Routing & Full OpenSSH / Apache MINA SSHD Options:
  - Network & prompt: `Ip` (`127.0.0.1`), `Port` (`auto` -> 22/2222), `SmartMultiplexerRoute` (`true`), `Hostname` (blank or `auto` = `mjt-box`), `PromptSymbol` (`auto`), `ShellMode` (inherits `account.conf`), `MaxSessions` (`0` = unlimited).
  - Port forwarding & tunnels: `AllowTcpForwarding` (default `all` — supports `ssh -L`, `ssh -R`, `ssh -D`), `PermitOpen` (`any` or comma-separated `host:port` list), `GatewayPorts`, `AllowAgentForwarding`, `AllowX11Forwarding`.
  - Authentication & access control: `PasswordAuthentication`, `PubkeyAuthentication`, `AuthorizedKeysFile`, `PreferredAuthentications`, `MaxAuthTries`, `LoginGraceTime`, `PermitTTY`, `PermitExec`.
  - Connection & transport tuning: `ClientAliveInterval`, `ClientAliveCountMax`, `IdleTimeout`, `ChannelOpenTimeout`, `MaxConcurrentChannels`, `WindowSize`, `MaxPacketSize`, `ForwarderBufferSize`, `HostKeyAlgorithm` (`RSA`/`ECDSA`/`EdDSA`), `HostKeySize`, `ServerIdentification`, `WelcomeBanner`, `ShowShellBanner`.
- **`config/service/sftp.conf`** — Network Binding & Full SFTP Subsystem Options:
  - `Ip` (`127.0.0.1`), `Port` (`auto` — shares the SSH port when `Ip` & `SmartMultiplexerRoute` match, requiring only 1 port), `SmartMultiplexerRoute` (`true`), `SftpVersion` (`auto` or `3..6`), `AutoFollowLinks`, `MaxOpenHandlesPerSession`, `MaxReadDataPacketLength`, `MaxWriteDataPacketLength`, `ReadBufferSize`, `WriteBufferSize`, `WriteChunkSize`, `PoolSize`, `NameDecodingCharset`, plus `RootDir` / `ReadOnly` / `MaxSessions` / `AuthorizedKeysFile` overrides (inherit `config/service/account.conf` when blank).
- **`config/service/ftp.conf`** — Network Binding & Full FTP Daemon Options:
  - `Ip` (`127.0.0.1`), `Port` (`auto` -> 21/2121), `SmartMultiplexerRoute` (`true`), `MaxSessions` (`0`), `MaxLogins`, `MaxThreads`, `MaxLoginFailures`, `LoginFailureDelayMs`, `MaxAnonymousLogins`, `IdleTimeoutSec`, `DataIdleTimeoutSec`, `ActiveEnabled`, `PassiveIpCheck`, `PassivePorts` (`auto` = `21200-21250`), `PassiveExternalAddress`, `AllowAnonymous` (`false`), plus `RootDir` / `ReadOnly` overrides (inherit `config/service/account.conf` when blank).

### 2. `config/general.conf` — General Settings & Ask-Once Language

| Key | Default | Description |
|---|---|---|
| `language` | *(chosen once on startup)* | Prompted once on first launch (`en` or `vi`) and saved here; change anytime to `en`, `vi`, or `ask` |
| `force-architecture` | `auto` | Override detected CPU architecture (`auto`, `x86_64`, `aarch64`, `armv7`, `armhf`, `x86`) |
| `cli-prefix` | `mjtbox` | CLI command subject name used during startup prompts and PRoot/SSH helper scripts |
| `restart-confirmation` | `true` | Require Yes/No confirmation before restarting PRoot (`true` / `false`) |
| `ansi-colors` | `true` | Toggle ANSI colors in console output |
| `hot-reload-interval-sec` | `3` | Polling interval (seconds) for configuration Hot-Reload |

> Existing `mjt.conf` files from earlier releases are automatically migrated into `config/general.conf` and `config/proot-config.conf`.

### 3. `config/proot-config.conf` — PRoot Version Check, Channels & Download Sources

| Key | Default | Description |
|---|---|---|
| `proot-version` | `auto` | `auto` / `latest` to track newest release, or pin a specific version (e.g., `5.5.0`, `5.4.1`, `5.3.0`) |
| `proot-channel` | `stable` | Release channel: `stable`, `beta` (pre-releases/RC), `dev`, or `nightly` |
| `proot-source` | `github` | Preferred source: `github` (default priority via `proot-me/proot`), `auto`, `alpine`, `gitlab`, or `custom` |
| `custom-download-url` | *(empty)* | Custom download URL supporting `{version}`, `{tag}`, `{arch}`, `{channel}`. **Note:** prefer GitHub URLs when available for reliability & SHA-256 verification |
| `check-latest-on-startup` | `true` | Check upstream for newer PRoot releases on startup (`true` / `false`) |
| `auto-update` | `false` | Automatically download and upgrade `.mjt-box/proot/bin/proot` when a newer version is available |
| `auto-boot-os` | *(empty)* | Distro ID to auto-boot without the console menu (`alpine-3.24`, `ubuntu-22.04`, `debian-bullseye`) |
| `debian-frontend-noninteractive` | `true` | Run `apt` non-interactively on Ubuntu/Debian |
| `proot-seccomp` | `auto` | Toggle PRoot seccomp (`auto`, `true`, `false`) |
| `execution-backend` | `auto` | Multi-tier execution backend: `auto` (`PRoot` -> `UserNS` -> `LD_PRELOAD` `fakechroot+fakeroot-tcp` -> `Host`), `proot`, `userns`, `rootless`, or `host` |

### 4. `config/minecraft-player-access.json` — In-Game `/mjtbox` Player Access Whitelist

Controls which Minecraft players are allowed to invoke `/mjtbox` or receive `/mjtbox` tab completions (Console and RCON always remain permitted; empty `{}` blocks all in-game players):

```json
{
    "PlayerOne": {
        "uuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5",
        "ip": "203.0.113.10"
    }
}
```

- Manage via CLI or Paper console: `mjtbox access add <player_name|uuid|ip>`, `mjtbox access remove <player_name|uuid|ip>`, and `mjtbox access show`.
- When running `/mjtbox access add <player_name>` on Paper while that player is online, MJT Box automatically populates their live UUID and IP address. Leave `uuid` or `ip` empty (`""` or `"*"`) to skip pinning that attribute.

### 5. `config/network.json` — Virtual Network and Smart Multiplexer

Configures `smart_multiplexer` (`enabled`, `share_paper_port`, `listen_port`, `public_host`, `public_port`, `ssh_check_timeout_ms`, `web_check_timeout_ms`), `ai_assistant`, `tcp` routing (`web_port`, `minecraft_pc`, ...), `udp` routing (`minecraft_pe`, ...), and `port_mappings`. When running as a Paper/Spigot plugin, `minecraft_pc` and `minecraft_pe` default to `enabled=false` (set `"enabled": true` explicitly to enable them). *(Legacy `network-config.json` files or an embedded `service` JSON object are migrated automatically to `config/service/`.)*

#### Website Routing in `tcp` (Web Service Groups, `web_main` & `404`)

Smart Multiplexer supports declaring web services directly inside `"tcp"` — either grouped (such as `"web_a"` -> `"sub_weba"`, `"about"`) or flat (such as `"vscode"`), while keeping backward compatibility with `"web_port"` — and allows repeated `sub_web` keys to share a single URL path segment across multiple backends/paths:

```text
http://<host>:<port>/<service_name>/<sub_web_name>[/<configured_path>]
http://<host>:<port>/<flat_service_name>[/<configured_path>]
```

| Field | Description |
|---|---|
| `enabled` | `true` / `false` — enable or disable a parent service or `sub_web` (disabled targets immediately return `404`) |
| `web_main` | `true` — marks the primary entry inside a web group (visiting `/web_a/` redirects `302` to `/web_a/<web_main_name>`) |
| `type`, `ip`, `listen_port` | Protocol `"tcp"`, backend IP (default `127.0.0.1`), target port or `"auto"` (inherits the port from `web_main=true`) |
| `path` | Subpath matched by `sub_web` on the backend (e.g., `"/"`, `"/about"`, or `"/404"`) |

**Example `tcp` configuration:**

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

**URL Mapping Rules & `404` Handling:**
- `http://<host>:<port>/web_a/` -> returns `302 Found` redirecting to `/web_a/sub_weba` (the entry with `web_main=true`).
- `http://<host>:<port>/web_a/sub_weba` -> routes to `sub_weba` (`127.0.0.1:8081`, path `/`).
- `http://<host>:<port>/web_a/sub_weba/about` -> routes to matching `sub_weba` with `path="/about"` (selecting an `enabled` backend such as `8081` or `8083`).
- `http://<host>:<port>/web_a/about` -> routes to `"about"` (`listen_port: "auto"` resolves to `8081` from `web_main`).
- `http://<host>:<port>/vscode/` -> routes directly to `"vscode"` (`127.0.0.1:3000`, WebSocket supported).
- **Returns `HTTP 404 Not Found`** immediately when: requesting root `/`, requesting `/404` (or `"path": "/404"`), or when the matching parent group / `sub_web` has `"enabled": false`. Returns `502 Bad Gateway` when `enabled=true` but the backend is unreachable.

---

## Runtime Directory Layout

At runtime, MJT Box organizes configuration and sandbox state cleanly under your workspace:

```text
<workspace>/
├── startup-commands.sh           # Commands executed inside PRoot upon boot
├── config/
│   ├── general.conf              # Language (ask-once persisted), CPU arch, CLI prefix, UI & Hot-Reload settings
│   ├── proot-config.conf         # PRoot version check, channel (stable/beta/dev/nightly), GitHub source & custom URL
│   ├── service/                  # All SSH / SFTP / FTP accounts, network & daemon configs (Hot-Reload)
│   │   ├── account.conf          # Service toggles (ssh/sftp/ftp), credentials & base account defaults
│   │   ├── sshd.conf             # SSH network (Ip, Port, SmartMultiplexerRoute) & full SSHD settings
│   │   ├── sftp.conf             # SFTP network & subsystem settings (SftpVersion, handles, buffers...)
│   │   └── ftp.conf              # FTP network & daemon settings (MaxLogins, timeouts, PassivePorts...)
│   ├── network.json              # Smart Multiplexer & TCP/UDP mapping configuration
│   ├── minecraft-player-access.json # Strict player whitelist (name, uuid, ip) for /mjtbox in-game commands
│   ├── lang/                     # Extracted translation bundles (directly editable)
│   │   ├── en.properties         # English language bundle (UTF-8)
│   │   └── vi.properties         # Vietnamese language bundle (UTF-8)
│   └── .keys/ssh_host_key.ser    # Persistent SSH host key pair
└── .mjt-box/                     # Internal runtime state & sandbox files
    ├── bin/                      # Host-mode mjtbox CLI wrapper scripts
    ├── cli/                      # Host <-> PRoot IPC request/response queue
    ├── profile                   # Active Linux distro & shell record
    ├── proot-version             # Installed PRoot version & CPU architecture
    ├── proot-tmp/                # Temporary directory (PROOT_TMP_DIR)
    ├── restart-request           # Restart flag triggered by mjtbox restart
    ├── jre/                      # Portable JRE (installed automatically by start.sh)
    ├── proot/bin/proot           # PRoot binary
    └── roots/<distro>-fs/        # Linux rootfs directories (e.g., ubuntu-22.04-fs, alpine-3.24-fs)
```

---

## Plugin Admin Commands

Required permission: `mjtbox.admin` (default `OP`).

| Command | Description |
|---|---|
| `/mjtbox status` | View virtual network, Port-25565 bridge, SmartPlex port, SSH/SFTP/FTP, and PRoot status |
| `/mjtbox setup [distro\|number] [confirm\|cancel]` | Check rootfs, download on first run or confirm clean reinstall of PRoot + rootfs (checks PRoot update) |
| `/mjtbox boot [distro]` | Start PRoot Linux in the background |
| `/mjtbox exec <command>` | Send a shell command to the running PRoot session |
| `/mjtbox log [line_count]` | Display recent PRoot output lines |
| `/mjtbox restart` | Request a PRoot restart (confirm with `/mjtbox confirm` or `/mjtbox cancel`) |
| `/mjtbox reload` | Reload `config/general.conf`, `config/proot-config.conf`, `startup-commands.sh`, `config/service/`, and `config/network.json` |
| `/mjtbox setting ...` / `/mjtbox proot ...` | Run `mjtbox setting` or `mjtbox proot` configuration & updater actions directly in Paper |
| `/mjtbox lang <en\|vi>` | Switch active display language between `en` and `vi` |
| `/mjtbox stop-os` | Stop the running PRoot Linux process |

---

## Reporting Issues & Contributing

If you encounter bugs during setup or operation, or would like to propose improvements, please open an issue on **[GitHub Issues](https://github.com/mjt-project/mjt-box/issues)** and include the following details:

1. **Version & Mode:** Exact MJT Box release (e.g., `beta v0.3.0`) and whether running in `Standalone` or `Paper/Spigot Plugin` mode.
2. **Environment:** Host OS (Linux, Docker/Panel, Termux, WSL), CPU architecture (`x86_64`, `aarch64`, etc.), active PRoot distro, and Java version (`java -version`).
3. **Steps to Reproduce:** Commands executed, URLs accessed, or specific actions leading to the issue.
4. **Logs:** Full console error output / stack trace, plus `/mjtbox status` or `/mjtbox log` output if applicable.
5. **Relevant Configs:** Contents of `config/general.conf`, `config/proot-config.conf`, `config/service/`, and `config/network.json`.

> [!CAUTION]
> **Sanitize Sensitive Data Before Posting:** Always **mask or remove passwords**, SSH keys (`.keys/`), private IPs, and sensitive tokens from configuration files and logs before posting publicly on GitHub Issues.

Bug reports, feedback, and Pull Requests are welcome to help make **MJT Box** more stable and reliable.

---

## Related Documentation

- [STRUCTER.md](STRUCTER.md) — Java source architecture and module overview.
- [CHANGELOG.md](CHANGELOG.md) — Version-by-version release history.

---

## Attributions and License

MJT Box is a standalone orchestrator. At runtime, it may dynamically fetch open-source components directly from their official upstream releases without bundling those binaries in the repository:

| Component | License | Official Source |
|---|---|---|
| PRoot | GPL-2.0 | https://github.com/proot-me/proot |
| BusyBox | GPL-2.0 | https://busybox.net/ |
| Eclipse Temurin JRE | GPL-2.0 (Classpath Exception) | https://adoptium.net/ |
| Alpine Linux Mini RootFS | MIT | https://alpinelinux.org/downloads/ |
| Ubuntu 22.04 Base RootFS | Ubuntu / Canonical Licensing | https://ubuntu.com/download/server |
| Debian Minimal RootFS | Debian Free Software Guidelines (DFSG) | https://www.debian.org/ |
| Apache MINA SSHD & FtpServer | Apache-2.0 | https://mina.apache.org/ |
| SLF4J | MIT | https://www.slf4j.org/ |

The **MJT Box** source code is licensed under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](LICENSE) for full terms and [NOTICE](NOTICE) for third-party attributions. Distributing `Apache-2.0` and `MIT` dependencies within a GPLv3 package follows FSF license-compatibility guidelines and preserves all upstream copyright notices.
