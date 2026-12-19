package com.mjt.box;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.mjt.box.boot.HardwareProber;
// import com.mjt.box.bridge.MjtControlBridgeServer;
import com.mjt.box.cli.MjtCliEngine;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MinecraftPlayerAccessManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.VirtualNetworkManager;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.registry.DistroManager;
import com.mjt.box.service.ServiceConfigManager;
import com.mjt.box.service.ServiceManager;
import com.mjt.box.ui.ConsoleMenu;
import com.mjt.box.ui.OutputLogger;

public class ServerMain {

    public static void main(String[] args) {
        MjtPaths.setPluginMode(false);
        MjtPaths.init(new File("."));
        ConfigManager.preloadSilent();

        String cliLang = extractCliLangArg(args);
        String resolvedLang = I18n.normalizeLocale(cliLang);
        if (resolvedLang != null) {
            I18n.setLocale(resolvedLang);
        } else {
            String saved = I18n.normalizeLocale(ConfigManager.get("language", "ask"));
            if (saved != null) {
                I18n.setLocale(saved);
                resolvedLang = saved;
            } else {
                I18n.setLocale(I18n.LANG_EN);
            }
        }

        // Standard CLI invocation: e.g. `java -jar mjt-box.jar mjtbox <subcmd>` or
        // `--help`
        int cliExit = MjtCliEngine.tryHandleStartupInvocation(args);
        if (cliExit >= 0) {
            System.exit(cliExit);
            return;
        }

        boolean askedLanguagePrompt = false;
        if (resolvedLang == null) {
            resolvedLang = ConsoleMenu.selectLanguage();
            askedLanguagePrompt = true;
        }
        I18n.setLocale(resolvedLang);
        I18n.ensureLangFiles();
        ConfigManager.loadConfig();
        if (askedLanguagePrompt || I18n.normalizeLocale(ConfigManager.get("language", "")) == null) {
            ConfigManager.updateLanguageSetting(resolvedLang);
        }

        String releaseLabel = DistroManager.getMjtBoxReleaseLabel();
        OutputLogger.banner(
                I18n.t("app.banner.title", releaseLabel),
                I18n.t("app.banner.subtitle"));

        boolean isNoGui = Arrays.asList(args).contains("nogui");
        OutputLogger.kv(I18n.t("app.mode.label"),
                I18n.t(isNoGui ? "app.mode.standalone.nogui" : "app.mode.standalone"));
        OutputLogger.kv(I18n.t("app.workdir.label"), MjtPaths.getBaseDir().getAbsolutePath());
        OutputLogger.kv(I18n.t("app.datadir.label"),
                MjtPaths.MJT_DIR + "/ | config/ | " + I18n.EXTERNAL_LANG_DIR + "/");
        OutputLogger.lightRule();

        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        MinecraftPlayerAccessManager.ensureConfigFile();
        HardwareProber.verifyHostEnvironment();
        File startupFile = StartupScriptManager.ensureStartupFile();
        OutputLogger.info(I18n.t("app.startup.file",
                startupFile.getPath(), StartupScriptManager.countExecutableLines()));

        MjtCliEngine.startIpcServer();
        // MjtControlBridgeServer.startIfEnabled("standalone");

        for (String startupCmd : extractStartupCmdArgs(args)) {
            MjtCliEngine.CliResult cmdRes = MjtCliEngine.executeLine(startupCmd, "startup-arg", "standalone");
            if (!cmdRes.getOutput().isEmpty()) {
                OutputLogger.plain(cmdRes.getOutput());
            }
            if ("stop-prompt".equals(cmdRes.getAction()) || "stop-console".equals(cmdRes.getAction())) {
                MjtCliEngine.stopIpcServer();
                return;
            }
        }

        try {
            String[] env = ensureEnvironmentProvisioned(true, null);
            String targetRootfs = env[0];
            String targetShell = env[1];

            // ==========================================
            // BUILT-IN SERVICES (SSH / SFTP / FTP) & VIRTUAL NETWORK
            // ==========================================
            ServiceManager serviceManager = new ServiceManager();
            serviceManager.start();

            NetworkConfig netConfig = NetworkConfig.load();
            VirtualNetworkManager networkManager = new VirtualNetworkManager(netConfig, serviceManager);
            networkManager.start();

            MjtCliEngine.RuntimeHooks hooks = MjtCliEngine.getRuntimeHooks();
            hooks.setServices(serviceManager, networkManager);

            printStartupSummary(serviceManager, networkManager, targetRootfs, targetShell);

            // ==========================================
            // ENGINE HANDOFF (+ RESTART CONFIRMATION)
            // ==========================================
            ProotOrchestrator engine = new ProotOrchestrator();
            AtomicBoolean skipNextRestartConfirm = new AtomicBoolean(false);
            AtomicBoolean stopRequestedByCli = new AtomicBoolean(false);
            hooks.setOrchestrator(engine, targetRootfs, targetShell);
            hooks.setCallbacks(
                    skipConfirm -> {
                        skipNextRestartConfirm.set(Boolean.TRUE.equals(skipConfirm));
                        if (engine.isAlive()) {
                            engine.stopEnvironment();
                        }
                    },
                    () -> {
                        stopRequestedByCli.set(true);
                        if (engine.isAlive()) {
                            engine.stopEnvironment();
                        }
                    });

            try {
                boolean keepRunning = true;
                while (keepRunning) {
                    engine.bootEnvironment(targetRootfs, targetShell);

                    if (stopRequestedByCli.getAndSet(false)) {
                        keepRunning = false;
                        break;
                    }

                    boolean requestedByCmd = StartupScriptManager.consumeRestartMarker();
                    if (requestedByCmd) {
                        OutputLogger.info(I18n.t("app.prerun.restart_req", StartupScriptManager.STARTUP_FILE));
                    } else {
                        OutputLogger.info(I18n.t("app.prerun.ended"));
                    }

                    boolean shouldRestart = skipNextRestartConfirm.getAndSet(false)
                            || (requestedByCmd && !ConfigManager.isRestartConfirmationEnabled())
                            || askRestartConfirmation(System.in, System.out);

                    if (shouldRestart) {
                        OutputLogger.info(I18n.t("app.prerun.reloading"));
                        ConfigManager.reloadSilent();
                        String updatedLang = I18n.normalizeLocale(ConfigManager.get("language", ""));
                        if (updatedLang != null) {
                            I18n.setLocale(updatedLang);
                        }
                        I18n.ensureLangFiles();
                        StartupScriptManager.normalizeAndRead();
                        networkManager.reloadAllNow();
                    } else {
                        keepRunning = false;
                    }
                }
            } finally {
                networkManager.stop();
                serviceManager.stop();
                // MjtControlBridgeServer.stop();
                MjtCliEngine.stopIpcServer();
            }

        } catch (Exception e) {
            // MjtControlBridgeServer.stop();
            MjtCliEngine.stopIpcServer();
            System.err.println("\n[MJTBox-Fatal] " + I18n.t("app.fatal", e.getMessage()));
            e.printStackTrace();
        }
    }

    private static List<String> extractStartupCmdArgs(String[] args) {
        List<String> out = new ArrayList<>();
        if (args == null)
            return out;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a == null)
                continue;
            if (a.startsWith("--cmd=") || a.startsWith("-cmd=")) {
                out.add(a.substring(a.indexOf('=') + 1));
            } else if (("--cmd".equals(a) || "-cmd".equals(a)) && i + 1 < args.length) {
                out.add(args[++i]);
            }
        }
        return out;
    }

    private static String extractCliLangArg(String[] args) {
        if (args == null)
            return null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a == null)
                continue;
            if (a.startsWith("--lang=") || a.startsWith("-lang=")) {
                return a.substring(a.indexOf('=') + 1);
            }
            if (("--lang".equals(a) || "-lang".equals(a)) && i + 1 < args.length) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static void printStartupSummary(ServiceManager serviceManager,
            VirtualNetworkManager networkManager,
            String targetRootfs, String targetShell) {
        int muxPort = networkManager.getActiveMultiplexerPort();
        boolean udpActive = networkManager.isMultiplexerUdpActive();
        String netDesc;
        if (!networkManager.isStarted()) {
            netDesc = I18n.t("app.summary.net.disabled", NetworkConfig.CONFIG_FILE);
        } else if (muxPort > 0) {
            netDesc = I18n.t("app.summary.net.mux", muxPort, udpActive ? "TCP + UDP" : "TCP");
        } else {
            netDesc = I18n.t("app.summary.net.active");
        }

        OutputLogger.section(I18n.t("app.summary.section"), I18n.t("app.summary.tag"));
        OutputLogger.kv(I18n.t("app.summary.label.mux"), netDesc);
        OutputLogger.kv(I18n.t("app.summary.label.services"), String.join(" | ", serviceManager.getStatusSummaries()));
        OutputLogger.kv(I18n.t("app.summary.label.sandbox"), targetRootfs + " (" + targetShell + ")");
        OutputLogger.kv(I18n.t("app.summary.label.startup"), I18n.t("app.summary.label.startup_val",
                StartupScriptManager.STARTUP_FILE, StartupScriptManager.countExecutableLines()));
        OutputLogger.kv(I18n.t("app.summary.label.quick"), I18n.t("app.summary.quick_val"));
        OutputLogger.heavyRule();
        OutputLogger.plain("");
    }

    /**
     * Prompts Yes/No confirmation before restarting PRoot and re-running
     * startup-commands.sh.
     * Never closes the input stream to preserve System.in.
     */
    public static boolean askRestartConfirmation(InputStream in, PrintStream out) {
        out.println("\n" + "=".repeat(OutputLogger.UI_WIDTH));
        out.println("[?] " + I18n.t("app.confirm.restart", StartupScriptManager.STARTUP_FILE));
        out.print(I18n.t("app.confirm.prompt"));
        out.flush();

        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            while (true) {
                String line = reader.readLine();
                if (line == null) {
                    return false;
                }
                String trimmed = line.trim();
                if (MjtCliEngine.isCliCommandLine(trimmed)) {
                    MjtCliEngine.CliResult res = MjtCliEngine.executeLine(trimmed, "startup-prompt", "standalone");
                    if (!res.getOutput().isEmpty()) {
                        out.println(res.getOutput());
                    }
                    if ("restart-prompt".equals(res.getAction())) {
                        return true;
                    }
                    if ("stop-prompt".equals(res.getAction())) {
                        return false;
                    }
                    out.print(I18n.t("app.confirm.prompt"));
                    out.flush();
                    continue;
                }
                if (trimmed.isEmpty() || StartupScriptManager.isNegative(trimmed)) {
                    return false;
                }
                if (StartupScriptManager.isAffirmative(trimmed)) {
                    return true;
                }
                out.print(I18n.t("app.confirm.invalid"));
                out.flush();
            }
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Đảm bảo PRoot + Rootfs đã được cài đặt và đồng bộ hóa với .mjt/profile trong
     * MjtPaths.
     * Dùng chung cho cả chế độ Standalone và chế độ Plugin (Paper).
     */
    public static String[] ensureEnvironmentProvisioned(boolean allowInteractiveMenu, String fallbackDistroId)
            throws Exception {
        return ensureEnvironmentProvisioned(allowInteractiveMenu, fallbackDistroId, false);
    }

    public static String[] ensureEnvironmentProvisioned(boolean allowInteractiveMenu, String fallbackDistroId,
            boolean forceSwitchIfDifferent)
            throws Exception {
        File profile = MjtPaths.resolveProfileFile();
        String targetRootfs = null;
        String targetShell = null;

        boolean needsProvisioning = true;

        if (profile.exists()) {
            String profileData = Files.readString(profile.toPath()).trim();
            String[] parts = profileData.split("\\|");
            String rawRootfs = parts[0].trim();
            targetRootfs = MjtPaths.normalizeAndMigrateRootfsPath(rawRootfs);
            targetShell = parts.length > 1 ? parts[1] : "/bin/sh";
            if (!targetRootfs.equals(rawRootfs)) {
                try {
                    Files.writeString(profile.toPath(), targetRootfs + "|" + targetShell);
                } catch (IOException ignored) {
                }
            }

            File rootfsDir = MjtPaths.resolve(targetRootfs);
            DistroProvisioner.ensureCompatibleProotIfPresent();
            File prootBinary = DistroProvisioner.resolveProotExecutable(false);

            boolean requestedOtherDistro = false;
            if (forceSwitchIfDifferent && fallbackDistroId != null && !fallbackDistroId.trim().isEmpty()) {
                try {
                    String requestedId = DistroProvisioner.getManifestById(fallbackDistroId.trim()).getId();
                    String expectedSuffix = "/" + requestedId + "-fs";
                    if (!targetRootfs.endsWith(expectedSuffix) && !(requestedId + "-fs").equals(targetRootfs)) {
                        requestedOtherDistro = true;
                    }
                } catch (Exception ignored) {
                }
            }

            if (requestedOtherDistro) {
                needsProvisioning = true;
            } else if (DistroProvisioner.isRootfsHealthy(rootfsDir, targetShell)
                    && prootBinary != null && prootBinary.exists() && prootBinary.length() > 0) {
                needsProvisioning = false;
                OutputLogger.success(I18n.t("app.profile.valid", targetRootfs));
            } else {
                OutputLogger.warning(I18n.t("app.profile.corrupt"));
                OutputLogger.info(I18n.t("app.profile.selfheal"));
                profile.delete();
            }
        }

        if (needsProvisioning) {
            OutputLogger.info(I18n.t("app.wizard.start"));

            String autoBootConfig = ConfigManager.get("auto-boot-os", "");
            String distroId;

            if (forceSwitchIfDifferent && fallbackDistroId != null && !fallbackDistroId.trim().isEmpty()) {
                distroId = fallbackDistroId.trim();
            } else if (!autoBootConfig.isEmpty()) {
                OutputLogger.info(I18n.t("app.autoboot.active", autoBootConfig));
                distroId = autoBootConfig;
            } else if (allowInteractiveMenu) {
                distroId = ConsoleMenu.showAndSelect();
            } else {
                distroId = (fallbackDistroId != null && !fallbackDistroId.isEmpty())
                        ? fallbackDistroId
                        : DistroManager.getDefaultDistroId();
                OutputLogger.warning(I18n.t("app.plugin.default_distro", distroId));
            }

            String[] provisionResult = DistroProvisioner.install(distroId);
            targetRootfs = provisionResult[0];
            targetShell = provisionResult[1];

            File parent = profile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Files.writeString(profile.toPath(), targetRootfs + "|" + targetShell);
            OutputLogger.success(I18n.t("app.profile.saved", profile.getPath()));
        }

        return new String[] { targetRootfs, targetShell };
    }
}