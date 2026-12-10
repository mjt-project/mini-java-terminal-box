package com.mjt.box.engine;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.boot.HardwareProber.HostProfile;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.i18n.I18n;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.ui.OutputLogger;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-tier rootless execution engine for containers where kernel {@code ptrace(TRACEME)}
 * is blocked ({@code Seccomp=2}, {@code CapEff=0}, {@code NoNewPrivs=1}).
 *
 * <p>Negotiates backends cleanly without touching host system / Docker settings:
 * <ol>
 *   <li>{@link ExecutionBackend#PROOT}: Standard PRoot ({@code ptrace})</li>
 *   <li>{@link ExecutionBackend#USERNS}: Kernel User Namespace ({@code bwrap} / {@code unshare -r -U -R})</li>
 *   <li>{@link ExecutionBackend#ROOTLESS_PRELOAD}: Pure user-space dynamic linker ({@code ld-linux}) +
 *       {@code LD_PRELOAD} ({@code libfakechroot.so} + {@code libfakeroot-tcp.so} + {@code faked-tcp})
 *       with self-provided UID=0, {@code /etc/resolv.conf}, {@code TMPDIR}, and {@code APT::Sandbox::User "root"}</li>
 *   <li>{@link ExecutionBackend#HOST}: Host container shell fallback</li>
 * </ol>
 */
public final class RootlessRuntimeEngine {

    public enum ExecutionBackend {
        PROOT("proot", "PRoot (ptrace)"),
        USERNS("userns", "User Namespace (unshare/bwrap)"),
        ROOTLESS_PRELOAD("rootless", "Rootless LD_PRELOAD (fakechroot + fakeroot-tcp)"),
        HOST("host", "Host Shell Fallback");

        private final String id;
        private final String displayName;

        ExecutionBackend(String id, String displayName) {
            this.id = id;
            this.displayName = displayName;
        }

        public String getId() {
            return id;
        }

        public String getDisplayName() {
            return displayName;
        }
    }

    public static final class UserNsSessionSpec {
        public final List<String> prefixCommand;
        public final String toolName;

        public UserNsSessionSpec(List<String> prefixCommand, String toolName) {
            this.prefixCommand = Collections.unmodifiableList(new ArrayList<>(prefixCommand));
            this.toolName = toolName;
        }
    }

    public static final class PreloadSessionSpec {
        public final String bundleDir;
        public final String elfLoaderPath;
        public final String targetShellHostPath;
        public final String libFakeChrootPath;
        public final String libFakeRootTcpPath;
        public final String fakedTcpPath;
        public final String fakerootKey;
        public final String rootfsBasePath;
        public final String hostBaseDirPath;
        public final String libraryPaths;
        public final String ldPreloadValue;
        public final String excludePaths;
        public final String cmdSubstValue;

        public PreloadSessionSpec(String bundleDir, String elfLoaderPath, String targetShellHostPath,
                                  String libFakeChrootPath, String libFakeRootTcpPath, String fakedTcpPath,
                                  String fakerootKey, String rootfsBasePath, String hostBaseDirPath,
                                  String libraryPaths, String ldPreloadValue,
                                  String excludePaths, String cmdSubstValue) {
            this.bundleDir = bundleDir;
            this.elfLoaderPath = elfLoaderPath;
            this.targetShellHostPath = targetShellHostPath;
            this.libFakeChrootPath = libFakeChrootPath;
            this.libFakeRootTcpPath = libFakeRootTcpPath;
            this.fakedTcpPath = fakedTcpPath;
            this.fakerootKey = fakerootKey;
            this.rootfsBasePath = rootfsBasePath;
            this.hostBaseDirPath = hostBaseDirPath;
            this.libraryPaths = libraryPaths;
            this.ldPreloadValue = ldPreloadValue;
            this.excludePaths = excludePaths;
            this.cmdSubstValue = cmdSubstValue;
        }

        public List<String> buildCommand(List<String> guestArgs) {
            List<String> cmd = new ArrayList<>();
            cmd.add(elfLoaderPath);
            cmd.add("--library-path");
            cmd.add(libraryPaths);
            if (guestArgs != null && !guestArgs.isEmpty()) {
                String first = guestArgs.get(0);
                if (first != null && first.startsWith("/")) {
                    File inside = resolvePathInsideRootfs(new File(rootfsBasePath), first);
                    cmd.add(inside != null ? inside.getAbsolutePath() : first);
                } else {
                    cmd.add(first);
                }
                for (int i = 1; i < guestArgs.size(); i++) {
                    cmd.add(guestArgs.get(i));
                }
            }
            return cmd;
        }

        public void applyEnvironment(Map<String, String> env, boolean pythonPtyWrapper,
                                     String guestHome, String guestPath) {
            env.put("FAKECHROOT_BASE", rootfsBasePath);
            env.put("FAKECHROOT_ELFLOADER", elfLoaderPath);
            env.put("FAKECHROOT_EXCLUDE_PATH", excludePaths);
            env.put("FAKECHROOT_CMD_SUBST", cmdSubstValue);
            env.put("FAKEROOTKEY", fakerootKey);
            env.put("FAKEROOTDONTTRYCHOWN", "1");
            env.put("TMPDIR", "/tmp");
            env.put("DEBIAN_FRONTEND",
                    ConfigManager.getBoolean("debian-frontend-noninteractive", true) ? "noninteractive" : "dialog");
            env.put("LC_ALL", "C.UTF-8");
            env.put("LANG", "C.UTF-8");
            env.put("MJT_EXEC_BACKEND", ExecutionBackend.ROOTLESS_PRELOAD.getId());
            env.put("MJT_WORKSPACE", "/workspace");

            if (pythonPtyWrapper) {
                env.remove("LD_PRELOAD");
                env.put("MJT_GUEST_LD_PRELOAD", ldPreloadValue);
                env.put("MJT_GUEST_LD_LIBRARY_PATH", libraryPaths);
                env.put("MJT_GUEST_HOME", guestHome);
                env.put("MJT_GUEST_PATH", guestPath);
            } else {
                env.put("LD_PRELOAD", ldPreloadValue);
                env.put("LD_LIBRARY_PATH", libraryPaths);
                env.put("HOME", guestHome);
                env.put("PATH", guestPath);
            }
        }
    }

    private static volatile ExecutionBackend activeBackend = ExecutionBackend.HOST;
    private static volatile String activeBackendDetail = "";
    private static volatile String cachedUserNsKey;
    private static volatile UserNsSessionSpec cachedUserNsSpec;
    private static volatile String cachedPreloadKey;
    private static volatile PreloadSessionSpec cachedPreloadSpec;
    private static volatile Process fakedProcess;
    private static volatile long fakedPid = -1L;
    private static volatile String activeFakedKey;
    private static volatile boolean preloadProbeAttemptedFailed = false;
    private static volatile String cachedPreloadFailureReason = "";

    private static final Pattern HREF_DEB_PATTERN = Pattern.compile("href=\"([^\"]+\\.deb)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern POOL_PATH_PATTERN = Pattern.compile("(pool/(?:main|universe)/f/(?:fakechroot|fakeroot)/[^\"<>\\s]+\\.deb)",
            Pattern.CASE_INSENSITIVE);

    private RootlessRuntimeEngine() {
    }

    public static ExecutionBackend getActiveBackend() {
        return activeBackend;
    }

    public static String getActiveBackendDetail() {
        return activeBackendDetail;
    }

    public static void setActiveBackend(ExecutionBackend backend, String detail) {
        activeBackend = backend != null ? backend : ExecutionBackend.HOST;
        activeBackendDetail = detail != null ? detail : "";
    }

    public static synchronized void resetRuntimeStateForTests() {
        activeBackend = ExecutionBackend.HOST;
        activeBackendDetail = "";
        cachedUserNsKey = null;
        cachedUserNsSpec = null;
        cachedPreloadKey = null;
        cachedPreloadSpec = null;
        preloadProbeAttemptedFailed = false;
        cachedPreloadFailureReason = "";
        stopManagedDaemons();
    }

    public static synchronized void stopManagedDaemons() {
        Process p = fakedProcess;
        fakedProcess = null;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(1, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        if (fakedPid > 0) {
            try {
                ProcessHandle.of(fakedPid).ifPresent(ProcessHandle::destroy);
            } catch (Throwable ignored) {
            }
            fakedPid = -1L;
        }
        activeFakedKey = null;
    }

    /**
     * Provisions rootless guest configuration inside {@code resolvedRootfs} so Ubuntu/Debian/Alpine
     * commands work cleanly without host kernel capabilities: {@code /etc/resolv.conf},
     * {@code /etc/hosts}, {@code /tmp}, {@code /workspace}, and {@code APT::Sandbox::User "root"}.
     */
    public static void prepareSelfProvidedGuestParams(File resolvedRootfs, String rootfsDir, File baseDir) {
        if (resolvedRootfs == null || !resolvedRootfs.isDirectory()) {
            return;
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

        new File(resolvedRootfs, "root").mkdirs();

        if (baseDir != null) {
            ensureGuestWorkspaceMapping(resolvedRootfs, baseDir);
        }

        File etcDir = new File(resolvedRootfs, "etc");
        if (etcDir.isDirectory()) {
            seedResolvConf(new File(etcDir, "resolv.conf"));
            seedHostsFile(new File(etcDir, "hosts"));
        }

        String lowerRoot = rootfsDir != null ? rootfsDir.toLowerCase(Locale.ROOT) : "";
        boolean debianLike = lowerRoot.contains("ubuntu") || lowerRoot.contains("debian")
                || new File(resolvedRootfs, "etc/apt").isDirectory();
        if (debianLike) {
            File ucfDir = new File(resolvedRootfs, "var/lib/ucf");
            if (!ucfDir.exists()) {
                ucfDir.mkdirs();
            }
            ucfDir.setWritable(true, false);

            File aptPartial = new File(resolvedRootfs, "var/lib/apt/lists/partial");
            aptPartial.mkdirs();
            aptPartial.setWritable(true, false);

            File aptCachePartial = new File(resolvedRootfs, "var/cache/apt/archives/partial");
            aptCachePartial.mkdirs();
            aptCachePartial.setWritable(true, false);

            File aptConfDir = new File(resolvedRootfs, "etc/apt/apt.conf.d");
            if (!aptConfDir.exists()) {
                aptConfDir.mkdirs();
            }
            if (aptConfDir.isDirectory()) {
                try {
                    File rootlessApt = new File(aptConfDir, "99-mjt-rootless");
                    String aptCfg = "// Managed by MJTBox Rootless Engine\n"
                            + "APT::Sandbox::User \"root\";\n"
                            + "APT::Install-Recommends \"false\";\n"
                            + "APT::Install-Suggests \"false\";\n"
                            + "Acquire::Retries \"3\";\n";
                    Files.writeString(rootlessApt.toPath(), aptCfg, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void ensureGuestWorkspaceMapping(File resolvedRootfs, File baseDir) {
        Path wsLink = new File(resolvedRootfs, "workspace").toPath();
        String hostWorkspace = baseDir.getAbsolutePath();
        try {
            if (Files.isSymbolicLink(wsLink)) {
                Path existingTarget = Files.readSymbolicLink(wsLink);
                if (hostWorkspace.equals(existingTarget.toString())) {
                    return;
                }
                Files.deleteIfExists(wsLink);
            } else if (Files.exists(wsLink, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isDirectory(wsLink, LinkOption.NOFOLLOW_LINKS)) {
                    String[] contents = wsLink.toFile().list();
                    if (contents != null && contents.length > 0) {
                        return;
                    }
                    Files.deleteIfExists(wsLink);
                } else {
                    return;
                }
            }
            Files.createSymbolicLink(wsLink, Paths.get(hostWorkspace));
        } catch (Throwable ignored) {
            // Fallback for filesystems without symlink permission
            wsLink.toFile().mkdirs();
        }
    }

    private static void seedResolvConf(File guestResolv) {
        try {
            if (guestResolv.exists() && guestResolv.length() > 0 && !Files.isSymbolicLink(guestResolv.toPath())) {
                return;
            }
            if (Files.isSymbolicLink(guestResolv.toPath())) {
                Files.deleteIfExists(guestResolv.toPath());
            }
            String content = "";
            File hostResolv = new File("/etc/resolv.conf");
            if (hostResolv.isFile() && hostResolv.canRead()) {
                String rawHost = Files.readString(hostResolv.toPath(), StandardCharsets.UTF_8);
                if (rawHost.contains("nameserver")) {
                    content = rawHost.endsWith("\n") ? rawHost : (rawHost + "\n");
                }
            }
            if (content.isEmpty()) {
                content = "nameserver 8.8.8.8\nnameserver 1.1.1.1\n";
            }
            Files.writeString(guestResolv.toPath(), content, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    private static void seedHostsFile(File guestHosts) {
        try {
            if (!guestHosts.exists() || guestHosts.length() == 0) {
                Files.writeString(guestHosts.toPath(),
                        "127.0.0.1 localhost\n::1 localhost\n", StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
        }
    }

    /**
     * Tier 2 probe: tries Bubblewrap ({@code bwrap}) or {@code unshare --user --map-root-user --root=...}
     * without requiring {@code ptrace}. Returns null when host kernel/seccomp blocks user namespaces.
     */
    public static UserNsSessionSpec tryNegotiateUserNs(File resolvedRootfs, String rootfsDir, String shellPath,
                                                         File baseDir, HostProfile profile) {
        if (profile == null || !profile.isLinuxKernel() || resolvedRootfs == null || !resolvedRootfs.isDirectory()) {
            return null;
        }
        String cacheKey = resolvedRootfs.getAbsolutePath() + "|" + shellPath;
        if (cacheKey.equals(cachedUserNsKey)) {
            return cachedUserNsSpec;
        }

        prepareSelfProvidedGuestParams(resolvedRootfs, rootfsDir, baseDir);
        String resolvedShell = normalizeShellRel(shellPath);

        // 1. Try bubblewrap (bwrap) if present on host
        if (DistroProvisioner.hasHostCommand("command -v bwrap >/dev/null 2>&1")) {
            List<String> prefix = new ArrayList<>();
            prefix.add("bwrap");
            prefix.add("--bind");
            prefix.add(resolvedRootfs.getAbsolutePath());
            prefix.add("/");
            prefix.add("--dev");
            prefix.add("/dev");
            prefix.add("--proc");
            prefix.add("/proc");
            prefix.add("--tmpfs");
            prefix.add("/tmp");
            if (baseDir != null) {
                prefix.add("--bind");
                prefix.add(baseDir.getAbsolutePath());
                prefix.add("/workspace");
            }
            prefix.add("--uid");
            prefix.add("0");
            prefix.add("--gid");
            prefix.add("0");

            List<String> testCmd = new ArrayList<>(prefix);
            testCmd.add("/" + resolvedShell);
            testCmd.add("-c");
            testCmd.add("id -u && test -d /etc");
            if (probeReturnsZeroUid(testCmd, null)) {
                UserNsSessionSpec spec = new UserNsSessionSpec(prefix, "bwrap");
                cachedUserNsKey = cacheKey;
                cachedUserNsSpec = spec;
                return spec;
            }
        }

        // 2. Try util-linux `unshare -r -U -R <rootfs>` if userns + chroot is permitted
        if (DistroProvisioner.hasHostCommand("command -v unshare >/dev/null 2>&1")) {
            List<String> prefix = new ArrayList<>();
            prefix.add("unshare");
            prefix.add("--user");
            prefix.add("--map-root-user");
            prefix.add("--root=" + resolvedRootfs.getAbsolutePath());

            List<String> testCmd = new ArrayList<>(prefix);
            testCmd.add("/" + resolvedShell);
            testCmd.add("-c");
            testCmd.add("id -u && test -d /etc");
            if (probeReturnsZeroUid(testCmd, null)) {
                UserNsSessionSpec spec = new UserNsSessionSpec(prefix, "unshare");
                cachedUserNsKey = cacheKey;
                cachedUserNsSpec = spec;
                return spec;
            }
        }

        cachedUserNsKey = cacheKey;
        cachedUserNsSpec = null;
        return null;
    }

    /**
     * Tier 3 probe & setup: Pure user-space execution using rootfs {@code ld-linux} +
     * {@code LD_PRELOAD} ({@code libfakechroot.so} + {@code libfakeroot-tcp.so} + {@code faked-tcp}).
     * Works even when {@code ptrace}, {@code unshare}, and {@code CAP_SYS_PTRACE} are blocked.
     */
    public static synchronized PreloadSessionSpec tryPrepareRootlessPreload(File resolvedRootfs, String rootfsDir,
                                                                            String shellPath, File baseDir,
                                                                            HostProfile profile, boolean quietIfCached) {
        if (profile == null || !profile.isLinuxKernel() || resolvedRootfs == null || !resolvedRootfs.isDirectory()) {
            return null;
        }
        String cacheKey = resolvedRootfs.getAbsolutePath() + "|" + shellPath + "|" + profile.getCpuArch();
        if (cacheKey.equals(cachedPreloadKey) && cachedPreloadSpec != null) {
            if (isFakedHealthy()) {
                return cachedPreloadSpec;
            }
        }

        prepareSelfProvidedGuestParams(resolvedRootfs, rootfsDir, baseDir);

        String arch = profile.getCpuArch();
        File elfLoader = findRootfsElfLoader(resolvedRootfs, arch);
        if (elfLoader == null || !elfLoader.isFile()) {
            preloadProbeAttemptedFailed = true;
            cachedPreloadFailureReason = "ELF dynamic linker not found in rootfs";
            return null;
        }

        File shellFile = resolvePathInsideRootfs(resolvedRootfs, normalizeShellRel(shellPath));
        if (shellFile == null || !shellFile.isFile()) {
            shellFile = resolvePathInsideRootfs(resolvedRootfs, "bin/sh");
        }
        if (shellFile == null || !shellFile.isFile()) {
            preloadProbeAttemptedFailed = true;
            cachedPreloadFailureReason = "Target shell binary not found in rootfs";
            return null;
        }

        OsReleaseMeta meta = readOsReleaseMeta(resolvedRootfs, rootfsDir);
        if (meta.isAlpine) {
            preloadProbeAttemptedFailed = true;
            cachedPreloadFailureReason = "Alpine musl fakechroot bundle unavailable offline/no-ptrace";
            return null;
        }

        String debArch = toDebianArch(arch);
        if (debArch == null) {
            preloadProbeAttemptedFailed = true;
            cachedPreloadFailureReason = "Unsupported architecture for rootless preload: " + arch;
            return null;
        }

        File bundleDir = MjtPaths.resolveInMjtDir("rootless/" + meta.bundleTag + "-" + debArch);
        File libDir = new File(bundleDir, "lib");
        File binDir = new File(bundleDir, "bin");
        File fakeChrootSo = new File(libDir, "libfakechroot.so");
        File fakeRootSo = new File(libDir, "libfakeroot-tcp.so");
        File fakedTcpBin = new File(binDir, "faked-tcp");

        String triple = toGnuTriple(debArch);
        String rootfsLibPaths = buildRootfsLibraryPaths(resolvedRootfs, triple, libDir);

        if (!fakeChrootSo.isFile() || fakeChrootSo.length() == 0
                || !fakeRootSo.isFile() || fakeRootSo.length() == 0
                || !fakedTcpBin.isFile() || fakedTcpBin.length() == 0) {
            if (!quietIfCached) {
                OutputLogger.info(I18n.t("engine.rootless.provisioning", meta.codename, debArch));
            }
            boolean ok = provisionDebianRootlessBundle(
                    resolvedRootfs, elfLoader, rootfsLibPaths, meta, debArch, triple,
                    bundleDir, fakeChrootSo, fakeRootSo, fakedTcpBin);
            if (!ok) {
                preloadProbeAttemptedFailed = true;
                return null;
            }
        }

        fakeChrootSo.setExecutable(true, false);
        fakeRootSo.setExecutable(true, false);
        fakedTcpBin.setExecutable(true, false);

        String fKey = ensureFakedTcpRunning(elfLoader, rootfsLibPaths, fakedTcpBin, bundleDir);
        if (fKey == null || fKey.isEmpty()) {
            preloadProbeAttemptedFailed = true;
            cachedPreloadFailureReason = "faked-tcp daemon failed to initialize";
            return null;
        }

        String excludePaths = buildExcludePathList(baseDir, bundleDir, resolvedRootfs);
        String cmdSubst = "/sbin/ldconfig=/bin/true:/usr/sbin/ldconfig=/bin/true:"
                + "/usr/bin/ischroot=/bin/true:/bin/mount=/bin/true:/bin/umount=/bin/true:"
                + "/sbin/start-stop-daemon=/bin/true:/usr/sbin/invoke-rc.d=/bin/true:/sbin/sysctl=/bin/true";
        // Load libfakeroot-tcp BEFORE libfakechroot so ownership/uid checks wrap translated chroot paths cleanly
        String ldPreload = fakeRootSo.getAbsolutePath() + ":" + fakeChrootSo.getAbsolutePath();

        PreloadSessionSpec spec = new PreloadSessionSpec(
                bundleDir.getAbsolutePath(),
                elfLoader.getAbsolutePath(),
                shellFile.getAbsolutePath(),
                fakeChrootSo.getAbsolutePath(),
                fakeRootSo.getAbsolutePath(),
                fakedTcpBin.getAbsolutePath(),
                fKey,
                resolvedRootfs.getAbsolutePath(),
                baseDir != null ? baseDir.getAbsolutePath() : resolvedRootfs.getAbsolutePath(),
                rootfsLibPaths,
                ldPreload,
                excludePaths,
                cmdSubst);

        List<String> probeCmd = spec.buildCommand(Arrays.asList("/" + normalizeShellRel(shellPath), "-c",
                "id -u && test -f /etc/os-release"));
        if (!probeReturnsZeroUid(probeCmd, env -> spec.applyEnvironment(env, false,
                "/workspace", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"))) {
            preloadProbeAttemptedFailed = true;
            cachedPreloadFailureReason = "LD_PRELOAD fakechroot+fakeroot-tcp smoke test failed";
            cachedPreloadKey = null;
            cachedPreloadSpec = null;
            return null;
        }

        preloadProbeAttemptedFailed = false;
        cachedPreloadFailureReason = "";
        cachedPreloadKey = cacheKey;
        cachedPreloadSpec = spec;
        return spec;
    }

    public static String getLastPreloadFailureReason() {
        return cachedPreloadFailureReason;
    }

    public static boolean isPreloadFallbackFailed() {
        return preloadProbeAttemptedFailed;
    }

    private static boolean provisionDebianRootlessBundle(File rootfs, File elfLoader, String rootfsLibPaths,
                                                       OsReleaseMeta meta, String debArch, String triple,
                                                       File bundleDir, File outFakeChroot, File outFakeRootTcp,
                                                       File outFakedTcp) {
        File stageDir = new File(bundleDir, "stage");
        DistroProvisioner.deleteRecursively(stageDir);
        stageDir.mkdirs();
        if (outFakeChroot.getParentFile() != null) {
            outFakeChroot.getParentFile().mkdirs();
        }
        if (outFakedTcp.getParentFile() != null) {
            outFakedTcp.getParentFile().mkdirs();
        }

        try {
            // Check first if already installed on host or inside rootfs
            File hostFc = findFirstExistingFile(
                    "/usr/lib/" + triple + "/fakechroot/libfakechroot.so",
                    "/usr/lib/x86_64-linux-gnu/fakechroot/libfakechroot.so",
                    "/usr/lib/aarch64-linux-gnu/fakechroot/libfakechroot.so",
                    "/usr/lib64/fakechroot/libfakechroot.so");
            File hostFr = findFirstExistingFile(
                    "/usr/lib/" + triple + "/libfakeroot/libfakeroot-tcp.so",
                    "/usr/lib/x86_64-linux-gnu/libfakeroot/libfakeroot-tcp.so",
                    "/usr/lib/aarch64-linux-gnu/libfakeroot/libfakeroot-tcp.so");
            File hostFd = findFirstExistingFile("/usr/bin/faked-tcp");

            if (hostFc != null && hostFr != null && hostFd != null && isUbuntuMatchingHost(meta, rootfs)) {
                Files.copy(hostFc.toPath(), outFakeChroot.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(hostFr.toPath(), outFakeRootTcp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(hostFd.toPath(), outFakedTcp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return true;
            }

            // Fetch official Ubuntu / Debian .deb packages dynamically
            File dlDir = MjtPaths.resolveInMjtDir("tmp/rootless-debs");
            dlDir.mkdirs();

            String fcUrl = resolveOfficialDebUrl(meta, "libfakechroot", debArch);
            String frLibUrl = resolveOfficialDebUrl(meta, "libfakeroot", debArch);
            String frBinUrl = resolveOfficialDebUrl(meta, "fakeroot", debArch);
            if (fcUrl == null || frLibUrl == null || frBinUrl == null) {
                cachedPreloadFailureReason = "Could not resolve fakechroot/fakeroot .deb URLs for "
                        + meta.codename + "/" + debArch;
                return false;
            }

            File fcDeb = new File(dlDir, "libfakechroot-" + meta.codename + "-" + debArch + ".deb");
            File frLibDeb = new File(dlDir, "libfakeroot-" + meta.codename + "-" + debArch + ".deb");
            File frBinDeb = new File(dlDir, "fakeroot-" + meta.codename + "-" + debArch + ".deb");

            if (!fcDeb.isFile() || fcDeb.length() < 1024) {
                DistroProvisioner.downloadFile(fcUrl, fcDeb.toPath(), "libfakechroot (" + debArch + ")");
            }
            if (!frLibDeb.isFile() || frLibDeb.length() < 1024) {
                DistroProvisioner.downloadFile(frLibUrl, frLibDeb.toPath(), "libfakeroot (" + debArch + ")");
            }
            if (!frBinDeb.isFile() || frBinDeb.length() < 1024) {
                DistroProvisioner.downloadFile(frBinUrl, frBinDeb.toPath(), "fakeroot (" + debArch + ")");
            }

            if (!unpackDebArchive(fcDeb, stageDir, rootfs, elfLoader, rootfsLibPaths)
                    || !unpackDebArchive(frLibDeb, stageDir, rootfs, elfLoader, rootfsLibPaths)
                    || !unpackDebArchive(frBinDeb, stageDir, rootfs, elfLoader, rootfsLibPaths)) {
                cachedPreloadFailureReason = "Failed extracting fakechroot/fakeroot .deb packages";
                return false;
            }

            File foundFc = findNamedFileRecursively(stageDir, "libfakechroot.so");
            File foundFr = findNamedFileRecursively(stageDir, "libfakeroot-tcp.so");
            File foundFd = findNamedFileRecursively(stageDir, "faked-tcp");
            if (foundFc == null || foundFr == null || foundFd == null) {
                cachedPreloadFailureReason = "Extracted packages missing libfakechroot.so/libfakeroot-tcp.so/faked-tcp";
                return false;
            }

            Files.copy(foundFc.toPath(), outFakeChroot.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.copy(foundFr.toPath(), outFakeRootTcp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.copy(foundFd.toPath(), outFakedTcp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            outFakedTcp.setExecutable(true, false);
            return true;
        } catch (Exception e) {
            cachedPreloadFailureReason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            OutputLogger.warning(I18n.t("engine.rootless.provision_warn", cachedPreloadFailureReason));
            return false;
        } finally {
            DistroProvisioner.deleteRecursively(stageDir);
        }
    }

    private static boolean isUbuntuMatchingHost(OsReleaseMeta guestMeta, File rootfs) {
        try {
            File hostOs = new File("/etc/os-release");
            if (!hostOs.isFile()) {
                return false;
            }
            String raw = Files.readString(hostOs.toPath(), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            return raw.contains(guestMeta.codename.toLowerCase(Locale.ROOT));
        } catch (IOException e) {
            return false;
        }
    }

    private static File findFirstExistingFile(String... paths) {
        for (String p : paths) {
            File f = new File(p);
            if (f.isFile() && f.length() > 0) {
                return f;
            }
        }
        return null;
    }

    private static File findNamedFileRecursively(File dir, String exactName) {
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File c : children) {
            if (c.isFile() && exactName.equals(c.getName()) && c.length() > 0) {
                return c;
            }
            if (c.isDirectory() && !Files.isSymbolicLink(c.toPath())) {
                File nested = findNamedFileRecursively(c, exactName);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static boolean unpackDebArchive(File debFile, File destDir, File rootfs, File elfLoader, String libPaths) {
        try {
            // 1. Try host dpkg-deb if available
            if (DistroProvisioner.hasHostCommand("command -v dpkg-deb >/dev/null 2>&1")) {
                if (runExitZero(Arrays.asList("dpkg-deb", "-x", debFile.getAbsolutePath(), destDir.getAbsolutePath()),
                        null, 15) == 0) {
                    return true;
                }
            }
            // 2. Use rootfs's own dpkg-deb executed via rootfs ld-linux (zero ptrace needed)
            File rootfsDpkgDeb = resolvePathInsideRootfs(rootfs, "usr/bin/dpkg-deb");
            if (rootfsDpkgDeb != null && rootfsDpkgDeb.isFile()) {
                List<String> cmd = Arrays.asList(
                        elfLoader.getAbsolutePath(),
                        "--library-path", libPaths,
                        rootfsDpkgDeb.getAbsolutePath(),
                        "-x", debFile.getAbsolutePath(), destDir.getAbsolutePath());
                if (runExitZero(cmd, null, 20) == 0) {
                    return true;
                }
            }
            // 3. Fallback: pure Java UNIX `ar` parser -> data.tar.* -> rootfs/host tar
            File dataTar = extractDebDataArchive(debFile, destDir);
            if (dataTar == null) {
                return false;
            }
            try {
                File rootfsTar = resolvePathInsideRootfs(rootfs, "bin/tar");
                if (rootfsTar == null || !rootfsTar.isFile()) {
                    rootfsTar = resolvePathInsideRootfs(rootfs, "usr/bin/tar");
                }
                if (rootfsTar != null && rootfsTar.isFile()) {
                    List<String> cmd = Arrays.asList(
                            elfLoader.getAbsolutePath(),
                            "--library-path", libPaths,
                            rootfsTar.getAbsolutePath(),
                            "-xf", dataTar.getAbsolutePath(), "-C", destDir.getAbsolutePath());
                    if (runExitZero(cmd, null, 20) == 0) {
                        return true;
                    }
                }
                return runExitZero(Arrays.asList("tar", "-xf", dataTar.getAbsolutePath(), "-C", destDir.getAbsolutePath()),
                        null, 20) == 0;
            } finally {
                try {
                    Files.deleteIfExists(dataTar.toPath());
                } catch (IOException ignored) {
                }
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Extracts the {@code data.tar.*} payload from a UNIX {@code ar} ({@code .deb}) archive in pure Java.
     */
    public static File extractDebDataArchive(File debFile, File targetDir) throws IOException {
        if (debFile == null || !debFile.isFile()) {
            return null;
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(debFile))) {
            byte[] magic = new byte[8];
            if (readFully(in, magic) != 8) {
                return null;
            }
            if (!"!<arch>\n".equals(new String(magic, StandardCharsets.US_ASCII))) {
                return null;
            }
            byte[] header = new byte[60];
            while (readFully(in, header) == 60) {
                String name = new String(header, 0, 16, StandardCharsets.US_ASCII).trim();
                if (name.endsWith("/")) {
                    name = name.substring(0, name.length() - 1);
                }
                String sizeStr = new String(header, 48, 10, StandardCharsets.US_ASCII).trim();
                long size = Long.parseLong(sizeStr);
                if (name.startsWith("data.tar")) {
                    File out = new File(targetDir, name.replace('/', '_'));
                    byte[] payload = readExact(in, (int) size);
                    Files.write(out.toPath(), payload);
                    return out;
                }
                skipExact(in, size + (size % 2));
            }
        }
        return null;
    }

    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        return off;
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        if (readFully(in, buf) != len) {
            throw new IOException("Unexpected EOF inside ar archive");
        }
        return buf;
    }

    private static void skipExact(InputStream in, long bytes) throws IOException {
        byte[] scratch = new byte[4096];
        long rem = bytes;
        while (rem > 0) {
            int n = in.read(scratch, 0, (int) Math.min(scratch.length, rem));
            if (n < 0) {
                break;
            }
            rem -= n;
        }
    }

    static String resolveOfficialDebUrl(OsReleaseMeta meta, String pkgName, String debArch) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.ALWAYS)
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            String trackerUrl;
            String mirrorPrefix;
            if (meta.isDebian) {
                trackerUrl = "https://packages.debian.org/" + meta.codename + "/" + debArch + "/" + pkgName + "/download";
                mirrorPrefix = "http://deb.debian.org/debian/";
            } else {
                boolean isPorts = "arm64".equals(debArch) || "armhf".equals(debArch);
                trackerUrl = "https://packages.ubuntu.com/" + meta.codename + "/" + debArch + "/" + pkgName + "/download";
                mirrorPrefix = isPorts ? "http://ports.ubuntu.com/ubuntu-ports/" : "http://archive.ubuntu.com/ubuntu/";
            }

            try {
                HttpRequest req = HttpRequest.newBuilder().uri(URI.create(trackerUrl))
                        .timeout(Duration.ofSeconds(10)).GET().build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    String path = parsePackageDownloadPathFromHtml(resp.body(), pkgName, debArch);
                    if (path != null) {
                        return path.startsWith("http") ? path : (mirrorPrefix + path);
                    }
                }
            } catch (Exception ignored) {
            }

            // Pool directory listing fallback
            String section = "libfakechroot".equals(pkgName) ? (meta.isDebian ? "main" : "universe") : "main";
            String srcPkg = pkgName.startsWith("libfakechroot") || "fakechroot".equals(pkgName)
                    ? "fakechroot"
                    : "fakeroot";
            String poolDirUrl = mirrorPrefix + "pool/" + section + "/f/" + srcPkg + "/";
            HttpRequest poolReq = HttpRequest.newBuilder().uri(URI.create(poolDirUrl))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            HttpResponse<String> poolResp = client.send(poolReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (poolResp.statusCode() == 200) {
                String picked = selectBestPoolDebFilename(poolResp.body(), pkgName, debArch, meta.codename);
                if (picked != null) {
                    return poolDirUrl + picked;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String parsePackageDownloadPathFromHtml(String html, String pkgName, String debArch) {
        if (html == null || html.isEmpty()) {
            return null;
        }
        Matcher m = POOL_PATH_PATTERN.matcher(html);
        while (m.find()) {
            String path = m.group(1);
            if (path.contains("/" + pkgName + "_") && (path.endsWith("_" + debArch + ".deb") || path.endsWith("_all.deb"))) {
                return path;
            }
        }
        Matcher direct = Pattern.compile("(https?://[^\"<>\\s]+/" + Pattern.quote(pkgName) + "_[^\"<>\\s]+\\.(?:deb))",
                Pattern.CASE_INSENSITIVE).matcher(html);
        if (direct.find()) {
            return direct.group(1);
        }
        return null;
    }

    public static String selectBestPoolDebFilename(String directoryHtml, String pkgName, String debArch, String codename) {
        if (directoryHtml == null || directoryHtml.isEmpty()) {
            return null;
        }
        List<String> matches = new ArrayList<>();
        Matcher m = HREF_DEB_PATTERN.matcher(directoryHtml);
        String prefix = pkgName + "_";
        String suffix = "_" + debArch + ".deb";
        while (m.find()) {
            String href = m.group(1);
            int slash = href.lastIndexOf('/');
            String file = slash >= 0 ? href.substring(slash + 1) : href;
            if (file.startsWith(prefix) && (file.endsWith(suffix) || file.endsWith("_all.deb"))) {
                matches.add(file);
            }
        }
        if (matches.isEmpty()) {
            return null;
        }
        String preferredToken = "bullseye".equals(codename)
                ? ("libfakechroot".equals(pkgName) ? "2.19" : "deb11")
                : ("jammy".equals(codename)
                        ? ("libfakechroot".equals(pkgName) ? "2.20.1" : "1.28-1")
                        : "");
        if (!preferredToken.isEmpty()) {
            for (String cand : matches) {
                if (cand.contains(preferredToken)) {
                    return cand;
                }
            }
        }
        return matches.get(matches.size() - 1);
    }

    private static synchronized String ensureFakedTcpRunning(File elfLoader, String rootfsLibPaths,
                                                             File fakedTcpBin, File bundleDir) {
        if (isFakedHealthy() && activeFakedKey != null) {
            return activeFakedKey;
        }
        stopManagedDaemons();

        try {
            List<String> cmd = Arrays.asList(
                    elfLoader.getAbsolutePath(),
                    "--library-path", rootfsLibPaths,
                    fakedTcpBin.getAbsolutePath());
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(bundleDir);
            pb.environment().put("LD_LIBRARY_PATH", rootfsLibPaths);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line = br.readLine();
                if (line != null && line.contains(":")) {
                    String[] parts = line.trim().split(":");
                    if (parts.length >= 2) {
                        String key = parts[0].trim();
                        long pid = Long.parseLong(parts[1].trim());
                        if (!key.isEmpty() && pid > 0) {
                            activeFakedKey = key;
                            fakedPid = pid;
                            return key;
                        }
                    }
                }
            }
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isFakedHealthy() {
        if (activeFakedKey == null || activeFakedKey.isEmpty() || fakedPid <= 0) {
            return false;
        }
        try {
            return ProcessHandle.of(fakedPid).map(ProcessHandle::isAlive).orElse(false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean probeReturnsZeroUid(List<String> cmd,
                                               java.util.function.Consumer<Map<String, String>> envHook) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            if (envHook != null) {
                envHook.accept(pb.environment());
            }
            Process proc = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            try (InputStream is = proc.getInputStream()) {
                int r;
                while ((r = is.read(buf)) != -1) {
                    if (out.size() < 4096) {
                        out.write(buf, 0, r);
                    }
                }
            }
            if (!proc.waitFor(4, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return false;
            }
            if (proc.exitValue() != 0) {
                return false;
            }
            String text = out.toString(StandardCharsets.UTF_8).trim();
            return "0".equals(text) || text.startsWith("0\n") || text.startsWith("0\r");
        } catch (Exception e) {
            return false;
        }
    }

    private static int runExitZero(List<String> cmd, Map<String, String> envExtra, int timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            if (envExtra != null) {
                pb.environment().putAll(envExtra);
            }
            Process p = pb.start();
            try (InputStream is = p.getInputStream()) {
                byte[] drain = new byte[1024];
                while (is.read(drain) != -1) {
                    // drain output cleanly
                }
            }
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return -1;
            }
            return p.exitValue();
        } catch (Exception e) {
            return -1;
        }
    }

    public static File findRootfsElfLoader(File rootfs, String cpuArch) {
        String arch = cpuArch != null ? cpuArch.toLowerCase(Locale.ROOT) : "";
        String[] candidates;
        if ("aarch64".equals(arch) || "arm64".equals(arch)) {
            candidates = new String[]{
                    "lib/ld-linux-aarch64.so.1",
                    "lib64/ld-linux-aarch64.so.1",
                    "lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
                    "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
                    "lib/ld-musl-aarch64.so.1"
            };
        } else if ("armv7".equals(arch) || "armhf".equals(arch) || "armv8".equals(arch) || "arm".equals(arch)) {
            candidates = new String[]{
                    "lib/ld-linux-armhf.so.3",
                    "lib/arm-linux-gnueabihf/ld-linux-armhf.so.3",
                    "usr/lib/arm-linux-gnueabihf/ld-linux-armhf.so.3",
                    "lib/ld-musl-armhf.so.1"
            };
        } else if ("x86".equals(arch) || "i386".equals(arch)) {
            candidates = new String[]{
                    "lib/ld-linux.so.2",
                    "lib/i386-linux-gnu/ld-linux.so.2",
                    "usr/lib/i386-linux-gnu/ld-linux.so.2",
                    "lib/ld-musl-i386.so.1"
            };
        } else {
            candidates = new String[]{
                    "lib64/ld-linux-x86-64.so.2",
                    "lib/x86_64-linux-gnu/ld-linux-x86-64.so.2",
                    "usr/lib64/ld-linux-x86-64.so.2",
                    "usr/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2",
                    "lib/ld-musl-x86_64.so.1"
            };
        }
        for (String rel : candidates) {
            File f = resolvePathInsideRootfs(rootfs, rel);
            if (f != null && f.isFile()) {
                return f;
            }
        }
        return null;
    }

    /**
     * Resolves a path inside {@code rootfs} while safely re-rooting absolute or relative
     * symlinks to stay strictly within {@code rootfs} (avoiding host symlink leaks).
     */
    public static File resolvePathInsideRootfs(File rootfs, String relativeOrGuestPath) {
        if (rootfs == null || relativeOrGuestPath == null || relativeOrGuestPath.trim().isEmpty()) {
            return null;
        }
        Path rootCanonical = rootfs.toPath().toAbsolutePath().normalize();
        String rel = relativeOrGuestPath.trim();
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if (rel.isEmpty()) {
            return rootCanonical.toFile();
        }

        Path cur = rootCanonical.resolve(rel).normalize();
        for (int hop = 0; hop < 12; hop++) {
            if (!cur.startsWith(rootCanonical)) {
                return null;
            }
            if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                return resolveParentSymlinksInsideRootfs(rootCanonical, rel, hop + 1);
            }
            if (!Files.isSymbolicLink(cur)) {
                return cur.toFile();
            }
            try {
                Path linkTarget = Files.readSymbolicLink(cur);
                String targetStr = linkTarget.toString().replace('\\', '/');
                if (targetStr.startsWith("/")) {
                    while (targetStr.startsWith("/")) {
                        targetStr = targetStr.substring(1);
                    }
                    cur = rootCanonical.resolve(targetStr).normalize();
                    rel = targetStr;
                } else {
                    cur = cur.getParent().resolve(linkTarget).normalize();
                    if (!cur.startsWith(rootCanonical)) {
                        return null;
                    }
                    rel = rootCanonical.relativize(cur).toString().replace('\\', '/');
                }
            } catch (IOException e) {
                return null;
            }
        }
        return null;
    }

    private static File resolveParentSymlinksInsideRootfs(Path rootCanonical, String rel, int depth) {
        if (depth > 12) {
            return null;
        }
        String[] parts = rel.split("/");
        Path cur = rootCanonical;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                cur = cur.getParent();
                if (cur == null || !cur.startsWith(rootCanonical)) {
                    return null;
                }
                continue;
            }
            cur = cur.resolve(part);
            if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            if (Files.isSymbolicLink(cur)) {
                try {
                    Path target = Files.readSymbolicLink(cur);
                    String targetStr = target.toString().replace('\\', '/');
                    Path resolvedBase;
                    if (targetStr.startsWith("/")) {
                        while (targetStr.startsWith("/")) {
                            targetStr = targetStr.substring(1);
                        }
                        resolvedBase = rootCanonical.resolve(targetStr).normalize();
                    } else {
                        resolvedBase = cur.getParent().resolve(target).normalize();
                    }
                    if (!resolvedBase.startsWith(rootCanonical)) {
                        return null;
                    }
                    StringBuilder rest = new StringBuilder(rootCanonical.relativize(resolvedBase).toString().replace('\\', '/'));
                    for (int j = i + 1; j < parts.length; j++) {
                        if (rest.length() > 0) {
                            rest.append('/');
                        }
                        rest.append(parts[j]);
                    }
                    return resolvePathInsideRootfs(rootCanonical.toFile(), rest.toString());
                } catch (IOException e) {
                    return null;
                }
            }
        }
        return cur.toFile();
    }

    private static String buildRootfsLibraryPaths(File rootfs, String triple, File bundleLibDir) {
        List<String> dirs = new ArrayList<>();
        dirs.add(bundleLibDir.getAbsolutePath());
        String[] rels = new String[]{
                "lib/" + triple,
                "usr/lib/" + triple,
                "lib",
                "lib64",
                "usr/lib",
                "usr/lib64",
                "usr/local/lib"
        };
        for (String rel : rels) {
            File d = resolvePathInsideRootfs(rootfs, rel);
            if (d != null && d.isDirectory()) {
                String path = d.getAbsolutePath();
                if (!dirs.contains(path)) {
                    dirs.add(path);
                }
            }
        }
        return String.join(File.pathSeparator, dirs);
    }

    private static String buildExcludePathList(File baseDir, File bundleDir, File rootfs) {
        List<String> excludes = new ArrayList<>();
        excludes.add("/dev");
        excludes.add("/proc");
        excludes.add("/sys");
        if (baseDir != null) {
            excludes.add(baseDir.getAbsolutePath());
        }
        if (bundleDir != null) {
            excludes.add(bundleDir.getAbsolutePath());
        }
        File mjtDir = MjtPaths.getMjtDir();
        if (mjtDir != null) {
            excludes.add(mjtDir.getAbsolutePath());
        }
        return String.join(":", excludes);
    }

    private static String normalizeShellRel(String shellPath) {
        String s = (shellPath == null || shellPath.trim().isEmpty()) ? "bin/sh" : shellPath.trim();
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s.isEmpty() ? "bin/sh" : s;
    }

    public static String toDebianArch(String cpuArch) {
        if (cpuArch == null) {
            return null;
        }
        switch (cpuArch.trim().toLowerCase(Locale.ROOT)) {
            case "x86_64":
            case "amd64":
            case "x64":
                return "amd64";
            case "aarch64":
            case "arm64":
                return "arm64";
            case "armv7":
            case "armhf":
            case "armv8":
            case "arm":
                return "armhf";
            case "x86":
            case "i386":
            case "i686":
                return "i386";
            default:
                return null;
        }
    }

    private static String toGnuTriple(String debArch) {
        switch (debArch) {
            case "arm64":
                return "aarch64-linux-gnu";
            case "armhf":
                return "arm-linux-gnueabihf";
            case "i386":
                return "i386-linux-gnu";
            case "amd64":
            default:
                return "x86_64-linux-gnu";
        }
    }

    public static final class OsReleaseMeta {
        public final String codename;
        public final boolean isDebian;
        public final boolean isAlpine;
        public final String bundleTag;

        OsReleaseMeta(String codename, boolean isDebian, boolean isAlpine, String bundleTag) {
            this.codename = codename;
            this.isDebian = isDebian;
            this.isAlpine = isAlpine;
            this.bundleTag = bundleTag;
        }
    }

    public static OsReleaseMeta readOsReleaseMeta(File rootfs, String rootfsDir) {
        String lowerDir = rootfsDir != null ? rootfsDir.toLowerCase(Locale.ROOT) : "";
        boolean isAlpine = lowerDir.contains("alpine");
        boolean isDebian = lowerDir.contains("debian");
        String codename = isDebian ? "bullseye" : "jammy";

        File osRel = resolvePathInsideRootfs(rootfs, "etc/os-release");
        if (osRel != null && osRel.isFile()) {
            try {
                String content = Files.readString(osRel.toPath(), StandardCharsets.UTF_8);
                for (String line : content.split("\r?\n")) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("ID=")) {
                        String id = trimmed.substring(3).replace("\"", "").trim().toLowerCase(Locale.ROOT);
                        if ("alpine".equals(id)) {
                            isAlpine = true;
                        } else if ("debian".equals(id)) {
                            isDebian = true;
                        } else if ("ubuntu".equals(id)) {
                            isDebian = false;
                            isAlpine = false;
                        }
                    } else if (trimmed.startsWith("VERSION_CODENAME=")) {
                        String c = trimmed.substring("VERSION_CODENAME=".length()).replace("\"", "").trim();
                        if (!c.isEmpty()) {
                            codename = c.toLowerCase(Locale.ROOT);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
        String tag = isAlpine ? "alpine" : ((isDebian ? "debian-" : "ubuntu-") + codename);
        return new OsReleaseMeta(codename, isDebian, isAlpine, tag);
    }
}
