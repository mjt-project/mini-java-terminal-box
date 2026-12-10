# Project Structure

This document describes the Java source layout and core components of **MJT Box (`beta v0.3.0`)**.

```text
mjt-box/
├── pom.xml                                  # Maven build & Shade plugin config (outputs target/mjt-box-beta-<version>.jar)
├── start.sh                                 # Linux Standalone launcher (auto-checks/installs Portable JRE under .mjt-box/jre/)
├── README.md                                # Primary documentation and usage guide
├── CHANGELOG.md                             # Version release history
├── STRUCTER.md                              # Project architecture overview
├── LICENSE                                  # GNU General Public License v3.0 (GPLv3)
├── NOTICE                                   # Third-party attributions and upstream licenses
└── src/
    ├── main/
    │   ├── resources/
    │   │   ├── app.properties               # Maven-filtered build metadata (version, release label)
    │   │   ├── distro-registry.json         # Supported Linux distros & download URLs per CPU architecture
    │   │   ├── lang/                        # Built-in bilingual language packs bundled inside JAR (UTF-8)
    │   │   │   ├── en.properties            # Default English translation bundle
    │   │   │   └── vi.properties            # Default Vietnamese translation bundle
    │   │   └── plugin.yml                   # Bukkit/Spigot/Paper/Purpur plugin descriptor & /mjtbox command registration
    │   └── java/
    │       ├── org/bukkit/                  # Clean-room compile-only Bukkit/Paper API stubs (excluded from shaded JAR)
    │       │   ├── Server.java
    │       │   ├── command/
    │       │   └── plugin/
    │       └── com/mjt/box/
    │           ├── ServerMain.java          # Standalone entrypoint, PRoot lifecycle & service/network orchestration
    │           ├── paper/
    │           │   ├── MjtPaperPlugin.java  # Minecraft Plugin entrypoint, /mjtbox command handler & virtual network bridge
    │           │   └── PaperPortBridge.java # Netty Port-25565 pipeline bridge forwarding non-Minecraft traffic to SmartPlex
    │           ├── boot/
    │           │   └── HardwareProber.java  # Host OS detection, CPU arch probing, Termux/Docker/WSL & ELF execution checks
    │           ├── cli/
    │           │   └── MjtCliEngine.java    # Standardized mjtbox CLI & .mjt-box/cli IPC bridge for startup & PRoot
    │           ├── i18n/
    │           │   └── I18n.java            # Localization engine (EN/VI), loads JAR defaults & config/lang/ overrides
    │           ├── config/
    │           │   ├── ConfigManager.java   # Manages config/general.conf (ask-once language, CLI, UI) & mjt.conf migration
    │           │   ├── MinecraftPlayerAccessManager.java # Manages config/minecraft-player-access.json (player/UUID/IP whitelist)
    │           │   ├── ProotConfigManager.java # Manages config/proot-config.conf (version, channel, source, custom URL, runtime)
    │           │   ├── MjtPaths.java        # Resolves workspace root, .mjt-box/, .mjt-box/roots/ & legacy migrations
    │           │   └── StartupScriptManager.java # Manages startup-commands.sh & restart flags inside .mjt-box/
    │           ├── registry/
    │           │   ├── DistroManager.java   # Loads distro-registry.json & filters compatible distros by CPU arch
    │           │   └── DistroManifest.java  # Linux distribution metadata model
    │           ├── provision/
    │           │   ├── DistroProvisioner.java # Installs PRoot (.mjt-box/proot/bin/proot), downloads & extracts rootfs
    │           │   └── ProotReleaseResolver.java # Checks PRoot latest releases, channels & GitHub-priority downloads
    │           ├── engine/
    │           │   ├── ProotOrchestrator.java # Boots PRoot/rootless backends, SSH sessions, PTY tiers & shell prompt
    │           │   └── RootlessRuntimeEngine.java # Non-ptrace UserNS & LD_PRELOAD (fakechroot + fakeroot-tcp) backend
    │           ├── service/
    │           │   ├── ServiceType.java     # SSH, SFTP, FTP identifiers with default & fallback ports
    │           │   ├── ServiceConfig.java   # Service configuration model & SSH prompt hostname settings
    │           │   ├── DaemonConfigs.java   # Models for account.conf, sshd.conf, sftp.conf, and ftp.conf
    │           │   ├── ServiceConfigManager.java # Manages config/service/{account,sshd,sftp,ftp}.conf & legacy cleanup
    │           │   ├── EmbeddedSshSftpServer.java # Built-in SSH + SFTP server (Apache MINA SSHD), Ctrl+C & PTY handling
    │           │   ├── EmbeddedFtpServer.java # Built-in FTP server (Apache FtpServer)
    │           │   └── ServiceManager.java  # Coordinates SSH/SFTP/FTP lifecycle, Hot-Reload & SmartPlex endpoint export
    │           ├── network/
    │           │   ├── VirtualNetworkManager.java # Coordinates port mappings, Minecraft Router & network Hot-Reload
    │           │   ├── NetworkConfig.java   # Reads, writes & migrates config/network.json
    │           │   ├── SimpleJsonParser.java # Pure-Java JSON parser (preserves duplicate keys & strips # comments)
    │           │   ├── ServiceEndpoint.java # Target service endpoint model (parentService, web_main, path)
    │           │   ├── PortMapping.java     # TCP/UDP port-mapping rule model
    │           │   ├── TcpForwarder.java    # Raw TCP proxy forwarder
    │           │   ├── UdpForwarder.java    # Raw UDP proxy forwarder
    │           │   ├── MinecraftRouter.java # Minecraft handshake & protocol router
    │           │   └── multiplexer/
    │           │       ├── SmartMultiplexer.java # 3-tier TCP + UDP single-port multiplexer (Service -> Web -> Other)
    │           │       ├── ProtocolSniffer.java # Protocol detector (SSH, FTP, HTTP, TLS, Minecraft)
    │           │       ├── ProtocolType.java # Detected protocol enum
    │           │       ├── MultiplexRule.java # Routing rule descriptor
    │           │       ├── MiniAiEngine.java # Traffic classifier & Q-Score heuristic engine
    │           │       └── NetherNetHelper.java # SDP ICE inspection & UDP relay helper for Minecraft Bedrock
    │           └── ui/
    │               ├── ConsoleColors.java   # ANSI color constants
    │               ├── ConsoleMenu.java     # Interactive language (EN/VI) & distro selection menu for Standalone CLI
    │               └── OutputLogger.java    # Formatted console & panel output logger
    └── test/
        └── java/com/mjt/box/service/
            └── ServiceIntegrationTest.java  # Integration suite for configs, .mjt-box/, SSH/SFTP/FTP & SmartMultiplexer
```
