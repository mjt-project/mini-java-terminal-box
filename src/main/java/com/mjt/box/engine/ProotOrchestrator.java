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
    private static final String PROFILE_FILE = ".mjt-profile";
    private static volatile String cachedLaunchKey;
    private static volatile LaunchConfig cachedLaunchConfig;
    private static volatile String cachedProotExeKey;
    private static volatile ProotCapabilities cachedProotCaps;
    private static volatile String cachedPythonPtyKey;
    private static volatile boolean cachedPythonPtyAvailable;

    private static final String PYTHON3_PTY_SCRIPT =
            "import fcntl,os,pty,select,struct,sys,termios\n"
            + "def wall(fd,b):\n"
            + "    v=memoryview(b)\n"
            + "    while v:\n"
            + "        n=os.write(fd,v)\n"
            + "        v=v[n:]\n"
            + "sh=sys.argv[1]\n"
            + "cols=int(os.environ.get('COLUMNS','80') or '80')\n"
            + "rows=int(os.environ.get('LINES','24') or '24')\n"
            + "m,s=pty.openpty()\n"
            + "try:\n"
            + "    fcntl.ioctl(s,termios.TIOCSWINSZ,struct.pack('HHHH',rows,cols,0,0))\n"
            + "except Exception:\n"
            + "    pass\n"
            + "pid=os.fork()\n"
            + "if pid==0:\n"
            + "    os.close(m)\n"
            + "    os.setsid()\n"
            + "    try:\n"
            + "        fcntl.ioctl(s,termios.TIOCSCTTY,0)\n"
            + "    except Exception:\n"
            + "        pass\n"
            + "    os.dup2(s,0);os.dup2(s,1);os.dup2(s,2)\n"
            + "    if s>2: os.close(s)\n"
            + "    os.execv(sh,[sh,'-i'])\n"
            + "os.close(s)\n"
            + "open_in=True\n"
            + "while True:\n"
            + "    rl=[m]+([0] if open_in else [])\n"
            + "    try:\n"
            + "        r,_,_=select.select(rl,[],[],0.2)\n"
            + "    except InterruptedError:\n"
            + "        continue\n"
            + "    if m in r:\n"
            + "        try: d=os.read(m,4096)\n"
            + "        except OSError: d=b''\n"
            + "        if not d: break\n"
            + "        wall(1,d)\n"
            + "    if 0 in r:\n"
            + "        try: d=os.read(0,4096)\n"
            + "        except OSError: d=b''\n"
            + "        if not d:\n"
            + "            open_in=False\n"
            + "            try: os.write(m,b'\\x04')\n"
            + "            except OSError: pass\n"
            + "        else: wall(m,d)\n"
            + "    wp,st=os.waitpid(pid,os.WNOHANG)\n"
            + "    if wp==pid:\n"
            + "        while True:\n"
            + "            try:\n"
            + "                d=os.read(m,4096)\n"
            + "                if not d: break\n"
            + "                wall(1,d)\n"
            + "            except OSError: break\n"
            + "        os.close(m)\n"
            + "        sys.exit(os.waitstatus_to_exitcode(st) if hasattr(os,'waitstatus_to_exitcode') else (st>>8))\n"
            + "os.close(m)\n"
            + "_,st=os.waitpid(pid,0)\n"
            + "sys.exit(os.waitstatus_to_exitcode(st) if hasattr(os,'waitstatus_to_exitcode') else (st>>8))\n";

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

        File resolvedRootfs = MjtPaths.resolve(rootfsDir);
        String seccompCfg = ConfigManager.get("proot-seccomp", "auto");
        ProotLaunchContext ctx = prepareProotLaunchContext(prootExe, rootfsDir, resolvedRootfs, shellPath, profile, seccompCfg);

        List<String> command = buildProotBaseCommand(
                prootExe, resolvedRootfs, baseDir.getAbsolutePath(), ctx.launchConfig.bindPaths,
                ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);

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
        configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                rootfsDir, resolvedRootfs, ctx.prootTmpDir, ctx.useLink2Symlink ? ctx.l2sDir : null,
                ctx.launchConfig.disableSeccomp, interactive);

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

    private static final class ProotLaunchContext {
        final boolean isTermuxNativeProot;
        final File prootTmpDir;
        final File l2sDir;
        final boolean useLink2Symlink;
        final boolean useSysvIpc;
        final boolean useKillOnExit;
        final LaunchConfig launchConfig;

        ProotLaunchContext(boolean isTermuxNativeProot, File prootTmpDir, File l2sDir,
                           boolean useLink2Symlink, boolean useSysvIpc, boolean useKillOnExit,
                           LaunchConfig launchConfig) {
            this.isTermuxNativeProot = isTermuxNativeProot;
            this.prootTmpDir = prootTmpDir;
            this.l2sDir = l2sDir;
            this.useLink2Symlink = useLink2Symlink;
            this.useSysvIpc = useSysvIpc;
            this.useKillOnExit = useKillOnExit;
            this.launchConfig = launchConfig;
        }
    }

    private static ProotCapabilities getCachedCapabilities(File prootExe) {
        String key = prootExe.getAbsolutePath() + "|" + prootExe.length() + "|" + prootExe.lastModified();
        ProotCapabilities caps = cachedProotCaps;
        if (caps == null || !key.equals(cachedProotExeKey)) {
            caps = parseCapabilitiesFromHelp(queryProotHelp(prootExe));
            cachedProotExeKey = key;
            cachedProotCaps = caps;
        }
        return caps;
    }

    private static ProotLaunchContext prepareProotLaunchContext(File prootExe, String rootfsDir, File resolvedRootfs,
                                                                String shellPath, HostProfile profile,
                                                                String seccompConfig) throws IOException {
        boolean isTermuxNativeProot = profile.isTermux() && isTermuxNativeBinary(prootExe, profile);
        File prootTmpDir = DistroProvisioner.resolveProotTmpDir();
        File l2sDir = prepareGuestDirectories(resolvedRootfs);
        applyDistroRuntimePatches(rootfsDir, resolvedRootfs);

        ProotCapabilities caps = getCachedCapabilities(prootExe);
        boolean useLink2Symlink = caps.link2symlink && profile.isAndroid();
        boolean useSysvIpc = caps.sysvipc && profile.isAndroid();
        boolean useKillOnExit = caps.killOnExit;

        String cacheKey = resolvedRootfs.getAbsolutePath() + "|" + shellPath + "|" + seccompConfig;
        LaunchConfig chosen = cachedLaunchConfig;
        if (chosen == null || !cacheKey.equals(cachedLaunchKey)) {
            chosen = negotiateLaunchConfig(
                    prootExe, resolvedRootfs, shellPath, profile, isTermuxNativeProot,
                    prootTmpDir, l2sDir, useLink2Symlink, useSysvIpc, useKillOnExit, seccompConfig);
            cachedLaunchKey = cacheKey;
            cachedLaunchConfig = chosen;
        }
        return new ProotLaunchContext(isTermuxNativeProot, prootTmpDir, l2sDir,
                useLink2Symlink, useSysvIpc, useKillOnExit, chosen);
    }

    private static boolean hasProotPython3Pty(File prootExe, String rootfsDir, File resolvedRootfs,
                                              String shellPath, HostProfile profile, ProotLaunchContext ctx) {
        String key = resolvedRootfs.getAbsolutePath();
        if (key.equals(cachedPythonPtyKey)) {
            return cachedPythonPtyAvailable;
        }
        boolean found = false;
        try {
            List<String> probeCmd = buildProotBaseCommand(
                    prootExe, resolvedRootfs, MjtPaths.getBaseDir().getAbsolutePath(), ctx.launchConfig.bindPaths,
                    ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);
            probeCmd.add(shellPath);
            probeCmd.add("-c");
            probeCmd.add("command -v python3 >/dev/null 2>&1 && python3 -c \"import fcntl,os,pty,select,struct,termios\"");

            ProcessBuilder pb = new ProcessBuilder(probeCmd).redirectErrorStream(true);
            pb.directory(MjtPaths.getBaseDir());
            configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                    ctx.useLink2Symlink ? ctx.l2sDir : null, ctx.launchConfig.disableSeccomp, false);
            Process p = pb.start();
            if (p.waitFor(4, TimeUnit.SECONDS)) {
                found = (p.exitValue() == 0);
            } else {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {
            found = false;
        }
        cachedPythonPtyKey = key;
        cachedPythonPtyAvailable = found;
        return found;
    }

    public static final class SshProcessSpec {
        public final ProcessBuilder processBuilder;
        public final boolean realPty;

        public SshProcessSpec(ProcessBuilder processBuilder, boolean realPty) {
            this.processBuilder = processBuilder;
            this.realPty = realPty;
        }
    }

    /**
     * Trả về [rootfsDirName, shellPath] của PRoot hiện đang sẵn sàng trên host Linux, hoặc null nếu chưa cài.
     */
    public static String[] readHealthyActiveProfile() {
        HostProfile profile = HardwareProber.probeHost();
        if (!profile.isLinuxKernel()) {
            return null;
        }
        File profileMarker = MjtPaths.resolve(PROFILE_FILE);
        if (!profileMarker.isFile()) {
            return null;
        }
        try {
            String raw = Files.readString(profileMarker.toPath(), StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return null;
            }
            String[] parts = raw.split("\\|");
            String rootfsName = parts[0].trim();
            String shellPath = parts.length > 1 && !parts[1].trim().isEmpty() ? parts[1].trim() : "/bin/sh";
            File rootfsDir = MjtPaths.resolve(rootfsName);
            File prootExe = DistroProvisioner.resolveProotExecutable(false);
            if (prootExe != null && prootExe.isFile() && prootExe.length() > 0
                    && DistroProvisioner.isRootfsHealthy(rootfsDir, shellPath)) {
                return new String[]{rootfsName, shellPath};
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Tạo ProcessBuilder cho phiên SSH (interactive shell hoặc exec command),
     * ưu tiên chạy bên trong Linux PRoot nếu đã cài đặt, hoặc dự phòng sang shell của máy chủ.
     */
    public static ProcessBuilder createSshProcessBuilder(String shellMode, String execCommand,
                                                         Map<String, String> sshEnv) throws IOException {
        return createSshProcessSpec(shellMode, execCommand, sshEnv).processBuilder;
    }

    /**
     * Tạo ProcessBuilder + cờ realPty cho phiên SSH (interactive shell hoặc exec command).
     * Trên Linux PRoot:
     *   - Nếu có python3 trong guest -> mở PTY thực sự (pty.openpty + TIOCSCTTY + setsid) để chạy shell -i đầy đủ.
     *   - Nếu chưa có python3 (vd Alpine tối giản) -> tách phiên bằng setsid và chạy shell không dùng -i,
     *     tránh lỗi SIGTTIN/treo /dev/tty khi chạy qua Java pipe.
     */
    public static SshProcessSpec createSshProcessSpec(String shellMode, String execCommand,
                                                      Map<String, String> sshEnv) throws IOException {
        String mode = shellMode == null ? "auto" : shellMode.trim().toLowerCase(Locale.ROOT);
        HostProfile profile = HardwareProber.probeHost();
        File baseDir = MjtPaths.getBaseDir();
        String[] activeProfile = !"host".equals(mode) ? readHealthyActiveProfile() : null;

        if ("proot".equals(mode) && activeProfile == null) {
            throw new IOException("Chế độ shell-mode=proot nhưng môi trường PRoot Linux chưa sẵn sàng (chỉ chạy trên host Linux đã setup).");
        }

        if (activeProfile != null) {
            try {
                String rootfsDir = activeProfile[0];
                String shellPath = activeProfile[1];
                File resolvedRootfs = MjtPaths.resolve(rootfsDir);
                File prootExe = DistroProvisioner.resolveProotExecutable(false);
                if (prootExe != null && prootExe.exists()) {
                    if (!prootExe.canExecute()) {
                        prootExe.setExecutable(true, false);
                    }
                    String seccompCfg = ConfigManager.get("proot-seccomp", "auto");
                    ProotLaunchContext ctx = prepareProotLaunchContext(
                            prootExe, rootfsDir, resolvedRootfs, shellPath, profile, seccompCfg);

                    List<String> cmd = buildProotBaseCommand(
                            prootExe, resolvedRootfs, baseDir.getAbsolutePath(), ctx.launchConfig.bindPaths,
                            ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);

                    boolean useRealPty = false;
                    if (execCommand != null && !execCommand.isEmpty()) {
                        cmd.add(shellPath);
                        cmd.add("-c");
                        cmd.add(execCommand);
                    } else if (hasProotPython3Pty(prootExe, rootfsDir, resolvedRootfs, shellPath, profile, ctx)) {
                        cmd.add("python3");
                        cmd.add("-c");
                        cmd.add(PYTHON3_PTY_SCRIPT);
                        cmd.add(shellPath);
                        useRealPty = true;
                    } else {
                        String safeDetachedCmd = "if command -v setsid >/dev/null 2>&1; then exec setsid "
                                + shellPath + "; "
                                + "elif command -v busybox >/dev/null 2>&1 && busybox setsid true 2>/dev/null; then exec busybox setsid "
                                + shellPath + "; "
                                + "else exec " + shellPath + "; fi";
                        cmd.add("/bin/sh");
                        cmd.add("-c");
                        cmd.add(safeDetachedCmd);
                    }

                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.directory(baseDir);
                    configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                            rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                            ctx.useLink2Symlink ? ctx.l2sDir : null,
                            ctx.launchConfig.disableSeccomp, false);
                    pb.environment().put("HOME", "/root");
                    pb.environment().put("USER", "root");
                    applySafeSshEnv(pb.environment(), sshEnv);
                    return new SshProcessSpec(pb, useRealPty);
                }
            } catch (Exception e) {
                if ("proot".equals(mode)) {
                    throw new IOException("Không thể khởi tạo phiên PRoot SSH: " + e.getMessage(), e);
                }
            }
        }

        // Dự phòng sang shell của máy chủ tại thư mục làm việc MjtPaths
        List<String> hostCmd = new ArrayList<>();
        if (profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
            hostCmd.add("cmd.exe");
            if (execCommand != null && !execCommand.isEmpty()) {
                hostCmd.add("/c");
                hostCmd.add(execCommand);
            } else {
                hostCmd.add("/Q");
            }
            ProcessBuilder pb = new ProcessBuilder(hostCmd);
            pb.directory(baseDir);
            applySafeSshEnv(pb.environment(), sshEnv);
            return new SshProcessSpec(pb, false);
        }

        String hostShell = new File("/bin/bash").canExecute() ? "/bin/bash" : "/bin/sh";
        if (execCommand != null && !execCommand.isEmpty()) {
            hostCmd.add(hostShell);
            hostCmd.add("-c");
            hostCmd.add(execCommand);
        } else {
            hostCmd.add("/bin/sh");
            hostCmd.add("-c");
            hostCmd.add("if command -v setsid >/dev/null 2>&1; then exec setsid " + hostShell
                    + "; else exec " + hostShell + "; fi");
        }
        ProcessBuilder pb = new ProcessBuilder(hostCmd);
        pb.directory(baseDir);
        applySafeSshEnv(pb.environment(), sshEnv);
        return new SshProcessSpec(pb, false);
    }

    private static void applySafeSshEnv(Map<String, String> targetEnv, Map<String, String> sshEnv) {
        if (sshEnv == null || sshEnv.isEmpty()) {
            return;
        }
        for (String key : new String[]{"TERM", "LANG", "LC_ALL", "COLORTERM", "COLUMNS", "LINES"}) {
            String val = sshEnv.get(key);
            if (val != null && !val.trim().isEmpty()) {
                targetEnv.put(key, val.trim());
            }
        }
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

    private static LaunchConfig negotiateLaunchConfig(File prootExe, File resolvedRootfs, String shellPath,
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

    private static String runProotSmokeTest(File prootExe, File resolvedRootfs, String shellPath,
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

    private static List<String> collectBindMounts(HostProfile profile, boolean minimalOnly) {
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

    private static List<String> buildProotBaseCommand(File prootExe, File resolvedRootfs, String hostWorkspace,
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

    private static File prepareGuestDirectories(File resolvedRootfs) {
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

    private static void seedGuestNetworkFiles(File resolvedRootfs) {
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

    private static void applyDistroRuntimePatches(String rootfsDir, File resolvedRootfs) {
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

    private static void fixJvmSecurityPolicyPermissions(File jvm) {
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

    private static void configureEnvironment(Map<String, String> env, HostProfile profile, boolean isTermuxNativeProot,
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

    private static boolean isTermuxNativeBinary(File prootExe, HostProfile profile) {
        String path = prootExe.getAbsolutePath();
        String prefix = profile.getTermuxPrefix();
        return (!prefix.isEmpty() && path.startsWith(prefix)) || path.contains("com.termux/files/usr/bin/proot");
    }

    private static String queryProotHelp(File prootExe) {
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
