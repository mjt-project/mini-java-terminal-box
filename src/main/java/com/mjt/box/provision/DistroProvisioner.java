package com.mjt.box.provision;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.boot.HardwareProber.HostProfile;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.config.ProotConfigManager.ProotConfig;
import com.mjt.box.i18n.I18n;
import com.mjt.box.provision.ProotReleaseResolver.ProotCheckResult;
import com.mjt.box.provision.ProotReleaseResolver.ProotReleaseInfo;
import com.mjt.box.registry.DistroManager;
import com.mjt.box.registry.DistroManifest;
import com.mjt.box.ui.OutputLogger;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public class DistroProvisioner {

    private static final String STATIC_BUSYBOX_X64_URL = "https://busybox.net/downloads/binaries/1.35.0-x86_64-linux-musl/busybox";
    private static final String STATIC_BUSYBOX_X86_URL = "https://busybox.net/downloads/binaries/1.35.0-i686-linux-musl/busybox";
    private static final String ALPINE_REPO_BASE = "https://dl-cdn.alpinelinux.org/alpine/v3.24/";
    private static final String PROOT_GITLAB_X64_URL = "https://proot.gitlab.io/proot/bin/proot";
    private static final String PROOT_VERSION_MARKER = "proot-version";
    private static final String LEGACY_PROOT_VERSION_MARKER = ".mjt-proot-version";

    /**
     * Hàm lõi điều phối toàn bộ luồng cài đặt
     * 
     * @return Mảng 2 phần tử: [Tên_Thư_mục_Rootfs, Đường_dẫn_Shell]
     */
    public static String[] install(String distroId) throws Exception {
        // 1. Đối chiếu ID để lấy khuôn mẫu (Manifest)
        DistroManifest manifest = getManifestById(distroId);

        OutputLogger.info(I18n.t("provision.start", manifest.getDisplayName()));

        // 2. Chuẩn bị lõi thực thi PRoot (ưu tiên bản 5.4+ hỗ trợ statx cho Java 21/25)
        ensureCompatibleProot();

        // 3. Chuẩn bị Hệ thống tệp gốc (Rootfs) tại .mjt-box/roots/<distroId>-fs
        String leafDirName = manifest.getId() + "-fs";
        String targetDirName = MjtPaths.normalizeAndMigrateRootfsPath(leafDirName);
        if (!targetDirName.startsWith(MjtPaths.ROOTS_DIR + "/")) {
            targetDirName = MjtPaths.ROOTS_DIR + "/" + leafDirName;
        }
        MjtPaths.getRootsDir();
        File rootfsDir = MjtPaths.resolve(targetDirName);

        if (rootfsDir.exists() && !isRootfsHealthy(rootfsDir, manifest.getShellPath())) {
            OutputLogger.warning(I18n.t("provision.rootfs.corrupt", targetDirName));
            deleteRecursively(rootfsDir);
        }

        if (!isRootfsHealthy(rootfsDir, manifest.getShellPath())) {
            String rootfsUrl = manifest.getDownloadUrl();
            String fileName = rootfsUrl.substring(rootfsUrl.lastIndexOf('/') + 1);
            File archiveFile = MjtPaths.resolveInMjtDir("tmp/" + fileName);
            if (archiveFile.getParentFile() != null && !archiveFile.getParentFile().exists()) {
                archiveFile.getParentFile().mkdirs();
            }

            if (!archiveFile.exists() || archiveFile.length() == 0) {
                OutputLogger.info(I18n.t("provision.connecting"));
                downloadFile(rootfsUrl, archiveFile.toPath(), manifest.getDisplayName());
            }

            OutputLogger.info(I18n.t("provision.extracting"));
            File stagingDir = MjtPaths.resolve(targetDirName + ".tmp");
            deleteRecursively(stagingDir);
            stagingDir.mkdirs();

            boolean extractedOk = false;
            try {
                extractArchive(archiveFile, stagingDir);
                if (!isRootfsHealthy(stagingDir, manifest.getShellPath())) {
                    throw new RuntimeException(I18n.t("provision.extract_missing_shell", manifest.getShellPath()));
                }
                Files.move(stagingDir.toPath(), rootfsDir.toPath(), StandardCopyOption.REPLACE_EXISTING);
                extractedOk = true;
            } finally {
                if (!extractedOk) {
                    deleteRecursively(stagingDir);
                }
            }
            OutputLogger.success(I18n.t("provision.success"));

            // Dọn dẹp rác (Xóa file nén sau khi bung xong để tiết kiệm dung lượng)
            archiveFile.delete();
        }

        return new String[] { targetDirName, manifest.getShellPath() };
    }

    /**
     * Checks whether any Linux rootfs profile or rootfs directory already exists
     * under {@code .mjt-box/}.
     */
    public static boolean hasInstalledRootfs() {
        File profile = MjtPaths.resolveProfileFile();
        if (profile.isFile() && profile.length() > 0) {
            return true;
        }
        return !listInstalledRootfsDirectories().isEmpty();
    }

    /**
     * Returns a short human-readable summary of currently installed rootfs entries
     * (or empty string if none).
     */
    public static String describeInstalledRootfs() {
        List<String> items = new ArrayList<>();
        File profile = MjtPaths.resolveProfileFile();
        if (profile.isFile()) {
            try {
                String raw = Files.readString(profile.toPath(), StandardCharsets.UTF_8).trim();
                String[] parts = raw.split("\\|");
                if (parts.length > 0 && !parts[0].trim().isEmpty()) {
                    items.add(parts[0].trim());
                }
            } catch (IOException ignored) {
            }
        }
        for (File dir : listInstalledRootfsDirectories()) {
            String rel = MjtPaths.ROOTS_DIR + "/" + dir.getName();
            if (!items.contains(rel)) {
                items.add(rel);
            }
        }
        return String.join(", ", items);
    }

    private static List<File> listInstalledRootfsDirectories() {
        List<File> out = new ArrayList<>();
        File rootsDir = MjtPaths.resolve(MjtPaths.ROOTS_DIR);
        if (!rootsDir.isDirectory()) {
            return out;
        }
        File[] children = rootsDir.listFiles();
        if (children == null) {
            return out;
        }
        for (File child : children) {
            if (child != null && child.isDirectory() && !child.getName().endsWith(".tmp")) {
                out.add(child);
            }
        }
        return out;
    }

    /**
     * Deletes ONLY PRoot binaries/markers and rootfs directories inside
     * {@code .mjt-box/} for clean reinstall.
     * Preserves {@code config/}, {@code startup-commands.sh},
     * {@code .mjt-box/bin/}, {@code .mjt-box/cli/},
     * {@code .mjt-box/jre/}, and user workspace files.
     */
    public static void wipeProotAndRootfs() {
        lastStartupCheckTimeMs = 0L;
        lastStartupCheckKey = "";

        File rootsDir = MjtPaths.resolve(MjtPaths.ROOTS_DIR);
        if (rootsDir.isDirectory()) {
            File[] children = rootsDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }

        for (File f : new File[] {
                MjtPaths.resolveProfileFile(),
                MjtPaths.resolve(".mjt/profile"),
                MjtPaths.resolve(".mjt-profile"),
                resolveInRuntimeMjtDir(PROOT_VERSION_MARKER),
                resolveExecutableHelper(".mjt/proot-version"),
                resolveExecutableHelper(LEGACY_PROOT_VERSION_MARKER)
        }) {
            if (f != null && f.exists()) {
                try {
                    Files.deleteIfExists(f.toPath());
                } catch (IOException ignored) {
                }
            }
        }

        File prootDir = resolveInRuntimeMjtDir("proot");
        deleteRecursively(prootDir);

        File tmpDir = resolveInRuntimeMjtDir("tmp");
        if (tmpDir.isDirectory()) {
            File[] cached = tmpDir.listFiles();
            if (cached != null) {
                for (File c : cached) {
                    String n = c.getName().toLowerCase(Locale.ROOT);
                    if (n.endsWith(".tar.gz") || n.endsWith(".tar.xz") || n.endsWith(".txz")
                            || n.endsWith(".tgz") || n.endsWith(".part") || n.startsWith("proot")) {
                        deleteRecursively(c);
                    }
                }
            }
        }
    }

    /**
     * Xác định thư mục an toàn cho file thực thi và PROOT_TMP_DIR (né phân vùng
     * 'noexec' như /sdcard trên Android).
     */
    public static File resolveRuntimeExecDir() {
        HostProfile profile = HardwareProber.probeHost();
        if (!profile.isBaseDirNoExec()) {
            return MjtPaths.getBaseDir();
        }
        String home = System.getenv("HOME");
        if (home != null && !home.trim().isEmpty()) {
            File homeDir = new File(home.trim(), ".mjt-box");
            if (!HardwareProber.isPathOnNoExecMount(homeDir.getAbsolutePath(), null, profile.isAndroid())) {
                homeDir.mkdirs();
                if (homeDir.isDirectory()) {
                    return homeDir;
                }
            }
        }
        String prefix = profile.getTermuxPrefix();
        if (prefix != null && !prefix.isEmpty()) {
            File prefixDir = new File(prefix, "var/lib/mjt-box");
            prefixDir.mkdirs();
            if (prefixDir.isDirectory()) {
                return prefixDir;
            }
        }
        File tmpFallback = new File(System.getProperty("java.io.tmpdir", "/tmp"), "mjt-box-exec");
        tmpFallback.mkdirs();
        return tmpFallback;
    }

    public static File resolveExecutableHelper(String name) {
        return new File(resolveRuntimeExecDir(), name);
    }

    /**
     * Giải quyết đường dẫn tương đối bên trong thư mục .mjt-box của runtime (né
     * lồng .mjt-box/.mjt-box trên Termux HOME).
     */
    private static File resolveInRuntimeMjtDir(String subPath) {
        File execDir = resolveRuntimeExecDir();
        if (execDir.equals(MjtPaths.getBaseDir())) {
            return MjtPaths.resolveInMjtDir(subPath);
        }
        if (MjtPaths.MJT_DIR.equals(execDir.getName())) {
            return new File(execDir, subPath);
        }
        return new File(new File(execDir, MjtPaths.MJT_DIR), subPath);
    }

    /**
     * Đường dẫn nhị phân PRoot chuẩn tại .mjt-box/proot/bin/proot (tự động di
     * chuyển bản cũ ngoài gốc nếu có).
     */
    private static File resolveLocalProotBinary() {
        File canonical = resolveInRuntimeMjtDir("proot/bin/proot");
        if (!canonical.exists()) {
            File[] legacyCandidates = {
                    resolveExecutableHelper("proot"),
                    resolveInRuntimeMjtDir("proot-bin")
            };
            for (File legacy : legacyCandidates) {
                if (legacy.isFile() && legacy.length() > 0) {
                    File parent = canonical.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    try {
                        Files.move(legacy.toPath(), canonical.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        canonical.setExecutable(true, false);
                        break;
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        return canonical;
    }

    /**
     * Tạo/trả về thư mục PROOT_TMP_DIR khả ghi nằm trên phân vùng có quyền thực
     * thi.
     */
    public static File resolveProotTmpDir() {
        HostProfile profile = HardwareProber.probeHost();
        File candidate;
        if (profile.isTermux() && profile.getTermuxPrefix() != null && !profile.getTermuxPrefix().isEmpty()) {
            candidate = new File(profile.getTermuxPrefix(), "tmp/mjt-proot");
        } else {
            File execDir = resolveRuntimeExecDir();
            File legacyTmp = new File(execDir, ".mjt-proot-tmp");
            if (legacyTmp.isDirectory()) {
                String[] leftover = legacyTmp.list();
                if (leftover == null || leftover.length == 0) {
                    legacyTmp.delete();
                }
            }
            candidate = resolveInRuntimeMjtDir("proot-tmp");
        }
        if (!candidate.exists()) {
            candidate.mkdirs();
        }
        candidate.setReadable(true, false);
        candidate.setWritable(true, false);
        candidate.setExecutable(true, false);
        return candidate;
    }

    /**
     * Kiểm tra và cung cấp binary PRoot tương thích với kiến trúc CPU + môi trường
     * (Termux / Docker / Linux thuần).
     */
    public static void ensureCompatibleProot() throws Exception {
        resolveProotExecutable(true);
    }

    /**
     * Phiên bản không làm gián đoạn khởi động nếu đã có proot cũ mà máy đang mất
     * mạng.
     */
    public static void ensureCompatibleProotIfPresent() {
        HostProfile profile = HardwareProber.probeHost();
        File localProot = resolveLocalProotBinary();
        if (!localProot.exists() && !profile.isTermux()) {
            return;
        }
        try {
            File resolved = resolveProotExecutable(true);
            ProotConfig cfg = ProotConfigManager.getConfig();
            if (cfg.isCheckLatestOnStartup() && !profile.isTermux()) {
                checkAndMaybeAutoUpdateStartup(resolved, cfg, profile);
            }
        } catch (Exception e) {
            OutputLogger.warning(I18n.t("provision.proot.upgrade_warn", e.getMessage()));
        }
    }

    /**
     * Queries upstream PRoot repository according to
     * {@code config/proot-config.conf}
     * and compares against the currently installed binary.
     */
    public static ProotCheckResult checkLatestProotVersion() {
        HostProfile profile = HardwareProber.probeHost();
        ProotConfig cfg = ProotConfigManager.getConfig();
        File prootFile = resolveLocalProotBinary();
        if (!prootFile.isFile()) {
            try {
                File alt = resolveProotExecutable(false);
                if (alt != null && alt.isFile()) {
                    prootFile = alt;
                }
            } catch (Exception ignored) {
            }
        }
        File markerFile = resolveProotVersionMarkerFile();
        String[] meta = readInstalledProotMetadata(prootFile, markerFile, profile);
        return ProotReleaseResolver.checkLatest(cfg, profile, meta[0], meta[1], meta[2]);
    }

    /**
     * Installs or upgrades the local PRoot binary according to
     * {@code config/proot-config.conf}.
     */
    private static volatile long lastStartupCheckTimeMs = 0L;
    private static volatile String lastStartupCheckKey = "";

    public static ProotCheckResult updateProotToConfiguredRelease(boolean force) throws Exception {
        lastStartupCheckTimeMs = 0L;
        HostProfile profile = HardwareProber.probeHost();
        ProotConfig cfg = ProotConfigManager.getConfig();
        File prootFile = resolveLocalProotBinary();
        File markerFile = resolveProotVersionMarkerFile();

        if (profile.isLinuxKernel() == false) {
            throw new IOException(I18n.t("paper.non_linux_cmd", System.getProperty("os.name")));
        }

        ProotCheckResult check = checkLatestProotVersion();
        if (check.getError() != null && !cfg.hasCustomDownloadUrl()) {
            throw new IOException(check.getError());
        }
        if (!force && prootFile.isFile() && prootFile.length() > 0 && !check.isUpdateAvailable()) {
            return check;
        }
        installModernProot(prootFile, markerFile, profile);
        prootFile.setExecutable(true, false);
        return checkLatestProotVersion();
    }

    private static void checkAndMaybeAutoUpdateStartup(File prootFile, ProotConfig cfg, HostProfile profile) {
        if (prootFile == null || !prootFile.isFile()) {
            return;
        }
        String checkKey = prootFile.getAbsolutePath() + "|" + cfg.getVersion() + "|" + cfg.getChannel() + "|"
                + cfg.getSource();
        long now = System.currentTimeMillis();
        if (checkKey.equals(lastStartupCheckKey) && (now - lastStartupCheckTimeMs) < 300_000L) {
            return;
        }
        lastStartupCheckKey = checkKey;
        lastStartupCheckTimeMs = now;

        File markerFile = resolveProotVersionMarkerFile();
        String[] meta = readInstalledProotMetadata(prootFile, markerFile, profile);
        ProotCheckResult result = ProotReleaseResolver.checkLatest(cfg, profile, meta[0], meta[1], meta[2]);
        if (result.getError() != null || result.getLatestRelease() == null) {
            return;
        }
        ProotReleaseInfo latest = result.getLatestRelease();
        if (result.isUpdateAvailable()) {
            if (cfg.isAutoUpdate()) {
                OutputLogger.info(I18n.t("provision.proot.auto_updating",
                        result.getInstalledVersion(), latest.getVersion(), latest.getChannel(), latest.getSource()));
                try {
                    installModernProot(prootFile, markerFile, profile);
                    prootFile.setExecutable(true, false);
                    OutputLogger.success(I18n.t("provision.proot.updated_ok", latest.getVersion(), latest.getSource()));
                } catch (Exception e) {
                    OutputLogger.warning(I18n.t("provision.proot.upgrade_warn", e.getMessage()));
                }
            } else {
                OutputLogger.warning(I18n.t("provision.proot.update_available",
                        latest.getChannel(), result.getInstalledVersion(), latest.getVersion(), latest.getSource()));
            }
        } else {
            OutputLogger.success(I18n.t("provision.proot.up_to_date",
                    result.getInstalledVersion(), latest.getChannel(), latest.getSource()));
        }
    }

    /**
     * Reads installed [version, source, channel] from marker file and live `proot
     * --version` output.
     */
    public static String[] readInstalledProotMetadata(File prootFile, File markerFile, HostProfile profile) {
        String ver = "";
        String src = "unknown";
        String chan = ProotConfigManager.getConfig().getChannel();
        if (markerFile != null && markerFile.isFile()) {
            try {
                String raw = Files.readString(markerFile.toPath(), StandardCharsets.UTF_8).trim();
                for (String token : raw.split("\\|")) {
                    if (token.startsWith("version=")) {
                        ver = token.substring("version=".length()).trim();
                    } else if (token.startsWith("source=")) {
                        src = token.substring("source=".length()).trim();
                    } else if (token.startsWith("channel=")) {
                        chan = token.substring("channel=".length()).trim();
                    } else if (token.startsWith("proot-static:")) {
                        if (ver.isEmpty())
                            ver = token.substring("proot-static:".length()).trim();
                        if ("unknown".equals(src))
                            src = "alpine";
                    } else if (token.startsWith("gitlab-ci:")) {
                        if ("unknown".equals(src))
                            src = "gitlab";
                    } else if (token.startsWith("detected:") && ver.isEmpty()) {
                        ver = ProotReleaseResolver.extractVersionNumber(token);
                    }
                }
            } catch (IOException ignored) {
            }
        }
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if ((ver == null || ver.isEmpty()) && osName.contains("linux")
                && prootFile != null && prootFile.isFile() && prootFile.canExecute()) {
            String out = readProcessOutput(prootFile.getAbsolutePath(), "--version");
            String detected = ProotReleaseResolver.extractVersionNumber(out);
            if (!detected.isEmpty()) {
                ver = detected;
            }
        }
        if (ver == null || ver.isEmpty()) {
            ver = (prootFile != null && prootFile.isFile()) ? "installed" : "none";
        }
        return new String[] { ver, src, chan };
    }

    /**
     * Tìm hoặc cài đặt đúng binary PRoot theo môi trường:
     * - Termux: ưu tiên PRoot native của Termux ($PREFIX/bin/proot -> tự chạy pkg
     * install proot nếu thiếu), dự phòng proot-static.
     * - Docker / Linux thuần / WSL: ưu tiên proot-static >= 5.3 đúng ELF arch, dự
     * phòng hệ thống hoặc GitLab/Legacy.
     */
    public static File resolveProotExecutable(boolean allowDownloadOrInstall) throws Exception {
        HostProfile profile = HardwareProber.probeHost();
        String targetArch = profile.getCpuArch();

        if (profile.isTermux()) {
            File termuxProot = findTermuxNativeProot(profile);
            if (termuxProot != null) {
                return termuxProot;
            }
            if (allowDownloadOrInstall) {
                OutputLogger.info(I18n.t("provision.termux.installing"));
                if (tryInstallTermuxProot(profile)) {
                    termuxProot = findTermuxNativeProot(profile);
                    if (termuxProot != null) {
                        OutputLogger.success(I18n.t("provision.termux.installed", termuxProot.getAbsolutePath()));
                        return termuxProot;
                    }
                }
                OutputLogger.warning(I18n.t("provision.termux.pkg_fail", targetArch));
            }
        }

        File prootFile = resolveLocalProotBinary();
        File markerFile = resolveProotVersionMarkerFile();

        if (prootFile.exists() && prootFile.length() > 0 && isProotUsable(prootFile, markerFile, profile)) {
            if (!prootFile.canExecute()) {
                prootFile.setExecutable(true, false);
            }
            return prootFile;
        }

        if (!allowDownloadOrInstall) {
            File systemFallback = findSystemProotIfCompatible(targetArch);
            return systemFallback != null ? systemFallback : prootFile;
        }

        if (prootFile.exists() && prootFile.length() > 0) {
            OutputLogger.warning(I18n.t("provision.proot.mismatch", targetArch));
        } else {
            OutputLogger.warning(I18n.t("provision.proot.missing", targetArch));
        }

        try {
            installModernProot(prootFile, markerFile, profile);
            prootFile.setExecutable(true, false);
            OutputLogger.success(I18n.t("provision.proot.ready", targetArch));
            return prootFile;
        } catch (Exception downloadErr) {
            File systemFallback = findSystemProotIfCompatible(targetArch);
            if (systemFallback != null) {
                OutputLogger.warning(I18n.t("provision.proot.download_fail_fallback",
                        downloadErr.getMessage(), systemFallback.getAbsolutePath()));
                return systemFallback;
            }
            throw downloadErr;
        }
    }

    private static File findTermuxNativeProot(HostProfile profile) {
        String prefix = profile.getTermuxPrefix();
        String[] candidates = {
                prefix != null && !prefix.isEmpty() ? prefix + "/bin/proot" : "",
                "/data/data/com.termux/files/usr/bin/proot"
        };
        for (String path : candidates) {
            if (path.isEmpty()) {
                continue;
            }
            File f = new File(path);
            if (f.isFile() && f.length() > 0) {
                if (!f.canExecute()) {
                    f.setExecutable(true, false);
                }
                if (canExecuteProotVersion(f)) {
                    OutputLogger.info(I18n.t("provision.termux.using", f.getAbsolutePath()));
                    return f;
                }
            }
        }
        return null;
    }

    private static boolean tryInstallTermuxProot(HostProfile profile) {
        String prefix = profile.getTermuxPrefix();
        if (prefix == null || prefix.isEmpty()) {
            return false;
        }
        String pkgBin = new File(prefix, "bin/pkg").isFile() ? prefix + "/bin/pkg" : "pkg";
        String aptBin = new File(prefix, "bin/apt-get").isFile() ? prefix + "/bin/apt-get" : "apt-get";

        if (runPackageInstall(new String[] { pkgBin, "install", "-y", "proot" })) {
            return true;
        }
        runPackageInstall(new String[] { aptBin, "update" });
        return runPackageInstall(new String[] {
                aptBin, "install", "-y", "-o", "Dpkg::Options::=--force-confnew", "proot"
        });
    }

    private static boolean runPackageInstall(String[] cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
            pb.environment().put("APT_LISTCHANGES_FRONTEND", "none");
            Process proc = pb.start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.contains("Setting up") || line.contains("Unpacking") || line.contains("Err:")) {
                        OutputLogger.info("[Termux-pkg] " + line);
                    }
                }
            }
            if (!proc.waitFor(90, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return false;
            }
            return proc.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static File findSystemProotIfCompatible(String targetArch) {
        for (String path : new String[] { "/usr/bin/proot", "/usr/local/bin/proot", "/bin/proot" }) {
            File f = new File(path);
            if (f.isFile() && f.canExecute() && HardwareProber.isElfFileCompatibleWithArch(f.toPath(), targetArch)) {
                String out = readProcessOutput(f.getAbsolutePath(), "--version");
                if (supportsStatxProotVersion(out)) {
                    return f;
                }
            }
        }
        return null;
    }

    private static boolean isProotUsable(File prootFile, File markerFile, HostProfile profile) {
        if (profile.isLinuxKernel()
                && !HardwareProber.isElfFileCompatibleWithArch(prootFile.toPath(), profile.getCpuArch())) {
            OutputLogger.warning(I18n.t("provision.proot.old_arch", profile.getCpuArch()));
            return false;
        }
        return isProotUpToDate(prootFile, markerFile, profile.getCpuArch());
    }

    private static boolean isProotUpToDate(File prootFile, File markerFile, String targetArch) {
        if (markerFile.exists()) {
            try {
                String marker = Files.readString(markerFile.toPath(), StandardCharsets.UTF_8).trim();
                boolean statxOk = marker.contains("statx") || supportsStatxProotVersion(marker);
                boolean archOk = !marker.contains("arch=") || marker.contains("arch=" + targetArch);
                if (statxOk && archOk) {
                    return true;
                }
            } catch (IOException ignored) {
            }
        }

        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!osName.contains("linux")) {
            return true;
        }

        if (!prootFile.canExecute()) {
            prootFile.setExecutable(true, false);
        }
        String verText = readProcessOutput(prootFile.getAbsolutePath(), "--version");
        if (supportsStatxProotVersion(verText)) {
            writeProotMarkerQuietly(markerFile, "arch=" + targetArch + "|detected:" + verText.trim());
            return true;
        }
        return false;
    }

    private static File resolveProotVersionMarkerFile() {
        File canonical = resolveInRuntimeMjtDir(PROOT_VERSION_MARKER);
        File[] legacyCandidates = {
                resolveExecutableHelper(".mjt/proot-version"),
                resolveExecutableHelper(LEGACY_PROOT_VERSION_MARKER)
        };
        for (File legacy : legacyCandidates) {
            if (!canonical.exists() && legacy.isFile()) {
                File parent = canonical.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                try {
                    Files.move(legacy.toPath(), canonical.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    break;
                } catch (Exception ignored) {
                    return legacy;
                }
            }
        }
        return canonical;
    }

    private static void writeProotMarkerQuietly(File markerFile, String content) {
        try {
            File parent = markerFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Files.writeString(markerFile.toPath(), content, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    private static boolean canExecuteProotVersion(File prootBin) {
        try {
            ProcessBuilder pb = new ProcessBuilder(prootBin.getAbsolutePath(), "--version")
                    .redirectErrorStream(true);
            pb.environment().remove("LD_PRELOAD");
            Process proc = pb.start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                while (r.readLine() != null) {
                    // drain
                }
            }
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return false;
            }
            return proc.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readProcessOutput(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.environment().remove("LD_PRELOAD");
            Process proc = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return "";
            }
            return out.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean supportsStatxProotVersion(String versionText) {
        if (versionText == null || versionText.isEmpty()) {
            return false;
        }
        Matcher m = Pattern.compile("\\b(\\d+)\\.(\\d+)(?:\\.(\\d+))?\\b").matcher(versionText);
        while (m.find()) {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            if (major > 5 || (major == 5 && minor >= 3)) {
                return true;
            }
        }
        return false;
    }

    private static void installModernProot(File prootFile, File markerFile, HostProfile profile) throws Exception {
        if (prootFile.getParentFile() != null && !prootFile.getParentFile().exists()) {
            prootFile.getParentFile().mkdirs();
        }
        String arch = profile.getCpuArch();
        ProotConfig cfg = ProotConfigManager.getConfig();
        OutputLogger.info(I18n.t("provision.proot.connecting_repo", arch)
                + " (" + profile.getEnvironment().getDisplayName()
                + " | channel=" + cfg.getChannel() + " | source=" + cfg.getSource() + ")");

        // 0. Custom download URL (when configured in config/proot-config.conf)
        Exception customError = null;
        if (cfg.hasCustomDownloadUrl() || "custom".equals(cfg.getSource())) {
            try {
                ProotReleaseInfo ref = ("custom".equals(cfg.getSource()))
                        ? null
                        : safeResolveGitHubForTemplate(cfg, arch);
                ProotReleaseInfo customRel = ProotReleaseResolver.buildCustomReleaseInfo(cfg, arch, cfg.getChannel(),
                        ref);
                if (!customRel.getDownloadUrl().toLowerCase(Locale.ROOT).contains("github.com")
                        && !customRel.getDownloadUrl().toLowerCase(Locale.ROOT).contains("githubusercontent.com")) {
                    OutputLogger.info(I18n.t("provision.proot.github_preferred_note"));
                }
                String installedVer = installFromReleaseInfo(customRel, prootFile, arch);
                writeStructuredProotMarker(markerFile, arch, installedVer, cfg.getChannel(), customRel.getSource());
                return;
            } catch (Exception e) {
                customError = e;
                if ("custom".equals(cfg.getSource())) {
                    throw e;
                }
                OutputLogger.warning(I18n.t("provision.proot.custom_warn", e.getMessage()));
            }
        }

        // 1. Prioritized Source: GitHub Releases (when source is "github" or "auto")
        Exception githubError = null;
        if ("github".equals(cfg.getSource()) || "auto".equals(cfg.getSource())) {
            try {
                ProotReleaseInfo ghRel = ProotReleaseResolver.resolvePreferredRelease(cfg, profile, arch);
                if (ghRel != null && !ghRel.getDownloadUrl().isEmpty()
                        && ghRel.getSource().contains("github")) {
                    String installedVer = installFromReleaseInfo(ghRel, prootFile, arch);
                    writeStructuredProotMarker(markerFile, arch, installedVer, ghRel.getChannel(), ghRel.getSource());
                    return;
                }
            } catch (Exception e) {
                githubError = e;
                OutputLogger.warning(I18n.t("provision.proot.github_warn", e.getMessage()));
            }
        }

        // 2. Alpine proot-static (edge for dev/nightly, v3.24 for stable/beta)
        Exception alpineError = null;
        if (!"gitlab".equals(cfg.getSource())) {
            try {
                String repoBase = ("dev".equals(cfg.getChannel()) || "nightly".equals(cfg.getChannel()))
                        ? ProotReleaseResolver.ALPINE_EDGE_BASE
                        : ProotReleaseResolver.ALPINE_STABLE_BASE;
                String apkVer = fetchAlpineApkBinary(repoBase, "community", "proot-static", "usr/bin/proot.static",
                        arch, prootFile, "PRoot Static", 100_000);
                writeStructuredProotMarker(markerFile, arch, apkVer, cfg.getChannel(), "alpine");
                return;
            } catch (Exception e) {
                alpineError = e;
                if ("alpine".equals(cfg.getSource())) {
                    if (customError != null)
                        e.addSuppressed(customError);
                    throw e;
                }
                OutputLogger.warning(I18n.t("provision.proot.alpine_warn", e.getMessage()));
            }
        }

        // 3. Official GitLab CI x86_64 fallback
        if ("x86_64".equals(arch)) {
            File tmpGitLab = new File(prootFile.getParentFile(), prootFile.getName() + ".gitlab.tmp");
            try {
                downloadFile(PROOT_GITLAB_X64_URL, tmpGitLab.toPath(), "PRoot (GitLab CI)");
                if (HardwareProber.isElfFileCompatibleWithArch(tmpGitLab.toPath(), arch)
                        && verifyBinaryRunsIfLinux(tmpGitLab)) {
                    Files.move(tmpGitLab.toPath(), prootFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    String detVer = detectInstalledVersionQuiet(prootFile, cfg.getChannel());
                    writeStructuredProotMarker(markerFile, arch, detVer, cfg.getChannel(), "gitlab");
                    return;
                }
            } catch (Exception e) {
                if ("gitlab".equals(cfg.getSource())) {
                    if (customError != null)
                        e.addSuppressed(customError);
                    throw e;
                }
                OutputLogger.warning(I18n.t("provision.proot.gitlab_warn", e.getMessage()));
            } finally {
                try {
                    Files.deleteIfExists(tmpGitLab.toPath());
                } catch (IOException ignored) {
                }
            }
        }

        // 4. Legacy static mirror fallback
        File tmpLegacy = new File(prootFile.getParentFile(), prootFile.getName() + ".legacy.tmp");
        try {
            String legacyUrl = fetchLegacyProotUrl(arch);
            downloadFile(legacyUrl, tmpLegacy.toPath(), "PRoot (Legacy Fallback)");
            if (!HardwareProber.isElfFileCompatibleWithArch(tmpLegacy.toPath(), arch)) {
                throw new IOException(I18n.t("provision.proot.elf_mismatch", arch));
            }
            Files.move(tmpLegacy.toPath(), prootFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            String detVer = detectInstalledVersionQuiet(prootFile, "5.3.0");
            writeStructuredProotMarker(markerFile, arch, detVer, cfg.getChannel(), "legacy");
        } catch (Exception legacyErr) {
            if (customError != null)
                legacyErr.addSuppressed(customError);
            if (githubError != null)
                legacyErr.addSuppressed(githubError);
            if (alpineError != null)
                legacyErr.addSuppressed(alpineError);
            throw legacyErr;
        } finally {
            try {
                Files.deleteIfExists(tmpLegacy.toPath());
            } catch (IOException ignored) {
            }
        }
    }

    private static ProotReleaseInfo safeResolveGitHubForTemplate(ProotConfig cfg, String arch) {
        try {
            ProotConfig ghProbeCfg = new ProotConfig(cfg.getVersion(), cfg.getChannel(), "github", "",
                    false, false, cfg.getAutoBootOs(), cfg.isDebianFrontendNoninteractive(), cfg.getProotSeccomp());
            return ProotReleaseResolver.resolvePreferredRelease(ghProbeCfg, null, arch);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String installFromReleaseInfo(ProotReleaseInfo rel, File targetProot, String arch) throws Exception {
        File dlTmp = new File(targetProot.getParentFile(), targetProot.getName() + ".dl.tmp");
        File binTmp = new File(targetProot.getParentFile(), targetProot.getName() + ".bin.tmp");
        try {
            String label = "PRoot " + rel.getVersion() + " (" + rel.getSource() + ")";
            downloadFile(rel.getDownloadUrl(), dlTmp.toPath(), label);
            ProotReleaseResolver.verifySha256IfAvailable(dlTmp.toPath(), rel.getChecksumUrl(), rel.getAssetName());
            byte[] elfBytes = ProotReleaseResolver.extractExecutablePayload(dlTmp, rel.getDownloadUrl());
            Files.write(binTmp.toPath(), elfBytes);
            if (!HardwareProber.isElfFileCompatibleWithArch(binTmp.toPath(), arch)) {
                throw new IOException(I18n.t("provision.proot.elf_mismatch", arch));
            }
            if (!verifyBinaryRunsIfLinux(binTmp)) {
                throw new IOException(I18n.t("provision.proot.exec_probe_fail", rel.getSource()));
            }
            Files.move(binTmp.toPath(), targetProot.toPath(), StandardCopyOption.REPLACE_EXISTING);
            targetProot.setExecutable(true, false);
            String detected = detectInstalledVersionQuiet(targetProot, rel.getVersion());
            return !detected.isEmpty() ? detected : rel.getVersion();
        } finally {
            try {
                Files.deleteIfExists(dlTmp.toPath());
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(binTmp.toPath());
            } catch (IOException ignored) {
            }
        }
    }

    private static boolean verifyBinaryRunsIfLinux(File binFile) {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!osName.contains("linux")) {
            return true;
        }
        binFile.setExecutable(true, false);
        return canExecuteProotVersion(binFile);
    }

    private static String detectInstalledVersionQuiet(File prootFile, String fallback) {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.contains("linux") && prootFile.isFile()) {
            prootFile.setExecutable(true, false);
            String out = readProcessOutput(prootFile.getAbsolutePath(), "--version");
            String parsed = ProotReleaseResolver.extractVersionNumber(out);
            if (!parsed.isEmpty()) {
                return parsed;
            }
        }
        return fallback != null ? fallback : "";
    }

    private static void writeStructuredProotMarker(File markerFile, String arch, String version,
            String channel, String source) {
        String content = "arch=" + arch
                + "|version=" + (version != null ? version : "unknown")
                + "|channel=" + (channel != null ? channel : "stable")
                + "|source=" + (source != null ? source : "github")
                + "|statx";
        writeProotMarkerQuietly(markerFile, content);
    }

    private static String fetchAlpineApkBinary(String repoSection, String packageName, String innerBinaryPath,
            String normalizedArch, File targetFile, String displayPrefix,
            int minBytes) throws Exception {
        return fetchAlpineApkBinary(ALPINE_REPO_BASE, repoSection, packageName, innerBinaryPath,
                normalizedArch, targetFile, displayPrefix, minBytes);
    }

    private static String fetchAlpineApkBinary(String repoBase, String repoSection, String packageName,
            String innerBinaryPath,
            String normalizedArch, File targetFile, String displayPrefix,
            int minBytes) throws Exception {
        String alpineArch = toAlpineArch(normalizedArch);
        String repoUrl = repoBase + repoSection + "/" + alpineArch + "/";
        if (targetFile.getParentFile() != null && !targetFile.getParentFile().exists()) {
            targetFile.getParentFile().mkdirs();
        }
        File tmpDir = resolveInRuntimeMjtDir("tmp");
        if (!tmpDir.exists()) {
            tmpDir.mkdirs();
        }

        File indexGzFile = new File(tmpDir, packageName + "-apkindex.tmp.tar.gz");
        File apkFile = new File(tmpDir, packageName + ".tmp.apk");
        File extractedTmp = new File(tmpDir, targetFile.getName() + ".extract.tmp");

        try {
            downloadFile(repoUrl + "APKINDEX.tar.gz", indexGzFile.toPath(), displayPrefix + " APKINDEX");
            byte[] indexBytes;
            try (InputStream is = new BufferedInputStream(Files.newInputStream(indexGzFile.toPath()))) {
                indexBytes = extractTarGzEntry(is, "APKINDEX");
            }
            if (indexBytes == null) {
                throw new IOException(I18n.t("provision.alpine.apkindex_missing", repoSection, alpineArch));
            }

            String version = parseApkPackageVersion(new String(indexBytes, StandardCharsets.UTF_8), packageName);
            if (version == null) {
                throw new IOException(I18n.t("provision.alpine.pkg_missing", packageName, alpineArch));
            }

            String apkName = packageName + "-" + version + ".apk";
            downloadFile(repoUrl + apkName, apkFile.toPath(), displayPrefix + " " + version);

            byte[] binBytes;
            try (InputStream is = new BufferedInputStream(Files.newInputStream(apkFile.toPath()))) {
                binBytes = extractTarGzEntry(is, innerBinaryPath);
            }
            if (binBytes == null || binBytes.length < minBytes) {
                throw new IOException(I18n.t("provision.alpine.extract_fail", innerBinaryPath, apkName));
            }

            Files.write(extractedTmp.toPath(), binBytes);
            if (!HardwareProber.isElfFileCompatibleWithArch(extractedTmp.toPath(), normalizedArch)) {
                throw new IOException(I18n.t("provision.alpine.elf_mismatch", innerBinaryPath, normalizedArch));
            }
            Files.move(extractedTmp.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return version;
        } finally {
            try {
                Files.deleteIfExists(indexGzFile.toPath());
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(apkFile.toPath());
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(extractedTmp.toPath());
            } catch (IOException ignored) {
            }
        }
    }

    private static String toAlpineArch(String normalizedArch) {
        if ("aarch64".equals(normalizedArch))
            return "aarch64";
        if ("x86".equals(normalizedArch))
            return "x86";
        if ("armv7".equals(normalizedArch) || "arm".equals(normalizedArch))
            return "armv7";
        if ("armhf".equals(normalizedArch))
            return "armhf";
        return "x86_64";
    }

    /**
     * Phân tích file APKINDEX dạng văn bản của Alpine để lấy phiên bản (V:) của gói
     * cần tìm (P:).
     */
    public static String parseApkPackageVersion(String apkIndexText, String packageName) {
        if (apkIndexText == null || packageName == null) {
            return null;
        }
        String currentPkg = null;
        String currentVer = null;
        for (String line : apkIndexText.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                if (packageName.equals(currentPkg) && currentVer != null && !currentVer.isEmpty()) {
                    return currentVer;
                }
                currentPkg = null;
                currentVer = null;
            } else if (trimmed.startsWith("P:")) {
                currentPkg = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("V:")) {
                currentVer = trimmed.substring(2).trim();
            }
        }
        if (packageName.equals(currentPkg) && currentVer != null && !currentVer.isEmpty()) {
            return currentVer;
        }
        return null;
    }

    /**
     * Trích xuất một file mục tiêu từ luồng .tar.gz hoặc .apk của Alpine
     * (hỗ trợ nhiều luồng gzip nối tiếp và PAX extended header 'x').
     */
    public static byte[] extractTarGzEntry(InputStream rawGzInput, String targetPath) throws IOException {
        String normalizedTarget = targetPath.startsWith("./") ? targetPath.substring(2) : targetPath;
        try (GZIPInputStream gzis = new GZIPInputStream(rawGzInput, 8192)) {
            byte[] header = new byte[512];
            String paxPathOverride = null;

            while (true) {
                int read = readFullyOrEof(gzis, header);
                if (read == 0) {
                    return null;
                }
                if (read < 512) {
                    return null;
                }
                if (isAllZeroBlock(header)) {
                    // Alpine .apk gồm nhiều stream tar.gz nối tiếp nhau → bỏ qua block đệm 0 để đọc
                    // stream kế tiếp
                    continue;
                }

                String name = readTarString(header, 0, 100);
                String prefix = readTarString(header, 345, 155);
                String fullName = prefix.isEmpty() ? name : prefix + "/" + name;
                if (paxPathOverride != null) {
                    fullName = paxPathOverride;
                    paxPathOverride = null;
                }
                if (fullName.startsWith("./")) {
                    fullName = fullName.substring(2);
                }

                byte typeFlag = header[156];
                long size = parseTarSize(header, 124, 12);
                long paddedSize = ((size + 511L) / 512L) * 512L;

                if (typeFlag == 'x') {
                    byte[] paxBytes = readExactBytes(gzis, (int) size);
                    long rem = paddedSize - size;
                    if (rem > 0)
                        skipFully(gzis, rem);
                    String parsedPath = parsePaxPath(new String(paxBytes, StandardCharsets.UTF_8));
                    if (parsedPath != null) {
                        paxPathOverride = parsedPath;
                    }
                    continue;
                }

                boolean isRegularFile = (typeFlag == '0' || typeFlag == 0);
                if (isRegularFile && normalizedTarget.equals(fullName)) {
                    return readExactBytes(gzis, (int) size);
                }

                if (paddedSize > 0) {
                    skipFully(gzis, paddedSize);
                }
            }
        }
    }

    private static String parsePaxPath(String paxRecord) {
        for (String line : paxRecord.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                int sp = line.indexOf(' ');
                if (sp > 0 && sp < eq) {
                    String key = line.substring(sp + 1, eq).trim();
                    if ("path".equals(key)) {
                        return line.substring(eq + 1);
                    }
                }
            }
        }
        return null;
    }

    private static int readFullyOrEof(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int r = in.read(buf, total, buf.length - total);
            if (r == -1) {
                return total;
            }
            total += r;
        }
        return total;
    }

    private static byte[] readExactBytes(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int total = 0;
        while (total < length) {
            int r = in.read(out, total, length - total);
            if (r == -1) {
                throw new EOFException(I18n.t("provision.tar.eof", length, total));
            }
            total += r;
        }
        return out;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        byte[] scratch = new byte[4096];
        long remaining = bytes;
        while (remaining > 0) {
            int toRead = (int) Math.min(scratch.length, remaining);
            int r = in.read(scratch, 0, toRead);
            if (r == -1) {
                return;
            }
            remaining -= r;
        }
    }

    private static boolean isAllZeroBlock(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String readTarString(byte[] header, int offset, int length) {
        int end = offset;
        int limit = offset + length;
        while (end < limit && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static long parseTarSize(byte[] header, int offset, int length) {
        if ((header[offset] & 0x80) != 0) {
            long val = 0;
            for (int i = 1; i < length; i++) {
                val = (val << 8) | (header[offset + i] & 0xFFL);
            }
            return val;
        }
        String str = readTarString(header, offset, length).trim();
        if (str.isEmpty()) {
            return 0L;
        }
        return Long.parseLong(str, 8);
    }

    /**
     * Kiểm tra một thư mục Rootfs có chứa đầy đủ cấu trúc tối thiểu (/etc và shell
     * đích) hay không.
     * Dùng LinkOption.NOFOLLOW_LINKS để không bị lỗi với symlink tuyệt đối (VD:
     * Debian/Alpine) ngoài chroot.
     */
    public static boolean isRootfsHealthy(File rootfsDir, String shellPath) {
        if (rootfsDir == null || !rootfsDir.isDirectory()) {
            return false;
        }
        File etcDir = new File(rootfsDir, "etc");
        if (!etcDir.isDirectory()) {
            return false;
        }
        String relShell = (shellPath == null || shellPath.trim().isEmpty())
                ? "bin/sh"
                : (shellPath.startsWith("/") ? shellPath.substring(1) : shellPath);

        if (existsNoFollow(rootfsDir, relShell) || existsNoFollow(rootfsDir, "usr/" + relShell)) {
            return true;
        }
        return existsNoFollow(rootfsDir, "bin/sh") || existsNoFollow(rootfsDir, "usr/bin/sh");
    }

    private static boolean existsNoFollow(File base, String relativePath) {
        return Files.exists(new File(base, relativePath).toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Xóa đệ quy an toàn, không bao giờ đi theo symbolic link ra ngoài Rootfs.
     */
    public static void deleteRecursively(File file) {
        if (file == null) {
            return;
        }
        Path path = file.toPath();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isSymbolicLink(path) && Files.isDirectory(path)) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    // ==========================================
    // CÁC HÀM HỖ TRỢ (HELPER METHODS)
    // ==========================================

    private static void extractArchive(File archiveFile, File stagingDir) throws Exception {
        String archiveArg = archiveFile.getAbsolutePath();
        String stagingArg = stagingDir.getAbsolutePath();
        String lower = archiveFile.getName().toLowerCase(Locale.ROOT);

        ProcessBuilder pb;
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) {
            pb = buildTarXzExtractor(archiveArg, stagingArg);
        } else {
            pb = new ProcessBuilder("tar", "-xf", archiveArg, "-C", stagingArg);
        }

        pb.directory(MjtPaths.getBaseDir()).redirectErrorStream(true);
        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (output.length() < 1500) {
                    output.append(line).append('\n');
                }
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            String detail = output.toString().trim();
            if (detail.contains("truncated") || detail.contains("unexpected EOF")
                    || detail.contains("File format not recognized")
                    || detail.contains("corrupt")) {
                archiveFile.delete();
            }
            throw new RuntimeException(I18n.t("provision.rootfs.extract_err", exitCode)
                    + (detail.isEmpty() ? "" : " | " + detail));
        }
    }

    private static ProcessBuilder buildTarXzExtractor(String archiveName, String stagingName) throws Exception {
        if (hasHostBinary("xz")) {
            return new ProcessBuilder("tar", "-xf", archiveName, "-C", stagingName);
        }

        if (hasHostCommand("busybox unxz --help >/dev/null 2>&1")) {
            OutputLogger.info(I18n.t("provision.xz.busybox"));
            return new ProcessBuilder("/bin/sh", "-c",
                    "busybox unxz -c \"$1\" | tar -xf - -C \"$2\"",
                    "_", archiveName, stagingName);
        }

        if (hasHostCommand("python3 -c \"import lzma\" >/dev/null 2>&1")) {
            OutputLogger.info(I18n.t("provision.xz.python"));
            return new ProcessBuilder("/bin/sh", "-c",
                    "python3 -c 'import lzma,sys,shutil; f=lzma.open(sys.argv[1]); shutil.copyfileobj(f,sys.stdout.buffer)' \"$1\" | tar -xf - -C \"$2\"",
                    "_", archiveName, stagingName);
        }

        String arch = HardwareProber.getSystemArchitecture();
        File busyboxBin = resolveInRuntimeMjtDir("busybox");
        File[] legacyBusyboxes = {
                resolveExecutableHelper(".mjt/busybox"),
                resolveExecutableHelper(".mjt-busybox")
        };
        for (File legacyBusybox : legacyBusyboxes) {
            if (!busyboxBin.exists() && legacyBusybox.isFile()) {
                File bbParent = busyboxBin.getParentFile();
                if (bbParent != null && !bbParent.exists()) {
                    bbParent.mkdirs();
                }
                try {
                    Files.move(legacyBusybox.toPath(), busyboxBin.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    break;
                } catch (IOException ignored) {
                }
            }
        }
        if (busyboxBin.getParentFile() != null && !busyboxBin.getParentFile().exists()) {
            busyboxBin.getParentFile().mkdirs();
        }
        boolean validBusybox = busyboxBin.exists() && busyboxBin.length() > 0
                && HardwareProber.isElfFileCompatibleWithArch(busyboxBin.toPath(), arch);
        if (!validBusybox) {
            OutputLogger.warning(I18n.t("provision.xz.downloading", arch));
            try {
                fetchAlpineApkBinary("main", "busybox-static", "bin/busybox.static",
                        arch, busyboxBin, "BusyBox Static", 100_000);
            } catch (Exception alpineErr) {
                String fallbackUrl = "x86_64".equals(arch)
                        ? STATIC_BUSYBOX_X64_URL
                        : ("x86".equals(arch) ? STATIC_BUSYBOX_X86_URL : null);
                if (fallbackUrl == null) {
                    throw alpineErr;
                }
                downloadFile(fallbackUrl, busyboxBin.toPath(), "BusyBox (unxz)");
            }
        }
        if (!busyboxBin.canExecute()) {
            busyboxBin.setExecutable(true, false);
        }
        return new ProcessBuilder("/bin/sh", "-c",
                "\"$1\" unxz -c \"$2\" | tar -xf - -C \"$3\"",
                "_", busyboxBin.getAbsolutePath(), archiveName, stagingName);
    }

    private static boolean hasHostBinary(String binName) {
        return hasHostCommand("command -v " + binName + " >/dev/null 2>&1");
    }

    public static boolean hasHostCommand(String shellTest) {
        try {
            Process p = new ProcessBuilder("/bin/sh", "-c", shellTest)
                    .redirectErrorStream(true)
                    .start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static DistroManifest resolveDistroSelection(String input) throws Exception {
        List<DistroManifest> distros = DistroManager.getAvailableDistros();
        String trimmed = input != null ? input.trim() : "";
        if (!trimmed.isEmpty()) {
            try {
                int idx = Integer.parseInt(trimmed);
                if (idx >= 1 && idx <= distros.size()) {
                    return distros.get(idx - 1);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return getManifestById(trimmed);
    }

    public static DistroManifest getManifestById(String id) throws Exception {
        List<DistroManifest> distros = DistroManager.getAvailableDistros();
        String query = (id == null) ? "" : id.trim();
        if (query.isEmpty()) {
            query = DistroManager.getDefaultDistroId();
        }

        // 1. Khớp chính xác theo ID (không phân biệt hoa/thường)
        for (DistroManifest d : distros) {
            if (d.getId().equalsIgnoreCase(query)) {
                return d;
            }
        }

        // 2. Khớp alias thân thiện (alpine / alpine-latest / ubuntu / debian)
        String lower = query.toLowerCase(Locale.ROOT);
        String familyPrefix;
        if ("alpine".equals(lower) || "alpine-latest".equals(lower)) {
            familyPrefix = "alpine";
        } else if ("ubuntu".equals(lower) || "ubuntu-latest".equals(lower)) {
            familyPrefix = "ubuntu";
        } else if ("debian".equals(lower) || "debian-latest".equals(lower)) {
            familyPrefix = "debian";
        } else {
            familyPrefix = lower;
        }

        for (DistroManifest d : distros) {
            if (d.getId().toLowerCase(Locale.ROOT).startsWith(familyPrefix)) {
                if (!d.getId().equalsIgnoreCase(query)) {
                    OutputLogger.info(I18n.t("provision.alias.mapped", query, d.getId()));
                }
                return d;
            }
        }

        StringBuilder validIds = new StringBuilder();
        for (DistroManifest d : distros) {
            if (validIds.length() > 0)
                validIds.append(", ");
            validIds.append(d.getId());
        }
        throw new RuntimeException(I18n.t("provision.distro.not_found", query) + " [" + validIds + "]");
    }

    public static void downloadFile(String url, Path target, String taskName) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url)).GET().build();

        // Tải về dạng InputStream để theo dõi tiến trình
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            throw new IOException(I18n.t("provision.http.rejected", response.statusCode()));
        }

        long totalBytes = response.headers().firstValueAsLong("Content-Length").orElse(-1);
        Path tempTarget = target.resolveSibling(target.getFileName().toString() + ".part");
        OutputLogger.resetProgress();

        boolean completed = false;
        try {
            try (InputStream in = response.body();
                    OutputStream out = Files.newOutputStream(tempTarget)) {
                byte[] buffer = new byte[8192];
                long downloadedBytes = 0;
                int bytesRead;

                while ((bytesRead = in.read(buffer)) != -1) {
                    out.write(buffer, 0, bytesRead);
                    downloadedBytes += bytesRead;
                    OutputLogger.printProgress(taskName, downloadedBytes, totalBytes);
                }
            }
            if (Files.size(tempTarget) <= 0) {
                throw new IOException(I18n.t("provision.download.empty", taskName));
            }
            Files.move(tempTarget, target, StandardCopyOption.REPLACE_EXISTING);
            completed = true;
        } finally {
            if (!completed) {
                try {
                    Files.deleteIfExists(tempTarget);
                } catch (IOException ignored) {
                }
            }
        }

        OutputLogger.finishProgress();
        OutputLogger.success(I18n.t("provision.download.done", taskName));
    }

    private static String fetchLegacyProotUrl(String arch) {
        if (arch.equals("x86_64") || arch.equals("amd64") || arch.equals("x64")) {
            return "https://raw.githubusercontent.com/proot-me/proot-static-build/master/static/proot-x86_64";
        } else if (arch.equals("x86") || arch.equals("i386")) {
            return "https://raw.githubusercontent.com/proot-me/proot-static-build/master/static/proot-x86";
        } else if (arch.equals("aarch64") || arch.equals("arm64")) {
            return "https://raw.githubusercontent.com/proot-me/proot-static-build/master/static/proot-arm64";
        } else if (arch.equals("armv8") || arch.equals("armv7l") || arch.equals("armv6l")
                || arch.equals("armhf") || arch.equals("arm") || arch.equals("armv7")) {
            return "https://raw.githubusercontent.com/proot-me/proot-static-build/master/static/proot-arm";
        }

        throw new RuntimeException(I18n.t("provision.arch.unsupported", arch));
    }
}
