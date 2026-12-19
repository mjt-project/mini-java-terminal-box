package com.mjt.box.paper;

import com.mjt.box.ServerMain;
import com.mjt.box.boot.HardwareProber;
import com.mjt.box.cli.MjtCliEngine;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MinecraftPlayerAccessManager;
import com.mjt.box.config.MinecraftPlayerAccessManager.PlayerAccessEntry;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.engine.RootlessRuntimeEngine;
import com.mjt.box.engine.RootlessRuntimeEngine.ExecutionBackend;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.ServiceEndpoint;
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
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Entrypoint cho chế độ Minecraft Plugin (Bukkit / CraftBukkit / SpigotMC /
 * Paper / Purpur).
 * Không hỗ trợ Folia. Sử dụng JVM và Bukkit/Paper API có sẵn của máy chủ
 * Minecraft.
 */
public class MjtPaperPlugin extends JavaPlugin {

    private static final long RESTART_CONFIRM_TTL_MS = 60_000L;

    private VirtualNetworkManager networkManager;
    private ServiceManager serviceManager;
    private NetworkConfig networkConfig;
    private PaperPortBridge portBridge;
    private ProotOrchestrator orchestrator;
    private Thread containerThread;
    private volatile Thread setupThread;
    private volatile boolean shuttingDown = false;
    private volatile String activeRootfs = null;
    private final Map<String, Long> pendingRestartRequests = new ConcurrentHashMap<>();

    @Override
    public void onLoad() {
        if (isFoliaServer()) {
            logFoliaUnsupported();
            return;
        }
        MjtPaths.setPluginMode(true);
        initPathsAndLogger();
        applyConfiguredLanguage();
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        MinecraftPlayerAccessManager.ensureConfigFile();
        StartupScriptManager.ensureStartupFile();
        OutputLogger.info(I18n.t("paper.loaded",
                DistroManager.getMjtBoxReleaseLabel(), MjtPaths.getBaseDir().getAbsolutePath()));
        checkViaVersionCompatibility(false);
    }

    @Override
    public void onEnable() {
        if (isFoliaServer()) {
            logFoliaUnsupported();
            return;
        }
        this.shuttingDown = false;
        MjtPaths.setPluginMode(true);
        initPathsAndLogger();
        applyConfiguredLanguage();
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        MinecraftPlayerAccessManager.ensureConfigFile();
        HardwareProber.verifyHostEnvironment();
        StartupScriptManager.ensureStartupFile();

        String releaseLabel = DistroManager.getMjtBoxReleaseLabel();
        OutputLogger.banner(
                I18n.t("paper.banner.title", releaseLabel),
                I18n.t("paper.banner.subtitle", MjtPaths.getBaseDir().getAbsolutePath()));

        PluginCommand mjtboxCmd = getCommand("mjtbox");
        if (mjtboxCmd != null) {
            mjtboxCmd.setExecutor(this);
            mjtboxCmd.setTabCompleter(this);
        }

        startBuiltInServices();
        startVirtualNetwork();
        checkViaVersionCompatibility(true);
        MjtCliEngine.startIpcServer();
        MjtCliEngine.RuntimeHooks hooks = MjtCliEngine.getRuntimeHooks();
        hooks.setServices(serviceManager, networkManager);
        hooks.setCallbacks(
                skipConfirm -> {
                    if (Boolean.TRUE.equals(skipConfirm)) {
                        restartContainerAsync(null);
                    } else {
                        pendingRestartRequests.put("*", System.currentTimeMillis());
                        OutputLogger.warning(I18n.t("paper.restart_pending", StartupScriptManager.STARTUP_FILE));
                    }
                },
                () -> {
                    if (orchestrator != null && orchestrator.isAlive()) {
                        orchestrator.stopEnvironment();
                    }
                });
        maybeAutoStartContainer();
    }

    @Override
    public void onDisable() {
        this.shuttingDown = true;
        MjtCliEngine.stopIpcServer();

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
        if (portBridge != null) {
            portBridge.stop();
            portBridge = null;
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
        if (!isAuthorizedSender(sender, true)) {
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
                handlePaperSetup(sender, Arrays.copyOfRange(args, 1, args.length));
                return true;
            case "boot": {
                String defaultId = DistroManager.getDefaultDistroId();
                String configuredId = ConfigManager.get("auto-boot-os", "");
                boolean explicitDistro = args.length > 1;
                String distroArg = explicitDistro ? args[1] : (configuredId.isEmpty() ? defaultId : configuredId);
                startContainerAsync(distroArg, sender, explicitDistro);
                return true;
            }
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
                if (MjtCliEngine.hasPendingSetupConfirmation() && !hasPendingRestartRequest(sender)) {
                    handlePaperSetup(sender, new String[] { "confirm" });
                } else {
                    handleConfirmRestart(sender);
                }
                return true;
            case "cancel":
            case "no":
            case "n":
                if (MjtCliEngine.hasPendingSetupConfirmation() && !hasPendingRestartRequest(sender)) {
                    MjtCliEngine.clearPendingSetup();
                    sender.sendMessage("[+] " + I18n.t("cli.setup.cancelled"));
                } else {
                    handleCancelRestart(sender);
                }
                return true;
            case "exec":
                if (args.length < 2) {
                    sender.sendMessage(I18n.t("paper.exec.usage"));
                    return true;
                }
                String shellCmd = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                if (orchestrator != null && orchestrator.isAlive()) {
                    if (orchestrator.sendInput(shellCmd)) {
                        sender.sendMessage(I18n.t("paper.exec.sent", shellCmd));
                    } else {
                        sender.sendMessage(I18n.t("paper.exec.fail"));
                    }
                    return true;
                }
                if (ProotOrchestrator.isPtraceBlockedOnHost() || isLinuxHost()) {
                    sender.sendMessage(I18n.t("paper.exec.fallback_running", shellCmd));
                    Thread execThread = new Thread(() -> {
                        int code = ProotOrchestrator.executeOneShotCommand(shellCmd, line -> sender.sendMessage(line));
                        sender.sendMessage(I18n.t("paper.exec.fallback_done", code));
                    }, "MJTBox-Exec-Fallback");
                    execThread.setDaemon(true);
                    execThread.start();
                    return true;
                }
                sender.sendMessage(I18n.t("paper.proot_not_running"));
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
            case "access":
            case "whitelist":
                return handleAccessCommand(sender, args);
            case "setting":
            case "settings":
            case "config":
            case "proot":
            case "version":
            case "help":
            case "--help":
            case "-h": {
                MjtCliEngine.CliResult cliRes = MjtCliEngine.executeTokens(
                        Arrays.asList(args), "paper", "plugin");
                if (!cliRes.getOutput().isEmpty()) {
                    for (String line : cliRes.getOutput().split("\r?\n")) {
                        sender.sendMessage(line);
                    }
                }
                return true;
            }
            default:
                sender.sendMessage(I18n.t("paper.cmd_help"));
                return true;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!isAuthorizedSender(sender, false)) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            List<String> subs = Arrays.asList("status", "reload", "lang", "setup", "boot", "restart",
                    "confirm", "cancel", "exec", "log", "stop-os", "access", "setting", "proot", "version", "help");
            List<String> matches = new ArrayList<>();
            String prefix = args[0].toLowerCase(Locale.ROOT);
            for (String s : subs) {
                if (s.startsWith(prefix)) {
                    matches.add(s);
                }
            }
            return matches;
        }
        if (args.length == 2 && ("access".equalsIgnoreCase(args[0]) || "whitelist".equalsIgnoreCase(args[0]))) {
            return filterPrefix(Arrays.asList("add", "remove", "show"), args[1]);
        }
        if (args.length == 3 && ("access".equalsIgnoreCase(args[0]) || "whitelist".equalsIgnoreCase(args[0]))) {
            if ("add".equalsIgnoreCase(args[1])) {
                return filterPrefix(getOnlinePlayerNames(), args[2]);
            }
            if ("remove".equalsIgnoreCase(args[1]) || "rm".equalsIgnoreCase(args[1])
                    || "del".equalsIgnoreCase(args[1]) || "delete".equalsIgnoreCase(args[1])) {
                return filterPrefix(new ArrayList<>(MinecraftPlayerAccessManager.loadAll().keySet()), args[2]);
            }
        }
        if (args.length == 2 && ("setting".equalsIgnoreCase(args[0]) || "settings".equalsIgnoreCase(args[0]))) {
            return filterPrefix(Arrays.asList("list", "get", "set", "general", "proot", "account", "service", "sshd",
                    "sftp", "ftp", "all"), args[1]);
        }
        if (args.length == 2 && "proot".equalsIgnoreCase(args[0])) {
            return filterPrefix(
                    Arrays.asList("status", "check", "update", "channel", "version", "source", "backend", "custom-url"),
                    args[1]);
        }
        if (args.length == 3 && "proot".equalsIgnoreCase(args[0]) && "backend".equalsIgnoreCase(args[1])) {
            return filterPrefix(Arrays.asList("auto", "proot", "userns", "rootless", "host"), args[2]);
        }
        if (args.length == 3 && "proot".equalsIgnoreCase(args[0]) && "channel".equalsIgnoreCase(args[1])) {
            return filterPrefix(Arrays.asList("stable", "beta", "dev", "nightly"), args[2]);
        }
        if (args.length == 3 && "proot".equalsIgnoreCase(args[0]) && "source".equalsIgnoreCase(args[1])) {
            return filterPrefix(Arrays.asList("github", "auto", "gitlab", "alpine", "custom"), args[2]);
        }
        if (args.length == 2 && ("lang".equalsIgnoreCase(args[0]) || "language".equalsIgnoreCase(args[0]))) {
            List<String> matches = new ArrayList<>();
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (String code : new String[] { "en", "vi" }) {
                if (code.startsWith(prefix)) {
                    matches.add(code);
                }
            }
            return matches;
        }
        if (args.length == 2 && ("setup".equalsIgnoreCase(args[0]) || "boot".equalsIgnoreCase(args[0]))) {
            List<String> matches = new ArrayList<>();
            String prefix = args[1].toLowerCase(Locale.ROOT);
            if ("setup".equalsIgnoreCase(args[0])) {
                for (String kw : new String[] { "confirm", "cancel", "--yes" }) {
                    if (kw.startsWith(prefix)) {
                        matches.add(kw);
                    }
                }
            }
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
        if (portBridge != null) {
            portBridge.stop();
            portBridge = null;
        }
        if (networkManager != null && networkManager.isStarted()) {
            networkManager.stop();
        }
        this.networkConfig = NetworkConfig.load();
        protectPaperServerPort(this.networkConfig);
        this.networkManager = new VirtualNetworkManager(this.networkConfig, this.serviceManager);
        this.networkManager.setConfigTransformer(this::protectPaperServerPort);
        this.networkManager.start();

        Server server = getServer();
        int paperPort = (server != null) ? server.getPort() : -1;
        if (this.networkConfig.isEnabled()
                && this.networkConfig.isSmartMultiplexerEnabled()
                && this.networkConfig.isSharePaperPort()
                && paperPort > 0) {
            this.portBridge = new PaperPortBridge(server, paperPort,
                    () -> networkManager != null ? networkManager.getActiveMultiplexerPort() : -1);
            boolean immediate = this.portBridge.start();
            if (immediate) {
                OutputLogger.success(I18n.t("paper.port_bridge_active",
                        paperPort, this.networkManager.getActiveMultiplexerPort()));
            } else {
                OutputLogger.info(I18n.t("paper.port_bridge_pending",
                        paperPort, this.networkManager.getActiveMultiplexerPort()));
            }
        }
    }

    private void protectPaperServerPort(NetworkConfig cfg) {
        Server server = getServer();
        int paperPort = (server != null) ? server.getPort() : -1;
        if (paperPort <= 0) {
            return;
        }

        // Prevent accidental self-loop back onto Paper's own Minecraft port
        cfg.getTcpOtherServices().removeIf(ep -> ep != null && ep.getPort() == paperPort
                && ("127.0.0.1".equals(ep.getIp()) || "localhost".equals(ep.getIp()) || "0.0.0.0".equals(ep.getIp())));

        if (cfg.isSmartMultiplexerEnabled()) {
            if (cfg.isSharePaperPort()) {
                int loopbackPort = (cfg.getSmartMultiplexerPort() == paperPort || cfg.getSmartMultiplexerPort() <= 0)
                        ? findAvailableLoopbackPort(paperPort + 1)
                        : cfg.getSmartMultiplexerPort();
                cfg.setBindAddress("127.0.0.1");
                cfg.setSmartMultiplexerPort(loopbackPort);
                if (cfg.getPublicPort() <= 0) {
                    cfg.setPublicPort(paperPort);
                }
            } else if (cfg.getSmartMultiplexerPort() == paperPort) {
                int safePort = findAvailableLoopbackPort(paperPort + 1);
                cfg.setSmartMultiplexerPort(safePort);
                OutputLogger.warning(I18n.t("paper.port_conflict_mux",
                        paperPort, safePort, NetworkConfig.getConfigFilePath()));
            }
        }

        if (cfg.isMinecraftRouterEnabled() && cfg.getMinecraftRouterPort() == paperPort) {
            int safeRouterPort = cfg.isSmartMultiplexerEnabled() ? cfg.getSmartMultiplexerPort() + 1 : paperPort + 1;
            cfg.setMinecraftRouterPort(safeRouterPort);
            OutputLogger.warning(I18n.t("paper.port_conflict_mc", paperPort, safeRouterPort));
        }
    }

    private static int findAvailableLoopbackPort(int startPort) {
        for (int candidate = Math.max(1025, startPort); candidate < startPort + 50 && candidate <= 65535; candidate++) {
            try (ServerSocket ignored = new ServerSocket(candidate, 1, InetAddress.getByName("127.0.0.1"))) {
                return candidate;
            } catch (IOException ignored) {
            }
        }
        return startPort;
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

        startContainerAsync(autoBoot.isEmpty() ? DistroManager.getDefaultDistroId() : autoBoot, null, false);
    }

    private void startContainerAsync(String distroId, CommandSender notifyTarget) {
        startContainerAsync(distroId, notifyTarget, false);
    }

    private synchronized void startContainerAsync(String distroId, CommandSender notifyTarget,
            boolean forceSwitchDistro) {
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
                String[] env = ServerMain.ensureEnvironmentProvisioned(false, fallbackDistro, forceSwitchDistro);
                if (shuttingDown || !isEnabled()) {
                    return;
                }
                this.activeRootfs = env[0];
                MjtCliEngine.getRuntimeHooks().setOrchestrator(orchestrator, env[0], env[1]);
                orchestrator.bootEnvironment(env[0], env[1], false, line -> {
                    if (line.startsWith("[MJTBOX-RESTART-PENDING]") || line.startsWith("[MJT-RESTART-PENDING]")) {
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

    private boolean hasPendingRestartRequest(CommandSender sender) {
        long now = System.currentTimeMillis();
        Long sTs = pendingRestartRequests.get(getSenderKey(sender));
        if (sTs != null && (now - sTs) <= RESTART_CONFIRM_TTL_MS) {
            return true;
        }
        Long gTs = pendingRestartRequests.get("*");
        return gTs != null && (now - gTs) <= RESTART_CONFIRM_TTL_MS;
    }

    private synchronized void handlePaperSetup(CommandSender sender, String[] setupArgs) {
        if (setupThread != null && setupThread.isAlive()) {
            sender.sendMessage("[!] " + I18n.t("cli.setup.in_progress"));
            return;
        }
        MjtCliEngine.SetupPlan plan = MjtCliEngine.prepareSetupPlan(
                Arrays.asList(setupArgs), "paper", "plugin", false);
        if (!plan.isReadyToExecute()) {
            MjtCliEngine.CliResult immediate = plan.getImmediateResult();
            if (immediate != null && !immediate.getOutput().isEmpty()) {
                for (String line : immediate.getOutput().split("\r?\n")) {
                    sender.sendMessage(line);
                }
            }
            return;
        }

        final DistroManifest manifest = plan.getManifest();
        final boolean reinstall = plan.isReinstall();
        sender.sendMessage("[*] " + I18n.t("cli.setup.starting_bg", manifest.getDisplayName()));

        this.setupThread = new Thread(() -> {
            if (orchestrator != null && orchestrator.isAlive()) {
                orchestrator.stopEnvironment();
            }
            Thread prevContainer = this.containerThread;
            if (prevContainer != null && prevContainer.isAlive()) {
                try {
                    prevContainer.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            MjtCliEngine.CliResult result = MjtCliEngine.executeCleanSetup(manifest, reinstall);
            if (!result.getOutput().isEmpty()) {
                for (String line : result.getOutput().split("\r?\n")) {
                    sender.sendMessage(line);
                }
            }
            if (result.getExitCode() == 0 && !shuttingDown && isEnabled()) {
                startContainerAsync(manifest.getId(), sender, false);
            }
        }, "MJTBox-Paper-Setup");
        this.setupThread.setDaemon(true);
        this.setupThread.start();
    }

    private String getSenderKey(CommandSender sender) {
        return (sender == null) ? "*" : sender.getClass().getName() + ":" + System.identityHashCode(sender);
    }

    private void reloadPluginRuntime(CommandSender sender) {
        applyConfiguredLanguage();
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        MinecraftPlayerAccessManager.ensureConfigFile();
        StartupScriptManager.normalizeAndRead();
        if (serviceManager != null) {
            serviceManager.reload();
        } else {
            startBuiltInServices();
        }
        startVirtualNetwork();
        sender.sendMessage(I18n.t("paper.reloaded",
                StartupScriptManager.STARTUP_FILE,
                ServiceConfigManager.SERVICE_DIR + "/",
                NetworkConfig.CONFIG_FILE,
                (networkManager != null ? networkManager.getActiveMultiplexerPort() : -1)));
    }

    private void applyConfiguredLanguage() {
        ConfigManager.preloadSilent();
        String configured = I18n.normalizeLocale(ConfigManager.get("language", "ask"));
        if (configured == null) {
            String sysLang = Locale.getDefault().getLanguage();
            configured = "vi".equalsIgnoreCase(sysLang) ? I18n.LANG_VI : I18n.LANG_EN;
            I18n.setLocale(configured);
            ConfigManager.updateLanguageSetting(configured);
        } else {
            I18n.setLocale(configured);
        }
    }

    private static List<String> filterPrefix(List<String> candidates, String arg) {
        List<String> out = new ArrayList<>();
        String p = arg != null ? arg.toLowerCase(Locale.ROOT) : "";
        for (String c : candidates) {
            if (c.startsWith(p)) {
                out.add(c);
            }
        }
        return out;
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
        String muxSuffix = muxPort > 0
                ? " (SmartMux " + muxPort + (udpActive ? " TCP+UDP" : " TCP")
                        + (portBridge != null && portBridge.isActive() ? " | Port-25565 Bridge ON" : "")
                        + ")"
                : "";
        sender.sendMessage(I18n.t("paper.status.net",
                I18n.t(netStarted ? "paper.status.running" : "paper.status.off"),
                muxSuffix));
        if (serviceManager != null) {
            sender.sendMessage(I18n.t("paper.status.svc", String.join(" | ", serviceManager.getStatusSummaries())));
        }
        ExecutionBackend activeBackend = RootlessRuntimeEngine.getActiveBackend();
        String prootState = prootAlive
                ? (activeBackend == ExecutionBackend.PROOT
                        ? I18n.t("paper.status.proot_up", activeRootfs)
                        : I18n.t("paper.status.rootless_up", activeBackend.getDisplayName(), activeRootfs))
                : (ProotOrchestrator.isPtraceBlockedOnHost()
                        ? I18n.t("paper.status.proot_ptrace_fallback")
                        : I18n.t("paper.status.inactive"));
        sender.sendMessage(I18n.t("paper.status.proot", prootState));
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

    private boolean isAuthorizedSender(CommandSender sender, boolean logDenial) {
        if (sender == null) {
            return false;
        }
        if (isConsoleOrRconSender(sender)) {
            return true;
        }
        UUID playerUuid = extractPlayerUuid(sender);
        if (playerUuid == null) {
            return false;
        }
        if (!sender.isOp() && !sender.hasPermission("mjtbox.admin")) {
            return false;
        }
        String playerName = safeSenderName(sender);
        String playerIp = extractPlayerIp(sender);
        boolean allowed = MinecraftPlayerAccessManager.isPlayerAuthorized(playerName, playerUuid, playerIp);
        if (!allowed && logDenial) {
            OutputLogger.warning(I18n.t("access.blocked_log",
                    playerName,
                    playerUuid.toString(),
                    MinecraftPlayerAccessManager.normalizeIpDisplay(playerIp),
                    MinecraftPlayerAccessManager.ACCESS_CONFIG_FILE));
        }
        return allowed;
    }

    private static boolean isConsoleOrRconSender(CommandSender sender) {
        return implementsNamedInterface(sender.getClass(), "org.bukkit.command.ConsoleCommandSender")
                || implementsNamedInterface(sender.getClass(), "org.bukkit.command.RemoteConsoleCommandSender");
    }

    private static boolean implementsNamedInterface(Class<?> cls, String interfaceName) {
        if (cls == null) {
            return false;
        }
        if (cls.getName().equals(interfaceName)) {
            return true;
        }
        for (Class<?> iface : cls.getInterfaces()) {
            if (implementsNamedInterface(iface, interfaceName)) {
                return true;
            }
        }
        return implementsNamedInterface(cls.getSuperclass(), interfaceName);
    }

    private static String safeSenderName(CommandSender sender) {
        try {
            String n = sender.getName();
            return n != null ? n.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static UUID extractPlayerUuid(Object target) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass().getMethod("getUniqueId");
            Object res = m.invoke(target);
            return (res instanceof UUID) ? (UUID) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractPlayerIp(Object target) {
        if (target == null) {
            return "";
        }
        try {
            Method m = target.getClass().getMethod("getAddress");
            Object addrObj = m.invoke(target);
            if (addrObj instanceof InetSocketAddress) {
                InetSocketAddress isa = (InetSocketAddress) addrObj;
                InetAddress addr = isa.getAddress();
                if (addr != null) {
                    return addr.getHostAddress();
                }
                return isa.getHostString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private boolean handleAccessCommand(CommandSender sender, String[] args) {
        List<String> effective = new ArrayList<>();
        effective.add("access");
        if (args.length >= 2 && "add".equalsIgnoreCase(args[1])) {
            effective.add("add");
            List<String> rawSpec = Arrays.asList(args).subList(2, args.length);
            String[] parsed = MinecraftPlayerAccessManager.parseAccessSpec(rawSpec);
            String pName = parsed[0];
            String pUuid = parsed[1];
            String pIp = parsed[2];

            Object onlinePlayer = null;
            if (!pName.isEmpty()) {
                onlinePlayer = findOnlinePlayerByName(pName);
            } else if (!pUuid.isEmpty() || !pIp.isEmpty()) {
                onlinePlayer = findOnlinePlayerByUuidOrIp(pUuid, pIp);
            }

            if (onlinePlayer != null) {
                String liveName = extractOnlinePlayerName(onlinePlayer);
                UUID liveUuid = extractPlayerUuid(onlinePlayer);
                String liveIp = extractPlayerIp(onlinePlayer);
                if (pName.isEmpty() && !liveName.isEmpty()) {
                    pName = liveName;
                }
                if (pUuid.isEmpty() && liveUuid != null) {
                    pUuid = liveUuid.toString();
                }
                if (pIp.isEmpty() && !liveIp.isEmpty()) {
                    pIp = liveIp;
                }
            }

            if (!pName.isEmpty() || !pUuid.isEmpty() || !pIp.isEmpty()) {
                effective.add(pName + "|" + pUuid + "|" + pIp);
            }
        } else {
            for (int i = 1; i < args.length; i++) {
                effective.add(args[i]);
            }
        }

        MjtCliEngine.CliResult res = MjtCliEngine.executeTokens(effective, "paper", "plugin");
        if (!res.getOutput().isEmpty()) {
            for (String line : res.getOutput().split("\r?\n")) {
                sender.sendMessage(line);
            }
        }
        return true;
    }

    private Object findOnlinePlayerByName(String playerName) {
        Server srv = getServer();
        if (srv == null || playerName == null || playerName.isEmpty()) {
            return null;
        }
        try {
            Method m = srv.getClass().getMethod("getPlayerExact", String.class);
            Object p = m.invoke(srv, playerName);
            if (p != null) {
                return p;
            }
        } catch (Throwable ignored) {
        }
        for (Object p : getOnlinePlayerObjects()) {
            if (playerName.equalsIgnoreCase(extractOnlinePlayerName(p))) {
                return p;
            }
        }
        return null;
    }

    private Object findOnlinePlayerByUuidOrIp(String uuidCriteria, String ipCriteria) {
        for (Object p : getOnlinePlayerObjects()) {
            UUID u = extractPlayerUuid(p);
            String ip = extractPlayerIp(p);
            if (uuidCriteria != null && !uuidCriteria.isEmpty() && u != null
                    && uuidCriteria.equalsIgnoreCase(u.toString())) {
                return p;
            }
            if (ipCriteria != null && !ipCriteria.isEmpty() && ip != null
                    && ipCriteria.equalsIgnoreCase(ip)) {
                return p;
            }
        }
        return null;
    }

    private List<Object> getOnlinePlayerObjects() {
        List<Object> out = new ArrayList<>();
        Server srv = getServer();
        if (srv == null) {
            return out;
        }
        try {
            Method m = srv.getClass().getMethod("getOnlinePlayers");
            Object res = m.invoke(srv);
            if (res instanceof Collection<?>) {
                for (Object o : (Collection<?>) res) {
                    if (o != null) {
                        out.add(o);
                    }
                }
            } else if (res instanceof Object[]) {
                for (Object o : (Object[]) res) {
                    if (o != null) {
                        out.add(o);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private List<String> getOnlinePlayerNames() {
        List<String> names = new ArrayList<>();
        for (Object p : getOnlinePlayerObjects()) {
            String n = extractOnlinePlayerName(p);
            if (!n.isEmpty()) {
                names.add(n);
            }
        }
        return names;
    }

    private static String extractOnlinePlayerName(Object player) {
        if (player == null) {
            return "";
        }
        try {
            Method m = player.getClass().getMethod("getName");
            Object res = m.invoke(player);
            return res != null ? String.valueOf(res).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void checkViaVersionCompatibility(boolean checkEnabledState) {
        Server srv = getServer();
        if (srv == null) {
            return;
        }
        try {
            Method getPm = srv.getClass().getMethod("getPluginManager");
            Object pm = getPm.invoke(srv);
            if (pm == null) {
                return;
            }
            Method getPlugin = pm.getClass().getMethod("getPlugin", String.class);
            Object viaPlugin = getPlugin.invoke(pm, "ViaVersion");
            if (viaPlugin == null) {
                return;
            }
            String viaVersion = "unknown";
            try {
                Object desc = viaPlugin.getClass().getMethod("getDescription").invoke(viaPlugin);
                if (desc != null) {
                    Object v = desc.getClass().getMethod("getVersion").invoke(desc);
                    if (v != null) {
                        viaVersion = String.valueOf(v).trim();
                    }
                }
            } catch (Throwable ignored) {
            }
            boolean viaEnabled = true;
            try {
                Object en = viaPlugin.getClass().getMethod("isEnabled").invoke(viaPlugin);
                if (en instanceof Boolean) {
                    viaEnabled = (Boolean) en;
                }
            } catch (Throwable ignored) {
            }
            String srvVer = srv.getVersion() != null ? srv.getVersion() : "";
            String bukkitVer = "";
            try {
                Object bv = srv.getClass().getMethod("getBukkitVersion").invoke(srv);
                if (bv != null) {
                    bukkitVer = String.valueOf(bv);
                }
            } catch (Throwable ignored) {
            }
            String combinedServerVer = (srvVer + " " + bukkitVer).trim();
            if ((combinedServerVer.contains("26.3") || combinedServerVer.contains("26.4"))
                    && compareSemverPrefix(viaVersion, 5, 12) < 0) {
                OutputLogger.warning(I18n.t("paper.viaversion_outdated", viaVersion, combinedServerVer));
            }
            if (checkEnabledState && !viaEnabled) {
                OutputLogger.warning(I18n.t("paper.viaversion_disabled", viaVersion, combinedServerVer));
            }
        } catch (Throwable ignored) {
        }
    }

    private static int compareSemverPrefix(String version, int targetMajor, int targetMinor) {
        if (version == null || version.isEmpty()) {
            return 0;
        }
        String[] parts = version.replaceAll("[^0-9.]", "").split("\\.");
        try {
            int major = parts.length > 0 && !parts[0].isEmpty() ? Integer.parseInt(parts[0]) : 0;
            if (major != targetMajor) {
                return Integer.compare(major, targetMajor);
            }
            int minor = parts.length > 1 && !parts[1].isEmpty() ? Integer.parseInt(parts[1]) : 0;
            return Integer.compare(minor, targetMinor);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
