package com.mjt.box.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.boot.HardwareProber.HostProfile;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.ui.OutputLogger;

public class ProotOrchestrator {

    private static final int MAX_LOG_LINES = 100;

    private volatile Process prootProcess;
    private BufferedWriter processStdin;
    private Thread shutdownHook;
    private final Deque<String> recentLogs = new ArrayDeque<>();

    /**
     * Cờ khả dụng của binary PRoot (phát hiện động từ `proot --help`).
     */
    public static final class ProotCapabilities {
        public final boolean link2symlink;
        public final boolean sysvipc;
        public final boolean killOnExit;

        public ProotCapabilities(boolean link2symlink, boolean sysvipc, boolean killOnExit) {
            this.link2symlink = link2symlink;
            this.sysvipc = sysvipc;
            this.killOnExit = killOnExit;
        }
    }

    public static final class LaunchConfig {
        public final List<String> bindPaths;
        public final boolean disableSeccomp;

        public LaunchConfig(List<String> bindPaths, boolean disableSeccomp) {
            this.bindPaths = bindPaths;
            this.disableSeccomp = disableSeccomp;
        }
    }

    public void bootEnvironment(String rootfsDir, String shellPath) throws Exception {
        bootEnvironment(rootfsDir, shellPath, true, null);
    }

    public void bootEnvironment(String rootfsDir, String shellPath, boolean interactive, Consumer<String> lineListener)
            throws Exception {
        OutputLogger.info("Đang nạp lõi Engine. Chuẩn bị đoạt quyền I/O...");

        HostProfile profile = HardwareProber.probeHost();
        File baseDir = MjtPaths.getBaseDir();
        File prootExe = DistroProvisioner.resolveProotExecutable(true);
        if (!prootExe.exists()) {
            throw new IOException("Không tìm thấy binary PRoot tại: " + prootExe.getAbsolutePath());
        }
        if (!prootExe.canExecute()) {
            prootExe.setExecutable(true, false);
        }

        boolean isTermuxNativeProot = profile.isTermux() && isTermuxNativeBinary(prootExe, profile);
        File prootTmpDir = DistroProvisioner.resolveProotTmpDir();
        File resolvedRootfs = MjtPaths.resolve(rootfsDir);
        File l2sDir = prepareGuestDirectories(resolvedRootfs);
        applyDistroRuntimePatches(rootfsDir, resolvedRootfs);

        ProotCapabilities caps = parseCapabilitiesFromHelp(queryProotHelp(prootExe));
        boolean useLink2Symlink = caps.link2symlink && profile.isAndroid();
        boolean useSysvIpc = caps.sysvipc && profile.isAndroid();
        boolean useKillOnExit = caps.killOnExit;

        LaunchConfig chosen = negotiateLaunchConfig(
                prootExe, resolvedRootfs, shellPath, profile, isTermuxNativeProot,
                prootTmpDir, l2sDir, useLink2Symlink, useSysvIpc, useKillOnExit,
                ConfigManager.get("proot-seccomp", "auto"));

        List<String> command = buildProotBaseCommand(
                prootExe, resolvedRootfs, baseDir.getAbsolutePath(), chosen.bindPaths,
                useLink2Symlink, useSysvIpc, useKillOnExit);

        StartupScriptManager.clearRestartMarker();
        installRestartCommand(resolvedRootfs);
        appendShellEntryCommand(command, shellPath);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(baseDir);
        if (interactive) {
            pb.inheritIO();
        } else {
            pb.redirectErrorStream(true);
        }
        configureEnvironment(pb.environment(), profile, isTermuxNativeProot,
                rootfsDir, resolvedRootfs, prootTmpDir, useLink2Symlink ? l2sDir : null,
                chosen.disableSeccomp, interactive);

        Process started = pb.start();
        synchronized (this) {
            this.prootProcess = started;
            if (!interactive) {
                this.processStdin = new BufferedWriter(
                        new OutputStreamWriter(started.getOutputStream(), StandardCharsets.UTF_8));
            } else {
                this.processStdin = null;
            }
        }

        Thread hook = new Thread(() -> {
            Process proc = this.prootProcess;
            if (proc != null && proc.isAlive()) {
                System.out.println("\n[MJT-Engine] Tín hiệu ngắt cấp bách! Đang tiêu diệt tiến trình ngầm...");
                proc.destroyForcibly();
            }
        }, "MJT-PRoot-ShutdownHook");
        this.shutdownHook = hook;
        Runtime.getRuntime().addShutdownHook(hook);

        Thread outputPump = null;
        if (!interactive) {
            outputPump = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        appendRecentLog(line);
                        if (lineListener != null) {
                            lineListener.accept(line);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "MJT-PRoot-Output");
            outputPump.setDaemon(true);
            outputPump.start();
        }

        OutputLogger.success("Đã truy cập thành công! Bàn giao Terminal cho Kernel ảo...\n");

        started.waitFor();
        if (outputPump != null) {
            try {
                outputPump.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        synchronized (this) {
            closeStdinQuietly();
            unregisterShutdownHook();
        }

        OutputLogger.info("Phiên làm việc kết thúc. Đã đóng gói và giải phóng vùng nhớ ảo.");
    }

    public static ProotCapabilities parseCapabilitiesFromHelp(String helpText) {
        if (helpText == null || helpText.isEmpty()) {
            return new ProotCapabilities(false, false, false);
        }
        String lower = helpText.toLowerCase(Locale.ROOT);
        return new ProotCapabilities(
                lower.contains("--link2symlink") || lower.contains("-l,"),
                lower.contains("--sysvipc"),
                lower.contains("--kill-on-exit"));
    }

    /**
     * Quyết định cấu hình Seccomp ưu tiên theo từng loại môi trường và cấu hình người dùng.
     */
    public static boolean resolvePreferredDisableSeccomp(HostProfile profile, boolean isTermuxNativeProot,
                                                         String seccompConfig) {
        String cfg = seccompConfig == null ? "auto" : seccompConfig.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(cfg) || "on".equals(cfg) || "enabled".equals(cfg)) {
            return false;
        }
        if ("false".equals(cfg) || "off".equals(cfg) || "disabled".equals(cfg)) {
            return true;
        }
        // Termux PRoot bản native đã vá Android seccomp; bật seccomp trước để đạt tốc độ cao và tránh lệch syscall
        if (profile.isTermux() && isTermuxNativeProot) {
            return false;
        }
        // Container (Docker/Panel) hoặc static PRoot trên Android dễ đụng filter seccomp của kernel host
        return true;
    }

    private LaunchConfig negotiateLaunchConfig(File prootExe, File resolvedRootfs, String shellPath,
                                               HostProfile profile, boolean isTermuxNativeProot,
                                               File prootTmpDir, File l2sDir,
                                               boolean useLink2Symlink, boolean useSysvIpc, boolean useKillOnExit,
                                               String seccompConfig) throws IOException {
        boolean preferredDisableSeccomp = resolvePreferredDisableSeccomp(profile, isTermuxNativeProot, seccompConfig);
        List<String> fullBinds = collectBindMounts(profile, false);
        List<String> minimalBinds = collectBindMounts(profile, true);

        if (!profile.isLinuxKernel() || !resolvedRootfs.isDirectory()) {
            return new LaunchConfig(fullBinds, preferredDisableSeccomp);
        }

        boolean explicitSeccomp = !"auto".equalsIgnoreCase(seccompConfig == null ? "auto" : seccompConfig.trim());
        List<LaunchConfig> candidates = new ArrayList<>();
        candidates.add(new LaunchConfig(fullBinds, preferredDisableSeccomp));
        if (!explicitSeccomp) {
            candidates.add(new LaunchConfig(fullBinds, !preferredDisableSeccomp));
        }
        if (minimalBinds.size() < fullBinds.size()) {
            candidates.add(new LaunchConfig(minimalBinds, preferredDisableSeccomp));
            if (!explicitSeccomp) {
                candidates.add(new LaunchConfig(minimalBinds, !preferredDisableSeccomp));
            }
        }

        StringBuilder lastFailure = new StringBuilder();
        for (int i = 0; i < candidates.size(); i++) {
            LaunchConfig candidate = candidates.get(i);
            String probeError = runProotSmokeTest(prootExe, resolvedRootfs, shellPath, profile,
                    isTermuxNativeProot, prootTmpDir, l2sDir,
                    useLink2Symlink, useSysvIpc, useKillOnExit, candidate);
            if (probeError == null) {
                if (i > 0) {
                    OutputLogger.info("Đã tự động chọn hồ sơ PRoot tương thích (Seccomp="
                            + (!candidate.disableSeccomp ? "ON" : "OFF")
                            + ", binds=" + candidate.bindPaths.size() + ").");
                }
                return candidate;
            }
            if (lastFailure.length() == 0) {
                lastFailure.append(probeError);
            }
        }

        OutputLogger.warning("Kiểm tra khởi chạy nhanh PRoot trả về lỗi (" + lastFailure.toString().trim()
                + "). Tiếp tục chạy với cấu hình dự phòng...");
        if (profile.isBaseDirNoExec()) {
            OutputLogger.warning("Gợi ý Termux: chuyển file JAR khỏi /sdcard sang thư mục Home (~/) của Termux nếu gặp Permission denied.");
        }
        return candidates.get(0);
    }

    private String runProotSmokeTest(File prootExe, File resolvedRootfs, String shellPath,
                                     HostProfile profile, boolean isTermuxNativeProot,
                                     File prootTmpDir, File l2sDir,
                                     boolean useLink2Symlink, boolean useSysvIpc, boolean useKillOnExit,
                                     LaunchConfig config) {
        try {
            List<String> cmd = buildProotBaseCommand(
                    prootExe, resolvedRootfs, MjtPaths.getBaseDir().getAbsolutePath(),
                    config.bindPaths, useLink2Symlink, useSysvIpc, useKillOnExit);
            cmd.add(shellPath);
            cmd.add("-c");
            cmd.add("true");

            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.directory(MjtPaths.getBaseDir());
            configureEnvironment(pb.environment(), profile, isTermuxNativeProot,
                    resolvedRootfs.getName(), resolvedRootfs, prootTmpDir,
                    useLink2Symlink ? l2sDir : null, config.disableSeccomp, true);

            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (out.length() < 600) {
                        out.append(line).append(' ');
                    }
                }
            }
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "Timeout (seccomp=" + (!config.disableSeccomp) + ")";
            }
            if (p.exitValue() == 0) {
                return null;
            }
            return "exit=" + p.exitValue() + (out.length() > 0 ? " [" + out.toString().trim() + "]" : "");
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    private List<String> collectBindMounts(HostProfile profile, boolean minimalOnly) {
        List<String> binds = new ArrayList<>();
        String[] candidates = minimalOnly
                ? new String[]{"/proc", "/dev"}
                : new String[]{"/proc", "/dev", "/sys", "/dev/pts", "/dev/shm"};

        for (String b : candidates) {
            File f = new File(b);
            if (f.exists()) {
                binds.add(b + ":" + b);
            }
        }
        File resolvConf = new File("/etc/resolv.conf");
        if (resolvConf.exists() && Files.isReadable(resolvConf.toPath()) && resolvConf.length() > 0) {
            binds.add("/etc/resolv.conf:/etc/resolv.conf");
        }
        return binds;
    }

    private List<String> buildProotBaseCommand(File prootExe, File resolvedRootfs, String hostWorkspace,
                                               List<String> bindPaths,
                                               boolean useLink2Symlink, boolean useSysvIpc, boolean useKillOnExit) {
        List<String> command = new ArrayList<>();
        command.add(prootExe.getAbsolutePath());
        if (useLink2Symlink) {
            command.add("--link2symlink");
        }
        if (useSysvIpc) {
            command.add("--sysvipc");
        }
        if (useKillOnExit) {
            command.add("--kill-on-exit");
        }
        command.add("-0");
        command.add("-r");
        command.add(resolvedRootfs.getAbsolutePath());
        command.add("-w");
        command.add("/root");
        command.add("-b");
        command.add(hostWorkspace + ":/workspace");
        for (String b : bindPaths) {
            command.add("-b");
            command.add(b);
        }
        return command;
    }

    private void appendShellEntryCommand(List<String> command, String shellPath) {
        boolean hasStartupScript = StartupScriptManager.hasExecutableCommands();
        command.add(shellPath);

        String startupCmd = ConfigManager.get("startup-command", "");
        if (hasStartupScript || !startupCmd.isEmpty()) {
            StringBuilder script = new StringBuilder();
            if (hasStartupScript) {
                OutputLogger.info("Đang chạy tệp lệnh khởi động: " + StartupScriptManager.STARTUP_FILE
                        + " (" + StartupScriptManager.countExecutableLines() + " dòng lệnh)");
                script.append("[ -f /workspace/").append(StartupScriptManager.STARTUP_FILE)
                        .append(" ] && ").append(shellPath).append(" /workspace/")
                        .append(StartupScriptManager.STARTUP_FILE).append("; ");
            }
            if (!startupCmd.isEmpty()) {
                OutputLogger.info("Kích hoạt lệnh khởi động tự động (Entrypoint): " + startupCmd);
                script.append(startupCmd);
                if (hasStartupScript) {
                    script.append("; exec ").append(shellPath);
                }
            } else {
                script.append("exec ").append(shellPath);
            }
            command.add("-c");
            command.add(script.toString());
        }
    }

    private File prepareGuestDirectories(File resolvedRootfs) {
        File l2sDir = new File(resolvedRootfs, ".l2s");
        if (!resolvedRootfs.isDirectory()) {
            return l2sDir;
        }
        File guestRoot = new File(resolvedRootfs, "root");
        if (!guestRoot.exists()) {
            guestRoot.mkdirs();
        }
        File guestTmp = new File(resolvedRootfs, "tmp");
        guestTmp.mkdirs();
        guestTmp.setReadable(true, false);
        guestTmp.setWritable(true, false);
        guestTmp.setExecutable(true, false);

        File guestDevShm = new File(resolvedRootfs, "dev/shm");
        guestDevShm.mkdirs();
        guestDevShm.setReadable(true, false);
        guestDevShm.setWritable(true, false);
        guestDevShm.setExecutable(true, false);

        l2sDir.mkdirs();
        seedGuestNetworkFiles(resolvedRootfs);
        return l2sDir;
    }

    private void seedGuestNetworkFiles(File resolvedRootfs) {
        File etcDir = new File(resolvedRootfs, "etc");
        if (!etcDir.isDirectory()) {
            return;
        }
        File guestResolv = new File(etcDir, "resolv.conf");
        try {
            if (!guestResolv.exists() || guestResolv.length() == 0) {
                Files.writeString(guestResolv.toPath(),
                        "nameserver 8.8.8.8\nnameserver 1.1.1.1\n", StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
        }
        File guestHosts = new File(etcDir, "hosts");
        try {
            if (!guestHosts.exists() || guestHosts.length() == 0) {
                Files.writeString(guestHosts.toPath(),
                        "127.0.0.1 localhost\n::1 localhost\n", StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
        }
    }

    private void applyDistroRuntimePatches(String rootfsDir, File resolvedRootfs) {
        if (!resolvedRootfs.isDirectory()) {
            return;
        }
        if (rootfsDir.contains("ubuntu") || rootfsDir.contains("debian")) {
            File ucfDir = new File(resolvedRootfs, "var/lib/ucf");
            if (!ucfDir.exists()) {
                ucfDir.mkdirs();
            }
            ucfDir.setWritable(true, false);

            File aptConfDir = new File(resolvedRootfs, "etc/apt/apt.conf.d");
            if (aptConfDir.exists()) {
                try {
                    File aptOptimize = new File(aptConfDir, "99-mjt-optimize");
                    Files.writeString(aptOptimize.toPath(),
                            "APT::Install-Recommends \"false\";\nAPT::Install-Suggests \"false\";\n");
                } catch (Exception e) {
                    OutputLogger.warning("Không thể ghi cấu hình tối ưu APT.");
                }
            }
        }

        if (rootfsDir.contains("alpine")) {
            try {
                StringBuilder ldBuilder = new StringBuilder(
                        "/lib\n/usr/local/lib\n/usr/lib\n/usr/lib/jvm/default-jvm/lib/jli\n/usr/lib/jvm/default-jvm/lib\n");
                File jvmDir = new File(resolvedRootfs, "usr/lib/jvm");
                if (jvmDir.isDirectory()) {
                    File[] jvms = jvmDir.listFiles();
                    if (jvms != null) {
                        for (File jvm : jvms) {
                            if (jvm.isDirectory() && !"default-jvm".equals(jvm.getName())) {
                                String base = "/usr/lib/jvm/" + jvm.getName();
                                ldBuilder.append(base).append("/lib/jli\n")
                                        .append(base).append("/lib\n");
                            }
                            fixJvmSecurityPolicyPermissions(jvm);
                        }
                    }
                }
                File etcDir = new File(resolvedRootfs, "etc");
                if (etcDir.exists()) {
                    String[] arches = {"x86_64", "aarch64", "armhf", "armv7", "x86"};
                    String ldPaths = ldBuilder.toString();
                    for (String arch : arches) {
                        File ldPathFile = new File(etcDir, "ld-musl-" + arch + ".path");
                        Files.writeString(ldPathFile.toPath(), ldPaths);
                    }
                }
            } catch (Exception e) {
                OutputLogger.warning("Không thể áp dụng bản vá tự động cho Alpine musl dynamic loader.");
            }
        }
    }

    private void fixJvmSecurityPolicyPermissions(File jvm) {
        File policyUnlimited = new File(jvm, "conf/security/policy/unlimited");
        if (!policyUnlimited.isDirectory()) {
            return;
        }
        File confDir = new File(jvm, "conf");
        File secDir = new File(confDir, "security");
        File polDir = new File(secDir, "policy");
        for (File d : new File[]{confDir, secDir, polDir, policyUnlimited}) {
            d.setReadable(true, false);
            d.setExecutable(true, false);
        }
        File[] policyFiles = policyUnlimited.listFiles();
        if (policyFiles != null) {
            for (File pf : policyFiles) {
                pf.setReadable(true, false);
            }
        }
    }

    private void configureEnvironment(Map<String, String> env, HostProfile profile, boolean isTermuxNativeProot,
                                      String rootfsDir, File resolvedRootfs, File prootTmpDir,
                                      File l2sDir, boolean disableSeccomp, boolean interactive) {
        // Loại bỏ LD_PRELOAD (VD: libtermux-exec.so trên Termux) để không làm lỗi execve trong PRoot guest
        env.remove("LD_PRELOAD");
        if (!isTermuxNativeProot) {
            env.remove("PROOT_LOADER");
            env.remove("PROOT_LOADER_32");
        } else {
            String prefix = profile.getTermuxPrefix();
            if (prefix != null && !prefix.isEmpty() && new File(prefix, "libexec/proot/loader").isFile()) {
                env.put("PROOT_LOADER", prefix + "/libexec/proot/loader");
            }
        }

        if (prootTmpDir != null) {
            env.put("PROOT_TMP_DIR", prootTmpDir.getAbsolutePath());
        }
        if (l2sDir != null) {
            env.put("PROOT_L2S_DIR", l2sDir.getAbsolutePath());
        }

        if (disableSeccomp) {
            env.put("PROOT_NO_SECCOMP", "1");
        } else {
            env.remove("PROOT_NO_SECCOMP");
        }

        env.put("LC_ALL", "C.UTF-8");
        env.put("LANG", "C.UTF-8");
        env.put("TERM", "xterm-256color");
        env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        env.put("MJT_MODE", interactive ? "standalone" : "plugin");

        if (rootfsDir.contains("alpine")) {
            StringBuilder ldEnv = new StringBuilder(
                    "/lib:/usr/local/lib:/usr/lib:/usr/lib/jvm/default-jvm/lib/jli:/usr/lib/jvm/default-jvm/lib");
            File jvmDir = new File(resolvedRootfs, "usr/lib/jvm");
            if (jvmDir.isDirectory()) {
                File[] jvms = jvmDir.listFiles();
                if (jvms != null) {
                    for (File jvm : jvms) {
                        if (jvm.isDirectory() && !"default-jvm".equals(jvm.getName())) {
                            ldEnv.append(":/usr/lib/jvm/").append(jvm.getName()).append("/lib/jli")
                                    .append(":/usr/lib/jvm/").append(jvm.getName()).append("/lib");
                        }
                    }
                }
            }
            env.put("LD_LIBRARY_PATH", ldEnv.toString());
        }

        boolean disableInteractive = ConfigManager.getBoolean("debian-frontend-noninteractive", true);
        if (disableInteractive && (rootfsDir.contains("ubuntu") || rootfsDir.contains("debian"))) {
            env.put("DEBIAN_FRONTEND", "noninteractive");
        }
    }

    private boolean isTermuxNativeBinary(File prootExe, HostProfile profile) {
        String path = prootExe.getAbsolutePath();
        String prefix = profile.getTermuxPrefix();
        return (!prefix.isEmpty() && path.startsWith(prefix)) || path.contains("com.termux/files/usr/bin/proot");
    }

    private String queryProotHelp(File prootExe) {
        try {
            ProcessBuilder pb = new ProcessBuilder(prootExe.getAbsolutePath(), "--help")
                    .redirectErrorStream(true);
            pb.environment().remove("LD_PRELOAD");
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Gửi một dòng lệnh vào stdin của phiên PRoot đang chạy ở chế độ không tương tác.
     */
    public synchronized boolean sendInput(String command) {
        Process proc = this.prootProcess;
        if (proc == null || !proc.isAlive() || this.processStdin == null || command == null) {
            return false;
        }
        try {
            this.processStdin.write(command);
            this.processStdin.newLine();
            this.processStdin.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public boolean isAlive() {
        Process proc = this.prootProcess;
        return proc != null && proc.isAlive();
    }

    public List<String> getRecentLogs() {
        synchronized (recentLogs) {
            return new ArrayList<>(recentLogs);
        }
    }

    /**
     * Dừng tiến trình PRoot an toàn khi Plugin unload hoặc server tắt.
     */
    public synchronized void stopEnvironment() {
        closeStdinQuietly();
        Process proc = this.prootProcess;
        if (proc != null && proc.isAlive()) {
            proc.destroy();
            try {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException e) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        unregisterShutdownHook();
    }

    private void appendRecentLog(String line) {
        synchronized (recentLogs) {
            if (recentLogs.size() >= MAX_LOG_LINES) {
                recentLogs.removeFirst();
            }
            recentLogs.addLast(line);
        }
    }

    private void closeStdinQuietly() {
        if (this.processStdin != null) {
            try {
                this.processStdin.close();
            } catch (IOException ignored) {
            }
            this.processStdin = null;
        }
    }

    private void unregisterShutdownHook() {
        if (this.shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
            } catch (IllegalStateException ignored) {
            }
            this.shutdownHook = null;
        }
    }

    private void installRestartCommand(File resolvedRootfs) {
        if (resolvedRootfs == null || !resolvedRootfs.exists()) {
            return;
        }
        try {
            File binDir = new File(resolvedRootfs, "usr/local/bin");
            if (!binDir.exists()) {
                binDir.mkdirs();
            }
            File restartBin = new File(binDir, "mjt-restart");
            String script = "#!/bin/sh\n"
                    + "touch /workspace/" + StartupScriptManager.RESTART_MARKER_FILE + "\n"
                    + "if [ \"$MJT_MODE\" = \"plugin\" ]; then\n"
                    + "    echo \"[MJT-RESTART-PENDING] Da ghi nhan yeu cau khoi dong lai. Dung /mjt confirm (Co) hoac /mjt cancel (Khong).\"\n"
                    + "    exit 0\n"
                    + "fi\n"
                    + "echo \"[MJT] Da ghi nhan yeu cau khoi dong lai. Chuyen sang hop thoai xac nhan...\"\n"
                    + "kill -TERM \"$PPID\" 2>/dev/null || true\n"
                    + "exit 0\n";
            Files.writeString(restartBin.toPath(), script, StandardCharsets.UTF_8);
            restartBin.setExecutable(true, false);
        } catch (IOException ignored) {
        }
    }
}
