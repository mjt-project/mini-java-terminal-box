package com.mjt.box.cli;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.boot.HardwareProber.HostProfile;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MinecraftPlayerAccessManager;
import com.mjt.box.config.MinecraftPlayerAccessManager.PlayerAccessEntry;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.config.ProotConfigManager.ProotConfig;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.engine.RootlessRuntimeEngine;
import com.mjt.box.engine.RootlessRuntimeEngine.ExecutionBackend;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.VirtualNetworkManager;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.provision.ProotReleaseResolver.ProotCheckResult;
import com.mjt.box.provision.ProotReleaseResolver.ProotReleaseInfo;
import com.mjt.box.registry.DistroManager;
import com.mjt.box.registry.DistroManifest;
import com.mjt.box.service.DaemonConfigs.AccountDirectoryConfig;
import com.mjt.box.service.DaemonConfigs.FtpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SftpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SshdDaemonConfig;
import com.mjt.box.service.ServiceConfig;
import com.mjt.box.service.ServiceConfigManager;
import com.mjt.box.service.ServiceManager;
import com.mjt.box.service.ServiceType;
import com.mjt.box.ui.ConsoleMenu;
import com.mjt.box.ui.OutputLogger;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;

/**
 * Unified standardized CLI command processor for the {@code mjtbox} command
 * family
 * ({@code mjtbox reload}, {@code mjtbox restart}, {@code mjtbox setting},
 * {@code mjtbox proot},
 * {@code mjtbox lang}, {@code mjtbox status}, {@code mjtbox version},
 * {@code mjtbox help}).
 *
 * Runs identically from:
 * - Startup JAR CLI arguments ({@code java -jar mjt-box.jar mjtbox ...})
 * - Interactive startup prompts ({@link com.mjt.box.ui.ConsoleMenu} / restart
 * dialog)
 * - Running PRoot / SSH terminals via the {@code .mjt-box/cli} IPC queue
 * - Minecraft Paper / Spigot console & chat ({@code /mjtbox})
 */
public final class MjtCliEngine {

    public static final String CLI_DIR = MjtPaths.MJT_DIR + "/cli";
    public static final String REQUESTS_DIR = CLI_DIR + "/requests";
    public static final String RESPONSES_DIR = CLI_DIR + "/responses";
    public static final String ALIVE_MARKER = CLI_DIR + "/daemon.alive";

    public static final class CliResult {
        private final int exitCode;
        private final String output;
        private final String action;
        private final String prompt;

        public CliResult(int exitCode, String output, String action) {
            this(exitCode, output, action, "");
        }

        public CliResult(int exitCode, String output, String action, String prompt) {
            this.exitCode = exitCode;
            this.output = output != null ? output : "";
            this.action = action != null ? action : "none";
            this.prompt = prompt != null ? prompt : "";
        }

        public int getExitCode() {
            return exitCode;
        }

        public String getOutput() {
            return output;
        }

        public String getAction() {
            return action;
        }

        public String getPrompt() {
            return prompt;
        }
    }

    public static final class SetupPlan {
        private final boolean readyToExecute;
        private final DistroManifest manifest;
        private final boolean reinstall;
        private final CliResult immediateResult;

        private SetupPlan(boolean readyToExecute, DistroManifest manifest, boolean reinstall,
                CliResult immediateResult) {
            this.readyToExecute = readyToExecute;
            this.manifest = manifest;
            this.reinstall = reinstall;
            this.immediateResult = immediateResult;
        }

        public static SetupPlan ready(DistroManifest manifest, boolean reinstall) {
            return new SetupPlan(true, manifest, reinstall, null);
        }

        public static SetupPlan done(CliResult result) {
            return new SetupPlan(false, null, false, result);
        }

        public boolean isReadyToExecute() {
            return readyToExecute;
        }

        public DistroManifest getManifest() {
            return manifest;
        }

        public boolean isReinstall() {
            return reinstall;
        }

        public CliResult getImmediateResult() {
            return immediateResult;
        }
    }

    private static final class PendingSetup {
        final String distroInput;
        final long createdAtMs;

        PendingSetup(String distroInput, long createdAtMs) {
            this.distroInput = distroInput;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final long SETUP_CONFIRM_TTL_MS = 60_000L;
    private static volatile PendingSetup pendingSetup;

    public static final class RuntimeHooks {
        private volatile ServiceManager serviceManager;
        private volatile VirtualNetworkManager networkManager;
        private volatile ProotOrchestrator orchestrator;
        private volatile Runnable stopCallback;
        private volatile Consumer<Boolean> restartCallback;
        private volatile String activeRootfs = "";
        private volatile String activeShell = "";

        public void setServices(ServiceManager serviceManager, VirtualNetworkManager networkManager) {
            this.serviceManager = serviceManager;
            this.networkManager = networkManager;
        }

        public void setOrchestrator(ProotOrchestrator orchestrator, String rootfs, String shell) {
            this.orchestrator = orchestrator;
            this.activeRootfs = rootfs != null ? rootfs : "";
            this.activeShell = shell != null ? shell : "";
        }

        public void setCallbacks(Consumer<Boolean> restartCallback, Runnable stopCallback) {
            this.restartCallback = restartCallback;
            this.stopCallback = stopCallback;
        }

        public ServiceManager getServiceManager() {
            return serviceManager;
        }

        public VirtualNetworkManager getNetworkManager() {
            return networkManager;
        }

        public ProotOrchestrator getOrchestrator() {
            return orchestrator;
        }

        public String getActiveRootfs() {
            return activeRootfs;
        }

        public String getActiveShell() {
            return activeShell;
        }
    }

    private static final RuntimeHooks ACTIVE_HOOKS = new RuntimeHooks();
    private static volatile Thread ipcThread;
    private static volatile boolean ipcRunning = false;

    private MjtCliEngine() {
    }

    public static RuntimeHooks getRuntimeHooks() {
        return ACTIVE_HOOKS;
    }

    /**
     * Checks whether a command-line string entered at an interactive console prompt
     * is targeted at {@code mjtbox} (or configured {@code cli-prefix}).
     */
    public static boolean isCliCommandLine(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        List<String> tokens = tokenizeShellLine(trimmed);
        if (tokens.isEmpty()) {
            return false;
        }
        return matchesCliSubject(tokens.get(0));
    }

    public static boolean matchesCliSubject(String token) {
        if (token == null) {
            return false;
        }
        String lower = token.trim().toLowerCase(Locale.ROOT);
        String configuredPrefix = ConfigManager.getCliPrefix().toLowerCase(Locale.ROOT);
        return "mjtbox".equals(lower) || "mjt-box".equals(lower) || configuredPrefix.equals(lower);
    }

    /**
     * Handles startup CLI invocations such as:
     * {@code java -jar mjt-box.jar mjtbox <cmd>...} or
     * {@code java -jar mjt-box.jar --help}.
     *
     * @return Exit code >= 0 if handled cleanly as a one-shot CLI call and JVM
     *         should exit,
     *         or {@code -1} if normal startup should proceed.
     */
    public static int tryHandleStartupInvocation(String[] rawArgs) {
        if (rawArgs == null || rawArgs.length == 0) {
            return -1;
        }
        List<String> extracted = extractStartupCliTokens(rawArgs);
        if (extracted == null) {
            return -1;
        }
        ensureConfigsReadyQuiet();
        CliResult res = executeTokens(extracted, "startup-arg", "standalone");
        if (!res.getOutput().isEmpty()) {
            PrintStream target = res.getExitCode() == 0 ? System.out : System.err;
            target.println(res.getOutput());
        }
        return res.getExitCode();
    }

    private static List<String> extractStartupCliTokens(String[] rawArgs) {
        if (rawArgs == null || rawArgs.length == 0) {
            return null;
        }
        for (int i = 0; i < rawArgs.length; i++) {
            String cur = rawArgs[i];
            if (cur == null)
                continue;
            if ("--cmd".equals(cur) || "-cmd".equals(cur) || "--lang".equals(cur) || "-lang".equals(cur)) {
                i++;
                continue;
            }
            if (cur.startsWith("--cmd=") || cur.startsWith("-cmd=") || cur.startsWith("--lang=")
                    || cur.startsWith("-lang=")) {
                continue;
            }
            if (matchesCliSubject(cur)) {
                if (i + 1 >= rawArgs.length) {
                    return Arrays.asList("help");
                }
                String sub = rawArgs[i + 1].toLowerCase(Locale.ROOT);
                if ("start".equals(sub) || "boot-server".equals(sub)) {
                    return null;
                }
                return Arrays.asList(Arrays.copyOfRange(rawArgs, i + 1, rawArgs.length));
            }
            if ("--help".equals(cur) || "-h".equals(cur)) {
                return Arrays.asList("help");
            }
            if ("--version".equals(cur) || "-v".equals(cur)) {
                return Arrays.asList("version");
            }
        }
        return null;
    }

    /**
     * Executes a {@code mjtbox ...} raw command line typed at an interactive
     * prompt.
     */
    public static CliResult executeLine(String rawLine, String origin, String mode) {
        List<String> tokens = tokenizeShellLine(rawLine);
        if (!tokens.isEmpty() && matchesCliSubject(tokens.get(0))) {
            tokens = tokens.subList(1, tokens.size());
        }
        return executeTokens(tokens, origin, mode);
    }

    public static CliResult executeTokens(List<String> args, String origin, String mode) {
        return executeTokensInternal(args, origin, mode, isIpcSessionOrigin(origin));
    }

    private static CliResult executeTokensInternal(List<String> args, String origin, String mode, boolean fromIpc) {
        List<String> cleanArgs = args != null ? args : new ArrayList<>();
        if (cleanArgs.isEmpty()) {
            return new CliResult(0, formatHelp(), "none");
        }

        String sub = cleanArgs.get(0).trim().toLowerCase(Locale.ROOT);
        List<String> rest = cleanArgs.size() > 1 ? cleanArgs.subList(1, cleanArgs.size()) : new ArrayList<>();

        switch (sub) {
            case "help":
            case "--help":
            case "-h":
            case "?":
                return new CliResult(0, formatHelp(), "none");
            case "version":
            case "--version":
            case "-v":
                return new CliResult(0, formatVersion(), "none");
            case "status":
                return new CliResult(0, formatStatus(), "none");
            case "reload":
                return handleReload();
            case "setup":
            case "install":
            case "reinstall":
                return handleSetup(rest, origin, mode, fromIpc);
            case "restart":
            case "rerun":
                return handleRestart(rest, origin, mode);
            case "stop":
            case "shutdown":
            case "exit":
                return handleStop(origin, mode);
            case "lang":
            case "language":
                return handleLang(rest);
            case "setting":
            case "settings":
            case "config":
                return handleSetting(rest);
            case "proot":
                return handleProot(rest);
            case "access":
            case "whitelist":
                return handleAccess(rest);
            default:
                return new CliResult(1,
                        I18n.t("cli.unknown_cmd", cleanArgs.get(0)) + "\n\n" + formatHelp(),
                        "none");
        }
    }

    private static boolean isIpcSessionOrigin(String origin) {
        return "ssh".equalsIgnoreCase(origin) || "pr".equalsIgnoreCase(origin);
    }

    private static boolean isInteractiveConsoleOrigin(String origin, boolean fromIpc) {
        if (fromIpc) {
            return false;
        }
        return ("startup-prompt".equalsIgnoreCase(origin) || "startup-arg".equalsIgnoreCase(origin))
                && System.console() != null
                && !Boolean.getBoolean("mjtbox.noninteractive");
    }

    public static boolean hasPendingSetupConfirmation() {
        PendingSetup p = pendingSetup;
        return p != null && (System.currentTimeMillis() - p.createdAtMs) <= SETUP_CONFIRM_TTL_MS;
    }

    public static void clearPendingSetup() {
        pendingSetup = null;
    }

    public static SetupPlan prepareSetupPlan(List<String> args, String origin, String mode) {
        return prepareSetupPlan(args, origin, mode, isIpcSessionOrigin(origin));
    }

    public static SetupPlan prepareSetupPlan(List<String> args, String origin, String mode, boolean fromIpc) {
        ensureConfigsReadyQuiet();

        boolean confirmed = false;
        boolean selectOnly = false;
        String distroInput = null;
        if (args != null) {
            for (String raw : args) {
                if (raw == null)
                    continue;
                String a = raw.trim();
                if (a.isEmpty())
                    continue;
                String low = a.toLowerCase(Locale.ROOT);
                if ("--yes".equals(low) || "-y".equals(low) || "--confirmed".equals(low) || "confirm".equals(low)) {
                    confirmed = true;
                } else if ("--select-only".equals(low)) {
                    selectOnly = true;
                } else if ("cancel".equals(low) || "no".equals(low) || "n".equals(low)) {
                    clearPendingSetup();
                    return SetupPlan.done(new CliResult(0, "[+] " + I18n.t("cli.setup.cancelled"), "none"));
                } else if ("help".equals(low) || "--help".equals(low) || "-h".equals(low)) {
                    return SetupPlan.done(new CliResult(0, I18n.t("cli.setup.usage"), "none"));
                } else if (distroInput == null) {
                    distroInput = a;
                }
            }
        }

        if ((distroInput == null || distroInput.isEmpty()) && confirmed && hasPendingSetupConfirmation()) {
            distroInput = pendingSetup.distroInput;
        }

        HostProfile host = HardwareProber.probeHost();
        if (!host.isLinuxKernel()) {
            return SetupPlan.done(
                    new CliResult(1, "[-] " + I18n.t("paper.non_linux_cmd", System.getProperty("os.name")), "none"));
        }

        DistroManifest resolvedManifest = null;
        if (distroInput != null && !distroInput.isEmpty()) {
            try {
                resolvedManifest = DistroProvisioner.resolveDistroSelection(distroInput);
            } catch (Exception e) {
                return SetupPlan.done(new CliResult(1, "[-] " + e.getMessage(), "none"));
            }
        }

        boolean existingRootfs = DistroProvisioner.hasInstalledRootfs();
        if (existingRootfs && !confirmed && !selectOnly) {
            pendingSetup = new PendingSetup(distroInput, System.currentTimeMillis());
            String installed = DistroProvisioner.describeInstalledRootfs();
            if (installed.isEmpty()) {
                installed = MjtPaths.ROOTS_DIR + "/";
            }
            String warning = "[!] " + I18n.t("cli.setup.reinstall_warning", installed);

            if (isInteractiveConsoleOrigin(origin, fromIpc)) {
                System.out.println(warning);
                if (!ConsoleMenu.askYesNo(I18n.t("cli.setup.reinstall_prompt") + " ")) {
                    clearPendingSetup();
                    return SetupPlan.done(new CliResult(0, "[+] " + I18n.t("cli.setup.cancelled"), "none"));
                }
                confirmed = true;
            } else {
                String action = fromIpc ? "setup-confirm-reinstall" : "none";
                String prompt = fromIpc ? I18n.t("cli.setup.reinstall_prompt") : "";
                String hint = fromIpc
                        ? I18n.t("cli.setup.reinstall_ipc_hint")
                        : ("plugin".equalsIgnoreCase(mode)
                                ? I18n.t("cli.setup.reinstall_paper_hint")
                                : I18n.t("cli.setup.reinstall_cli_hint"));
                return SetupPlan.done(new CliResult(0, warning + "\n" + hint, action, prompt));
            }
        }

        if (resolvedManifest == null) {
            if (isInteractiveConsoleOrigin(origin, fromIpc)) {
                try {
                    String selectedId = ConsoleMenu.showAndSelect();
                    resolvedManifest = DistroProvisioner.resolveDistroSelection(selectedId);
                } catch (Exception e) {
                    return SetupPlan.done(new CliResult(1, "[-] " + e.getMessage(), "none"));
                }
            } else {
                List<DistroManifest> distros;
                try {
                    distros = DistroManager.getAvailableDistros();
                } catch (Exception e) {
                    return SetupPlan.done(new CliResult(1, "[-] " + e.getMessage(), "none"));
                }
                StringBuilder menu = new StringBuilder();
                menu.append("=== ").append(I18n.t("cli.setup.choose_title", HardwareProber.getSystemArchitecture()))
                        .append(" ===\n");
                for (int i = 0; i < distros.size(); i++) {
                    DistroManifest d = distros.get(i);
                    menu.append(String.format("  [%d] %s (%s)%n", i + 1, d.getDisplayName(), d.getId()));
                }
                if (existingRootfs && confirmed) {
                    pendingSetup = new PendingSetup("", System.currentTimeMillis());
                }
                String action = fromIpc ? "setup-select-distro" : "none";
                String prompt = fromIpc ? I18n.t("cli.setup.select_prompt", distros.size()) : "";
                String hint = fromIpc
                        ? I18n.t("cli.setup.select_ipc_hint")
                        : ("plugin".equalsIgnoreCase(mode)
                                ? (existingRootfs && confirmed
                                        ? I18n.t("cli.setup.select_paper_confirm_hint")
                                        : I18n.t("cli.setup.select_paper_hint"))
                                : I18n.t("cli.setup.select_cli_hint"));
                return SetupPlan.done(new CliResult(0, menu.toString() + hint, action, prompt));
            }
        }

        clearPendingSetup();
        return SetupPlan.ready(resolvedManifest, existingRootfs && confirmed);
    }

    private static CliResult handleSetup(List<String> args, String origin, String mode, boolean fromIpc) {
        SetupPlan plan = prepareSetupPlan(args, origin, mode, fromIpc);
        if (!plan.isReadyToExecute()) {
            return plan.getImmediateResult();
        }
        return executeCleanSetup(plan.getManifest(), plan.isReinstall());
    }

    /**
     * Executes clean PRoot + rootfs installation (wiping existing rootfs & PRoot if
     * {@code reinstall} is true,
     * checking/updating PRoot per {@code config/proot-config.conf}, then
     * provisioning the selected Linux rootfs).
     */
    public static CliResult executeCleanSetup(DistroManifest manifest, boolean reinstall) {
        clearPendingSetup();
        StringBuilder log = new StringBuilder();

        if (reinstall) {
            ProotOrchestrator orch = ACTIVE_HOOKS.getOrchestrator();
            if (orch != null && orch.isAlive()) {
                orch.stopEnvironment();
                long deadline = System.currentTimeMillis() + 3000L;
                while (orch.isAlive() && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            DistroProvisioner.wipeProotAndRootfs();
            ACTIVE_HOOKS.setOrchestrator(orch, "", "");
            log.append("[+] ").append(I18n.t("cli.setup.wiped")).append('\n');
        }

        // 1. Check PRoot update & install PRoot according to config/proot-config.conf
        ProotConfigManager.reloadSilent();
        log.append("[*] ").append(I18n.t("cli.setup.proot_updating")).append('\n');
        try {
            ProotCheckResult prootCheck = DistroProvisioner.updateProotToConfiguredRelease(true);
            String ver = prootCheck.getInstalledVersion();
            if ((ver == null || ver.isEmpty() || "none".equals(ver) || "installed".equals(ver))
                    && prootCheck.getLatestRelease() != null) {
                ver = prootCheck.getLatestRelease().getVersion();
            }
            log.append("[+] ").append(I18n.t("cli.proot.update_done",
                    ver, prootCheck.getConfig().getChannel(), prootCheck.getInstalledSource())).append('\n');
        } catch (Exception prootUpdateErr) {
            OutputLogger.warning(I18n.t("provision.proot.upgrade_warn", prootUpdateErr.getMessage()));
            try {
                DistroProvisioner.ensureCompatibleProot();
                log.append("[*] ").append(I18n.t("cli.setup.proot_fallback", prootUpdateErr.getMessage())).append('\n');
            } catch (Exception fatalProotErr) {
                return new CliResult(1,
                        log.toString() + "[-] " + I18n.t("cli.proot.update_fail", fatalProotErr.getMessage()), "none");
            }
        }

        // 2. Download & install selected rootfs
        try {
            String[] res = DistroProvisioner.install(manifest.getId());
            File profile = MjtPaths.resolveProfileFile();
            if (profile.getParentFile() != null && !profile.getParentFile().exists()) {
                profile.getParentFile().mkdirs();
            }
            Files.writeString(profile.toPath(), res[0] + "|" + res[1], StandardCharsets.UTF_8);
            installGuestCliScripts(MjtPaths.resolve(res[0]));
            installHostBinScripts();
            ACTIVE_HOOKS.setOrchestrator(ACTIVE_HOOKS.getOrchestrator(), res[0], res[1]);

            log.append("[+] ").append(I18n.t("cli.setup.rootfs_done", manifest.getDisplayName(), res[0], res[1]));
            if (ACTIVE_HOOKS.restartCallback != null) {
                log.append('\n').append("[*] ").append(I18n.t("cli.setup.next_hint"));
            }
            return new CliResult(0, log.toString(), "none");
        } catch (Exception e) {
            return new CliResult(1, log.toString() + "[-] " + I18n.t("cli.setup.rootfs_fail", e.getMessage()), "none");
        }
    }

    private static CliResult handleReload() {
        ConfigManager.reloadSilent();
        String updatedLang = I18n.normalizeLocale(ConfigManager.get("language", ""));
        if (updatedLang != null) {
            I18n.setLocale(updatedLang);
        }
        I18n.ensureLangFiles();
        StartupScriptManager.normalizeAndRead();
        MinecraftPlayerAccessManager.ensureConfigFile();

        VirtualNetworkManager net = ACTIVE_HOOKS.getNetworkManager();
        ServiceManager svc = ACTIVE_HOOKS.getServiceManager();
        if (net != null) {
            net.reloadAllNow();
        } else if (svc != null) {
            svc.reloadIfChanged();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("[+] ").append(I18n.t("cli.reload.done")).append('\n');
        sb.append("    - ").append(ConfigManager.GENERAL_CONFIG_FILE).append('\n');
        sb.append("    - ").append(ProotConfigManager.PROOT_CONFIG_FILE).append('\n');
        sb.append("    - ").append(StartupScriptManager.STARTUP_FILE).append('\n');
        sb.append("    - ").append(ServiceConfigManager.SERVICE_DIR).append("/\n");
        sb.append("    - ").append(NetworkConfig.CONFIG_FILE).append('\n');
        sb.append("    - ").append(MinecraftPlayerAccessManager.ACCESS_CONFIG_FILE);
        return new CliResult(0, sb.toString(), "none");
    }

    private static CliResult handleRestart(List<String> args, String origin, String mode) {
        boolean skipConfirm = false;
        for (String a : args) {
            if ("--yes".equalsIgnoreCase(a) || "-y".equalsIgnoreCase(a) || "confirm".equalsIgnoreCase(a)) {
                skipConfirm = true;
            }
        }
        StartupScriptManager.ensureStartupFile();
        try {
            File marker = StartupScriptManager.getRestartMarkerFile();
            if (marker.getParentFile() != null && !marker.getParentFile().exists()) {
                marker.getParentFile().mkdirs();
            }
            if (!marker.exists()) {
                Files.writeString(marker.toPath(), "restart\n", StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
        }

        Consumer<Boolean> cb = ACTIVE_HOOKS.restartCallback;
        if ("plugin".equalsIgnoreCase(mode)) {
            if (cb != null) {
                cb.accept(skipConfirm);
            }
            return new CliResult(0, "[MJTBOX-RESTART-PENDING] " + I18n.t("cli.restart.plugin_queued"), "none");
        }

        if ("console".equalsIgnoreCase(origin)) {
            return new CliResult(0, "[+] " + I18n.t("cli.restart.console_accepted"), "restart-console");
        }

        if ("ssh".equalsIgnoreCase(origin)) {
            if (cb != null) {
                cb.accept(skipConfirm);
                return new CliResult(0, "[+] " + I18n.t("cli.restart.triggered"), "none");
            }
            ProotOrchestrator orch = ACTIVE_HOOKS.getOrchestrator();
            if (orch != null && orch.isAlive()) {
                orch.stopEnvironment();
                return new CliResult(0, "[+] " + I18n.t("cli.restart.triggered"), "none");
            }
        }

        if ("prompt".equalsIgnoreCase(origin) || "startup-prompt".equalsIgnoreCase(origin)) {
            return new CliResult(0, "[+] " + I18n.t("cli.restart.triggered"), "restart-prompt");
        }

        return new CliResult(0, "[+] " + I18n.t("cli.restart.marker_written"), "none");
    }

    private static CliResult handleStop(String origin, String mode) {
        if ("console".equalsIgnoreCase(origin)) {
            StartupScriptManager.clearRestartMarker();
            Runnable cb = ACTIVE_HOOKS.stopCallback;
            if (cb != null) {
                cb.run();
            }
            return new CliResult(0, "[*] " + I18n.t("cli.stop.accepted"), "stop-console");
        }
        if ("prompt".equalsIgnoreCase(origin) || "startup-prompt".equalsIgnoreCase(origin)) {
            Runnable cb = ACTIVE_HOOKS.stopCallback;
            if (cb != null) {
                cb.run();
            }
            return new CliResult(0, "[*] " + I18n.t("cli.stop.accepted"), "stop-prompt");
        }
        Runnable cb = ACTIVE_HOOKS.stopCallback;
        if (cb != null) {
            cb.run();
            return new CliResult(0, "[*] " + I18n.t("cli.stop.accepted"), "none");
        }
        ProotOrchestrator orch = ACTIVE_HOOKS.getOrchestrator();
        if (orch != null && orch.isAlive()) {
            orch.stopEnvironment();
            return new CliResult(0, "[*] " + I18n.t("cli.stop.accepted"), "none");
        }
        return new CliResult(0, "[*] " + I18n.t("cli.stop.none"), "none");
    }

    private static CliResult handleLang(List<String> args) {
        if (args.isEmpty()) {
            return new CliResult(0, I18n.t("cli.lang.current",
                    I18n.getCurrentLocale(), ConfigManager.GENERAL_CONFIG_FILE), "none");
        }
        String raw = args.get(0).trim().toLowerCase(Locale.ROOT);
        if ("ask".equals(raw)) {
            ConfigManager.setGeneralSetting("language", "ask");
            return new CliResult(0, "[+] " + I18n.t("cli.lang.reset_ask", ConfigManager.GENERAL_CONFIG_FILE), "none");
        }
        String normalized = I18n.normalizeLocale(raw);
        if (normalized == null) {
            return new CliResult(1, I18n.t("cli.lang.usage"), "none");
        }
        ConfigManager.updateLanguageSetting(normalized);
        I18n.setLocale(normalized);
        I18n.ensureLangFiles();
        return new CliResult(0, "[+] " + I18n.t("cli.lang.updated", normalized, ConfigManager.GENERAL_CONFIG_FILE),
                "none");
    }

    private static CliResult handleSetting(List<String> args) {
        ensureConfigsReadyQuiet();
        if (args.isEmpty() || "list".equalsIgnoreCase(args.get(0))) {
            String section = args.size() > 1 ? args.get(1).trim().toLowerCase(Locale.ROOT) : "summary";
            return new CliResult(0, formatSettingsSection(section), "none");
        }
        String sub = args.get(0).trim().toLowerCase(Locale.ROOT);
        if ("help".equals(sub) || "--help".equals(sub) || "-h".equals(sub)) {
            return new CliResult(0, I18n.t("cli.setting.usage"), "none");
        }
        if ("get".equals(sub)) {
            if (args.size() < 2) {
                return new CliResult(1, I18n.t("cli.setting.usage"), "none");
            }
            return handleSettingGet(args.get(1));
        }
        if ("set".equals(sub)) {
            if (args.size() < 3) {
                return new CliResult(1, I18n.t("cli.setting.usage"), "none");
            }
            String key = args.get(1);
            String value = String.join(" ", args.subList(2, args.size()));
            return handleSettingSet(key, value);
        }
        // Shorthand: `mjtbox setting <section>` -> list that section
        return new CliResult(0, formatSettingsSection(sub), "none");
    }

    private static CliResult handleSettingGet(String rawKey) {
        SettingTarget target = resolveSettingTarget(rawKey);
        if (target == null) {
            return new CliResult(1, I18n.t("cli.setting.key_unknown", rawKey), "none");
        }
        String val = readSettingValue(target.file, target.key);
        return new CliResult(0, target.scope + "." + target.key + "=" + (val != null ? val : ""), "none");
    }

    private static CliResult handleSettingSet(String rawKey, String value) {
        SettingTarget target = resolveSettingTarget(rawKey);
        if (target == null) {
            return new CliResult(1, I18n.t("cli.setting.key_unknown", rawKey), "none");
        }
        String v = value != null ? value.trim() : "";
        boolean ok;
        if ("general".equals(target.scope)) {
            if ("language".equals(target.key)) {
                if ("ask".equalsIgnoreCase(v)) {
                    ok = ConfigManager.setGeneralSetting("language", "ask");
                } else {
                    String norm = I18n.normalizeLocale(v);
                    if (norm == null) {
                        return new CliResult(1, I18n.t("cli.lang.usage"), "none");
                    }
                    ConfigManager.updateLanguageSetting(norm);
                    I18n.setLocale(norm);
                    I18n.ensureLangFiles();
                    ok = true;
                }
            } else {
                ok = ConfigManager.setGeneralSetting(target.key, v);
            }
        } else if ("proot".equals(target.scope)) {
            ok = ProotConfigManager.setProotSetting(target.key, v);
        } else {
            File targetFile = MjtPaths.resolve(target.file);
            try {
                ConfigManager.updateOrAddProperty(targetFile, target.key, v);
                ok = true;
            } catch (IOException e) {
                return new CliResult(1, "[-] " + e.getMessage(), "none");
            }
        }
        if (!ok) {
            return new CliResult(1, "[-] " + I18n.t("cli.setting.save_fail", target.file), "none");
        }
        handleReload();
        return new CliResult(0, "[+] " + I18n.t("cli.setting.updated",
                target.file, target.key, readSettingValue(target.file, target.key)), "none");
    }

    private static CliResult handleProot(List<String> args) {
        ensureConfigsReadyQuiet();
        if (args.isEmpty() || "status".equalsIgnoreCase(args.get(0))) {
            return new CliResult(0, formatProotStatus(), "none");
        }
        String sub = args.get(0).trim().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "check":
            case "check-update":
            case "latest":
                return formatProotCheckOutput(DistroProvisioner.checkLatestProotVersion());
            case "update":
            case "upgrade": {
                boolean force = false;
                String explicitVersion = null;
                for (int i = 1; i < args.size(); i++) {
                    String a = args.get(i).trim();
                    if ("--force".equalsIgnoreCase(a) || "-f".equalsIgnoreCase(a)) {
                        force = true;
                    } else if (!a.isEmpty()) {
                        explicitVersion = a;
                    }
                }
                if (explicitVersion != null) {
                    ProotConfigManager.setProotSetting("proot-version", explicitVersion);
                    force = true;
                }
                try {
                    ProotCheckResult after = DistroProvisioner.updateProotToConfiguredRelease(force);
                    ProotReleaseInfo latest = after.getLatestRelease();
                    String ver = after.getInstalledVersion();
                    String src = after.getInstalledSource();
                    if (latest != null && ("installed".equals(ver) || "none".equals(ver))) {
                        ver = latest.getVersion();
                    }
                    return new CliResult(0, "[+] " + I18n.t("cli.proot.update_done",
                            ver, after.getConfig().getChannel(), src), "none");
                } catch (Exception e) {
                    return new CliResult(1, "[-] " + I18n.t("cli.proot.update_fail", e.getMessage()), "none");
                }
            }
            case "channel":
                if (args.size() < 2) {
                    return new CliResult(0, "proot-channel=" + ProotConfigManager.getConfig().getChannel(), "none");
                }
                ProotConfigManager.setProotSetting("proot-channel", args.get(1));
                return new CliResult(0, "[+] proot-channel=" + ProotConfigManager.getConfig().getChannel(), "none");
            case "version":
                if (args.size() < 2) {
                    return new CliResult(0, "proot-version=" + ProotConfigManager.getConfig().getVersion(), "none");
                }
                ProotConfigManager.setProotSetting("proot-version", args.get(1));
                return new CliResult(0, "[+] proot-version=" + ProotConfigManager.getConfig().getVersion(), "none");
            case "source":
                if (args.size() < 2) {
                    return new CliResult(0, "proot-source=" + ProotConfigManager.getConfig().getSource(), "none");
                }
                ProotConfigManager.setProotSetting("proot-source", args.get(1));
                return new CliResult(0, "[+] proot-source=" + ProotConfigManager.getConfig().getSource(), "none");
            case "custom-url":
            case "url":
                if (args.size() < 2) {
                    return new CliResult(0,
                            "custom-download-url=" + ProotConfigManager.getConfig().getCustomDownloadUrl(), "none");
                }
                ProotConfigManager.setProotSetting("custom-download-url", args.get(1));
                return new CliResult(0,
                        "[+] custom-download-url=" + ProotConfigManager.getConfig().getCustomDownloadUrl(), "none");
            case "backend":
            case "exec-backend":
            case "execution-backend":
                if (args.size() < 2) {
                    return new CliResult(0, "execution-backend=" + ProotConfigManager.getConfig().getExecutionBackend()
                            + " (active=" + RootlessRuntimeEngine.getActiveBackend().getDisplayName() + ")", "none");
                }
                ProotConfigManager.setProotSetting("execution-backend", args.get(1));
                return new CliResult(0, "[+] execution-backend=" + ProotConfigManager.getConfig().getExecutionBackend(),
                        "none");
            case "help":
            case "--help":
            case "-h":
                return new CliResult(0, I18n.t("cli.proot.usage"), "none");
            default:
                return new CliResult(1, I18n.t("cli.proot.usage"), "none");
        }
    }

    private static CliResult handleAccess(List<String> args) {
        ensureConfigsReadyQuiet();
        if (args.isEmpty() || "show".equalsIgnoreCase(args.get(0)) || "list".equalsIgnoreCase(args.get(0))) {
            return new CliResult(0, formatAccessList(), "none");
        }
        String sub = args.get(0).trim().toLowerCase(Locale.ROOT);
        List<String> rest = args.size() > 1 ? args.subList(1, args.size()) : new ArrayList<>();
        switch (sub) {
            case "add": {
                String[] parsed = MinecraftPlayerAccessManager.parseAccessSpec(rest);
                String name = parsed[0];
                String uuid = parsed[1];
                String ip = parsed[2];
                if (name.isEmpty() && uuid.isEmpty() && ip.isEmpty()) {
                    return new CliResult(1, I18n.t("access.usage"), "none");
                }
                if (name.isEmpty()) {
                    PlayerAccessEntry updated = MinecraftPlayerAccessManager.updateByUuidOrIp(uuid, ip);
                    if (updated != null) {
                        return new CliResult(0, "[+] " + I18n.t("access.added",
                                updated.getPlayerName(),
                                MinecraftPlayerAccessManager.normalizeUuidDisplay(updated.getUuid()),
                                MinecraftPlayerAccessManager.normalizeIpDisplay(updated.getIp())), "none");
                    }
                    return new CliResult(1, "[-] " + I18n.t("access.add_need_name"), "none");
                }
                PlayerAccessEntry entry = MinecraftPlayerAccessManager.upsertEntry(name, uuid, ip);
                if (entry == null) {
                    return new CliResult(1, "[-] " + I18n.t("access.add_need_name"), "none");
                }
                return new CliResult(0, "[+] " + I18n.t("access.added",
                        entry.getPlayerName(),
                        MinecraftPlayerAccessManager.normalizeUuidDisplay(entry.getUuid()),
                        MinecraftPlayerAccessManager.normalizeIpDisplay(entry.getIp())), "none");
            }
            case "remove":
            case "rm":
            case "del":
            case "delete": {
                if (rest.isEmpty()) {
                    return new CliResult(1, I18n.t("access.usage"), "none");
                }
                List<PlayerAccessEntry> removed = MinecraftPlayerAccessManager.removeMatching(rest);
                if (removed.isEmpty()) {
                    return new CliResult(1, "[-] " + I18n.t("access.remove_none", String.join(" ", rest)), "none");
                }
                List<String> names = new ArrayList<>();
                for (PlayerAccessEntry e : removed) {
                    names.add(e.getPlayerName());
                }
                return new CliResult(0, "[+] " + I18n.t("access.removed", String.join(", ", names)), "none");
            }
            case "help":
            case "--help":
            case "-h":
                return new CliResult(0, I18n.t("access.usage"), "none");
            default:
                return new CliResult(1, I18n.t("access.usage"), "none");
        }
    }

    private static String formatAccessList() {
        Map<String, PlayerAccessEntry> entries = MinecraftPlayerAccessManager.loadAll();
        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(I18n.t("access.header",
                MinecraftPlayerAccessManager.ACCESS_CONFIG_FILE, entries.size())).append(" ===\n");
        if (entries.isEmpty()) {
            sb.append("  ").append(I18n.t("access.empty")).append('\n');
        } else {
            int idx = 1;
            for (PlayerAccessEntry e : entries.values()) {
                sb.append(String.format("  [%d] %-18s | uuid=%-36s | ip=%s%n",
                        idx++,
                        e.getPlayerName(),
                        MinecraftPlayerAccessManager.normalizeUuidDisplay(e.getUuid()),
                        MinecraftPlayerAccessManager.normalizeIpDisplay(e.getIp())));
            }
        }
        sb.append(I18n.t("access.hint"));
        return sb.toString().trim();
    }

    private static CliResult formatProotCheckOutput(ProotCheckResult r) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(I18n.t("cli.proot.check_title")).append(" ===\n");
        sb.append("  Arch / Channel    : ").append(r.getArch()).append(" | ").append(r.getConfig().getChannel())
                .append('\n');
        sb.append("  Configured Source : ").append(r.getConfig().getSource())
                .append(" (target=").append(r.getConfig().getVersion()).append(")\n");
        if (r.getConfig().hasCustomDownloadUrl()) {
            sb.append("  Custom URL        : ").append(r.getConfig().getCustomDownloadUrl()).append('\n');
        }
        sb.append("  Installed PRoot   : ").append(r.getInstalledVersion())
                .append(" (source=").append(r.getInstalledSource()).append(")\n");
        if (r.getError() != null) {
            sb.append("  Upstream Check    : [!] ").append(r.getError());
            return new CliResult(1, sb.toString(), "none");
        }
        ProotReleaseInfo latest = r.getLatestRelease();
        if (latest == null) {
            sb.append("  Latest Release    : (unavailable)");
            return new CliResult(1, sb.toString(), "none");
        }
        sb.append("  Latest Available  : ").append(latest.getVersion())
                .append(" [tag=").append(latest.getTagName())
                .append(", source=").append(latest.getSource()).append("]\n");
        if (!latest.getPublishedAt().isEmpty()) {
            sb.append("  Published At      : ").append(latest.getPublishedAt()).append('\n');
        }
        if (!latest.getDownloadUrl().isEmpty()) {
            sb.append("  Download URL      : ").append(latest.getDownloadUrl()).append('\n');
        }
        if (r.isUpdateAvailable()) {
            sb.append("  Status            : [!] ").append(I18n.t("cli.proot.update_ready", latest.getVersion()));
        } else {
            sb.append("  Status            : [+] ").append(I18n.t("cli.proot.up_to_date"));
        }
        return new CliResult(0, sb.toString(), "none");
    }

    private static String formatProotStatus() {
        ProotConfig cfg = ProotConfigManager.getConfig();
        File prootBin;
        try {
            prootBin = DistroProvisioner.resolveProotExecutable(false);
        } catch (Exception e) {
            prootBin = null;
        }
        String[] meta = DistroProvisioner.readInstalledProotMetadata(
                prootBin, MjtPaths.resolveInMjtDir("proot-version"), HardwareProber.probeHost());
        StringBuilder sb = new StringBuilder();
        sb.append("=== PRoot Config (").append(ProotConfigManager.PROOT_CONFIG_FILE).append(") ===\n");
        sb.append("  installed-binary          : ")
                .append(prootBin != null && prootBin.exists() ? prootBin.getPath() : "(missing)").append('\n');
        sb.append("  installed-version         : ").append(meta[0]).append(" (source=").append(meta[1]).append(")\n");
        ExecutionBackend activeBackend = RootlessRuntimeEngine.getActiveBackend();
        sb.append("  active-backend            : ").append(activeBackend.getDisplayName());
        if (!RootlessRuntimeEngine.getActiveBackendDetail().isEmpty()) {
            sb.append(" [").append(RootlessRuntimeEngine.getActiveBackendDetail()).append("]");
        }
        sb.append('\n');
        if (ProotOrchestrator.isPtraceBlockedOnHost()) {
            sb.append("  kernel-ptrace             : BLOCKED by host container (")
                    .append(activeBackend.getDisplayName()).append(" active)\n");
        }
        for (Map.Entry<String, String> e : ProotConfigManager.getSettingsSnapshot().entrySet()) {
            sb.append(String.format("  %-26s: %s\n", e.getKey(), e.getValue()));
        }
        if (cfg.hasCustomDownloadUrl() && !cfg.getCustomDownloadUrl().toLowerCase(Locale.ROOT).contains("github.com")) {
            sb.append("  [*] ").append(I18n.t("provision.proot.github_preferred_note"));
        }
        return sb.toString().trim();
    }

    private static String formatSettingsSection(String section) {
        StringBuilder sb = new StringBuilder();
        boolean all = "all".equals(section);
        boolean summary = "summary".equals(section);

        if (summary || all || "general".equals(section)) {
            sb.append("[general] (").append(ConfigManager.GENERAL_CONFIG_FILE).append(")\n");
            for (Map.Entry<String, String> e : ConfigManager.getGeneralSettingsSnapshot().entrySet()) {
                sb.append(String.format("  %-30s = %s\n", e.getKey(), e.getValue()));
            }
        }
        if (summary || all || "proot".equals(section)) {
            sb.append("[proot] (").append(ProotConfigManager.PROOT_CONFIG_FILE).append(")\n");
            for (Map.Entry<String, String> e : ProotConfigManager.getSettingsSnapshot().entrySet()) {
                sb.append(String.format("  %-30s = %s\n", e.getKey(), e.getValue()));
            }
        }
        boolean serviceGroup = "service".equals(section);
        if (summary || all || serviceGroup || "account".equals(section)) {
            AccountDirectoryConfig acc = ServiceConfigManager.loadAccountConfig();
            sb.append("[account] (").append(ServiceConfigManager.ACCOUNT_CONFIG_FILE).append(")\n");
            sb.append(String.format("  %-30s = %s\n", "ssh", acc.isSshEnabled()));
            sb.append(String.format("  %-30s = %s\n", "sftp", acc.isSftpEnabled()));
            sb.append(String.format("  %-30s = %s\n", "ftp", acc.isFtpEnabled()));
            if (acc.getPrimaryAccount() != null) {
                sb.append(String.format("  %-30s = %s\n", "username", acc.getPrimaryAccount().getUsername()));
                sb.append(String.format("  %-30s = %s\n", "password",
                        acc.getPrimaryAccount().getPassword().isEmpty() ? "(empty)" : "********"));
                sb.append(String.format("  %-30s = %s\n", "root-dir", acc.getPrimaryAccount().getRootDir()));
                sb.append(String.format("  %-30s = %s\n", "shell-mode", acc.getPrimaryAccount().getShellMode()));
            }
        }
        if (summary || all || serviceGroup || "sshd".equals(section)) {
            SshdDaemonConfig sshd = ServiceConfigManager.loadSshdDaemonConfig();
            sb.append("[sshd] (").append(ServiceConfigManager.SSHD_CONFIG_FILE).append(")\n");
            sb.append(String.format("  %-30s = %s\n", "Ip", sshd.getIp()));
            sb.append(String.format("  %-30s = %s\n", "Port", sshd.getPortRaw()));
            sb.append(String.format("  %-30s = %s\n", "SmartMultiplexerRoute", sshd.isSmartMultiplexerRoute()));
            sb.append(String.format("  %-30s = %s\n", "Hostname",
                    sshd.getHostnameOverride().isEmpty() ? "mjt-box" : sshd.getHostnameOverride()));
            sb.append(String.format("  %-30s = %s\n", "MaxSessions", sshd.getMaxSessionsOverride()));
            sb.append(String.format("  %-30s = %s\n", "AllowTcpForwarding", sshd.getAllowTcpForwarding()));
            sb.append(String.format("  %-30s = %s\n", "PermitOpen", sshd.getPermitOpen()));
            sb.append(String.format("  %-30s = %s\n", "GatewayPorts", sshd.getGatewayPorts()));
            sb.append(String.format("  %-30s = %s\n", "PermitTTY", sshd.isPermitTty()));
            sb.append(String.format("  %-30s = %s\n", "PermitExec", sshd.isPermitExec()));
            sb.append(String.format("  %-30s = %s\n", "PasswordAuthentication", sshd.isPasswordAuthentication()));
            sb.append(String.format("  %-30s = %s\n", "PubkeyAuthentication", sshd.isPubkeyAuthentication()));
        }
        if (summary || all || serviceGroup || "sftp".equals(section)) {
            SftpDaemonConfig sftpCfg = ServiceConfigManager.loadSftpDaemonConfig();
            sb.append("[sftp] (").append(ServiceConfigManager.SFTP_CONFIG_FILE).append(")\n");
            sb.append(String.format("  %-30s = %s\n", "Ip", sftpCfg.getIp()));
            sb.append(String.format("  %-30s = %s\n", "Port", sftpCfg.getPortRaw()));
            sb.append(String.format("  %-30s = %s\n", "SmartMultiplexerRoute", sftpCfg.isSmartMultiplexerRoute()));
            sb.append(String.format("  %-30s = %s\n", "SftpVersion",
                    sftpCfg.getSftpVersion() > 0 ? sftpCfg.getSftpVersion() : "auto"));
            sb.append(String.format("  %-30s = %s\n", "AutoFollowLinks", sftpCfg.isAutoFollowLinks()));
            sb.append(
                    String.format("  %-30s = %s\n", "MaxOpenHandlesPerSession", sftpCfg.getMaxOpenHandlesPerSession()));
        }
        if (summary || all || serviceGroup || "ftp".equals(section)) {
            FtpDaemonConfig ftpCfg = ServiceConfigManager.loadFtpDaemonConfig();
            sb.append("[ftp] (").append(ServiceConfigManager.FTP_CONFIG_FILE).append(")\n");
            sb.append(String.format("  %-30s = %s\n", "Ip", ftpCfg.getIp()));
            sb.append(String.format("  %-30s = %s\n", "Port", ftpCfg.getPortRaw()));
            sb.append(String.format("  %-30s = %s\n", "SmartMultiplexerRoute", ftpCfg.isSmartMultiplexerRoute()));
            sb.append(String.format("  %-30s = %s\n", "PassivePorts", ftpCfg.getPassivePortsOverride()));
            sb.append(String.format("  %-30s = %s\n", "MaxLogins", ftpCfg.getMaxLogins()));
            sb.append(String.format("  %-30s = %s\n", "IdleTimeoutSec", ftpCfg.getIdleTimeoutSec()));
            sb.append(String.format("  %-30s = %s\n", "ActiveEnabled", ftpCfg.isActiveEnabled()));
        }
        if (sb.length() == 0) {
            return I18n.t("cli.setting.usage");
        }
        sb.append("\nTip: ").append(I18n.t("cli.setting.hint"));
        return sb.toString().trim();
    }

    private static String formatHelp() {
        return I18n.t("cli.help.body", DistroManager.getMjtBoxReleaseLabel(), ConfigManager.getCliPrefix());
    }

    private static String formatVersion() {
        HostProfile host = HardwareProber.probeHost();
        ProotConfig cfg = ProotConfigManager.getConfig();
        String[] meta = DistroProvisioner.readInstalledProotMetadata(
                null, MjtPaths.resolveInMjtDir("proot-version"), host);
        return "MJT Box " + DistroManager.getMjtBoxReleaseLabel() + "\n"
                + "Java        : " + System.getProperty("java.version") + "\n"
                + "Environment : " + host.describeSummary() + "\n"
                + "Language    : " + I18n.getCurrentLocale() + " (" + ConfigManager.GENERAL_CONFIG_FILE + ")\n"
                + "PRoot       : " + meta[0] + " (channel=" + cfg.getChannel() + ", source=" + cfg.getSource() + ")";
    }

    private static String formatStatus() {
        ensureConfigsReadyQuiet();
        HostProfile host = HardwareProber.probeHost();
        ProotConfig pCfg = ProotConfigManager.getConfig();
        String[] meta = DistroProvisioner.readInstalledProotMetadata(
                MjtPaths.resolveInMjtDir("proot/bin/proot"),
                MjtPaths.resolveInMjtDir("proot-version"),
                host);

        StringBuilder sb = new StringBuilder();
        sb.append("=== MJT Box (").append(DistroManager.getMjtBoxReleaseLabel()).append(") ===\n");
        sb.append("  Environment : ").append(host.describeSummary()).append('\n');
        sb.append("  Language    : ").append(I18n.getCurrentLocale())
                .append(" (").append(ConfigManager.GENERAL_CONFIG_FILE).append(")\n");
        ExecutionBackend activeBackend = RootlessRuntimeEngine.getActiveBackend();
        sb.append("  PRoot       : ").append(meta[0])
                .append(" [channel=").append(pCfg.getChannel())
                .append(", source=").append(pCfg.getSource())
                .append(", target=").append(pCfg.getVersion()).append("]")
                .append(ProotOrchestrator.isPtraceBlockedOnHost()
                        ? " [ptrace blocked -> " + activeBackend.getDisplayName() + "]"
                        : "")
                .append('\n');
        sb.append("  Backend     : ").append(activeBackend.getDisplayName())
                .append(" (configured=").append(pCfg.getExecutionBackend()).append(")\n");
        if (!ACTIVE_HOOKS.getActiveRootfs().isEmpty()) {
            sb.append("  RootFS      : ").append(ACTIVE_HOOKS.getActiveRootfs())
                    .append(" (").append(ACTIVE_HOOKS.getActiveShell()).append(")\n");
        }
        ServiceManager svc = ACTIVE_HOOKS.getServiceManager();
        if (svc != null) {
            sb.append("  Services    : ").append(String.join(" | ", svc.getStatusSummaries())).append('\n');
        } else {
            AccountDirectoryConfig acc = ServiceConfigManager.loadAccountConfig();
            sb.append("  Services    : ssh=").append(acc.isSshEnabled())
                    .append(" | sftp=").append(acc.isSftpEnabled())
                    .append(" | ftp=").append(acc.isFtpEnabled()).append('\n');
        }
        VirtualNetworkManager net = ACTIVE_HOOKS.getNetworkManager();
        if (net != null) {
            int muxPort = net.getActiveMultiplexerPort();
            sb.append("  Network     : ").append(net.isStarted()
                    ? (muxPort > 0 ? "SmartMux port " + muxPort : "Active")
                    : "Disabled");
        } else {
            NetworkConfig nc = NetworkConfig.load();
            sb.append("  Network     : ").append(nc.isEnabled()
                    ? ("SmartMux port " + nc.getSmartMultiplexerPort())
                    : "Disabled");
        }
        return sb.toString();
    }

    private static final class SettingTarget {
        final String scope;
        final String file;
        final String key;

        SettingTarget(String scope, String file, String key) {
            this.scope = scope;
            this.file = file;
            this.key = key;
        }
    }

    private static SettingTarget resolveSettingTarget(String rawKey) {
        if (rawKey == null || rawKey.trim().isEmpty()) {
            return null;
        }
        String k = rawKey.trim();
        int dot = k.indexOf('.');
        if (dot > 0 && dot < k.length() - 1) {
            String scope = k.substring(0, dot).toLowerCase(Locale.ROOT);
            String subKey = k.substring(dot + 1);
            switch (scope) {
                case "general":
                    return new SettingTarget("general", ConfigManager.GENERAL_CONFIG_FILE, subKey);
                case "proot":
                    return new SettingTarget("proot", ProotConfigManager.PROOT_CONFIG_FILE,
                            ProotConfigManager.canonicalizeKey(subKey));
                case "account":
                case "accounts":
                    return new SettingTarget("account", ServiceConfigManager.ACCOUNT_CONFIG_FILE, subKey);
                case "service":
                    return resolveUnscopedServiceKey(subKey);
                case "sshd":
                    return new SettingTarget("sshd", ServiceConfigManager.SSHD_CONFIG_FILE,
                            canonicalizeDaemonKey("sshd", subKey));
                case "sftp":
                    return new SettingTarget("sftp", ServiceConfigManager.SFTP_CONFIG_FILE,
                            canonicalizeDaemonKey("sftp", subKey));
                case "ftp":
                    return new SettingTarget("ftp", ServiceConfigManager.FTP_CONFIG_FILE,
                            canonicalizeDaemonKey("ftp", subKey));
                default:
                    // Could be user.<name>.<field> inside account.conf!
                    if ("user".equals(scope)) {
                        return new SettingTarget("account", ServiceConfigManager.ACCOUNT_CONFIG_FILE, k);
                    }
                    break;
            }
        }

        String lower = k.toLowerCase(Locale.ROOT);
        if ("language".equals(lower) || "lang".equals(lower)) {
            return new SettingTarget("general", ConfigManager.GENERAL_CONFIG_FILE, "language");
        }
        if ("force-architecture".equals(lower) || "cli-prefix".equals(lower)
                || "restart-confirmation".equals(lower) || "ansi-colors".equals(lower)
                || "hot-reload-interval-sec".equals(lower)) {
            return new SettingTarget("general", ConfigManager.GENERAL_CONFIG_FILE, lower);
        }
        if ("proot-version".equals(lower) || "proot-channel".equals(lower) || "proot-source".equals(lower)
                || "custom-download-url".equals(lower) || "check-latest-on-startup".equals(lower)
                || "auto-update".equals(lower) || "auto-boot-os".equals(lower)
                || "debian-frontend-noninteractive".equals(lower) || "proot-seccomp".equals(lower)
                || "execution-backend".equals(lower) || "backend".equals(lower) || "rootless-backend".equals(lower)
                || "version".equals(lower) || "channel".equals(lower) || "source".equals(lower)
                || "custom-url".equals(lower)) {
            return new SettingTarget("proot", ProotConfigManager.PROOT_CONFIG_FILE,
                    ProotConfigManager.canonicalizeKey(lower));
        }
        if ("ssh".equals(lower) || "sftp".equals(lower) || "ftp".equals(lower) || "fpt".equals(lower)
                || "username".equals(lower) || "password".equals(lower) || "allow-ssh".equals(lower)
                || "allow-sftp".equals(lower) || "allow-ftp".equals(lower) || "read-only".equals(lower)
                || "root-dir".equals(lower) || "authorized-keys-file".equals(lower) || "shell-mode".equals(lower)) {
            String keyOut = "fpt".equals(lower) ? "ftp" : lower;
            return new SettingTarget("account", ServiceConfigManager.ACCOUNT_CONFIG_FILE, keyOut);
        }
        return resolveUnscopedServiceKey(k);
    }

    private static SettingTarget resolveUnscopedServiceKey(String rawKey) {
        String lower = rawKey.toLowerCase(Locale.ROOT);
        if (lower.startsWith("ssh-")) {
            return new SettingTarget("sshd", ServiceConfigManager.SSHD_CONFIG_FILE,
                    canonicalizeDaemonKey("sshd", lower.substring(4)));
        }
        if (lower.startsWith("sftp-")) {
            return new SettingTarget("sftp", ServiceConfigManager.SFTP_CONFIG_FILE,
                    canonicalizeDaemonKey("sftp", lower.substring(5)));
        }
        if (lower.startsWith("ftp-")) {
            return new SettingTarget("ftp", ServiceConfigManager.FTP_CONFIG_FILE,
                    canonicalizeDaemonKey("ftp", lower.substring(4)));
        }
        if ("hostname".equals(lower) || "prompt-symbol".equals(lower) || "ip".equals(lower)
                || "smart-multiplexer-route".equals(lower) || "max-sessions".equals(lower)) {
            return new SettingTarget("sshd", ServiceConfigManager.SSHD_CONFIG_FILE,
                    canonicalizeDaemonKey("sshd", lower));
        }
        return null;
    }

    private static String canonicalizeDaemonKey(String daemon, String subKey) {
        String norm = subKey.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
        switch (norm) {
            case "ip":
            case "bindip":
            case "host":
                return "Ip";
            case "port":
            case "listenport":
                return "Port";
            case "smartmultiplexerroute":
            case "smartplexroute":
            case "mjtboxroute":
            case "multiplexroute":
                return "SmartMultiplexerRoute";
            case "maxsessions":
                return "MaxSessions";
            case "hostname":
            case "displayhost":
                return "Hostname";
            case "promptsymbol":
                return "PromptSymbol";
            case "shellmode":
                return "ShellMode";
            case "authorizedkeysfile":
            case "authorizedkeys":
                return "AuthorizedKeysFile";
            case "rootdir":
            case "homedir":
                return "RootDir";
            case "readonly":
                return "ReadOnly";
            case "passiveports":
                return "PassivePorts";
            case "passiveexternaladdress":
            case "passiveexternalip":
                return "PassiveExternalAddress";
            case "allowanonymous":
                return "AllowAnonymous";
            default:
                return subKey;
        }
    }

    private static String readSettingValue(String fileRel, String key) {
        Properties props = new Properties();
        ConfigManager.loadFileInto(MjtPaths.resolve(fileRel), props);
        String exact = props.getProperty(key);
        if (exact != null) {
            return exact;
        }
        for (String name : props.stringPropertyNames()) {
            if (name.equalsIgnoreCase(key)) {
                return props.getProperty(name);
            }
        }
        return null;
    }

    private static void ensureConfigsReadyQuiet() {
        ConfigManager.preloadSilent();
        String savedLang = I18n.normalizeLocale(ConfigManager.get("language", ""));
        if (savedLang != null && !savedLang.equals(I18n.getCurrentLocale())) {
            I18n.setLocale(savedLang);
        }
        if (!MjtPaths.resolve(ConfigManager.GENERAL_CONFIG_FILE).isFile()) {
            ConfigManager.reloadSilent();
        } else if (!MjtPaths.resolve(ProotConfigManager.PROOT_CONFIG_FILE).isFile()) {
            ProotConfigManager.reloadSilent();
        }
        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        MinecraftPlayerAccessManager.ensureConfigFile();
        I18n.ensureLangFiles();
    }

    // =========================================================================
    // IPC Bridge & PRoot/Host Shell Command Scripts (/usr/local/bin/mjtbox)
    // =========================================================================

    public static synchronized void startIpcServer() {
        if (ipcRunning && ipcThread != null && ipcThread.isAlive()) {
            return;
        }
        File reqDir = MjtPaths.resolve(REQUESTS_DIR);
        File respDir = MjtPaths.resolve(RESPONSES_DIR);
        reqDir.mkdirs();
        respDir.mkdirs();
        writeAliveMarker(true);
        installHostBinScripts();

        ipcRunning = true;
        ipcThread = new Thread(() -> {
            while (ipcRunning) {
                try {
                    File[] reqFiles = reqDir.listFiles((dir, name) -> name.endsWith(".req"));
                    if (reqFiles != null && reqFiles.length > 0) {
                        for (File req : reqFiles) {
                            processIpcRequestFile(req, respDir);
                        }
                    }
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    break;
                } catch (Exception ignored) {
                }
            }
            writeAliveMarker(false);
        }, "MJT-CLI-IPC");
        ipcThread.setDaemon(true);
        ipcThread.start();
    }

    public static synchronized void stopIpcServer() {
        ipcRunning = false;
        if (ipcThread != null) {
            ipcThread.interrupt();
            ipcThread = null;
        }
        writeAliveMarker(false);
    }

    private static void writeAliveMarker(boolean alive) {
        File marker = MjtPaths.resolve(ALIVE_MARKER);
        try {
            if (alive) {
                if (marker.getParentFile() != null) {
                    marker.getParentFile().mkdirs();
                }
                Files.writeString(marker.toPath(), String.valueOf(ProcessHandle.current().pid()),
                        StandardCharsets.UTF_8);
            } else {
                Files.deleteIfExists(marker.toPath());
            }
        } catch (Exception ignored) {
        }
    }

    private static void processIpcRequestFile(File reqFile, File respDir) {
        String id = reqFile.getName();
        if (id.endsWith(".req")) {
            id = id.substring(0, id.length() - 4);
        }
        String origin = "pr";
        String mode = "standalone";
        List<String> args = new ArrayList<>();
        try {
            String raw = Files.readString(reqFile.toPath(), StandardCharsets.UTF_8);
            Files.deleteIfExists(reqFile.toPath());
            for (String line : raw.split("\r?\n")) {
                if (line.startsWith("ORIGIN=")) {
                    origin = line.substring("ORIGIN=".length()).trim();
                } else if (line.startsWith("MODE=")) {
                    mode = line.substring("MODE=".length()).trim();
                } else if (line.startsWith("ARG=")) {
                    args.add(line.substring("ARG=".length()));
                }
            }
        } catch (IOException ignored) {
            return;
        }

        CliResult result;
        try {
            result = executeTokensInternal(args, origin, mode, true);
        } catch (Exception e) {
            result = new CliResult(1, "[-] " + e.getMessage(), "none");
        }

        File tmpResp = new File(respDir, id + ".resp.tmp");
        File finalResp = new File(respDir, id + ".resp");
        try {
            StringBuilder payload = new StringBuilder();
            payload.append("EXIT=").append(result.getExitCode()).append('\n');
            payload.append("ACTION=").append(result.getAction()).append('\n');
            if (!result.getPrompt().isEmpty()) {
                payload.append("PROMPT=").append(result.getPrompt().replace('\n', ' ').replace('\r', ' ')).append('\n');
            }
            payload.append(result.getOutput()).append('\n');
            Files.writeString(tmpResp.toPath(), payload.toString(), StandardCharsets.UTF_8);
            Files.move(tmpResp.toPath(), finalResp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    /**
     * Installs POSIX shell entrypoint {@code mjtbox} inside {@code .mjt-box/bin/}
     * so host shell SSH sessions also resolve {@code mjtbox}.
     */
    public static void installHostBinScripts() {
        File binDir = MjtPaths.resolveInMjtDir("bin");
        installCliScriptsIntoDir(binDir, true);
    }

    /**
     * Installs {@code /usr/local/bin/mjtbox} inside a guest rootfs.
     */
    public static void installGuestCliScripts(File resolvedRootfs) {
        if (resolvedRootfs == null || !resolvedRootfs.isDirectory()) {
            return;
        }
        File binDir = new File(resolvedRootfs, "usr/local/bin");
        installCliScriptsIntoDir(binDir, false);
    }

    private static void installCliScriptsIntoDir(File binDir, boolean hostMode) {
        if (binDir == null) {
            return;
        }
        try {
            if (!binDir.exists()) {
                binDir.mkdirs();
            }
            String defaultWorkspace = hostMode
                    ? MjtPaths.getBaseDir().toPath().toAbsolutePath().normalize().toString().replace('\\', '/')
                    : "/workspace";

            String mjtboxScript = "#!/bin/sh\n"
                    + "MJT_WORKSPACE=\"${MJT_WORKSPACE:-" + defaultWorkspace + "}\"\n"
                    + "CLI_DIR=\"$MJT_WORKSPACE/" + CLI_DIR + "\"\n"
                    + "REQ_DIR=\"$CLI_DIR/requests\"\n"
                    + "RESP_DIR=\"$CLI_DIR/responses\"\n"
                    + "ALIVE_FILE=\"$CLI_DIR/daemon.alive\"\n"
                    + "if [ ! -f \"$ALIVE_FILE\" ]; then\n"
                    + "    echo \"[MJTBox-CLI] MJTBox host CLI daemon is not active.\"\n"
                    + "    exit 1\n"
                    + "fi\n"
                    + "mkdir -p \"$REQ_DIR\" \"$RESP_DIR\"\n"
                    + "if [ \"$#\" -eq 0 ]; then\n"
                    + "    set -- help\n"
                    + "fi\n"
                    + "REQ_SEQ=0\n"
                    + "EXIT_CODE=0\n"
                    + "ACTION=\"none\"\n"
                    + "PROMPT_TEXT=\"\"\n"
                    + "\n"
                    + "send_ipc() {\n"
                    + "    REQ_SEQ=$((REQ_SEQ + 1))\n"
                    + "    ID=\"cli_$$_$(date +%s 2>/dev/null || echo 0)_$REQ_SEQ\"\n"
                    + "    TMP_FILE=\"$REQ_DIR/$ID.tmp\"\n"
                    + "    REQ_FILE=\"$REQ_DIR/$ID.req\"\n"
                    + "    RESP_FILE=\"$RESP_DIR/$ID.resp\"\n"
                    + "    {\n"
                    + "        printf 'ORIGIN=%s\\n' \"${MJT_SESSION:-pr}\"\n"
                    + "        printf 'MODE=%s\\n' \"${MJT_MODE:-standalone}\"\n"
                    + "        for arg in \"$@\"; do\n"
                    + "            printf 'ARG=%s\\n' \"$arg\"\n"
                    + "        done\n"
                    + "    } > \"$TMP_FILE\"\n"
                    + "    mv \"$TMP_FILE\" \"$REQ_FILE\"\n"
                    + "    WAIT_COUNT=0\n"
                    + "    while [ ! -f \"$RESP_FILE\" ]; do\n"
                    + "        WAIT_COUNT=$((WAIT_COUNT + 1))\n"
                    + "        if [ \"$WAIT_COUNT\" -ge 6000 ]; then\n"
                    + "            rm -f \"$REQ_FILE\"\n"
                    + "            echo \"[MJTBox-CLI] Timeout waiting for host MJTBox response.\"\n"
                    + "            EXIT_CODE=1\n"
                    + "            ACTION=\"none\"\n"
                    + "            PROMPT_TEXT=\"\"\n"
                    + "            return 1\n"
                    + "        fi\n"
                    + "        sleep 0.1 2>/dev/null || usleep 100000 2>/dev/null || sleep 1\n"
                    + "    done\n"
                    + "    EXIT_CODE=0\n"
                    + "    ACTION=\"none\"\n"
                    + "    PROMPT_TEXT=\"\"\n"
                    + "    LINE_NO=0\n"
                    + "    while IFS= read -r line || [ -n \"$line\" ]; do\n"
                    + "        LINE_NO=$((LINE_NO + 1))\n"
                    + "        if [ \"$LINE_NO\" -eq 1 ]; then\n"
                    + "            case \"$line\" in EXIT=*) EXIT_CODE=${line#EXIT=}; continue ;; esac\n"
                    + "        fi\n"
                    + "        if [ \"$LINE_NO\" -eq 2 ]; then\n"
                    + "            case \"$line\" in ACTION=*) ACTION=${line#ACTION=}; continue ;; esac\n"
                    + "        fi\n"
                    + "        if [ \"$LINE_NO\" -eq 3 ]; then\n"
                    + "            case \"$line\" in PROMPT=*) PROMPT_TEXT=${line#PROMPT=}; continue ;; esac\n"
                    + "        fi\n"
                    + "        printf '%s\\n' \"$line\"\n"
                    + "    done < \"$RESP_FILE\"\n"
                    + "    rm -f \"$RESP_FILE\"\n"
                    + "    return \"$EXIT_CODE\"\n"
                    + "}\n"
                    + "\n"
                    + "send_ipc \"$@\"\n"
                    + "\n"
                    + "if [ \"$ACTION\" = \"setup-confirm-reinstall\" ] && [ -t 0 ]; then\n"
                    + "    printf '%s ' \"${PROMPT_TEXT:-Confirm reinstall? [y/N]:}\"\n"
                    + "    IFS= read -r REINSTALL_ANS || REINSTALL_ANS=\"\"\n"
                    + "    case \"$REINSTALL_ANS\" in\n"
                    + "        y|Y|yes|YES|Yes|co|Co|CO|có|Có|CÓ)\n"
                    + "            HAS_DISTRO=\"\"\n"
                    + "            for arg in \"$@\"; do\n"
                    + "                case \"$arg\" in\n"
                    + "                    setup|install|reinstall|--yes|-y|--confirmed|confirm|--select-only) ;;\n"
                    + "                    *) HAS_DISTRO=\"$arg\"; break ;;\n"
                    + "                esac\n"
                    + "            done\n"
                    + "            if [ -n \"$HAS_DISTRO\" ]; then\n"
                    + "                echo \"[*] Installing PRoot & rootfs ($HAS_DISTRO), please wait...\"\n"
                    + "                send_ipc setup --yes \"$HAS_DISTRO\"\n"
                    + "            else\n"
                    + "                send_ipc setup --select-only\n"
                    + "            fi\n"
                    + "            ;;\n"
                    + "        *)\n"
                    + "            send_ipc setup cancel\n"
                    + "            exit \"$EXIT_CODE\"\n"
                    + "            ;;\n"
                    + "    esac\n"
                    + "fi\n"
                    + "\n"
                    + "if [ \"$ACTION\" = \"setup-select-distro\" ] && [ -t 0 ]; then\n"
                    + "    printf '%s ' \"${PROMPT_TEXT:-Select OS:}\"\n"
                    + "    IFS= read -r DISTRO_CHOICE || DISTRO_CHOICE=\"\"\n"
                    + "    case \"$DISTRO_CHOICE\" in\n"
                    + "        \"\"|q|Q|0|cancel|CANCEL|exit|EXIT|n|N|no|NO)\n"
                    + "            send_ipc setup cancel\n"
                    + "            exit \"$EXIT_CODE\"\n"
                    + "            ;;\n"
                    + "        *)\n"
                    + "            echo \"[*] Installing PRoot & rootfs, please wait...\"\n"
                    + "            send_ipc setup --yes \"$DISTRO_CHOICE\"\n"
                    + "            ;;\n"
                    + "    esac\n"
                    + "fi\n"
                    + "\n"
                    + "if [ \"$ACTION\" = \"restart-console\" ] || [ \"$ACTION\" = \"stop-console\" ]; then\n"
                    + "    kill -TERM \"$PPID\" 2>/dev/null || true\n"
                    + "fi\n"
                    + "exit \"$EXIT_CODE\"\n";

            File mjtboxBin = new File(binDir, "mjtbox");
            Files.writeString(mjtboxBin.toPath(), mjtboxScript, StandardCharsets.UTF_8);
            mjtboxBin.setExecutable(true, false);

            // Custom prefix alias if user configured cli-prefix in config/general.conf
            String customPrefix = ConfigManager.getCliPrefix();
            if (!"mjtbox".equalsIgnoreCase(customPrefix)) {
                File customBin = new File(binDir, customPrefix);
                Files.writeString(customBin.toPath(), "#!/bin/sh\nexec \"$(dirname \"$0\")/mjtbox\" \"$@\"\n",
                        StandardCharsets.UTF_8);
                customBin.setExecutable(true, false);
            }
        } catch (IOException ignored) {
        }
    }

    public static List<String> tokenizeShellLine(String line) {
        List<String> out = new ArrayList<>();
        if (line == null) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaping = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (escaping) {
                cur.append(c);
                escaping = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaping = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                continue;
            }
            cur.append(c);
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private static String formatWaitHint() {
        return "";
    }

    static {
        // Keep OutputLogger quiet helper clean
        formatWaitHint();
    }
}
