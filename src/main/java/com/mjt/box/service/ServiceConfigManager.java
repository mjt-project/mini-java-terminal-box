package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.ui.OutputLogger;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Quản lý thư mục config/service/ chứa cấu hình cho SSH, SFTP và FTP:
 *   - config/service/ssh-config.conf
 *   - config/service/sftp-config.conf
 *   - config/service/ftp-config.conf
 */
public class ServiceConfigManager {

    public static final String CONFIG_DIR = "config";
    public static final String SERVICE_DIR = "config/service";

    private static final String PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int DEFAULT_PASSWORD_LENGTH = 12;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Đảm bảo thư mục config/ và config/service/ tồn tại cùng các tệp cấu hình dịch vụ mặc định.
     */
    public static void ensureConfigLayout() {
        File configDir = MjtPaths.resolve(CONFIG_DIR);
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        File serviceDir = MjtPaths.resolve(SERVICE_DIR);
        if (!serviceDir.exists()) {
            serviceDir.mkdirs();
        }
        for (ServiceType type : ServiceType.values()) {
            File existing = findExistingConfigFile(type);
            if (existing == null) {
                File target = getCanonicalConfigFile(type);
                createDefaultServiceConfig(type, target);
            }
        }
    }

    public static File getServiceDirectory() {
        return MjtPaths.resolve(SERVICE_DIR);
    }

    public static File getCanonicalConfigFile(ServiceType type) {
        return MjtPaths.resolve(SERVICE_DIR + "/" + type.getConfigFileName());
    }

    /**
     * Tìm file cấu hình hiện có (ưu tiên .conf, đồng thời hỗ trợ file không đuôi hoặc .properties nếu người dùng tạo thủ công).
     */
    public static File resolveConfigFile(ServiceType type) {
        File existing = findExistingConfigFile(type);
        return existing != null ? existing : getCanonicalConfigFile(type);
    }

    private static File findExistingConfigFile(ServiceType type) {
        String base = SERVICE_DIR + "/" + type.getBaseFileName();
        for (String candidate : new String[]{base + ".conf", base, base + ".properties"}) {
            File f = MjtPaths.resolve(candidate);
            if (f.isFile()) {
                return f;
            }
        }
        return null;
    }

    public static Map<ServiceType, ServiceConfig> loadAll() {
        ensureConfigLayout();
        Map<ServiceType, ServiceConfig> result = new EnumMap<>(ServiceType.class);
        for (ServiceType type : ServiceType.values()) {
            result.put(type, load(type));
        }
        return result;
    }

    public static ServiceConfig load(ServiceType type) {
        ensureConfigLayout();
        File file = resolveConfigFile(type);
        Properties props = new Properties();
        try (InputStreamReader reader = new InputStreamReader(
                Files.newInputStream(file.toPath()), StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException e) {
            OutputLogger.error("Lỗi đọc cấu hình dịch vụ " + file.getPath() + ": " + e.getMessage());
        }

        boolean enabled = getBoolean(props, true, "enabled", "enable");
        boolean smartPlexRoute = getBoolean(props, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");

        String defaultUser = defaultUsernameFor(type);
        String username = getString(props, defaultUser, "username", "user");
        String password = getString(props, "", "password", "pass");
        String ip = getString(props, "127.0.0.1", "ip", "bind-ip", "host");
        String portRaw = getString(props, "auto", "port", "listen-port", "listen_port");
        int explicitPort = parsePort(portRaw, file.getName());

        String rootDir = getString(props, "auto", "root-dir", "home-dir");
        boolean readOnly = getBoolean(props, false, "read-only", "readonly");
        String shellMode = getString(props, "auto", "shell-mode");
        String authorizedKeysFile = getString(props, "", "authorized-keys-file", "authorized-keys");
        String passivePorts = getString(props, "auto", "passive-ports");
        String passiveExternalAddress = getString(props, "", "passive-external-address", "passive-external-ip");
        boolean allowAnonymous = getBoolean(props, false, "allow-anonymous");

        return new ServiceConfig(
                type, enabled, smartPlexRoute, username, password, ip,
                portRaw, explicitPort, rootDir, readOnly, shellMode,
                authorizedKeysFile, passivePorts, passiveExternalAddress, allowAnonymous);
    }

    /**
     * Tạo chữ ký thời gian + kích thước các file cấu hình service để phục vụ Hot-Reload.
     */
    public static String computeFingerprint() {
        StringBuilder sb = new StringBuilder();
        for (ServiceType type : ServiceType.values()) {
            File f = resolveConfigFile(type);
            sb.append(type.getId()).append('=')
                    .append(f.exists() ? f.lastModified() : -1).append(':')
                    .append(f.exists() ? f.length() : -1).append(';');
        }
        return sb.toString();
    }

    /**
     * Giải quyết thư mục gốc cho SFTP / FTP theo cấu hình root-dir (auto, rootfs, hoặc đường dẫn tùy chỉnh).
     */
    public static Path resolveRootPath(ServiceConfig cfg) {
        String raw = cfg != null ? cfg.getRootDir() : "auto";
        if (raw == null || raw.isEmpty()
                || "auto".equalsIgnoreCase(raw)
                || "workspace".equalsIgnoreCase(raw)) {
            return MjtPaths.getBaseDir().toPath().toAbsolutePath().normalize();
        }
        if ("rootfs".equalsIgnoreCase(raw)) {
            String[] active = ProotOrchestrator.readHealthyActiveProfile();
            if (active != null) {
                File rootfsDir = MjtPaths.resolve(active[0]);
                if (rootfsDir.isDirectory()) {
                    return rootfsDir.toPath().toAbsolutePath().normalize();
                }
            }
            return MjtPaths.getBaseDir().toPath().toAbsolutePath().normalize();
        }
        File custom = MjtPaths.resolve(raw);
        if (!custom.exists()) {
            custom.mkdirs();
        }
        if (custom.isDirectory()) {
            return custom.toPath().toAbsolutePath().normalize();
        }
        OutputLogger.warning("Thư mục root-dir='" + raw + "' không hợp lệ cho "
                + cfg.getType().getId().toUpperCase(Locale.ROOT) + "; chuyển về workspace mặc định.");
        return MjtPaths.getBaseDir().toPath().toAbsolutePath().normalize();
    }

    /**
     * Xây dựng danh sách cổng thử theo thứ tự: cổng tiêu chuẩn (nếu auto) → các cổng dự phòng → ephemeral (0).
     */
    public static List<Integer> resolveCandidatePorts(ServiceConfig cfg, Set<Integer> excludedPorts) {
        List<Integer> ports = new ArrayList<>();
        if (!cfg.isPortAuto()) {
            ports.add(cfg.getExplicitPort());
            return ports;
        }
        int std = cfg.getType().getStandardPort();
        if (excludedPorts == null || !excludedPorts.contains(std)) {
            ports.add(std);
        }
        for (int fb : cfg.getType().getFallbackPorts()) {
            if ((excludedPorts == null || !excludedPorts.contains(fb)) && !ports.contains(fb)) {
                ports.add(fb);
            }
        }
        ports.add(0);
        return ports;
    }

    private static void createDefaultServiceConfig(ServiceType type, File file) {
        String username = defaultUsernameFor(type);
        String password = generateSecurePassword();
        String content = buildDefaultTemplate(type, username, password);
        try {
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
            OutputLogger.success("Đã tạo cấu hình dịch vụ: " + file.getPath()
                    + " (username=" + username + ", xem mật khẩu trong tệp cấu hình)");
        } catch (IOException e) {
            OutputLogger.error("Không thể ghi tệp cấu hình dịch vụ " + file.getPath() + ": " + e.getMessage());
        }
    }

    private static String buildDefaultTemplate(ServiceType type, String username, String password) {
        switch (type) {
            case SSH:
                return "# ==========================================\n"
                        + "# MJT BOX - SSH SERVICE CONFIGURATION\n"
                        + "# ==========================================\n\n"
                        + "# Bật/tắt dịch vụ SSH tích hợp (true/false)\n"
                        + "enabled=true\n\n"
                        + "# Bật để Smart Multiplexer (SmartPlex) điều phối kết nối SSH qua cổng chung của MJT Box.\n"
                        + "# - true : Smart Multiplexer tự nhận diện giao thức SSH và chuyển tiếp vào đây.\n"
                        + "# - false: Mở SSH trực tiếp tại ip/port bên dưới, không qua Smart Multiplexer.\n"
                        + "smart-multiplexer-route=true\n\n"
                        + "# Tài khoản và mật khẩu đăng nhập SSH (tự sinh ngẫu nhiên lần đầu, hãy đổi theo ý muốn)\n"
                        + "username=" + username + "\n"
                        + "password=" + password + "\n\n"
                        + "# Địa chỉ IP bind nội bộ (mặc định luôn là 127.0.0.1)\n"
                        + "ip=127.0.0.1\n\n"
                        + "# Cổng dịch vụ (tiêu chuẩn SSH là 22):\n"
                        + "# - auto : Tự dùng cổng 22 (tự chuyển sang 2222 nếu thiếu quyền <1024 hoặc cổng 22 đang bận)\n"
                        + "# - Hoặc nhập số cổng cụ thể (vd: 2222)\n"
                        + "port=auto\n\n"
                        + "# Chế độ Shell khi đăng nhập SSH (auto, proot, host):\n"
                        + "# - auto : Tự động vào Linux PRoot nếu đã cài đặt, nếu chưa có sẽ mở shell tại thư mục làm việc\n"
                        + "# - proot: Bắt buộc chạy bên trong Linux PRoot\n"
                        + "# - host : Luôn chạy shell trực tiếp tại thư mục làm việc MJT Box\n"
                        + "shell-mode=auto\n\n"
                        + "# Đường dẫn file authorized_keys OpenSSH (tùy chọn, để trống nếu chỉ dùng mật khẩu)\n"
                        + "authorized-keys-file=\n";

            case SFTP:
                return "# ==========================================\n"
                        + "# MJT BOX - SFTP SERVICE CONFIGURATION\n"
                        + "# ==========================================\n\n"
                        + "# Bật/tắt dịch vụ SFTP tích hợp (true/false)\n"
                        + "enabled=true\n\n"
                        + "# Bật để Smart Multiplexer (SmartPlex) điều phối kết nối SFTP qua cổng chung của MJT Box.\n"
                        + "# - true : Dùng chung cổng Smart Multiplexer (chạy trên 1 kết nối TCP, rất ổn định qua NAT/Panel).\n"
                        + "# - false: Mở SFTP trực tiếp tại ip/port bên dưới, không qua Smart Multiplexer.\n"
                        + "smart-multiplexer-route=true\n\n"
                        + "# Tài khoản và mật khẩu đăng nhập SFTP (tự sinh ngẫu nhiên lần đầu)\n"
                        + "username=" + username + "\n"
                        + "password=" + password + "\n\n"
                        + "# Địa chỉ IP bind nội bộ (mặc định luôn là 127.0.0.1)\n"
                        + "ip=127.0.0.1\n\n"
                        + "# Cổng dịch vụ (tiêu chuẩn SFTP là 22):\n"
                        + "# - auto : Dùng cổng 22 (nếu SSH cũng chạy cùng ip & chế độ route, SFTP tự dùng chung cổng SSH;\n"
                        + "#          nếu SSH tắt hoặc cổng 22 bận/thiếu quyền, tự chuyển sang cổng dự phòng như 2222)\n"
                        + "# - Hoặc nhập số cổng cụ thể (vd: 2022) nếu muốn chạy SFTP trên cổng riêng\n"
                        + "port=auto\n\n"
                        + "# Thư mục gốc SFTP nhìn thấy khi kết nối (auto, rootfs, hoặc đường dẫn cụ thể):\n"
                        + "# - auto  : Thư mục làm việc MJT Box (workspace hiện tại)\n"
                        + "# - rootfs: Thư mục gốc của hệ điều hành PRoot Linux (nếu đã cài đặt)\n"
                        + "root-dir=auto\n\n"
                        + "# Chế độ chỉ đọc (false = cho phép tải lên/sửa/xóa, true = chỉ đọc)\n"
                        + "read-only=false\n\n"
                        + "# Đường dẫn file authorized_keys OpenSSH (tùy chọn)\n"
                        + "authorized-keys-file=\n";

            case FTP:
            default:
                return "# ==========================================\n"
                        + "# MJT BOX - FTP SERVICE CONFIGURATION\n"
                        + "# ==========================================\n\n"
                        + "# Bật/tắt dịch vụ FTP tích hợp (true/false)\n"
                        + "enabled=true\n\n"
                        + "# Bật để Smart Multiplexer (SmartPlex) điều phối kết nối điều khiển FTP qua cổng chung của MJT Box.\n"
                        + "# - true : Smart Multiplexer nhận diện phản hồi FTP (220) và điều phối vào dịch vụ FTP.\n"
                        + "# - false: Mở FTP trực tiếp tại ip/port bên dưới, không qua Smart Multiplexer.\n"
                        + "# Lưu ý: Trong môi trường chỉ có 1 cổng mở (Panel/NAT), FTP Passive Mode cần mở dải passive-ports;\n"
                        + "#        nếu không mở thêm cổng phụ được, hãy dùng SFTP để truyền file qua 1 cổng duy nhất.\n"
                        + "smart-multiplexer-route=true\n\n"
                        + "# Tài khoản và mật khẩu đăng nhập FTP (tự sinh ngẫu nhiên lần đầu)\n"
                        + "username=" + username + "\n"
                        + "password=" + password + "\n\n"
                        + "# Địa chỉ IP bind nội bộ (mặc định luôn là 127.0.0.1)\n"
                        + "ip=127.0.0.1\n\n"
                        + "# Cổng dịch vụ (tiêu chuẩn FTP là 21):\n"
                        + "# - auto : Tự dùng cổng 21 (tự chuyển sang 2121 nếu thiếu quyền <1024 hoặc cổng 21 đang bận)\n"
                        + "# - Hoặc nhập số cổng cụ thể (vd: 2121)\n"
                        + "port=auto\n\n"
                        + "# Thư mục gốc FTP nhìn thấy khi kết nối (auto, rootfs, hoặc đường dẫn cụ thể)\n"
                        + "root-dir=auto\n\n"
                        + "# Chế độ chỉ đọc (false = cho phép tải lên/sửa/xóa, true = chỉ đọc)\n"
                        + "read-only=false\n\n"
                        + "# Dải cổng dữ liệu Passive Mode (auto = 21200-21250, hoặc nhập dải cổng vd: 21200-21250)\n"
                        + "passive-ports=auto\n\n"
                        + "# IP công khai trả về cho client ở Passive Mode khi chạy sau NAT (để trống = tự động)\n"
                        + "passive-external-address=\n\n"
                        + "# Cho phép đăng nhập ẩn danh (khuyến nghị giữ false để bảo mật)\n"
                        + "allow-anonymous=false\n";
        }
    }

    private static String defaultUsernameFor(ServiceType type) {
        switch (type) {
            case SSH:
                return "mjt";
            case SFTP:
                return "sftp";
            case FTP:
            default:
                return "ftp";
        }
    }

    private static String generateSecurePassword() {
        StringBuilder sb = new StringBuilder(DEFAULT_PASSWORD_LENGTH);
        for (int i = 0; i < DEFAULT_PASSWORD_LENGTH; i++) {
            sb.append(PASSWORD_ALPHABET.charAt(SECURE_RANDOM.nextInt(PASSWORD_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static String getString(Properties props, String fallback, String... keys) {
        for (String key : keys) {
            String val = props.getProperty(key);
            if (val != null) {
                return val.trim();
            }
        }
        return fallback;
    }

    private static boolean getBoolean(Properties props, boolean fallback, String... keys) {
        for (String key : keys) {
            String val = props.getProperty(key);
            if (val != null && !val.trim().isEmpty()) {
                String norm = val.trim().toLowerCase(Locale.ROOT);
                if ("true".equals(norm) || "1".equals(norm) || "yes".equals(norm) || "on".equals(norm)) {
                    return true;
                }
                if ("false".equals(norm) || "0".equals(norm) || "no".equals(norm) || "off".equals(norm)) {
                    return false;
                }
            }
        }
        return fallback;
    }

    private static int parsePort(String portRaw, String fileName) {
        if (portRaw == null || portRaw.trim().isEmpty() || "auto".equalsIgnoreCase(portRaw.trim())) {
            return -1;
        }
        try {
            int port = Integer.parseInt(portRaw.trim());
            if (port >= 1 && port <= 65535) {
                return port;
            }
            OutputLogger.warning("Giá trị port='" + portRaw + "' trong " + fileName
                    + " ngoài khoảng 1..65535; chuyển về chế độ 'auto'.");
        } catch (NumberFormatException e) {
            OutputLogger.warning("Giá trị port='" + portRaw + "' trong " + fileName
                    + " không hợp lệ; chuyển về chế độ 'auto'.");
        }
        return -1;
    }
}
