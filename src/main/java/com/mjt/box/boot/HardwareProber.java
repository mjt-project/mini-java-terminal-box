package com.mjt.box.boot;

import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.ui.OutputLogger;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class HardwareProber {

    public enum HostEnvironment {
        ANDROID_TERMUX("Android / Termux"),
        ANDROID_GENERIC("Android (Linux Kernel)"),
        LINUX_DOCKER("Linux Container"),
        LINUX_WSL("Windows Subsystem for Linux (WSL)"),
        LINUX_PROOT_NESTED("Linux (Nested PRoot)"),
        LINUX_NATIVE("Linux (Native / VM)"),
        WINDOWS("Windows"),
        MACOS("macOS");

        private final String displayName;

        HostEnvironment(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }
    }

    /**
     * Dữ liệu thô thu thập từ JVM, biến môi trường và hệ thống tệp Linux/Android.
     * Tách riêng thành value object để có thể unit-test tất cả kịch bản Termux/Docker/Linux.
     */
    public static final class HostSignals {
        public String osName = "";
        public String osVersion = "";
        public String jvmArch = "";
        public String dataModel = "";
        public String forceConfig = "auto";
        public String kernelArch = "";
        public String pkgArch = "";
        public String androidAbi = "";
        public int androidSdk = -1;
        public String procVersion = "";
        public String cgroupText = "";
        public String tracerName = "";
        public String procMounts = "";
        public boolean hasDockerEnv = false;
        public boolean hasContainerEnv = false;
        public boolean hasAndroidBuildProp = false;
        public boolean hasTermuxPrefixDir = false;
        public String baseDirPath = "";
        public Map<String, String> env = new HashMap<>();
    }

    public static final class HostProfile {
        private final HostEnvironment environment;
        private final String containerRuntime;
        private final boolean android;
        private final boolean termux;
        private final boolean container;
        private final boolean nestedProot;
        private final String cpuArch;
        private final String kernelArch;
        private final String jvmArch;
        private final String dataModel;
        private final String pkgArch;
        private final String androidAbi;
        private final int androidApiLevel;
        private final String termuxPrefix;
        private final boolean baseDirNoExec;
        private final boolean forcedArch;
        private final boolean wsl2;

        public HostProfile(HostEnvironment environment, String containerRuntime,
                           boolean android, boolean termux, boolean container, boolean nestedProot,
                           String cpuArch, String kernelArch, String jvmArch, String dataModel,
                           String pkgArch, String androidAbi, int androidApiLevel,
                           String termuxPrefix, boolean baseDirNoExec, boolean forcedArch, boolean wsl2) {
            this.environment = environment;
            this.containerRuntime = containerRuntime;
            this.android = android;
            this.termux = termux;
            this.container = container;
            this.nestedProot = nestedProot;
            this.cpuArch = cpuArch;
            this.kernelArch = kernelArch;
            this.jvmArch = jvmArch;
            this.dataModel = dataModel;
            this.pkgArch = pkgArch;
            this.androidAbi = androidAbi;
            this.androidApiLevel = androidApiLevel;
            this.termuxPrefix = termuxPrefix;
            this.baseDirNoExec = baseDirNoExec;
            this.forcedArch = forcedArch;
            this.wsl2 = wsl2;
        }

        public HostEnvironment getEnvironment() { return environment; }
        public String getContainerRuntime() { return containerRuntime; }
        public boolean isAndroid() { return android; }
        public boolean isTermux() { return termux; }
        public boolean isContainer() { return container; }
        public boolean isNestedProot() { return nestedProot; }
        public String getCpuArch() { return cpuArch; }
        public String getKernelArch() { return kernelArch; }
        public String getJvmArch() { return jvmArch; }
        public String getDataModel() { return dataModel; }
        public String getPkgArch() { return pkgArch; }
        public String getAndroidAbi() { return androidAbi; }
        public int getAndroidApiLevel() { return androidApiLevel; }
        public String getTermuxPrefix() { return termuxPrefix; }
        public boolean isBaseDirNoExec() { return baseDirNoExec; }
        public boolean isForcedArch() { return forcedArch; }
        public boolean isWsl2() { return wsl2; }

        public boolean isLinuxKernel() {
            return environment != HostEnvironment.WINDOWS && environment != HostEnvironment.MACOS;
        }

        public String describeSummary() {
            StringBuilder sb = new StringBuilder(environment.getDisplayName());
            if (!containerRuntime.isEmpty() && environment != HostEnvironment.LINUX_DOCKER) {
                sb.append(" [").append(containerRuntime).append(']');
            } else if (!containerRuntime.isEmpty()) {
                sb.append(" (").append(containerRuntime).append(')');
            }
            if (androidApiLevel > 0) {
                sb.append(" [Android API ").append(androidApiLevel).append(']');
            }
            if (environment == HostEnvironment.LINUX_WSL) {
                sb.append(wsl2 ? " [WSL2]" : " [WSL1]");
            }
            if (nestedProot) {
                sb.append(" [Nested-PRoot]");
            }
            sb.append(" | CPU=").append(cpuArch);
            if (!kernelArch.isEmpty() && !kernelArch.equalsIgnoreCase(cpuArch)) {
                sb.append(" (Kernel=").append(kernelArch).append(')');
            }
            return sb.toString();
        }
    }

    private static volatile HostProfile cachedProfile;

    public static void invalidateCache() {
        cachedProfile = null;
    }

    /**
     * Nội soi phần cứng và phân loại chính xác môi trường vận hành (Termux / Android / Docker / Linux thuần / WSL).
     */
    public static HostProfile probeHost() {
        HostProfile existing = cachedProfile;
        String currentForce = ConfigManager.get("force-architecture", "auto");
        if (existing != null && currentForce.equalsIgnoreCase(
                existing.isForcedArch() ? existing.getCpuArch() : "auto")) {
            return existing;
        }
        HostSignals signals = collectHostSignals();
        HostProfile built = analyzeHostSignals(signals);
        cachedProfile = built;
        return built;
    }

    /**
     * Nội soi kiến trúc CPU và chuẩn hóa định danh: x86_64, aarch64, armv7, armhf, x86.
     */
    public static String getSystemArchitecture() {
        return probeHost().getCpuArch();
    }

    /**
     * Kiểm tra và in báo cáo môi trường vật lý (Host OS) kèm cảnh báo tương thích.
     */
    public static void verifyHostEnvironment() {
        HostProfile p = probeHost();

        if (p.getEnvironment() == HostEnvironment.WINDOWS) {
            OutputLogger.warning("Môi trường: Windows (" + p.getCpuArch() + "). PRoot chỉ chạy trên nhân Linux.");
            OutputLogger.warning("Khuyến nghị: Chạy ứng dụng qua WSL2 hoặc Linux Container.");
            return;
        }
        if (p.getEnvironment() == HostEnvironment.MACOS) {
            OutputLogger.warning("Môi trường: macOS/Darwin (" + p.getCpuArch() + "). PRoot không hỗ trợ nhân Darwin.");
            return;
        }

        OutputLogger.info("Môi trường phát hiện: " + p.describeSummary());
        if (p.isTermux()) {
            OutputLogger.info("Chế độ Termux/Android: ưu tiên PRoot bản Termux, bật PROOT_TMP_DIR, --link2symlink và xóa LD_PRELOAD.");
            if (p.isBaseDirNoExec()) {
                OutputLogger.warning("Thư mục chạy hiện tại nằm trên phân vùng 'noexec' (/sdcard). PRoot sẽ tự đặt binary vào bộ nhớ trong Termux!");
            }
            if (p.getAndroidApiLevel() >= 31) {
                OutputLogger.warning("Android 12+ (API " + p.getAndroidApiLevel()
                        + "): nếu bị Android giết tiến trình nền (Signal 9), hãy tắt Phantom Process Killer trong Tùy chọn nhà phát triển / ADB.");
            }
        } else if (p.isAndroid()) {
            OutputLogger.warning("Phát hiện nhân Android ngoài Termux: sẽ cấu hình PRoot static + PROOT_TMP_DIR + --link2symlink.");
        } else if (p.isContainer()) {
            OutputLogger.info("Chế độ Container (" + (p.getContainerRuntime().isEmpty() ? "OCI" : p.getContainerRuntime())
                    + "): dùng PRoot >= 5.3 hỗ trợ statx và tự dò seccomp tương thích.");
        }

        if (p.isNestedProot()) {
            OutputLogger.warning("CẢNH BÁO: Tiến trình đang chạy LỒNG bên trong một PRoot khác (TracerPid=proot). PRoot lồng PRoot có thể bị nhân chặn ptrace!");
        }

        String normKernel = normalizeArchitecture(p.getKernelArch());
        if (!normKernel.isEmpty() && !normKernel.equals(p.getCpuArch()) && !p.isForcedArch()) {
            OutputLogger.warning("Phát hiện userland JVM '" + p.getCpuArch() + "' khác với nhân '" + normKernel
                    + "'. Hệ thống chọn '" + p.getCpuArch() + "' để khớp ABI hiện tại (có thể chỉnh force-architecture trong mjt.conf).");
        }
    }

    /**
     * Phân tích HostSignals thuần logic (không chạm đĩa/mạng) -> dùng cho cả runtime lẫn unit test.
     */
    public static HostProfile analyzeHostSignals(HostSignals s) {
        String osLower = safe(s.osName).toLowerCase(Locale.ROOT);
        Map<String, String> env = s.env != null ? s.env : Map.of();

        String archForce = normalizeArchitecture(s.forceConfig);
        boolean isForced = !archForce.isEmpty();
        String resolvedArch = isForced
                ? archForce
                : resolveArchitecture(s.jvmArch, s.dataModel, s.kernelArch, s.pkgArch, s.androidAbi, isTermuxSignals(s, env));

        if (osLower.contains("win")) {
            return new HostProfile(HostEnvironment.WINDOWS, "", false, false, false, false,
                    resolvedArch, safe(s.kernelArch), safe(s.jvmArch), safe(s.dataModel),
                    safe(s.pkgArch), safe(s.androidAbi), -1, "", false, isForced, false);
        }
        if (osLower.contains("mac") || osLower.contains("darwin")) {
            return new HostProfile(HostEnvironment.MACOS, "", false, false, false, false,
                    resolvedArch, safe(s.kernelArch), safe(s.jvmArch), safe(s.dataModel),
                    safe(s.pkgArch), safe(s.androidAbi), -1, "", false, isForced, false);
        }

        boolean isTermux = isTermuxSignals(s, env);
        boolean isAndroid = isTermux || isAndroidSignals(s, env);
        String containerRuntime = detectContainerRuntime(s, env);
        boolean isContainer = !containerRuntime.isEmpty();
        boolean isNestedProot = isNestedProotSignals(s, env);
        boolean isWsl = isWslSignals(s);
        boolean isWsl2 = isWsl && (safe(s.procVersion).toLowerCase(Locale.ROOT).contains("wsl2")
                || safe(s.procVersion).toLowerCase(Locale.ROOT).contains("microsoft-standard-wsl2"));

        HostEnvironment primaryEnv;
        if (isTermux) {
            primaryEnv = HostEnvironment.ANDROID_TERMUX;
        } else if (isAndroid) {
            primaryEnv = HostEnvironment.ANDROID_GENERIC;
        } else if (isNestedProot) {
            primaryEnv = HostEnvironment.LINUX_PROOT_NESTED;
        } else if (isContainer) {
            primaryEnv = HostEnvironment.LINUX_DOCKER;
        } else if (isWsl) {
            primaryEnv = HostEnvironment.LINUX_WSL;
        } else {
            primaryEnv = HostEnvironment.LINUX_NATIVE;
        }

        String termuxPrefix = resolveTermuxPrefix(s, env, isTermux);
        boolean noExec = isPathOnNoExecMount(s.baseDirPath, s.procMounts, isAndroid);

        return new HostProfile(primaryEnv, containerRuntime, isAndroid, isTermux, isContainer, isNestedProot,
                resolvedArch, safe(s.kernelArch), safe(s.jvmArch), safe(s.dataModel),
                safe(s.pkgArch), safe(s.androidAbi), s.androidSdk, termuxPrefix, noExec, isForced, isWsl2);
    }

    /**
     * Chuẩn hóa tên kiến trúc CPU thô về một trong 5 chuẩn: x86_64, aarch64, armv7, armhf, x86.
     * Trả về "" nếu không nhận diện được (hoặc "auto" / "unknown").
     */
    public static String normalizeArchitecture(String raw) {
        if (raw == null) {
            return "";
        }
        String r = raw.trim().toLowerCase(Locale.ROOT);
        if (r.isEmpty() || "auto".equals(r) || "unknown".equals(r)) {
            return "";
        }
        if (r.contains("x86_64") || r.contains("amd64") || "x64".equals(r)) {
            return "x86_64";
        }
        if (r.contains("aarch64") || r.contains("arm64")) {
            return "aarch64";
        }
        if (r.contains("armhf") || r.contains("armv6") || r.contains("armel")) {
            return "armhf";
        }
        if (r.contains("armv7") || r.contains("armv8l") || r.contains("armeabi") || "arm32".equals(r) || "arm".equals(r)) {
            return "armv7";
        }
        if (r.contains("i386") || r.contains("i486") || r.contains("i586") || r.contains("i686") || "x86".equals(r) || "ia32".equals(r)) {
            return "x86";
        }
        if (r.contains("riscv64")) {
            return "riscv64";
        }
        return "";
    }

    /**
     * Kết hợp thông tin từ JVM, userland package manager (dpkg/apk) và kernel (uname -m)
     * để chọn đúng kiến trúc chạy không lỗi Exec format error.
     */
    public static String resolveArchitecture(String jvmArch, String dataModel, String kernelArch,
                                             String pkgArch, String androidAbi, boolean isTermux) {
        String jvmRaw = safe(jvmArch).trim().toLowerCase(Locale.ROOT);
        String pkgRaw = safe(pkgArch).trim().toLowerCase(Locale.ROOT);
        String kernelRaw = safe(kernelArch).trim().toLowerCase(Locale.ROOT);
        String abiRaw = safe(androidAbi).trim().toLowerCase(Locale.ROOT);

        String normJvm = normalizeArchitecture(jvmRaw);
        String normPkg = normalizeArchitecture(pkgRaw);
        String normAbi = normalizeArchitecture(abiRaw);
        String normKernel = normalizeArchitecture(kernelRaw);

        // Phân giải riêng dòng ARM32 giữa 'armv7' (ARMv7 / Android / Ubuntu / Debian) và 'armhf' (ARMv6 RPi1 / Alpine armhf)
        if ("arm".equals(jvmRaw) || "armhf".equals(normPkg) || "armv7".equals(normPkg)) {
            if ("armhf".equals(pkgRaw) && !isTermux && (kernelRaw.contains("armv6") || normKernel.isEmpty())) {
                return "armhf";
            }
            if (kernelRaw.contains("armv6")) {
                return "armhf";
            }
            if ("armhf".equals(pkgRaw) && !abiRaw.contains("v7")) {
                // Trên Debian/Ubuntu armhf thực chất là ARMv7 hard-float; trên Alpine armhf là ARMv6.
                // Cả hai đều chạy tốt với userland armv7/armhf tương ứng; ưu tiên apk arch nếu chạy trên Alpine ARMv6.
                if (kernelRaw.contains("armv7") || kernelRaw.contains("armv8") || kernelRaw.contains("aarch64") || isTermux) {
                    return "armv7";
                }
                return "armhf";
            }
            return "armv7";
        }

        // Xử lý container 32-bit chạy trên kernel 64-bit (VD: Docker --platform linux/386 hoặc Termux 32-bit trên máy ARM64)
        if ("32".equals(dataModel)) {
            if ("x86".equals(normJvm) || "x86".equals(normPkg)) {
                return "x86";
            }
            if ("armhf".equals(normJvm) || "armv7".equals(normJvm) || "armhf".equals(normPkg) || "armv7".equals(normPkg)) {
                return kernelRaw.contains("armv6") ? "armhf" : "armv7";
            }
        }

        if (!normJvm.isEmpty()) {
            return normJvm;
        }
        if (!normPkg.isEmpty()) {
            return normPkg;
        }
        if (!normAbi.isEmpty()) {
            return normAbi;
        }
        if (!normKernel.isEmpty()) {
            return normKernel;
        }

        OutputLogger.warning("Không nhận diện được kiến trúc CPU (os.arch=" + jvmRaw + ", kernel=" + kernelRaw
                + "). Dự phòng mặc định x86_64.");
        return "x86_64";
    }

    /**
     * Kiểm tra header ELF (tối thiểu 20 byte đầu) để chắc chắn binary khớp CPU mục tiêu trước khi thực thi.
     */
    public static boolean isElfCompatibleWithArch(byte[] elfBytes, String targetArch) {
        if (elfBytes == null || elfBytes.length < 20) {
            return false;
        }
        if (elfBytes[0] != 0x7F || elfBytes[1] != 'E' || elfBytes[2] != 'L' || elfBytes[3] != 'F') {
            return false;
        }
        int eiClass = elfBytes[4] & 0xFF; // 1 = ELF32, 2 = ELF64
        int eiData = elfBytes[5] & 0xFF;  // 1 = LSB (Little-Endian)
        if (eiData != 1) {
            return false;
        }
        int eMachine = (elfBytes[18] & 0xFF) | ((elfBytes[19] & 0xFF) << 8);

        String arch = normalizeArchitecture(targetArch);
        if ("x86_64".equals(arch)) {
            return eiClass == 2 && eMachine == 0x3E; // EM_X86_64
        }
        if ("aarch64".equals(arch)) {
            return eiClass == 2 && eMachine == 0xB7; // EM_AARCH64
        }
        if ("armv7".equals(arch) || "armhf".equals(arch)) {
            return eiClass == 1 && eMachine == 0x28; // EM_ARM
        }
        if ("x86".equals(arch)) {
            return eiClass == 1 && eMachine == 0x03; // EM_386
        }
        if ("riscv64".equals(arch)) {
            return eiClass == 2 && eMachine == 0xF3; // EM_RISCV
        }
        return false;
    }

    public static boolean isElfFileCompatibleWithArch(Path elfPath, String targetArch) {
        if (elfPath == null || !Files.isRegularFile(elfPath)) {
            return false;
        }
        try (InputStream is = Files.newInputStream(elfPath)) {
            byte[] header = new byte[20];
            int total = 0;
            while (total < header.length) {
                int r = is.read(header, total, header.length - total);
                if (r == -1) {
                    return false;
                }
                total += r;
            }
            return isElfCompatibleWithArch(header, targetArch);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Kiểm tra một thư mục có nằm trên phân vùng gắn cờ 'noexec' (VD: /sdcard trên Android) hay không.
     */
    public static boolean isPathOnNoExecMount(String pathStr, String procMountsContent, boolean isAndroid) {
        if (pathStr == null || pathStr.trim().isEmpty()) {
            return false;
        }
        String normPath = pathStr.replace('\\', '/');
        if (isAndroid && (normPath.startsWith("/sdcard")
                || normPath.startsWith("/storage/emulated")
                || normPath.startsWith("/mnt/media_rw"))) {
            return true;
        }
        if (procMountsContent == null || procMountsContent.isEmpty()) {
            return false;
        }

        String bestMountPoint = null;
        String bestOptions = "";
        for (String line : procMountsContent.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 4) {
                continue;
            }
            String mountPoint = fields[1];
            boolean matches = "/".equals(mountPoint)
                    || normPath.equals(mountPoint)
                    || normPath.startsWith(mountPoint + "/");
            if (matches && (bestMountPoint == null || mountPoint.length() > bestMountPoint.length())) {
                bestMountPoint = mountPoint;
                bestOptions = fields[3];
            }
        }
        for (String opt : bestOptions.split(",")) {
            if ("noexec".equals(opt.trim())) {
                return true;
            }
        }
        return false;
    }

    // ==========================================
    // NHẬN DIỆN CHI TIẾT MÔI TRƯỜNG
    // ==========================================

    private static boolean isTermuxSignals(HostSignals s, Map<String, String> env) {
        String prefix = safe(env.get("PREFIX"));
        String home = safe(env.get("HOME"));
        String path = safe(env.get("PATH"));
        String termuxVer = safe(env.get("TERMUX_VERSION"));
        return !termuxVer.isEmpty()
                || prefix.contains("com.termux")
                || home.contains("com.termux")
                || path.contains("com.termux")
                || s.hasTermuxPrefixDir;
    }

    private static boolean isAndroidSignals(HostSignals s, Map<String, String> env) {
        String androidRoot = safe(env.get("ANDROID_ROOT"));
        String androidData = safe(env.get("ANDROID_DATA"));
        String procVer = safe(s.procVersion).toLowerCase(Locale.ROOT);
        return s.hasAndroidBuildProp
                || s.androidSdk > 0
                || !androidRoot.isEmpty()
                || !androidData.isEmpty()
                || procVer.contains("-android");
    }

    private static String detectContainerRuntime(HostSignals s, Map<String, String> env) {
        String containerEnv = safe(env.get("container")).toLowerCase(Locale.ROOT);
        String cgroup = safe(s.cgroupText).toLowerCase(Locale.ROOT);
        if (s.hasDockerEnv || cgroup.contains("docker")) {
            if (!safe(env.get("P_SERVER_UUID")).isEmpty() || !safe(env.get("SERVER_MEMORY")).isEmpty()
                    || safe(s.baseDirPath).startsWith("/home/container")) {
                return "Docker / Panel";
            }
            return "Docker";
        }
        if (s.hasContainerEnv || "podman".equals(containerEnv) || cgroup.contains("libpod") || cgroup.contains("podman")) {
            return "Podman";
        }
        if (cgroup.contains("kubepods") || !safe(env.get("KUBERNETES_SERVICE_HOST")).isEmpty()) {
            return "Kubernetes";
        }
        if (cgroup.contains("lxc") || "lxc".equals(containerEnv)) {
            return "LXC";
        }
        if (cgroup.contains("containerd") || !containerEnv.isEmpty()) {
            return "Container";
        }
        if (!safe(env.get("P_SERVER_UUID")).isEmpty() || !safe(env.get("SERVER_MEMORY")).isEmpty()) {
            return "Docker / Panel";
        }
        return "";
    }

    private static boolean isNestedProotSignals(HostSignals s, Map<String, String> env) {
        String tracer = safe(s.tracerName).toLowerCase(Locale.ROOT);
        if (tracer.contains("proot")) {
            return true;
        }
        // PROOT_TMP_DIR đặt sẵn bởi proot/proot-distro bên ngoài trước khi chạy MJT Box
        String existingProotTmp = safe(env.get("PROOT_TMP_DIR"));
        String existingL2s = safe(env.get("PROOT_L2S_DIR"));
        return (!existingProotTmp.isEmpty() && safe(env.get("MJT_MODE")).isEmpty()) || !existingL2s.isEmpty();
    }

    private static boolean isWslSignals(HostSignals s) {
        String procVer = safe(s.procVersion).toLowerCase(Locale.ROOT);
        String osVer = safe(s.osVersion).toLowerCase(Locale.ROOT);
        return procVer.contains("microsoft") || procVer.contains("wsl") || osVer.contains("microsoft");
    }

    private static String resolveTermuxPrefix(HostSignals s, Map<String, String> env, boolean isTermux) {
        String prefix = safe(env.get("PREFIX"));
        if (!prefix.isEmpty()) {
            return prefix;
        }
        if (isTermux && s.hasTermuxPrefixDir) {
            return "/data/data/com.termux/files/usr";
        }
        return "";
    }

    // ==========================================
    // THU THẬP DỮ LIỆU HỆ THỐNG THẬT
    // ==========================================

    private static HostSignals collectHostSignals() {
        HostSignals s = new HostSignals();
        s.osName = System.getProperty("os.name", "");
        s.osVersion = System.getProperty("os.version", "");
        s.jvmArch = System.getProperty("os.arch", "");
        s.dataModel = System.getProperty("sun.arch.data.model", "");
        s.forceConfig = ConfigManager.get("force-architecture", "auto");
        s.env = new HashMap<>(System.getenv());

        try {
            File base = MjtPaths.getBaseDir();
            s.baseDirPath = base != null ? base.getAbsolutePath() : "";
        } catch (Exception ignored) {
        }

        if (s.osName.toLowerCase(Locale.ROOT).contains("win") || s.osName.toLowerCase(Locale.ROOT).contains("mac")) {
            return s;
        }

        s.hasDockerEnv = new File("/.dockerenv").exists();
        s.hasContainerEnv = new File("/run/.containerenv").exists();
        s.hasAndroidBuildProp = new File("/system/build.prop").exists() || new File("/vendor/build.prop").exists();
        String prefixEnv = safe(s.env.get("PREFIX"));
        s.hasTermuxPrefixDir = new File("/data/data/com.termux/files/usr").isDirectory()
                || (!prefixEnv.isEmpty() && prefixEnv.contains("com.termux") && new File(prefixEnv).isDirectory());

        s.procVersion = readTextQuietly(Paths.get("/proc/version"), 2048);
        s.cgroupText = readTextQuietly(Paths.get("/proc/1/cgroup"), 4096);
        s.procMounts = readTextQuietly(Paths.get("/proc/mounts"), 8192);
        s.tracerName = detectTracerComm();

        s.kernelArch = runQuickCommand("uname", "-m");
        s.pkgArch = detectPackageManagerArch();

        if (s.hasAndroidBuildProp || !safe(s.env.get("ANDROID_ROOT")).isEmpty() || s.hasTermuxPrefixDir) {
            s.androidAbi = runQuickCommand("getprop", "ro.product.cpu.abi");
            String sdkStr = runQuickCommand("getprop", "ro.build.version.sdk");
            if (!sdkStr.isEmpty()) {
                try {
                    s.androidSdk = Integer.parseInt(sdkStr.trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return s;
    }

    private static String detectPackageManagerArch() {
        String apkArch = readTextQuietly(Paths.get("/etc/apk/arch"), 128).trim();
        if (!apkArch.isEmpty()) {
            return apkArch;
        }
        String dpkgArch = runQuickCommand("dpkg", "--print-architecture");
        if (!dpkgArch.isEmpty()) {
            return dpkgArch;
        }
        return runQuickCommand("apk", "--print-arch");
    }

    private static String detectTracerComm() {
        String status = readTextQuietly(Paths.get("/proc/self/status"), 4096);
        if (status.isEmpty()) {
            return "";
        }
        for (String line : status.split("\n")) {
            if (line.startsWith("TracerPid:")) {
                String pidStr = line.substring("TracerPid:".length()).trim();
                try {
                    int pid = Integer.parseInt(pidStr);
                    if (pid > 0) {
                        return readTextQuietly(Paths.get("/proc/" + pid + "/comm"), 128).trim();
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return "";
    }

    private static String readTextQuietly(Path path, int maxBytes) {
        try {
            if (!Files.isReadable(path)) {
                return "";
            }
            byte[] data = Files.readAllBytes(path);
            int len = Math.min(data.length, maxBytes);
            return new String(data, 0, len, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String runQuickCommand(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "";
            }
            if (p.exitValue() != 0) {
                return "";
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                return line != null ? line.trim() : "";
            }
        } catch (Exception e) {
            return "";
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
