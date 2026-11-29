package com.mjt.box.provision;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.config.MjtPaths;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public class DistroProvisioner {

    private static final String STATIC_BUSYBOX_X64_URL =
            "https://busybox.net/downloads/binaries/1.35.0-x86_64-linux-musl/busybox";
    private static final String ALPINE_COMMUNITY_BASE =
            "https://dl-cdn.alpinelinux.org/alpine/v3.24/community/";
    private static final String PROOT_GITLAB_X64_URL =
            "https://proot.gitlab.io/proot/bin/proot";
    private static final String PROOT_VERSION_MARKER = ".mjt-proot-version";

    /**
     * Hàm lõi điều phối toàn bộ luồng cài đặt
     * @return Mảng 2 phần tử: [Tên_Thư_mục_Rootfs, Đường_dẫn_Shell]
     */
    public static String[] install(String distroId) throws Exception {
        // 1. Đối chiếu ID để lấy khuôn mẫu (Manifest)
        DistroManifest manifest = getManifestById(distroId);

        OutputLogger.info("Bắt đầu tiến trình cấp phát tài nguyên cho: " + manifest.getDisplayName());

        // 2. Chuẩn bị lõi thực thi PRoot (ưu tiên bản 5.4+ hỗ trợ statx cho Java 21/25)
        ensureCompatibleProot();

        // 3. Chuẩn bị Hệ thống tệp gốc (Rootfs)
        String targetDirName = manifest.getId() + "-fs";
        File rootfsDir = MjtPaths.resolve(targetDirName);

        if (rootfsDir.exists() && !isRootfsHealthy(rootfsDir, manifest.getShellPath())) {
            OutputLogger.warning("Phát hiện thư mục Rootfs bị lỗi hoặc giải nén dở ("
                    + targetDirName + "). Đang dọn sạch để cài đặt lại...");
            deleteRecursively(rootfsDir);
        }

        if (!isRootfsHealthy(rootfsDir, manifest.getShellPath())) {
            // Lấy URL và trích xuất tên file (VD: ubuntu-base.tar.gz)
            String rootfsUrl = manifest.getDownloadUrl();
            String fileName = rootfsUrl.substring(rootfsUrl.lastIndexOf('/') + 1);
            File archiveFile = MjtPaths.resolve(fileName);

            if (!archiveFile.exists() || archiveFile.length() == 0) {
                OutputLogger.info("Đang kết nối đến máy chủ kho lưu trữ gốc...");
                downloadFile(rootfsUrl, archiveFile.toPath(), manifest.getDisplayName());
            }

            // Giải nén vào thư mục tạm .tmp, chỉ đổi tên thành rootfsDir sau khi xác minh thành công
            OutputLogger.info("Đang bung nén không gian bộ nhớ (Quá trình này có thể mất vài phút)...");
            File stagingDir = MjtPaths.resolve(targetDirName + ".tmp");
            deleteRecursively(stagingDir);
            stagingDir.mkdirs();

            boolean extractedOk = false;
            try {
                extractArchive(archiveFile, stagingDir);
                if (!isRootfsHealthy(stagingDir, manifest.getShellPath())) {
                    throw new RuntimeException("Giải nén kết thúc nhưng không tìm thấy hệ thống tệp gốc hoặc shell ("
                            + manifest.getShellPath() + ").");
                }
                Files.move(stagingDir.toPath(), rootfsDir.toPath(), StandardCopyOption.REPLACE_EXISTING);
                extractedOk = true;
            } finally {
                if (!extractedOk) {
                    deleteRecursively(stagingDir);
                }
            }
            OutputLogger.success("Khởi tạo không gian hệ điều hành thành công.");

            // Dọn dẹp rác (Xóa file nén sau khi bung xong để tiết kiệm dung lượng)
            archiveFile.delete();
        }

        return new String[]{targetDirName, manifest.getShellPath()};
    }

    /**
     * Kiểm tra lõi PRoot đã tồn tại và đạt phiên bản >= 5.3 (hỗ trợ syscall statx cho Java 21/25 trên Alpine/Debian).
     * Nếu đang là bản PRoot cũ hơn, tự động nâng cấp lên proot-static mới nhất.
     */
    public static void ensureCompatibleProot() throws Exception {
        File prootFile = MjtPaths.resolve("proot");
        File markerFile = MjtPaths.resolve(PROOT_VERSION_MARKER);

        if (prootFile.exists() && prootFile.length() > 0 && isProotUpToDate(prootFile, markerFile)) {
            if (!prootFile.canExecute()) {
                prootFile.setExecutable(true, false);
            }
            return;
        }

        if (prootFile.exists() && prootFile.length() > 0) {
            OutputLogger.warning("Phát hiện lõi PRoot cũ chưa hỗ trợ syscall statx (dễ lỗi Java trên Alpine/Debian). Đang nâng cấp...");
        } else {
            OutputLogger.warning("Thiếu lõi PRoot. Đang truy xuất PRoot mới (hỗ trợ statx)...");
        }

        installModernProot(prootFile, markerFile);
        prootFile.setExecutable(true, false);
        OutputLogger.success("Đã sẵn sàng lõi ảo hóa PRoot (hỗ trợ Java 11/17/21/25).");
    }

    /**
     * Phiên bản không làm gián đoạn khởi động nếu đã có proot cũ mà máy đang mất mạng.
     */
    public static void ensureCompatibleProotIfPresent() {
        File prootFile = MjtPaths.resolve("proot");
        if (!prootFile.exists() || prootFile.length() == 0) {
            return;
        }
        try {
            ensureCompatibleProot();
        } catch (Exception e) {
            OutputLogger.warning("Không thể nâng cấp PRoot tự động (sẽ dùng bản hiện có): " + e.getMessage());
        }
    }

    private static boolean isProotUpToDate(File prootFile, File markerFile) {
        if (markerFile.exists()) {
            try {
                String marker = Files.readString(markerFile.toPath(), StandardCharsets.UTF_8).trim();
                if (marker.contains("statx") || supportsStatxProotVersion(marker)) {
                    return true;
                }
            } catch (IOException ignored) {
            }
        }

        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!osName.contains("linux")) {
            return true;
        }

        try {
            if (!prootFile.canExecute()) {
                prootFile.setExecutable(true, false);
            }
            Process proc = new ProcessBuilder(prootFile.getAbsolutePath(), "--version")
                    .redirectErrorStream(true)
                    .start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            proc.waitFor(3, TimeUnit.SECONDS);
            String verText = out.toString();
            if (supportsStatxProotVersion(verText)) {
                Files.writeString(markerFile.toPath(), "detected:" + verText.trim(), StandardCharsets.UTF_8);
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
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

    private static void installModernProot(File prootFile, File markerFile) throws Exception {
        String arch = HardwareProber.getSystemArchitecture();
        OutputLogger.info("Đang kết nối kho lưu trữ lõi PRoot cho CPU: " + arch);

        // 1. Ưu tiên proot-static (v5.4.0+) từ kho Alpine Community (hỗ trợ cả x86_64, aarch64, armv7, x86)
        Exception alpineError = null;
        try {
            String apkVer = fetchAlpineStaticProot(arch, prootFile);
            Files.writeString(markerFile.toPath(), "proot-static:" + apkVer, StandardCharsets.UTF_8);
            return;
        } catch (Exception e) {
            alpineError = e;
            OutputLogger.warning("Không lấy được proot-static từ Alpine CDN (" + e.getMessage() + "), thử nguồn dự phòng...");
        }

        // 2. Dự phòng x86_64 từ GitLab CI chính thức của PRoot (hỗ trợ statx)
        if ("x86_64".equals(arch)) {
            try {
                downloadFile(PROOT_GITLAB_X64_URL, prootFile.toPath(), "Lõi PRoot (GitLab CI)");
                if (isElfBinary(prootFile.toPath())) {
                    Files.writeString(markerFile.toPath(), "gitlab-ci:statx", StandardCharsets.UTF_8);
                    return;
                }
            } catch (Exception e) {
                OutputLogger.warning("Nguồn PRoot GitLab CI tạm thời lỗi: " + e.getMessage());
            }
        }

        // 3. Dự phòng cuối cùng từ mirror tĩnh cũ
        try {
            String legacyUrl = fetchLegacyProotUrl(arch);
            downloadFile(legacyUrl, prootFile.toPath(), "Lõi PRoot (Legacy Fallback)");
            Files.writeString(markerFile.toPath(), "legacy", StandardCharsets.UTF_8);
        } catch (Exception legacyErr) {
            if (alpineError != null) {
                legacyErr.addSuppressed(alpineError);
            }
            throw legacyErr;
        }
    }

    private static String fetchAlpineStaticProot(String normalizedArch, File prootTarget) throws Exception {
        String alpineArch = toAlpineArch(normalizedArch);
        String repoUrl = ALPINE_COMMUNITY_BASE + alpineArch + "/";
        File indexGzFile = MjtPaths.resolve(".mjt-apkindex.tmp.tar.gz");
        File apkFile = MjtPaths.resolve(".mjt-proot.tmp.apk");
        File extractedTmp = MjtPaths.resolve("proot.tmp");

        try {
            downloadFile(repoUrl + "APKINDEX.tar.gz", indexGzFile.toPath(), "Chỉ mục PRoot (Alpine)");
            byte[] indexBytes;
            try (InputStream is = new BufferedInputStream(Files.newInputStream(indexGzFile.toPath()))) {
                indexBytes = extractTarGzEntry(is, "APKINDEX");
            }
            if (indexBytes == null) {
                throw new IOException("Không tìm thấy APKINDEX trong kho Alpine " + alpineArch);
            }

            String version = parseApkPackageVersion(new String(indexBytes, StandardCharsets.UTF_8), "proot-static");
            if (version == null) {
                throw new IOException("Không tìm thấy gói proot-static cho kiến trúc " + alpineArch);
            }

            String apkName = "proot-static-" + version + ".apk";
            downloadFile(repoUrl + apkName, apkFile.toPath(), "PRoot Static " + version);

            byte[] prootBinary;
            try (InputStream is = new BufferedInputStream(Files.newInputStream(apkFile.toPath()))) {
                prootBinary = extractTarGzEntry(is, "usr/bin/proot.static");
            }
            if (prootBinary == null || prootBinary.length < 100_000) {
                throw new IOException("Không trích xuất được usr/bin/proot.static từ " + apkName);
            }

            Files.write(extractedTmp.toPath(), prootBinary);
            if (!isElfBinary(extractedTmp.toPath())) {
                throw new IOException("File proot.static trích xuất không phải ELF hợp lệ");
            }
            Files.move(extractedTmp.toPath(), prootTarget.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return version;
        } finally {
            try { Files.deleteIfExists(indexGzFile.toPath()); } catch (IOException ignored) {}
            try { Files.deleteIfExists(apkFile.toPath()); } catch (IOException ignored) {}
            try { Files.deleteIfExists(extractedTmp.toPath()); } catch (IOException ignored) {}
        }
    }

    private static String toAlpineArch(String normalizedArch) {
        if ("aarch64".equals(normalizedArch)) return "aarch64";
        if ("x86".equals(normalizedArch)) return "x86";
        if ("armv7".equals(normalizedArch) || "arm".equals(normalizedArch)) return "armv7";
        if ("armhf".equals(normalizedArch)) return "armhf";
        return "x86_64";
    }

    private static boolean isElfBinary(Path path) throws IOException {
        if (!Files.exists(path) || Files.size(path) < 4) {
            return false;
        }
        byte[] magic = new byte[4];
        try (InputStream is = Files.newInputStream(path)) {
            if (is.read(magic) != 4) {
                return false;
            }
        }
        return magic[0] == 0x7F && magic[1] == 'E' && magic[2] == 'L' && magic[3] == 'F';
    }

    /**
     * Phân tích file APKINDEX dạng văn bản của Alpine để lấy phiên bản (V:) của gói cần tìm (P:).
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
                    // Alpine .apk gồm nhiều stream tar.gz nối tiếp nhau → bỏ qua block đệm 0 để đọc stream kế tiếp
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
                    if (rem > 0) skipFully(gzis, rem);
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
                throw new EOFException("Luồng tar.gz kết thúc sớm (cần " + length + " byte, nhận " + total + ")");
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
     * Kiểm tra một thư mục Rootfs có chứa đầy đủ cấu trúc tối thiểu (/etc và shell đích) hay không.
     * Dùng LinkOption.NOFOLLOW_LINKS để không bị lỗi với symlink tuyệt đối (VD: Debian/Alpine) ngoài chroot.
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
        String archiveName = archiveFile.getName();
        String stagingName = stagingDir.getName();
        String lower = archiveName.toLowerCase(Locale.ROOT);

        ProcessBuilder pb;
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) {
            pb = buildTarXzExtractor(archiveName, stagingName);
        } else {
            pb = new ProcessBuilder("tar", "-xf", archiveName, "-C", stagingName);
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
            throw new RuntimeException("Lỗi bung nén Rootfs! Mã thoát: " + exitCode
                    + (detail.isEmpty() ? "" : " | " + detail));
        }
    }

    private static ProcessBuilder buildTarXzExtractor(String archiveName, String stagingName) throws Exception {
        if (hasHostBinary("xz")) {
            return new ProcessBuilder("tar", "-xf", archiveName, "-C", stagingName);
        }

        if (hasHostCommand("busybox unxz --help >/dev/null 2>&1")) {
            OutputLogger.info("Host không có lệnh 'xz' — chuyển sang 'busybox unxz' để giải nén .tar.xz...");
            return new ProcessBuilder("/bin/sh", "-c",
                    "busybox unxz -c \"$1\" | tar -xf - -C \"$2\"",
                    "_", archiveName, stagingName);
        }

        if (hasHostCommand("python3 -c \"import lzma\" >/dev/null 2>&1")) {
            OutputLogger.info("Host không có lệnh 'xz' — chuyển sang 'python3 lzma' để giải nén .tar.xz...");
            return new ProcessBuilder("/bin/sh", "-c",
                    "python3 -c 'import lzma,sys,shutil; f=lzma.open(sys.argv[1]); shutil.copyfileobj(f,sys.stdout.buffer)' \"$1\" | tar -xf - -C \"$2\"",
                    "_", archiveName, stagingName);
        }

        String arch = HardwareProber.getSystemArchitecture();
        if ("x86_64".equals(arch)) {
            File busyboxBin = MjtPaths.resolve(".mjt-busybox");
            if (!busyboxBin.exists() || busyboxBin.length() == 0) {
                OutputLogger.warning("Host thiếu 'xz'. Đang tải static BusyBox (~1 MB) để giải nén file .tar.xz...");
                downloadFile(STATIC_BUSYBOX_X64_URL, busyboxBin.toPath(), "BusyBox (unxz)");
                busyboxBin.setExecutable(true, false);
            } else if (!busyboxBin.canExecute()) {
                busyboxBin.setExecutable(true, false);
            }
            return new ProcessBuilder("/bin/sh", "-c",
                    "\"$1\" unxz -c \"$2\" | tar -xf - -C \"$3\"",
                    "_", busyboxBin.getAbsolutePath(), archiveName, stagingName);
        }

        throw new RuntimeException(
                "Host thiếu công cụ 'xz' (và 'busybox unxz' / 'python3 lzma') để giải nén file .tar.xz! "
                        + "Hãy chọn Ubuntu 22.04 hoặc Alpine 3.24 (dùng .tar.gz).");
    }

    private static boolean hasHostBinary(String binName) {
        return hasHostCommand("command -v " + binName + " >/dev/null 2>&1");
    }

    private static boolean hasHostCommand(String shellTest) {
        try {
            Process p = new ProcessBuilder("/bin/sh", "-c", shellTest)
                    .redirectErrorStream(true)
                    .start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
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
                    OutputLogger.info("Ánh xạ bí danh '" + query + "' → '" + d.getId() + "'.");
                }
                return d;
            }
        }

        StringBuilder validIds = new StringBuilder();
        for (DistroManifest d : distros) {
            if (validIds.length() > 0) validIds.append(", ");
            validIds.append(d.getId());
        }
        throw new RuntimeException("Lỗi cấu trúc: Không tìm thấy dữ liệu cho ID '" + query
                + "'. Các ID hợp lệ: [" + validIds + "]");
    }

    private static void downloadFile(String url, Path target, String taskName) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url)).GET().build();

        // Tải về dạng InputStream để theo dõi tiến trình
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            throw new IOException("Máy chủ từ chối kết nối HTTP: " + response.statusCode());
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
                throw new IOException("File tải về bị rỗng: " + taskName);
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
        OutputLogger.success("Tải hoàn tất: " + taskName);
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

        throw new RuntimeException("Kiến trúc CPU không được hỗ trợ: " + arch);
    }
}
