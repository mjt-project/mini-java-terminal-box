package com.mjt.box.paper;

import com.mjt.box.ServerMain;
import com.mjt.box.boot.HardwareProber;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.VirtualNetworkManager;
import com.mjt.box.registry.DistroManager;
import com.mjt.box.registry.DistroManifest;
import com.mjt.box.service.ServiceConfigManager;
import com.mjt.box.service.ServiceManager;
import com.mjt.box.ui.OutputLogger;

import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Entrypoint cho chế độ Minecraft Plugin (Bukkit / CraftBukkit / SpigotMC / Paper / Purpur).
 * Không hỗ trợ Folia. Sử dụng JVM và Bukkit/Paper API có sẵn của máy chủ Minecraft.
 */
public class MjtPaperPlugin extends JavaPlugin {

    private static final long RESTART_CONFIRM_TTL_MS = 60_000L;

    private VirtualNetworkManager networkManager;
    private ServiceManager serviceManager;
    private NetworkConfig networkConfig;
    private ProotOrchestrator orchestrator;
    private Thread containerThread;
    private volatile boolean shuttingDown = false;
    private volatile String activeRootfs = null;
    private final Map<String, Long> pendingRestartRequests = new ConcurrentHashMap<>();

    @Override
    public void onLoad() {
        if (isFoliaServer()) {
            logFoliaUnsupported();
            return;
        }
        initPathsAndLogger();
        applyConfiguredLanguage();
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        StartupScriptManager.ensureStartupFile();
        OutputLogger.info(I18n.t("paper.loaded",
                DistroManager.getMjtBoxReleaseLabel(), MjtPaths.getBaseDir().getAbsolutePath()));
    }

    @Override
    public void onEnable() {
        if (isFoliaServer()) {
            logFoliaUnsupported();
            return;
        }
        this.shuttingDown = false;
        initPathsAndLogger();
        applyConfiguredLanguage();
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        HardwareProber.verifyHostEnvironment();
        StartupScriptManager.ensureStartupFile();

        String releaseLabel = DistroManager.getMjtBoxReleaseLabel();
        OutputLogger.banner(
                I18n.t("paper.banner.title", releaseLabel),
                I18n.t("paper.banner.subtitle", MjtPaths.getBaseDir().getAbsolutePath()));

        PluginCommand mjtCmd = getCommand("mjt");
        if (mjtCmd != null) {
            mjtCmd.setExecutor(this);
            mjtCmd.setTabCompleter(this);
        }

        startBuiltInServices();
        startVirtualNetwork();
        maybeAutoStartContainer();
    }

    @Override
    public void onDisable() {
        this.shuttingDown = true;

        if (orchestrator != null) {
            orchestrator.stopEnvironment();
        }
        if (containerThread != null && containerThread.isAlive()) {
            containerThread.interrupt();
            try {
                containerThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (networkManager != null) {
            networkManager.stop();
            networkManager = null;
        }
        if (serviceManager != null) {
            serviceManager.stop();
            serviceManager = null;
        }

        OutputLogger.setLogSink(null);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.isOp() && !sender.hasPermission("mjt.admin")) {
            sender.sendMessage(I18n.t("paper.no_perm"));
            return true;
        }

        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            sendStatus(sender);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload":
                reloadPluginRuntime(sender);
                return true;
            case "lang":
            case "language":
                if (args.length < 2) {
                    sender.sendMessage(I18n.t("paper.lang.usage"));
                    return true;
                }
                String targetLang = I18n.normalizeLocale(args[1]);
                if (targetLang == null) {
                    sender.sendMessage(I18n.t("paper.lang.usage"));
                    return true;
                }
                ConfigManager.updateLanguageSetting(targetLang);
                I18n.setLocale(targetLang);
                I18n.ensureLangFiles();
                sender.sendMessage(I18n.t("paper.lang.changed"));
                return true;
            case "setup":
            case "boot":
                String defaultId = DistroManager.getDefaultDistroId();
                String configuredId = ConfigManager.get("auto-boot-os", "");
                String distroArg = args.length > 1 ? args[1] : (configuredId.isEmpty() ? defaultId : configuredId);
                startContainerAsync(distroArg, sender);
                return true;
            case "restart":
            case "rerun":
                if (args.length > 1) {
                    if (StartupScriptManager.isAffirmative(args[1]) || "confirm".equalsIgnoreCase(args[1])) {
                        handleConfirmRestart(sender);
                        return true;
                    }
                    if (StartupScriptManager.isNegative(args[1])) {
                        handleCancelRestart(sender);
                        return true;
                    }
                }
                requestRestartConfirmation(sender);
                return true;
            case "confirm":
            case "yes":
            case "y":
                handleConfirmRestart(sender);
                return true;
            case "cancel":
            case "no":
            case "n":
                handleCancelRestart(sender);
                return true;
            case "exec":
                if (args.length < 2) {
                    sender.sendMessage(I18n.t("paper.exec.usage"));
                    return true;
                }
                if (orchestrator == null || !orchestrator.isAlive()) {
                    sender.sendMessage(I18n.t("paper.proot_not_running"));
                    return true;
                }
                String shellCmd = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                if (orchestrator.sendInput(shellCmd)) {
                    sender.sendMessage(I18n.t("paper.exec.sent", shellCmd));
                } else {
                    sender.sendMessage(I18n.t("paper.exec.fail"));
                }
                return true;
            case "log":
                sendRecentLogs(sender, args.length > 1 ? parsePositiveInt(args[1], 10) : 10);
                return true;
            case "stop-os":
                if (orchestrator != null && orchestrator.isAlive()) {
                    orchestrator.stopEnvironment();
                    sender.sendMessage(I18n.t("paper.stop_sent"));
                } else {
                    sender.sendMessage(I18n.t("paper.stop_none"));
                }
                return true;
            default:
                sender.sendMessage(I18n.t("paper.cmd_help"));
                return true;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = Arrays.asList("status", "reload", "lang", "setup", "boot", "restart",
                    "confirm", "cancel", "exec", "log", "stop-os");
            List<String> matches = new ArrayList<>();
            String prefix = args[0].toLowerCase(Locale.ROOT);
            for (String s : subs) {
                if (s.startsWith(prefix)) {
                    matches.add(s);
                }
            }
            return matches;
        }
        if (args.length == 2 && ("lang".equalsIgnoreCase(args[0]) || "language".equalsIgnoreCase(args[0]))) {
            List<String> matches = new ArrayList<>();
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (String code : new String[]{"en", "vi"}) {
                if (code.startsWith(prefix)) {
                    matches.add(code);
                }
            }
            return matches;
        }
        if (args.length == 2 && ("setup".equalsIgnoreCase(args[0]) || "boot".equalsIgnoreCase(args[0]))) {
            List<String> matches = new ArrayList<>();
            String prefix = args[1].toLowerCase(Locale.ROOT);
            try {
                for (DistroManifest d : DistroManager.getAvailableDistros()) {
                    if (d.getId().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                        matches.add(d.getId());
                    }
                }
            } catch (Exception ignored) {
            }
            return matches;
        }
        return Collections.emptyList();
    }

    private void initPathsAndLogger() {
        File dataFolder = getDataFolder();
        if (dataFolder != null) {
            if (!dataFolder.exists()) {
                dataFolder.mkdirs();
            }
            MjtPaths.init(dataFolder);
        }

        final Logger logger = getLogger();
        if (logger != null) {
            OutputLogger.setLogSink((level, msg) -> {
                if ("WARN".equals(level)) {
                    logger.warning(msg);
                } else if ("ERROR".equals(level)) {
                    logger.severe(msg);
                } else {
                    logger.info(msg);
                }
            });
        }
    }

    private void startBuiltInServices() {
        if (serviceManager == null) {
            serviceManager = new ServiceManager();
        }
        serviceManager.start();
    }

    private void startVirtualNetwork() {
        if (networkManager != null && networkManager.isStarted()) {
            networkManager.stop();
        }
        this.networkConfig = NetworkConfig.load();
        protectPaperServerPort(this.networkConfig);
        this.networkManager = new VirtualNetworkManager(this.networkConfig, this.serviceManager);
        this.networkManager.start();
    }

    private void protectPaperServerPort(NetworkConfig cfg) {
        Server server = getServer();
        int paperPort = (server != null) ? server.getPort() : -1;
        if (paperPort <= 0) {
            return;
        }

        if (cfg.isSmartMultiplexerEnabled() && cfg.getSmartMultiplexerPort() == paperPort) {
            int safePort = paperPort + 1;
            cfg.setSmartMultiplexerPort(safePort);
            OutputLogger.warning(I18n.t("paper.port_conflict_mux",
                    paperPort, safePort, NetworkConfig.getConfigFilePath()));
        }

        if (cfg.isMinecraftRouterEnabled() && cfg.getMinecraftRouterPort() == paperPort) {
            int safeRouterPort = cfg.isSmartMultiplexerEnabled() ? cfg.getSmartMultiplexerPort() + 1 : paperPort + 1;
            cfg.setMinecraftRouterPort(safeRouterPort);
            OutputLogger.warning(I18n.t("paper.port_conflict_mc", paperPort, safeRouterPort));
        }
    }

    private void maybeAutoStartContainer() {
        if (!isLinuxHost()) {
            OutputLogger.warning(I18n.t("paper.non_linux_skip", System.getProperty("os.name")));
            return;
        }

        boolean hasProfile = MjtPaths.resolveProfileFile().exists();
        String autoBoot = ConfigManager.get("auto-boot-os", "");
        if (!hasProfile && autoBoot.isEmpty()) {
            OutputLogger.info(I18n.t("paper.idle_hint"));
            return;
        }

        startContainerAsync(autoBoot.isEmpty() ? DistroManager.getDefaultDistroId() : autoBoot, null);
    }

    private synchronized void startContainerAsync(String distroId, CommandSender notifyTarget) {
        if (!isLinuxHost()) {
            String msg = I18n.t("paper.non_linux_cmd", System.getProperty("os.name"));
            if (notifyTarget != null)
                notifyTarget.sendMessage(msg);
            else
                OutputLogger.warning(msg);
            return;
        }

        if (containerThread != null && containerThread.isAlive()) {
            String msg = I18n.t("paper.already_running");
            if (notifyTarget != null)
                notifyTarget.sendMessage(msg);
            return;
        }

        if (orchestrator == null) {
            orchestrator = new ProotOrchestrator();
        }

        final String fallbackDistro = (distroId != null && !distroId.trim().isEmpty())
                ? distroId.trim()
                : DistroManager.getDefaultDistroId();
        this.containerThread = new Thread(() -> {
            try {
                String[] env = ServerMain.ensureEnvironmentProvisioned(false, fallbackDistro);
                if (shuttingDown || !isEnabled()) {
                    return;
                }
                this.activeRootfs = env[0];
                orchestrator.bootEnvironment(env[0], env[1], false, line -> {
                    if (line.startsWith("[MJT-RESTART-PENDING]")) {
                        StartupScriptManager.consumeRestartMarker();
                        pendingRestartRequests.put("*", System.currentTimeMillis());
                        OutputLogger.warning(I18n.t("paper.restart_pending", StartupScriptManager.STARTUP_FILE));
                    } else {
                        OutputLogger.info("[PRoot] " + line);
                    }
                });
            } catch (Exception e) {
                OutputLogger.error(I18n.t("paper.boot_err", e.getMessage()));
            }
        }, "MJT-Paper-PRoot");
        this.containerThread.setDaemon(true);
        this.containerThread.start();

        if (notifyTarget != null) {
            notifyTarget.sendMessage(I18n.t("paper.boot_starting", fallbackDistro));
        }
    }

    private void requestRestartConfirmation(CommandSender sender) {
        StartupScriptManager.ensureStartupFile();
        String key = getSenderKey(sender);
        pendingRestartRequests.put(key, System.currentTimeMillis());
        int cmdCount = StartupScriptManager.countExecutableLines();
        sender.sendMessage(I18n.t("paper.confirm.title", StartupScriptManager.STARTUP_FILE, cmdCount));
        sender.sendMessage(I18n.t("paper.confirm.hint"));
    }

    private void handleConfirmRestart(CommandSender sender) {
        String key = getSenderKey(sender);
        Long ts = pendingRestartRequests.remove(key);
        if (ts == null) {
            ts = pendingRestartRequests.remove("*");
        } else {
            pendingRestartRequests.remove("*");
        }

        if (ts == null || (System.currentTimeMillis() - ts) > RESTART_CONFIRM_TTL_MS) {
            sender.sendMessage(I18n.t("paper.confirm.none"));
            return;
        }

        sender.sendMessage(I18n.t("paper.confirm.accepted", StartupScriptManager.STARTUP_FILE));
        restartContainerAsync(sender);
    }

    private void handleCancelRestart(CommandSender sender) {
        String key = getSenderKey(sender);
        boolean removedSender = pendingRestartRequests.remove(key) != null;
        boolean removedGlobal = pendingRestartRequests.remove("*") != null;
        if (removedSender || removedGlobal) {
            sender.sendMessage(I18n.t("paper.cancel.done"));
        } else {
            sender.sendMessage(I18n.t("paper.cancel.none"));
        }
    }

    private void restartContainerAsync(CommandSender sender) {
        if (!isLinuxHost()) {
            sender.sendMessage(I18n.t("paper.non_linux_cmd", System.getProperty("os.name")));
            return;
        }

        Thread restartThread = new Thread(() -> {
            if (orchestrator != null && orchestrator.isAlive()) {
                orchestrator.stopEnvironment();
            }
            Thread prev = this.containerThread;
            if (prev != null && prev.isAlive()) {
                try {
                    prev.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (shuttingDown || !isEnabled()) {
                return;
            }
            ConfigManager.loadConfig();
            StartupScriptManager.normalizeAndRead();
            String configuredId = ConfigManager.get("auto-boot-os", "");
            String distro = configuredId.isEmpty() ? DistroManager.getDefaultDistroId() : configuredId;
            startContainerAsync(distro, sender);
        }, "MJT-Paper-Restart");
        restartThread.setDaemon(true);
        restartThread.start();
    }

    private String getSenderKey(CommandSender sender) {
        return (sender == null) ? "*" : sender.getClass().getName() + ":" + System.identityHashCode(sender);
    }

    private void reloadPluginRuntime(CommandSender sender) {
        applyConfiguredLanguage();
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        StartupScriptManager.normalizeAndRead();
        if (serviceManager != null) {
            serviceManager.reload();
        } else {
            startBuiltInServices();
        }
        startVirtualNetwork();
        sender.sendMessage(I18n.t("paper.reloaded",
                StartupScriptManager.STARTUP_FILE,
                ServiceConfigManager.SERVICE_CONFIG_FILE,
                NetworkConfig.CONFIG_FILE,
                (networkManager != null ? networkManager.getActiveMultiplexerPort() : -1)));
    }

    private void applyConfiguredLanguage() {
        ConfigManager.preloadSilent();
        String configured = I18n.normalizeLocale(ConfigManager.get("language", "ask"));
        if (configured == null) {
            String sysLang = Locale.getDefault().getLanguage();
            configured = "vi".equalsIgnoreCase(sysLang) ? I18n.LANG_VI : I18n.LANG_EN;
        }
        I18n.setLocale(configured);
    }

    private void sendStatus(CommandSender sender) {
        String releaseLabel = DistroManager.getMjtBoxReleaseLabel();
        int muxPort = networkManager != null ? networkManager.getActiveMultiplexerPort() : -1;
        boolean netStarted = networkManager != null && networkManager.isStarted();
        boolean udpActive = networkManager != null && networkManager.isMultiplexerUdpActive();
        boolean prootAlive = orchestrator != null && orchestrator.isAlive();
        int startupLines = StartupScriptManager.countExecutableLines();

        sender.sendMessage(I18n.t("paper.status.title", releaseLabel));
        sender.sendMessage(I18n.t("paper.status.env", HardwareProber.probeHost().describeSummary()));
        sender.sendMessage(I18n.t("paper.status.dir", MjtPaths.getBaseDir().getPath()));
        sender.sendMessage(I18n.t("paper.status.startup",
                StartupScriptManager.getStartupFile().getPath(), startupLines));
        sender.sendMessage(I18n.t("paper.status.net",
                I18n.t(netStarted ? "paper.status.running" : "paper.status.off"),
                muxPort > 0 ? " (SmartMux " + muxPort + (udpActive ? " TCP+UDP" : " TCP") + ")" : ""));
        if (serviceManager != null) {
            sender.sendMessage(I18n.t("paper.status.svc", String.join(" | ", serviceManager.getStatusSummaries())));
        }
        sender.sendMessage(I18n.t("paper.status.proot",
                prootAlive ? I18n.t("paper.status.proot_up", activeRootfs) : I18n.t("paper.status.inactive")));
    }

    private void sendRecentLogs(CommandSender sender, int limit) {
        if (orchestrator == null) {
            sender.sendMessage(I18n.t("paper.logs.empty"));
            return;
        }
        List<String> logs = orchestrator.getRecentLogs();
        if (logs.isEmpty()) {
            sender.sendMessage(I18n.t("paper.logs.no_output"));
            return;
        }
        int start = Math.max(0, logs.size() - limit);
        sender.sendMessage(I18n.t("paper.logs.header", (logs.size() - start)));
        for (int i = start; i < logs.size(); i++) {
            sender.sendMessage(logs.get(i));
        }
    }

    private boolean isFoliaServer() {
        Server srv = getServer();
        if (srv == null) {
            return false;
        }
        String name = srv.getName() != null ? srv.getName().toLowerCase(Locale.ROOT) : "";
        String ver = srv.getVersion() != null ? srv.getVersion().toLowerCase(Locale.ROOT) : "";
        return name.contains("folia") || ver.contains("folia");
    }

    private void logFoliaUnsupported() {
        applyConfiguredLanguage();
        Logger logger = getLogger();
        String msg = I18n.t("paper.folia_unsupported");
        if (logger != null) {
            logger.severe(msg);
        } else {
            System.err.println("[MJTBox] " + msg);
        }
    }

    private static boolean isLinuxHost() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    private static int parsePositiveInt(String text, int fallback) {
        try {
            int v = Integer.parseInt(text.trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
