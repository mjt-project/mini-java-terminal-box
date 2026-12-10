# Changelog

All notable changes to **MJT Box** are documented in this file.

---

## [release v0.2.2] - 2026-12-08

### Added
- **Full Bilingual EN / VI Support (`I18n`, `src/main/resources/lang/`, `config/lang/`)**:
  - Converted console logs, banners, distro selection menus, auto-generated configuration files (`mjt.conf`, `startup-commands.sh`, `config/service.conf`), `SSH/SFTP/FTP` status messages, `SmartMultiplexer` (`HTTP 404/502`), `MinecraftRouter`, `MiniAiEngine`, `NetherNetHelper`, and `/mjt` Paper commands to `I18n.t(...)` translation keys.
  - Added startup language prompt (`ConsoleMenu.selectLanguage()`), `--lang=en|vi` CLI flag, `language=ask|en|vi` setting in `mjt.conf`, and `/mjt lang <en|vi>` command in Paper Plugin mode.
  - Bundled translation files under `src/main/resources/lang/{en,vi}.properties` and automatically extracted editable copies to `config/lang/{en,vi}.properties`.
- **Unified Account & Service Switch File (`config/service/account.conf`)**:
  - Separated login accounts (`username`, `password`, per-protocol permissions `allow-ssh`/`allow-sftp`/`allow-ftp`, `read-only`, `root-dir`, `authorized-keys-file`, `shell-mode`), multi-account definitions (`user.<name>.*`), and the 3 top-level service switches (`ssh=true`, `sftp=true`, `ftp=false`) into `config/service/account.conf` with Hot-Reload support.
  - Automatically migrates existing `username`/`password` and service toggles from `config/service.conf` when upgrading from older versions without `account.conf`.

### Changed
- **Full SSHD / SFTP / FTP Config Exposure in `config/service/` & SSH Port Forwarding Fix (`DaemonConfigs`, `ServiceConfigManager`, `EmbeddedSshSftpServer`, `EmbeddedFtpServer`, `ServiceManager`)**:
  - Fixed `channel 3: open failed: administratively prohibited` on `ssh -L` / `-R` / `-D` tunnels (e.g. VNC forwarding `ssh -L 5901:127.0.0.1:5901`) by configuring a real `ForwardingFilter` on Apache MINA SSHD instead of the default deny-all filter.
  - Re-introduced `config/service/` with dedicated daemon configuration files (`sshd.conf`, `sftp.conf`, `ftp.conf`) exposing core daemon controls (`AllowTcpForwarding`, `PermitOpen`, `GatewayPorts`, `AllowAgentForwarding`, `AllowX11Forwarding`, `PermitTTY`, `PermitExec`, `ClientAliveInterval`, `IdleTimeout`, `MaxConcurrentChannels`, `WindowSize`, `SftpVersion`, `MaxOpenHandlesPerSession`, `MaxLogins`, `DataIdleTimeoutSec`, etc.) with automatic Hot-Reload.
  - Added integration tests verifying `ssh -L` port forwarding through Smart Multiplexer and enforcing `PermitOpen`, `AllowTcpForwarding`, and `PermitTTY` policies.
- **GPLv3 Licensing, Disclaimer & Hosting Compliance (`LICENSE`, `NOTICE`, `README.md`, `.gitignore`)**:
  - Replaced `LICENSE` with the full **GNU General Public License v3.0 (GPLv3)** text and added `NOTICE` crediting upstream Apache-2.0 / MIT dependencies.
  - Added a **Disclaimer & Acceptable Use (GPLv3)** section in `README.md` warning about Terms of Service / ban risks on shared Minecraft hosting and neutralized provider/panel examples.
  - Added clean-room compile-only stub notices to all files under `src/main/java/org/bukkit/` and updated `.gitignore` to exclude `.mjt-box/`, `config/`, `mjt.conf`, `startup-commands.sh`, `*.tar.xz`, and local test workspaces.
- **Refined Startup UI (`OutputLogger`, `ServerMain`, `SmartMultiplexer`, `ServiceManager`, `MjtPaperPlugin`)**:
  - Standardized startup output into fixed-width sections (`Banner` -> `Built-in Services` -> hierarchical `Virtual Network & Smart Multiplexer` tree -> `System Ready Summary`).
  - Streamlined PRoot launch/shutdown logs in `ProotOrchestrator` and aligned `/mjt status` columns in `MjtPaperPlugin`.
  - Removed duplicate borders during first-run distro selection in `ConsoleMenu`.
- **Packaging & Release Channel Label (`release v0.2.2`)**:
  - Standardized displayed version label to `release v0.2.2` (`app.properties` & `DistroManager.getMjtBoxReleaseLabel()`) and shaded JAR output to `target/mjt-box-release-0.2.2.jar`.
  - Updated `start.sh` to auto-detect both `mjt-box-release-*.jar` and `mjt-box_*.jar`.

---

## [0.2.1] - 2026-12-07

### Added
- **Hierarchical Web Service Routing in `tcp` (`SmartMultiplexer` & `NetworkConfig`)**:
  - Added support for declaring grouped web services directly inside `tcp` (e.g., `web_a` -> `sub_weba`, `about`), flat web services (e.g., `vscode`), and legacy `web_port` blocks.
  - Preserved duplicate `sub_web` / service keys in declaration order via `JsonObjectNode` and ignored `#` comments in `SimpleJsonParser` so multiple backends/subpaths can share a URL prefix.
  - Added `web_main=true` routing (auto-redirecting `/web_a/` via `302 Found` to `/web_a/sub_weba`) and `"listen_port": "auto"` resolution from `web_main`; removed redundant `group` and `group_member` fields (grouping is derived directly from service keys).
- **Integration Tests (`ServiceIntegrationTest`)**: Added end-to-end coverage for service-name web routing (`web_home`, `web_about`, `vscode`), nested groups (`web_a`/`sub_weba`/`about`), duplicate keys, `#` comments, `Location:` header rewriting, `502` fault isolation, and `404` responses.

### Changed
- **URL Mapping & `HTTP 404 Not Found` / `502 Bad Gateway` Handling**:
  - Standardized HTTP URL formats as `http://<host>:<port>/<service_name>/<sub_web>[/<path>]` and flat `/<service_name>[/<path>]`.
  - Immediately returns `HTTP/1.1 404 Not Found` for root `/`, `/404`, targets configured with `"path": "/404"`, or disabled parent/`sub_web` services (`"enabled": false`).
  - Rewrites relative `Location: /...` redirect headers with the service prefix, isolates HTTP connections (`Connection: close`) across services (preserving WebSocket upgrades for `vscode`), and returns `502 Bad Gateway` when enabled backends are offline.
- Updated Maven/Shade output artifact filename to `target/mjt-box_0.2.1.jar`.
- Standardized multiplexer branding to `Smart Multiplexer` (removed `v4` and `[PrimaryMux]` suffixes).

---

## [0.2.0] - 2026-12-07

### Added
- **Built-in SSH / SFTP / FTP Servers**: Embedded Apache MINA SSHD (`2.14.0`) and Apache FtpServer (`1.2.1`) into the shaded JAR (`mjt-box_0.2.0.jar`) so remote shell and file transfer start alongside MJT Box without host OS daemon setup.
- **Unified Service Configuration (`config/service.conf` & `config/network.json`)**:
  - Separated service definitions out of `config/network.json` into `config/service.conf` with `ssh-enable`, `sftp-enable`, and `ftp-enable`.
  - Unified shared credentials (`username`, `password`) across SSH, SFTP, and FTP along with custom SSH prompt `hostname=`.
  - Added automatic migration from legacy layouts (`network-config.json`, `config/server.conf`, `config/service/*`).
- **Isolated Runtime Directory (`.mjt-box/`)**: Consolidated runtime artifacts under `.mjt-box/` (`.mjt-box/proot/bin/proot`, `.mjt-box/roots/<distro>-fs`, `.mjt-box/profile`, `.mjt-box/proot-version`, `.mjt-box/proot-tmp`, `.mjt-box/restart-request`, `.mjt-box/jre/`) with automatic migration of legacy folders.
- **Integration Test Suite (`ServiceIntegrationTest`)**: Verified config initialization/migration, concurrent SSH/SFTP/FTP sessions through `SmartMultiplexer`, arrow-key command history, `Ctrl+C`, and shell prompt formatting.

### Changed
- **Multi-tier SSH Terminal & PTY**:
  - Implemented progressive PTY allocation order: `guest-python3` -> `host-python3` (wrapping PRoot for minimal rootfs images like Alpine) -> `script` -> `pipe` fallback.
  - Standardized default prompt to `<username>@mjt-box:<cwd>$ ` (or `>`) rooted at the MJT Box workspace (`/workspace`) as `HOME`.
  - Added `Ctrl+C` (`SIGINT` to foreground child process), `Ctrl+L` screen clear, and arrow-key command history support across both PTY and Pipe modes.
- **Smart Multiplexer (SSH/SFTP & FTP Passive)**:
  - Separated SSH/SFTP detection from FTP on Tier 1, added delayed SSH packet rescue, and improved concurrent reconnection handling.
  - Bound Passive FTP on `0.0.0.0` and disabled strict source-IP verification behind `SmartMultiplexer` (documenting SFTP `sftp://` usage on FileZilla for single-port NAT environments).

---

## [0.1.0] - 2026-11-27

### Added
- **Dual-Mode Single JAR**: Supports running standalone via CLI or as a Minecraft server plugin (`MJTBox` for Bukkit / CraftBukkit / SpigotMC / Paper / Purpur) with automatic `server-port` conflict avoidance.
- **Rootless Linux Provisioning**: Downloads static PRoot binaries and rootfs archives (`ubuntu-22.04`, `alpine-3.24`, `debian-bullseye`) matched to CPU architecture, extracts atomically, and provides pure-Java `.tar.xz` extraction fallback when host `xz` is unavailable.
- **Startup Commands & Safe Restart**: Executes `startup-commands.sh` automatically inside PRoot and requires explicit Yes/No confirmation for `mjt-restart` / `/mjt restart`.
- **Smart Multiplexer + Mini AI + MCPE NetherNet**: 3-tier single-port TCP/UDP multiplexer supporting HTTP path routing, Minecraft Java Edition, and Bedrock Edition.
