package com.mjt.box.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.cli.MjtCliEngine;
import com.mjt.box.i18n.I18n;
import com.mjt.box.boot.HardwareProber.HostProfile;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.RootlessRuntimeEngine.ExecutionBackend;
import com.mjt.box.engine.RootlessRuntimeEngine.PreloadSessionSpec;
import com.mjt.box.engine.RootlessRuntimeEngine.UserNsSessionSpec;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.ui.OutputLogger;

public class ProotOrchestrator {

    private static final int MAX_LOG_LINES = 100;
    private static volatile String cachedLaunchKey;
    private static volatile LaunchConfig cachedLaunchConfig;
    private static volatile String cachedProotExeKey;
    private static volatile ProotCapabilities cachedProotCaps;
    private static volatile String cachedGuestPythonPtyRootfs;
    private static volatile String cachedHostPython3Exe;
    private static volatile String cachedGuestScriptRootfs;
    private static volatile String cachedGuestScriptFmt;
    private static volatile String cachedHostScriptExe;
    private static volatile String cachedHostScriptFmt;
    private static volatile boolean ptraceBlockedOnHost;

    public static boolean isPtraceBlockedOnHost() {
        return ptraceBlockedOnHost;
    }

    public static void resetRuntimeStateForTests() {
        ptraceBlockedOnHost = false;
        cachedLaunchKey = null;
        cachedLaunchConfig = null;
        RootlessRuntimeEngine.resetRuntimeStateForTests();
    }

    private static final String PYTHON3_PTY_SCRIPT =
            "import errno,fcntl,os,pty,select,signal,struct,sys,termios\n"
            + "def wall(fd,b):\n"
            + "    v=memoryview(b)\n"
            + "    while v:\n"
            + "        try: n=os.write(fd,v)\n"
            + "        except OSError as e:\n"
            + "            if e.errno in (errno.EAGAIN,errno.EINTR): continue\n"
            + "            raise\n"
            + "        v=v[n:]\n"
            + "cmd=sys.argv[1:]\n"
            + "cols=int(os.environ.get('COLUMNS','80') or '80')\n"
            + "rows=int(os.environ.get('LINES','24') or '24')\n"
            + "m,s=pty.openpty()\n"
            + "try:\n"
            + "    fcntl.ioctl(s,termios.TIOCSWINSZ,struct.pack('HHHH',rows,cols,0,0))\n"
            + "except Exception:\n"
            + "    pass\n"
            + "try:\n"
            + "    t=termios.tcgetattr(s)\n"
            + "    t[0]|=termios.ICRNL\n"
            + "    t[1]|=termios.OPOST|termios.ONLCR\n"
            + "    t[3]|=termios.ISIG|termios.ICANON|termios.ECHO|termios.ECHOE|termios.ECHOK\n"
            + "    t[6][termios.VINTR]=b'\\x03'\n"
            + "    t[6][termios.VEOF]=b'\\x04'\n"
            + "    t[6][termios.VERASE]=b'\\x7f'\n"
            + "    termios.tcsetattr(s,termios.TCSANOW,t)\n"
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
            + "    for k in ('HOME','PATH','LD_LIBRARY_PATH','LD_PRELOAD'):\n"
            + "        v=os.environ.pop('MJT_GUEST_'+k,None)\n"
            + "        if v is not None: os.environ[k]=v\n"
            + "    if os.environ.pop('MJT_STRIP_LD_PRELOAD',None)=='1':\n"
            + "        os.environ.pop('LD_PRELOAD',None)\n"
            + "    os.dup2(s,0);os.dup2(s,1);os.dup2(s,2)\n"
            + "    if s>2: os.close(s)\n"
            + "    os.execvp(cmd[0],cmd)\n"
            + "os.close(s)\n"
            + "def _hup(sig,frm):\n"
            + "    try: os.close(m)\n"
            + "    except OSError: pass\n"
            + "    try: os.killpg(pid,signal.SIGHUP)\n"
            + "    except Exception: pass\n"
            + "    sys.exit(128+sig)\n"
            + "try:\n"
            + "    signal.signal(signal.SIGTERM,_hup)\n"
            + "    signal.signal(signal.SIGHUP,_hup)\n"
            + "except Exception:\n"
            + "    pass\n"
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
        OutputLogger.info(I18n.t("engine.booting"));

        HostProfile profile = HardwareProber.probeHost();
        File rawBaseDir = MjtPaths.getBaseDir();
        File baseDir;
        try {
            baseDir = rawBaseDir.toPath().toAbsolutePath().normalize().toFile();
        } catch (Exception ignored) {
            baseDir = rawBaseDir;
        }
        File resolvedRootfs = MjtPaths.resolve(rootfsDir);
        RootlessRuntimeEngine.prepareSelfProvidedGuestParams(resolvedRootfs, rootfsDir, baseDir);

        String configuredBackend = ProotConfigManager.getConfig().getExecutionBackend();
        if ("host".equals(configuredBackend)) {
            RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.HOST, "configured host backend");
            runHostFallbackConsole(baseDir, profile, interactive, lineListener);
            return;
        }

        boolean allowProot = "auto".equals(configuredBackend) || "proot".equals(configuredBackend);
        if (allowProot) {
            File prootExe = DistroProvisioner.resolveProotExecutable(true);
            if (!prootExe.exists()) {
                if ("proot".equals(configuredBackend)) {
                    throw new IOException(I18n.t("engine.proot_missing", prootExe.getAbsolutePath()));
                }
            } else {
                if (!prootExe.canExecute()) {
                    prootExe.setExecutable(true, false);
                }
                String seccompCfg = ConfigManager.get("proot-seccomp", "auto");
                ProotLaunchContext ctx = prepareProotLaunchContext(prootExe, rootfsDir, resolvedRootfs, shellPath, profile, seccompCfg);

                if (!ptraceBlockedOnHost) {
                    RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.PROOT, "ptrace");
                    List<String> command = buildProotBaseCommand(
                            prootExe, resolvedRootfs, baseDir.getAbsolutePath(), ctx.launchConfig.bindPaths,
                            ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);

                    StartupScriptManager.clearRestartMarker();
                    MjtCliEngine.installGuestCliScripts(resolvedRootfs);
                    MjtCliEngine.installHostBinScripts();
                    appendShellEntryCommand(command, shellPath);

                    ProcessBuilder pb = new ProcessBuilder(command);
                    pb.directory(baseDir);
                    configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                            rootfsDir, resolvedRootfs, ctx.prootTmpDir, ctx.useLink2Symlink ? ctx.l2sDir : null,
                            ctx.launchConfig.disableSeccomp, interactive);
                    pb.environment().put("MJT_EXEC_BACKEND", ExecutionBackend.PROOT.getId());
                    runLifecycleProcess(pb, interactive, lineListener, I18n.t("engine.ready"), I18n.t("engine.closed"));
                    return;
                }
                if ("proot".equals(configuredBackend)) {
                    RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.HOST, "ptrace blocked; backend pinned to proot");
                    runHostFallbackConsole(baseDir, profile, interactive, lineListener);
                    return;
                }
            }
        }

        bootNonPtraceRootless(configuredBackend, rootfsDir, resolvedRootfs, shellPath, baseDir, profile,
                interactive, lineListener);
    }

    private void bootNonPtraceRootless(String configuredBackend, String rootfsDir, File resolvedRootfs,
                                       String shellPath, File baseDir, HostProfile profile,
                                       boolean interactive, Consumer<String> lineListener) throws Exception {
        StartupScriptManager.clearRestartMarker();
        MjtCliEngine.installGuestCliScripts(resolvedRootfs);
        MjtCliEngine.installHostBinScripts();

        List<String> guestShellArgs = new ArrayList<>();
        appendShellEntryCommand(guestShellArgs, shellPath);

        boolean allowUserNs = "auto".equals(configuredBackend) || "userns".equals(configuredBackend);
        if (allowUserNs) {
            UserNsSessionSpec userNs = RootlessRuntimeEngine.tryNegotiateUserNs(
                    resolvedRootfs, rootfsDir, shellPath, baseDir, profile);
            if (userNs != null) {
                RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.USERNS, userNs.toolName);
                OutputLogger.success(I18n.t("engine.rootless.userns_active", userNs.toolName));
                List<String> cmd = new ArrayList<>(userNs.prefixCommand);
                cmd.addAll(guestShellArgs);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(baseDir);
                Map<String, String> env = pb.environment();
                env.remove("LD_PRELOAD");
                env.put("HOME", "/workspace");
                env.put("TMPDIR", "/tmp");
                env.put("LC_ALL", "C.UTF-8");
                env.put("LANG", "C.UTF-8");
                env.put("TERM", "xterm-256color");
                env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
                env.put("DEBIAN_FRONTEND",
                        ConfigManager.getBoolean("debian-frontend-noninteractive", true) ? "noninteractive" : "dialog");
                env.put("MJT_MODE", interactive ? "standalone" : "plugin");
                env.put("MJT_SESSION", interactive ? "console" : "plugin");
                env.put("MJT_WORKSPACE", "/workspace");
                env.put("MJT_EXEC_BACKEND", ExecutionBackend.USERNS.getId());
                runLifecycleProcess(pb, interactive, lineListener,
                        I18n.t("engine.rootless.ready", "UserNS/" + userNs.toolName),
                        I18n.t("engine.closed"));
                return;
            }
        }

        boolean allowPreload = "auto".equals(configuredBackend) || "rootless".equals(configuredBackend);
        if (allowPreload) {
            PreloadSessionSpec preload = RootlessRuntimeEngine.tryPrepareRootlessPreload(
                    resolvedRootfs, rootfsDir, shellPath, baseDir, profile, false);
            if (preload != null) {
                RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.ROOTLESS_PRELOAD, "fakechroot+fakeroot-tcp");
                OutputLogger.success(I18n.t("engine.rootless.preload_active"));
                List<String> cmd = preload.buildCommand(guestShellArgs);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(baseDir);
                preload.applyEnvironment(pb.environment(), false,
                        "/workspace", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
                pb.environment().put("TERM", "xterm-256color");
                pb.environment().put("MJT_MODE", interactive ? "standalone" : "plugin");
                pb.environment().put("MJT_SESSION", interactive ? "console" : "plugin");
                runLifecycleProcess(pb, interactive, lineListener,
                        I18n.t("engine.rootless.ready", "LD_PRELOAD fakechroot+fakeroot-tcp"),
                        I18n.t("engine.closed"));
                return;
            }
        }

        String reason = RootlessRuntimeEngine.getLastPreloadFailureReason();
        if (reason != null && !reason.isEmpty()) {
            OutputLogger.warning(I18n.t("engine.rootless.unavailable_reason", reason));
        }
        RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.HOST,
                ptraceBlockedOnHost ? "ptrace/userns/preload unavailable" : "fallback");
        runHostFallbackConsole(baseDir, profile, interactive, lineListener);
    }

    private void runLifecycleProcess(ProcessBuilder pb, boolean interactive, Consumer<String> lineListener,
                                     String readyMessage, String closedMessage) throws Exception {
        if (interactive) {
            pb.inheritIO();
        } else {
            pb.redirectErrorStream(true);
        }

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
                System.out.println(I18n.t("engine.stopping_bg"));
                proc.destroyForcibly();
            }
            RootlessRuntimeEngine.stopManagedDaemons();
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

        OutputLogger.success(readyMessage);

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

        OutputLogger.info(closedMessage);
    }

    private void runHostFallbackConsole(File baseDir, HostProfile profile,
                                        boolean interactive, Consumer<String> lineListener) {
        if (!interactive) {
            OutputLogger.warning(I18n.t("engine.proot.host_fallback_plugin"));
            return;
        }
        OutputLogger.warning(I18n.t("engine.proot.host_fallback_ready"));
        MjtCliEngine.installHostBinScripts();
        String hostHome = baseDir.getAbsolutePath();
        String hostCliBinPath = new File(MjtPaths.getMjtDir(), "bin").getAbsolutePath();
        String hostShell = new File("/bin/bash").canExecute() ? "/bin/bash" : "/bin/sh";

        try {
            ProcessBuilder pb = new ProcessBuilder(hostShell);
            pb.directory(baseDir);
            pb.inheritIO();
            Map<String, String> env = pb.environment();
            env.put("HOME", hostHome);
            env.put("MJT_WORKSPACE", hostHome);
            env.put("MJT_MODE", "standalone");
            env.put("MJT_SESSION", "console");
            env.put("TERM", "xterm-256color");
            String existingPath = env.getOrDefault("PATH", "/usr/local/bin:/usr/bin:/bin");
            if (!existingPath.contains(hostCliBinPath)) {
                env.put("PATH", hostCliBinPath + File.pathSeparator + existingPath);
            }
            applySshPromptEnvironment(env, hostShell, true, "mjt", "mjt-host", "$");

            Process started = pb.start();
            synchronized (this) {
                this.prootProcess = started;
                this.processStdin = null;
            }
            started.waitFor();
            synchronized (this) {
                this.prootProcess = null;
            }
            OutputLogger.info(I18n.t("engine.proot.host_fallback_closed"));
        } catch (Exception e) {
            OutputLogger.error(I18n.t("app.fatal", e.getMessage()));
        }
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

    private static boolean guestBinaryExists(File resolvedRootfs, String... relPaths) {
        if (resolvedRootfs == null || !resolvedRootfs.isDirectory()) {
            return false;
        }
        Path root = resolvedRootfs.toPath();
        for (String rel : relPaths) {
            if (Files.exists(root.resolve(rel), LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        return false;
    }

    private static String findHostExecutable(HostProfile profile, String name) {
        if (profile == null || profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
            return null;
        }
        List<String> dirs = new ArrayList<>();
        if (profile.isTermux() && profile.getTermuxPrefix() != null && !profile.getTermuxPrefix().isEmpty()) {
            dirs.add(profile.getTermuxPrefix() + "/bin");
        }
        dirs.add("/opt/homebrew/bin");
        dirs.add("/usr/local/bin");
        dirs.add("/usr/bin");
        dirs.add("/bin");
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isEmpty()) {
            for (String p : pathEnv.split(File.pathSeparator)) {
                if (!p.isEmpty() && !dirs.contains(p)) {
                    dirs.add(p);
                }
            }
        }
        for (String dir : dirs) {
            File candidate = new File(dir, name);
            if (candidate.isFile() && candidate.canExecute()) {
                return candidate.getAbsolutePath();
            }
        }
        return null;
    }

    private static boolean hasProotPython3Pty(File prootExe, String rootfsDir, File resolvedRootfs,
                                              String shellPath, HostProfile profile, ProotLaunchContext ctx) {
        String key = resolvedRootfs.getAbsolutePath();
        if (key.equals(cachedGuestPythonPtyRootfs)
                && guestBinaryExists(resolvedRootfs, "usr/bin/python3", "usr/local/bin/python3", "bin/python3")) {
            return true;
        }
        if (!guestBinaryExists(resolvedRootfs, "usr/bin/python3", "usr/local/bin/python3", "bin/python3")) {
            return false;
        }
        try {
            List<String> probeCmd = buildProotBaseCommand(
                    prootExe, resolvedRootfs, MjtPaths.getBaseDir().getAbsolutePath(), ctx.launchConfig.bindPaths,
                    ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);
            probeCmd.add("python3");
            probeCmd.add("-c");
            probeCmd.add("import errno,fcntl,os,pty,select,signal,struct,sys,termios; m,s=pty.openpty(); os.close(m); os.close(s)");

            ProcessBuilder pb = new ProcessBuilder(probeCmd).redirectErrorStream(true);
            pb.directory(MjtPaths.getBaseDir());
            configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                    ctx.useLink2Symlink ? ctx.l2sDir : null, ctx.launchConfig.disableSeccomp, false);
            Process p = pb.start();
            p.getOutputStream().close();
            if (p.waitFor(4, TimeUnit.SECONDS) && p.exitValue() == 0) {
                cachedGuestPythonPtyRootfs = key;
                return true;
            }
            if (p.isAlive()) {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String resolveHostPython3Pty(HostProfile profile) {
        if (profile == null || profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
            return null;
        }
        String cached = cachedHostPython3Exe;
        if (cached != null && new File(cached).canExecute()) {
            return cached;
        }
        String candidate = findHostExecutable(profile, "python3");
        if (candidate == null) {
            return null;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(candidate, "-c",
                    "import errno,fcntl,os,pty,select,signal,struct,sys,termios; m,s=pty.openpty(); os.close(m); os.close(s)")
                    .redirectErrorStream(true);
            Process p = pb.start();
            p.getOutputStream().close();
            if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                cachedHostPython3Exe = candidate;
                return candidate;
            }
            if (p.isAlive()) {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean probeScriptSuccess(ProcessBuilder pb, String marker) {
        try {
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
            }
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (out.length() < 512) {
                        out.append(line);
                    }
                }
            }
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0 && out.toString().contains(marker);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String resolveGuestScriptFormat(File prootExe, String rootfsDir, File resolvedRootfs,
                                                   HostProfile profile, ProotLaunchContext ctx) {
        String key = resolvedRootfs.getAbsolutePath();
        if (key.equals(cachedGuestScriptRootfs) && guestBinaryExists(resolvedRootfs, "usr/bin/script", "bin/script")) {
            return cachedGuestScriptFmt;
        }
        if (!guestBinaryExists(resolvedRootfs, "usr/bin/script", "bin/script")) {
            return null;
        }
        String marker = "__MJT_PTY_OK__";
        String[][] attempts = {
            {"qefc", "script -qefc 'printf " + marker + "' /dev/null"},
            {"qc", "script -q -c 'printf " + marker + "' /dev/null"}
        };
        for (String[] attempt : attempts) {
            List<String> probeCmd = buildProotBaseCommand(
                    prootExe, resolvedRootfs, MjtPaths.getBaseDir().getAbsolutePath(), ctx.launchConfig.bindPaths,
                    ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);
            probeCmd.add("/bin/sh");
            probeCmd.add("-c");
            probeCmd.add(attempt[1]);
            ProcessBuilder pb = new ProcessBuilder(probeCmd);
            pb.directory(MjtPaths.getBaseDir());
            configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                    ctx.useLink2Symlink ? ctx.l2sDir : null, ctx.launchConfig.disableSeccomp, false);
            if (probeScriptSuccess(pb, marker)) {
                cachedGuestScriptRootfs = key;
                cachedGuestScriptFmt = attempt[0];
                return attempt[0];
            }
        }
        return null;
    }

    private static String[] resolveHostScriptSupport(HostProfile profile) {
        if (profile == null || profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
            return null;
        }
        if (cachedHostScriptExe != null && cachedHostScriptFmt != null && new File(cachedHostScriptExe).canExecute()) {
            return new String[]{cachedHostScriptExe, cachedHostScriptFmt};
        }
        String exe = findHostExecutable(profile, "script");
        if (exe == null) {
            return null;
        }
        String marker = "__MJT_PTY_OK__";
        List<String[]> candidates = new ArrayList<>();
        candidates.add(new String[]{"qefc", exe, "-qefc", "printf " + marker, "/dev/null"});
        candidates.add(new String[]{"qc", exe, "-q", "-c", "printf " + marker, "/dev/null"});
        if (profile.getEnvironment() == HardwareProber.HostEnvironment.MACOS) {
            candidates.add(new String[]{"bsd", exe, "-q", "/dev/null", "/bin/sh", "-c", "printf " + marker});
        }
        for (String[] cand : candidates) {
            List<String> args = Arrays.asList(cand).subList(1, cand.length);
            ProcessBuilder pb = new ProcessBuilder(args);
            if (probeScriptSuccess(pb, marker)) {
                cachedHostScriptExe = exe;
                cachedHostScriptFmt = cand[0];
                return new String[]{exe, cand[0]};
            }
        }
        return null;
    }

    private static String shellQuote(String s) {
        if (s == null) {
            return "''";
        }
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    private static void appendScriptPtyArgs(List<String> cmd, String scriptExe, String fmt, List<String> targetCmd) {
        cmd.add(scriptExe);
        if ("bsd".equals(fmt)) {
            cmd.add("-q");
            cmd.add("/dev/null");
            cmd.addAll(targetCmd);
            return;
        }
        if ("qefc".equals(fmt)) {
            cmd.add("-qefc");
        } else {
            cmd.add("-q");
            cmd.add("-c");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < targetCmd.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(shellQuote(targetCmd.get(i)));
        }
        cmd.add(sb.toString());
        cmd.add("/dev/null");
    }

    public static final class SshProcessSpec {
        public final ProcessBuilder processBuilder;
        public final boolean realPty;
        public final String ptyMethod;

        public SshProcessSpec(ProcessBuilder processBuilder, boolean realPty) {
            this(processBuilder, realPty, realPty ? "pty" : "pipe");
        }

        public SshProcessSpec(ProcessBuilder processBuilder, boolean realPty, String ptyMethod) {
            this.processBuilder = processBuilder;
            this.realPty = realPty;
            this.ptyMethod = ptyMethod;
        }
    }

    /**
     * Trả về [rootfsDirName, shellPath] của PRoot hiện đang sẵn sàng trên host Linux, hoặc null nếu chưa cài
     * hoặc host chặn ptrace / cấu hình không chọn PRoot.
     */
    public static String[] readHealthyActiveProfile() {
        String backend = ProotConfigManager.getConfig().getExecutionBackend();
        if (ptraceBlockedOnHost || "host".equals(backend) || "userns".equals(backend) || "rootless".equals(backend)) {
            return null;
        }
        String[] stored = readStoredHealthyRootfsProfile();
        if (stored == null) {
            return null;
        }
        try {
            File prootExe = DistroProvisioner.resolveProotExecutable(false);
            if (prootExe != null && prootExe.isFile() && prootExe.length() > 0) {
                return stored;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Trả về [rootfsDirName, shellPath] từ {@code .mjt-box/profile} nếu rootfs hợp lệ
     * (bất kể {@code ptrace} có bị chặn trên container hay không — dùng cho UserNS / Rootless LD_PRELOAD).
     */
    public static String[] readStoredHealthyRootfsProfile() {
        HostProfile profile = HardwareProber.probeHost();
        if (!profile.isLinuxKernel()) {
            return null;
        }
        File profileMarker = MjtPaths.resolveProfileFile();
        if (!profileMarker.isFile()) {
            return null;
        }
        try {
            String raw = Files.readString(profileMarker.toPath(), StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return null;
            }
            String[] parts = raw.split("\\|");
            String rawRootfs = parts[0].trim();
            String rootfsName = MjtPaths.normalizeAndMigrateRootfsPath(rawRootfs);
            String shellPath = parts.length > 1 && !parts[1].trim().isEmpty() ? parts[1].trim() : "/bin/sh";
            if (!rootfsName.equals(rawRootfs)) {
                try {
                    Files.writeString(profileMarker.toPath(), rootfsName + "|" + shellPath);
                } catch (IOException ignored) {
                }
            }
            File rootfsDir = MjtPaths.resolve(rootfsName);
            if (DistroProvisioner.isRootfsHealthy(rootfsDir, shellPath)) {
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
     */
    public static SshProcessSpec createSshProcessSpec(String shellMode, String execCommand,
                                                      Map<String, String> sshEnv) throws IOException {
        return createSshProcessSpec(shellMode, execCommand, sshEnv, execCommand == null);
    }

    public static SshProcessSpec createSshProcessSpec(String shellMode, String execCommand,
                                                      Map<String, String> sshEnv,
                                                      boolean ptyRequested) throws IOException {
        return createSshProcessSpec(shellMode, execCommand, sshEnv, ptyRequested, "mjt", "mjt-box", "auto");
    }

    /**
     * Tạo ProcessBuilder + cờ realPty cho phiên SSH (interactive shell hoặc exec command).
     * Đặt thư mục gốc nơi MJT Box khởi chạy làm HOME &amp; thư mục làm việc mặc định,
     * đồng thời cấu hình dấu nhắc theo mẫu {@code <user>@<host>:<cwd>$ } (hoặc {@code >}).
     */
    public static SshProcessSpec createSshProcessSpec(String shellMode, String execCommand,
                                                      Map<String, String> sshEnv,
                                                      boolean ptyRequested,
                                                      String promptUser,
                                                      String promptHost,
                                                      String promptSymbol) throws IOException {
        String mode = shellMode == null ? "auto" : shellMode.trim().toLowerCase(Locale.ROOT);
        HostProfile profile = HardwareProber.probeHost();
        File rawBaseDir = MjtPaths.getBaseDir();
        File baseDir;
        try {
            baseDir = rawBaseDir.toPath().toAbsolutePath().normalize().toFile();
        } catch (Exception ignored) {
            baseDir = rawBaseDir;
        }
        String safeUser = sanitizePromptToken(promptUser, "mjt");
        String safeHost = sanitizePromptToken(promptHost, "mjt-box");
        String[] activeProfile = !"host".equals(mode) ? readHealthyActiveProfile() : null;

        if ("proot".equals(mode) && activeProfile == null) {
            throw new IOException(I18n.t("engine.ssh.proot_not_ready"));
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

                    List<String> prootBaseCmd = buildProotBaseCommand(
                            prootExe, resolvedRootfs, baseDir.getAbsolutePath(), "/workspace",
                            ctx.launchConfig.bindPaths, ctx.useLink2Symlink, ctx.useSysvIpc, ctx.useKillOnExit);
                    MjtCliEngine.installGuestCliScripts(resolvedRootfs);

                    if (execCommand != null && !execCommand.isEmpty()) {
                        prootBaseCmd.add(shellPath);
                        prootBaseCmd.add("-c");
                        prootBaseCmd.add(execCommand);
                        ProcessBuilder pb = new ProcessBuilder(prootBaseCmd);
                        pb.directory(baseDir);
                        configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                                rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                                ctx.useLink2Symlink ? ctx.l2sDir : null,
                                ctx.launchConfig.disableSeccomp, false);
                        pb.environment().put("HOME", "/workspace");
                        pb.environment().put("USER", safeUser);
                        pb.environment().put("MJT_SESSION", "ssh");
                        applySafeSshEnv(pb.environment(), sshEnv, false);
                        return new SshProcessSpec(pb, false, "exec");
                    }

                    String resolvedSym = resolvePromptSymbol(promptSymbol, shellPath, profile);

                    if (ptyRequested) {
                        if (hasProotPython3Pty(prootExe, rootfsDir, resolvedRootfs, shellPath, profile, ctx)) {
                            List<String> cmd = new ArrayList<>(prootBaseCmd);
                            cmd.add("python3");
                            cmd.add("-c");
                            cmd.add(PYTHON3_PTY_SCRIPT);
                            cmd.add(shellPath);
                            cmd.add("-i");
                            ProcessBuilder pb = new ProcessBuilder(cmd);
                            pb.directory(baseDir);
                            configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                                    ctx.useLink2Symlink ? ctx.l2sDir : null,
                                    ctx.launchConfig.disableSeccomp, false);
                            pb.environment().put("HOME", "/workspace");
                            pb.environment().put("USER", safeUser);
                            pb.environment().put("MJT_SESSION", "ssh");
                            applySshPromptEnvironment(pb.environment(), shellPath, false, safeUser, safeHost, resolvedSym);
                            applySafeSshEnv(pb.environment(), sshEnv, false);
                            return new SshProcessSpec(pb, true, "guest-python3");
                        }

                        String hostPy = resolveHostPython3Pty(profile);
                        if (hostPy != null) {
                            List<String> cmd = new ArrayList<>();
                            cmd.add(hostPy);
                            cmd.add("-c");
                            cmd.add(PYTHON3_PTY_SCRIPT);
                            cmd.addAll(prootBaseCmd);
                            cmd.add(shellPath);
                            cmd.add("-i");

                            Map<String, String> prootEnv = new HashMap<>();
                            configureEnvironment(prootEnv, profile, ctx.isTermuxNativeProot,
                                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                                    ctx.useLink2Symlink ? ctx.l2sDir : null,
                                    ctx.launchConfig.disableSeccomp, false);

                            ProcessBuilder pb = new ProcessBuilder(cmd);
                            pb.directory(baseDir);
                            Map<String, String> env = pb.environment();
                            String guestPath = prootEnv.remove("PATH");
                            String guestLd = prootEnv.remove("LD_LIBRARY_PATH");
                            env.putAll(prootEnv);
                            env.put("MJT_GUEST_HOME", "/workspace");
                            if (guestPath != null) {
                                env.put("MJT_GUEST_PATH", guestPath);
                            }
                            if (guestLd != null) {
                                env.put("MJT_GUEST_LD_LIBRARY_PATH", guestLd);
                            }
                            env.put("MJT_STRIP_LD_PRELOAD", "1");
                            env.put("USER", safeUser);
                            env.put("MJT_SESSION", "ssh");
                            applySshPromptEnvironment(env, shellPath, false, safeUser, safeHost, resolvedSym);
                            applySafeSshEnv(env, sshEnv, false);
                            return new SshProcessSpec(pb, true, "host-python3");
                        }

                        String guestScriptFmt = resolveGuestScriptFormat(prootExe, rootfsDir, resolvedRootfs, profile, ctx);
                        if (guestScriptFmt != null) {
                            List<String> cmd = new ArrayList<>(prootBaseCmd);
                            appendScriptPtyArgs(cmd, "script", guestScriptFmt, Arrays.asList(shellPath, "-i"));
                            ProcessBuilder pb = new ProcessBuilder(cmd);
                            pb.directory(baseDir);
                            configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                                    ctx.useLink2Symlink ? ctx.l2sDir : null,
                                    ctx.launchConfig.disableSeccomp, false);
                            pb.environment().put("HOME", "/workspace");
                            pb.environment().put("USER", safeUser);
                            pb.environment().put("MJT_SESSION", "ssh");
                            applySshPromptEnvironment(pb.environment(), shellPath, false, safeUser, safeHost, resolvedSym);
                            applySafeSshEnv(pb.environment(), sshEnv, false);
                            return new SshProcessSpec(pb, true, "guest-script");
                        }

                        String[] hostScript = resolveHostScriptSupport(profile);
                        if (hostScript != null && !"bsd".equals(hostScript[1])) {
                            Map<String, String> prootEnv = new HashMap<>();
                            configureEnvironment(prootEnv, profile, ctx.isTermuxNativeProot,
                                    rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                                    ctx.useLink2Symlink ? ctx.l2sDir : null,
                                    ctx.launchConfig.disableSeccomp, false);
                            List<String> targetProot = new ArrayList<>();
                            targetProot.add("env");
                            targetProot.add("-u");
                            targetProot.add("LD_PRELOAD");
                            targetProot.add("HOME=/workspace");
                            targetProot.add("MJT_SESSION=ssh");
                            if (prootEnv.containsKey("PATH")) {
                                targetProot.add("PATH=" + prootEnv.remove("PATH"));
                            }
                            if (prootEnv.containsKey("LD_LIBRARY_PATH")) {
                                targetProot.add("LD_LIBRARY_PATH=" + prootEnv.remove("LD_LIBRARY_PATH"));
                            }
                            targetProot.addAll(prootBaseCmd);
                            targetProot.add(shellPath);
                            targetProot.add("-i");

                            List<String> cmd = new ArrayList<>();
                            appendScriptPtyArgs(cmd, hostScript[0], hostScript[1], targetProot);

                            ProcessBuilder pb = new ProcessBuilder(cmd);
                            pb.directory(baseDir);
                            pb.environment().putAll(prootEnv);
                            pb.environment().put("USER", safeUser);
                            pb.environment().put("MJT_SESSION", "ssh");
                            applySshPromptEnvironment(pb.environment(), shellPath, false, safeUser, safeHost, resolvedSym);
                            applySafeSshEnv(pb.environment(), sshEnv, false);
                            return new SshProcessSpec(pb, true, "host-script");
                        }
                    }

                    String safeDetachedCmd = "if command -v setsid >/dev/null 2>&1; then exec setsid "
                            + shellPath + "; "
                            + "elif command -v busybox >/dev/null 2>&1 && busybox setsid true 2>/dev/null; then exec busybox setsid "
                            + shellPath + "; "
                            + "else exec " + shellPath + "; fi";
                    List<String> fallbackCmd = new ArrayList<>(prootBaseCmd);
                    fallbackCmd.add("/bin/sh");
                    fallbackCmd.add("-c");
                    fallbackCmd.add(safeDetachedCmd);

                    ProcessBuilder pb = new ProcessBuilder(fallbackCmd);
                    pb.directory(baseDir);
                    configureEnvironment(pb.environment(), profile, ctx.isTermuxNativeProot,
                            rootfsDir, resolvedRootfs, ctx.prootTmpDir,
                            ctx.useLink2Symlink ? ctx.l2sDir : null,
                            ctx.launchConfig.disableSeccomp, false);
                    pb.environment().put("HOME", "/workspace");
                    pb.environment().put("USER", safeUser);
                    pb.environment().put("MJT_SESSION", "ssh");
                    applySshPromptEnvironment(pb.environment(), shellPath, false, safeUser, safeHost, resolvedSym);
                    applySafeSshEnv(pb.environment(), sshEnv, false);
                    return new SshProcessSpec(pb, false, "pipe");
                }
            } catch (Exception e) {
                if ("proot".equals(mode)) {
                    throw new IOException(I18n.t("engine.ssh.launch_err", e.getMessage()), e);
                }
            }
        }

        // Tier 2 / Tier 3 Rootless SSH (UserNS or LD_PRELOAD fakechroot+fakeroot-tcp) when PRoot unavailable or disabled
        String configuredBackend = ProotConfigManager.getConfig().getExecutionBackend();
        if (!"host".equals(mode) && !"proot".equals(mode) && !"host".equals(configuredBackend)
                && profile.isLinuxKernel()) {
            String[] storedProfile = readStoredHealthyRootfsProfile();
            if (storedProfile != null) {
                SshProcessSpec rootlessSpec = createNonPtraceSshProcessSpec(
                        configuredBackend, storedProfile[0], storedProfile[1],
                        execCommand, sshEnv, ptyRequested, safeUser, safeHost, promptSymbol, baseDir, profile);
                if (rootlessSpec != null) {
                    return rootlessSpec;
                }
            }
        }

        // Dự phòng sang shell của máy chủ tại thư mục gốc khởi động của MJT Box (HOME)
        List<String> hostCmd = new ArrayList<>();
        if (profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
            boolean hasExec = (execCommand != null && !execCommand.isEmpty());
            hostCmd.add("cmd.exe");
            if (hasExec) {
                hostCmd.add("/c");
                hostCmd.add(execCommand);
            } else {
                hostCmd.add("/Q");
            }
            ProcessBuilder pb = new ProcessBuilder(hostCmd);
            pb.directory(baseDir);
            if (!hasExec) {
                String resolvedSym = resolvePromptSymbol(promptSymbol, "cmd.exe", profile);
                String winSym = ">".equals(resolvedSym) ? "$G" : ("$".equals(resolvedSym) ? "$$" : resolvedSym);
                pb.environment().put("PROMPT", safeUser + "@" + safeHost + ":$P" + winSym + " ");
            }
            applySafeSshEnv(pb.environment(), sshEnv, true);
            return new SshProcessSpec(pb, false, hasExec ? "exec" : "pipe");
        }

        String hostShell = new File("/bin/bash").canExecute() ? "/bin/bash" : "/bin/sh";
        String resolvedSym = resolvePromptSymbol(promptSymbol, hostShell, profile);
        String hostHome = baseDir.getAbsolutePath();
        MjtCliEngine.installHostBinScripts();
        String hostCliBinPath = new File(MjtPaths.getMjtDir(), "bin").getAbsolutePath();
        if (execCommand != null && !execCommand.isEmpty()) {
            hostCmd.add(hostShell);
            hostCmd.add("-c");
            hostCmd.add(execCommand);
            ProcessBuilder pb = new ProcessBuilder(hostCmd);
            pb.directory(baseDir);
            configureHostCliEnvironment(pb.environment(), hostHome, hostCliBinPath, false);
            pb.environment().put("HOME", hostHome);
            pb.environment().put("USER", safeUser);
            pb.environment().put("TERM", "xterm-256color");
            applySafeSshEnv(pb.environment(), sshEnv, true);
            return new SshProcessSpec(pb, false, "exec");
        }

        if (ptyRequested) {
            String hostPy = resolveHostPython3Pty(profile);
            if (hostPy != null) {
                hostCmd.add(hostPy);
                hostCmd.add("-c");
                hostCmd.add(PYTHON3_PTY_SCRIPT);
                hostCmd.add(hostShell);
                hostCmd.add("-i");
                ProcessBuilder pb = new ProcessBuilder(hostCmd);
                pb.directory(baseDir);
                configureHostCliEnvironment(pb.environment(), hostHome, hostCliBinPath, true);
                pb.environment().put("MJT_GUEST_HOME", hostHome);
                pb.environment().put("USER", safeUser);
                pb.environment().put("TERM", "xterm-256color");
                applySshPromptEnvironment(pb.environment(), hostShell, true, safeUser, safeHost, resolvedSym);
                applySafeSshEnv(pb.environment(), sshEnv, true);
                return new SshProcessSpec(pb, true, "host-python3");
            }
            String[] hostScript = resolveHostScriptSupport(profile);
            if (hostScript != null) {
                appendScriptPtyArgs(hostCmd, hostScript[0], hostScript[1], Arrays.asList(hostShell, "-i"));
                ProcessBuilder pb = new ProcessBuilder(hostCmd);
                pb.directory(baseDir);
                configureHostCliEnvironment(pb.environment(), hostHome, hostCliBinPath, false);
                pb.environment().put("HOME", hostHome);
                pb.environment().put("USER", safeUser);
                pb.environment().put("TERM", "xterm-256color");
                applySshPromptEnvironment(pb.environment(), hostShell, true, safeUser, safeHost, resolvedSym);
                applySafeSshEnv(pb.environment(), sshEnv, true);
                return new SshProcessSpec(pb, true, "host-script");
            }
        }

        hostCmd.add("/bin/sh");
        hostCmd.add("-c");
        hostCmd.add("if command -v setsid >/dev/null 2>&1; then exec setsid " + hostShell
                + "; else exec " + hostShell + "; fi");
        ProcessBuilder pb = new ProcessBuilder(hostCmd);
        pb.directory(baseDir);
        configureHostCliEnvironment(pb.environment(), hostHome, hostCliBinPath, false);
        pb.environment().put("HOME", hostHome);
        pb.environment().put("USER", safeUser);
        pb.environment().put("TERM", "xterm-256color");
        applySshPromptEnvironment(pb.environment(), hostShell, true, safeUser, safeHost, resolvedSym);
        applySafeSshEnv(pb.environment(), sshEnv, true);
        return new SshProcessSpec(pb, false, "pipe");
    }

    private static void configureHostCliEnvironment(Map<String, String> env, String hostHome,
                                                    String cliBinDir, boolean pythonPtyWrapper) {
        env.put("MJT_WORKSPACE", hostHome);
        env.put("MJT_SESSION", "ssh");
        String existingPath = env.getOrDefault("PATH", "/usr/local/bin:/usr/bin:/bin");
        String updatedPath = existingPath.contains(cliBinDir) ? existingPath : (cliBinDir + File.pathSeparator + existingPath);
        if (pythonPtyWrapper) {
            env.put("MJT_GUEST_PATH", updatedPath);
        } else {
            env.put("PATH", updatedPath);
        }
    }

    public static String sanitizePromptToken(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String cleaned = value.trim().replaceAll("[\\r\\n\\t'\"`$;\\\\]", "");
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    public static String resolvePromptSymbol(String configuredSymbol, String shellPath, HostProfile profile) {
        if (configuredSymbol != null) {
            String s = configuredSymbol.trim();
            if ("$".equals(s) || ">".equals(s) || "#".equals(s)) {
                return s;
            }
        }
        if (profile != null && profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
            return ">";
        }
        if (shellPath != null) {
            String lower = shellPath.toLowerCase(Locale.ROOT);
            if (lower.endsWith("fish") || lower.endsWith("tcsh") || lower.endsWith("csh") || lower.endsWith("zsh")) {
                return ">";
            }
        }
        return "$";
    }

    private static void applySshPromptEnvironment(Map<String, String> env, String shellPath,
                                                  boolean checkHostDash,
                                                  String safeUser, String safeHost, String sym) {
        env.remove("ENV");
        env.put("HISTFILE", "/tmp/.mjt_ssh_history");
        String lowerShell = shellPath != null ? shellPath.toLowerCase(Locale.ROOT) : "";
        if (lowerShell.endsWith("bash")) {
            String ps1 = safeUser + "@" + safeHost + ":\\w" + sym + " ";
            env.put("PS1", ps1);
            env.put("PROMPT_COMMAND", "PS1='" + ps1 + "'");
        } else if (lowerShell.endsWith("zsh")) {
            String ps1 = safeUser + "@" + safeHost + ":%~" + sym + " ";
            env.put("PROMPT", ps1);
            env.put("PS1", ps1);
        } else if (checkHostDash && isHostDashShell(shellPath)) {
            env.put("PS1", safeUser + "@" + safeHost + ":${PWD}" + sym + " ");
        } else {
            env.put("PS1", safeUser + "@" + safeHost + ":\\w" + sym + " ");
        }
    }

    private static boolean isHostDashShell(String shellPath) {
        if (shellPath == null || !shellPath.endsWith("/sh")) {
            return false;
        }
        try {
            Path resolved = Paths.get(shellPath).toRealPath();
            return resolved.getFileName().toString().toLowerCase(Locale.ROOT).contains("dash");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void applySafeSshEnv(Map<String, String> targetEnv, Map<String, String> sshEnv,
                                        boolean allowLocaleCopy) {
        if (sshEnv != null && !sshEnv.isEmpty()) {
            String[] keys = allowLocaleCopy
                    ? new String[]{"TERM", "LANG", "LC_ALL", "COLORTERM", "COLUMNS", "LINES"}
                    : new String[]{"TERM", "COLORTERM", "COLUMNS", "LINES"};
            for (String key : keys) {
                String val = sshEnv.get(key);
                if (val != null && !val.trim().isEmpty()) {
                    targetEnv.put(key, val.trim());
                }
            }
        }
        String clientTerm = sshEnv != null ? sshEnv.get("TERM") : null;
        if (clientTerm == null || clientTerm.trim().isEmpty()) {
            String term = targetEnv.get("TERM");
            if (term == null || term.trim().isEmpty()
                    || "dumb".equalsIgnoreCase(term.trim())
                    || "unknown".equalsIgnoreCase(term.trim())) {
                targetEnv.put("TERM", "xterm-256color");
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

        ptraceBlockedOnHost = false;
        StringBuilder lastFailure = new StringBuilder();
        int ptraceFailures = 0;
        for (int i = 0; i < candidates.size(); i++) {
            LaunchConfig candidate = candidates.get(i);
            String probeError = runProotSmokeTest(prootExe, resolvedRootfs, shellPath, profile,
                    isTermuxNativeProot, prootTmpDir, l2sDir,
                    useLink2Symlink, useSysvIpc, useKillOnExit, candidate);
            if (probeError == null) {
                ptraceBlockedOnHost = false;
                if (i > 0) {
                    OutputLogger.info(I18n.t("engine.seccomp.selected",
                            !candidate.disableSeccomp ? "ON" : "OFF",
                            candidate.bindPaths.size(),
                            useKillOnExit));
                }
                return candidate;
            }
            if (lastFailure.length() == 0) {
                lastFailure.append(probeError);
            }
            if (isPtraceDeniedError(probeError)) {
                ptraceFailures++;
                // After testing seccomp disabled vs enabled on full binds and both fail ptrace(TRACEME), skip redundant bind retries
                if (ptraceFailures >= (explicitSeccomp ? 1 : 2)) {
                    break;
                }
            }
        }

        // One extra sanity probe without --kill-on-exit / --link2symlink in case container blocks PR_SET_PDEATHSIG
        if (lastFailure.length() > 0 && (useKillOnExit || useLink2Symlink || useSysvIpc)) {
            LaunchConfig stripped = new LaunchConfig(minimalBinds, true);
            if (runProotSmokeTest(prootExe, resolvedRootfs, shellPath, profile,
                    isTermuxNativeProot, prootTmpDir, l2sDir,
                    false, false, false, stripped) == null) {
                ptraceBlockedOnHost = false;
                return stripped;
            }
        }

        String summaryErr = lastFailure.toString().trim();
        if (isPtraceDeniedError(summaryErr)) {
            ptraceBlockedOnHost = true;
            String kernelDiag = readKernelPtraceDiagnostics();
            OutputLogger.warning(I18n.t("engine.proot.ptrace_blocked", kernelDiag));
            return candidates.get(0);
        }

        OutputLogger.warning(I18n.t("engine.proot.probe_fail", summaryErr));
        if (profile.isBaseDirNoExec()) {
            OutputLogger.warning(I18n.t("engine.proot.termux_hint"));
        }
        return candidates.get(0);
    }

    public static boolean isPtraceDeniedError(String errorText) {
        if (errorText == null || errorText.isEmpty()) {
            return false;
        }
        String lower = errorText.toLowerCase(Locale.ROOT);
        return lower.contains("ptrace(") && lower.contains("operation not permitted");
    }

    public static String parseKernelPtraceDiagnostics(String procSelfStatus, String yamaScope) {
        List<String> tags = new ArrayList<>();
        if (procSelfStatus != null && !procSelfStatus.isEmpty()) {
            for (String line : procSelfStatus.split("\r?\n")) {
                if (line.startsWith("Seccomp:") || line.startsWith("NoNewPrivs:") || line.startsWith("CapEff:")) {
                    tags.add(line.trim().replaceFirst(":\\s*", "="));
                }
            }
        }
        if (yamaScope != null && !yamaScope.trim().isEmpty()) {
            tags.add("yama_ptrace_scope=" + yamaScope.trim());
        }
        return tags.isEmpty() ? "Seccomp/SYS_PTRACE restricted" : String.join(", ", tags);
    }

    private static String readKernelPtraceDiagnostics() {
        String status = "";
        String yama = "";
        try {
            Path sp = Paths.get("/proc/self/status");
            if (Files.isReadable(sp)) {
                status = Files.readString(sp, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }
        try {
            Path yp = Paths.get("/proc/sys/kernel/yama/ptrace_scope");
            if (Files.isReadable(yp)) {
                yama = Files.readString(yp, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }
        return parseKernelPtraceDiagnostics(status, yama);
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
        return buildProotBaseCommand(prootExe, resolvedRootfs, hostWorkspace, "/root",
                bindPaths, useLink2Symlink, useSysvIpc, useKillOnExit);
    }

    private static List<String> buildProotBaseCommand(File prootExe, File resolvedRootfs, String hostWorkspace,
                                               String workingDir, List<String> bindPaths,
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
        command.add(workingDir);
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
                OutputLogger.info(I18n.t("engine.startup.running",
                        StartupScriptManager.STARTUP_FILE, StartupScriptManager.countExecutableLines()));
                script.append("[ -f /workspace/").append(StartupScriptManager.STARTUP_FILE)
                        .append(" ] && ").append(shellPath).append(" /workspace/")
                        .append(StartupScriptManager.STARTUP_FILE).append("; ");
            }
            if (!startupCmd.isEmpty()) {
                OutputLogger.info(I18n.t("engine.startup.entrypoint", startupCmd));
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
        File guestWorkspace = new File(resolvedRootfs, "workspace");
        if (!guestWorkspace.exists()) {
            guestWorkspace.mkdirs();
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
                    OutputLogger.warning(I18n.t("engine.apt.write_warn"));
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
                OutputLogger.warning(I18n.t("engine.alpine.patch_warn"));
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
        env.put("MJT_SESSION", interactive ? "console" : "plugin");
        env.put("MJT_WORKSPACE", "/workspace");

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
        RootlessRuntimeEngine.stopManagedDaemons();
    }

    private static SshProcessSpec createNonPtraceSshProcessSpec(String configuredBackend, String rootfsDir, String shellPath,
                                                              String execCommand, Map<String, String> sshEnv,
                                                              boolean ptyRequested, String safeUser, String safeHost,
                                                              String promptSymbol, File baseDir, HostProfile profile) {
        File resolvedRootfs = MjtPaths.resolve(rootfsDir);
        if (!resolvedRootfs.isDirectory()) {
            return null;
        }
        MjtCliEngine.installGuestCliScripts(resolvedRootfs);
        MjtCliEngine.installHostBinScripts();
        String resolvedSym = resolvePromptSymbol(promptSymbol, shellPath, profile);
        String guestPath = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

        boolean allowUserNs = "auto".equals(configuredBackend) || "userns".equals(configuredBackend);
        if (allowUserNs) {
            UserNsSessionSpec userNs = RootlessRuntimeEngine.tryNegotiateUserNs(
                    resolvedRootfs, rootfsDir, shellPath, baseDir, profile);
            if (userNs != null) {
                RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.USERNS, userNs.toolName);
                List<String> target = new ArrayList<>(userNs.prefixCommand);
                boolean hasExec = (execCommand != null && !execCommand.isEmpty());
                if (hasExec) {
                    target.add(shellPath);
                    target.add("-c");
                    target.add(execCommand);
                    ProcessBuilder pb = new ProcessBuilder(target);
                    pb.directory(baseDir);
                    pb.environment().put("HOME", "/workspace");
                    pb.environment().put("USER", safeUser);
                    pb.environment().put("TMPDIR", "/tmp");
                    pb.environment().put("PATH", guestPath);
                    pb.environment().put("MJT_SESSION", "ssh");
                    pb.environment().put("MJT_EXEC_BACKEND", ExecutionBackend.USERNS.getId());
                    applySafeSshEnv(pb.environment(), sshEnv, false);
                    return new SshProcessSpec(pb, false, "userns-exec");
                }
                return wrapGuestCommandForInteractiveSsh(
                        target, shellPath, resolvedRootfs, baseDir, profile, safeUser, safeHost, resolvedSym, sshEnv,
                        ptyRequested, false, null, guestPath, ExecutionBackend.USERNS.getId(), userNs.toolName);
            }
        }

        boolean allowPreload = "auto".equals(configuredBackend) || "rootless".equals(configuredBackend);
        if (allowPreload) {
            PreloadSessionSpec preload = RootlessRuntimeEngine.tryPrepareRootlessPreload(
                    resolvedRootfs, rootfsDir, shellPath, baseDir, profile, true);
            if (preload != null) {
                RootlessRuntimeEngine.setActiveBackend(ExecutionBackend.ROOTLESS_PRELOAD, "fakechroot+fakeroot-tcp");
                boolean hasExec = (execCommand != null && !execCommand.isEmpty());
                if (hasExec) {
                    List<String> cmd = preload.buildCommand(Arrays.asList(shellPath, "-c", execCommand));
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.directory(baseDir);
                    preload.applyEnvironment(pb.environment(), false, "/workspace", guestPath);
                    pb.environment().put("USER", safeUser);
                    pb.environment().put("MJT_SESSION", "ssh");
                    applySafeSshEnv(pb.environment(), sshEnv, false);
                    return new SshProcessSpec(pb, false, "rootless-exec");
                }
                List<String> baseCmd = preload.buildCommand(Collections.emptyList());
                return wrapGuestCommandForInteractiveSsh(
                        baseCmd, shellPath, resolvedRootfs, baseDir, profile, safeUser, safeHost, resolvedSym, sshEnv,
                        ptyRequested, true, preload, guestPath, ExecutionBackend.ROOTLESS_PRELOAD.getId(), "rootless");
            }
        }

        return null;
    }

    private static SshProcessSpec wrapGuestCommandForInteractiveSsh(List<String> launcherPrefix, String shellPath,
                                                                  File resolvedRootfs, File baseDir, HostProfile profile,
                                                                  String safeUser, String safeHost, String resolvedSym,
                                                                  Map<String, String> sshEnv, boolean ptyRequested,
                                                                  boolean preloadMode, PreloadSessionSpec preload,
                                                                  String guestPath, String backendId, String labelPrefix) {
        File resolvedGuestShell = preloadMode
                ? RootlessRuntimeEngine.resolvePathInsideRootfs(resolvedRootfs, shellPath)
                : null;
        String guestShellArg = (resolvedGuestShell != null) ? resolvedGuestShell.getAbsolutePath() : shellPath;

        if (ptyRequested) {
            String hostPy = resolveHostPython3Pty(profile);
            if (hostPy != null) {
                List<String> cmd = new ArrayList<>();
                cmd.add(hostPy);
                cmd.add("-c");
                cmd.add(PYTHON3_PTY_SCRIPT);
                cmd.addAll(launcherPrefix);
                cmd.add(guestShellArg);
                cmd.add("-i");

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(baseDir);
                Map<String, String> env = pb.environment();
                if (preloadMode && preload != null) {
                    preload.applyEnvironment(env, true, "/workspace", guestPath);
                } else {
                    env.put("MJT_GUEST_HOME", "/workspace");
                    env.put("MJT_GUEST_PATH", guestPath);
                    env.put("MJT_STRIP_LD_PRELOAD", "1");
                    env.put("TMPDIR", "/tmp");
                    env.put("MJT_EXEC_BACKEND", backendId);
                }
                env.put("USER", safeUser);
                env.put("MJT_SESSION", "ssh");
                applySshPromptEnvironment(env, shellPath, false, safeUser, safeHost, resolvedSym);
                applySafeSshEnv(env, sshEnv, false);
                return new SshProcessSpec(pb, true, labelPrefix + "-python3");
            }

            String[] hostScript = resolveHostScriptSupport(profile);
            if (hostScript != null && !"bsd".equals(hostScript[1])) {
                Map<String, String> innerEnv = new LinkedHashMap<>();
                if (preloadMode && preload != null) {
                    preload.applyEnvironment(innerEnv, false, "/workspace", guestPath);
                } else {
                    innerEnv.put("HOME", "/workspace");
                    innerEnv.put("PATH", guestPath);
                    innerEnv.put("TMPDIR", "/tmp");
                    innerEnv.put("MJT_EXEC_BACKEND", backendId);
                }
                innerEnv.put("USER", safeUser);
                innerEnv.put("MJT_SESSION", "ssh");
                applySshPromptEnvironment(innerEnv, shellPath, false, safeUser, safeHost, resolvedSym);
                applySafeSshEnv(innerEnv, sshEnv, false);

                List<String> targetCmd = buildIsolatedScriptTargetCommand(
                        launcherPrefix, Arrays.asList(guestShellArg, "-i"), innerEnv, !preloadMode);

                List<String> cmd = new ArrayList<>();
                appendScriptPtyArgs(cmd, hostScript[0], hostScript[1], targetCmd);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(baseDir);
                stripGuestLoaderVars(pb.environment());
                applySafeSshEnv(pb.environment(), sshEnv, false);
                return new SshProcessSpec(pb, true, labelPrefix + "-script");
            }
        }

        List<String> pipeCmd = new ArrayList<>(launcherPrefix);
        pipeCmd.add(guestShellArg);
        ProcessBuilder pb = new ProcessBuilder(pipeCmd);
        pb.directory(baseDir);
        Map<String, String> env = pb.environment();
        if (preloadMode && preload != null) {
            preload.applyEnvironment(env, false, "/workspace", guestPath);
        } else {
            env.remove("LD_PRELOAD");
            env.put("HOME", "/workspace");
            env.put("PATH", guestPath);
            env.put("TMPDIR", "/tmp");
            env.put("MJT_EXEC_BACKEND", backendId);
        }
        env.put("USER", safeUser);
        env.put("MJT_SESSION", "ssh");
        applySshPromptEnvironment(env, shellPath, false, safeUser, safeHost, resolvedSym);
        applySafeSshEnv(env, sshEnv, false);
        return new SshProcessSpec(pb, false, labelPrefix + "-pipe");
    }

    public static List<String> buildIsolatedScriptTargetCommand(List<String> launcherPrefix,
                                                                List<String> trailingArgs,
                                                                Map<String, String> innerEnv,
                                                                boolean unsetPreloadAndLibPath) {
        List<String> targetCmd = new ArrayList<>();
        targetCmd.add("env");
        if (unsetPreloadAndLibPath) {
            targetCmd.add("-u");
            targetCmd.add("LD_PRELOAD");
            targetCmd.add("-u");
            targetCmd.add("LD_LIBRARY_PATH");
        }
        if (innerEnv != null) {
            for (Map.Entry<String, String> entry : innerEnv.entrySet()) {
                targetCmd.add(entry.getKey() + "=" + entry.getValue());
            }
        }
        if (launcherPrefix != null) {
            targetCmd.addAll(launcherPrefix);
        }
        if (trailingArgs != null) {
            targetCmd.addAll(trailingArgs);
        }
        return targetCmd;
    }

    public static void stripGuestLoaderVars(Map<String, String> hostEnv) {
        if (hostEnv == null) {
            return;
        }
        hostEnv.remove("LD_PRELOAD");
        hostEnv.remove("LD_LIBRARY_PATH");
        hostEnv.remove("FAKECHROOT_BASE");
        hostEnv.remove("FAKECHROOT_ELFLOADER");
        hostEnv.remove("FAKECHROOT_EXCLUDE_PATH");
        hostEnv.remove("FAKECHROOT_CMD_SUBST");
        hostEnv.remove("FAKEROOTKEY");
        hostEnv.remove("FAKEROOTDONTTRYCHOWN");
    }

    /**
     * Runs a one-shot command inside Host Shell Fallback (or active rootless backend) when no background
     * interactive shell process is running (used by Paper's {@code /mjtbox exec} in fallback mode).
     */
    public static int executeOneShotCommand(String shellCommand, Consumer<String> lineConsumer) {
        if (shellCommand == null || shellCommand.trim().isEmpty()) {
            return 1;
        }
        HostProfile profile = HardwareProber.probeHost();
        File baseDir = MjtPaths.getBaseDir();
        try {
            ProcessBuilder pb;
            if (profile.getEnvironment() == HardwareProber.HostEnvironment.WINDOWS) {
                pb = new ProcessBuilder("cmd.exe", "/c", shellCommand);
            } else {
                String shell = new File("/bin/bash").canExecute() ? "/bin/bash" : "/bin/sh";
                pb = new ProcessBuilder(shell, "-c", shellCommand);
            }
            pb.directory(baseDir);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (lineConsumer != null) {
                        lineConsumer.accept(line);
                    }
                }
            }
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return 124;
            }
            return p.exitValue();
        } catch (Exception e) {
            if (lineConsumer != null) {
                lineConsumer.accept("Error: " + e.getMessage());
            }
            return 1;
        }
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
}
