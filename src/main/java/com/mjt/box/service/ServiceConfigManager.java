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
 * Quản lý cấu hình dịch vụ tích hợp (SSH / SFTP / FTP) tại config/server.conf.
 * Tự động di chuyển nếu phát hiện cấu hình cũ tại config/service/.
 */
public class ServiceConfigManager {

    public static final String CONFIG_DIR = "config";
    public static final String SERVER_CONFIG_FILE = "config/server.conf";
    private static final String LEGACY_SERVICE_DIR = "config/service";

    private static final String PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int DEFAULT_PASSWORD_LENGTH = 12;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Đảm bảo thư mục config/ và tệp config/server.conf tồn tại.
     */
    public static void ensureConfigLayout() {
        File configDir = MjtPaths.resolve(CONFIG_DIR);
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        File serverFile = resolveServerConfigFile();
        if (!serverFile.exists()) {
            if (!tryMigrateLegacyServiceDir(serverFile)) {
                createDefaultServerConfig(serverFile);
            }
        }
    }

    public static File getCanonicalServerConfigFile() {
        return MjtPaths.resolve(SERVER_CONFIG_FILE);
    }

    public static File resolveServerConfigFile() {
        for (String candidate : new String[]{
                SERVER_CONFIG_FILE,
                "config/server.config",
                "config/service.conf",
                "config/server",
                "config/server.properties"
        }) {
            File f = MjtPaths.resolve(candidate);
            if (f.isFile()) {
                return f;
            }
        }
        return getCanonicalServerConfigFile();
    }

    public static Map<ServiceType, ServiceConfig> loadAll() {
        ensureConfigLayout();
        Properties props = loadProperties(resolveServerConfigFile());
        Map<ServiceType, ServiceConfig> result = new EnumMap<>(ServiceType.class);
        for (ServiceType type : ServiceType.values()) {
            result.put(type, buildServiceConfig(type, props));
        }
        return result;
    }

    public static ServiceConfig load(ServiceType type) {
        return loadAll().get(type);
    }

    /**
     * Tạo chữ ký thời gian + kích thước của config/server.conf để phục vụ Hot-Reload.
     */
    public static String computeFingerprint() {
        File f = resolveServerConfigFile();
        return (f.exists() ? f.lastModified() : -1) + ":" + (f.exists() ? f.length() : -1);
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

    private static Properties loadProperties(File file) {
        Properties props = new Properties();
        if (file != null && file.isFile()) {
            try (InputStreamReader reader = new InputStreamReader(
                    Files.newInputStream(file.toPath()), StandardCharsets.UTF_8)) {
                props.load(reader);
            } catch (IOException e) {
                OutputLogger.error("Lỗi đọc cấu hình " + file.getPath() + ": " + e.getMessage());
            }
        }
        return props;
    }

    private static ServiceConfig buildServiceConfig(ServiceType type, Properties props) {
        String p = type.getId();
        boolean enabled = getBoolean(props, true,
                p + "-enable", p + "-enabled");

        boolean globalRoute = getBoolean(props, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        boolean smartPlexRoute = getBoolean(props, globalRoute,
                p + "-smart-multiplexer-route", p + "-smartplex-route", p + "-mjt-box-route", p + "-multiplex-route");

        String sharedUser = getString(props, "", "username", "user");
        String sharedPass = getString(props, "", "password", "pass");
        String defaultUser = defaultUsernameFor(type);

        String username = getString(props, sharedUser.isEmpty() ? defaultUser : sharedUser,
                p + "-username", p + "-user");
        String password = getString(props, sharedPass,
                p + "-password", p + "-pass");

        String globalIp = getString(props, "127.0.0.1", "ip", "bind-ip", "host");
        String ip = getString(props, globalIp,
                p + "-ip", p + "-bind-ip", p + "-host");
        String globalDisplayHost = getString(props, "",
                "hostname", "host-name", "display-host", "server-name", "domain");
        String displayHost = getString(props, globalDisplayHost,
                p + "-hostname", p + "-host-name", p + "-display-host", p + "-server-name", p + "-domain");
        String promptSymbol = getString(props, "auto",
                p + "-prompt-symbol", "prompt-symbol");

        String portRaw = getString(props, "auto",
                p + "-port", p + "-listen-port");
        int explicitPort = parsePort(portRaw, SERVER_CONFIG_FILE);

        int maxSessions = getNonNegativeInt(props, 0,
                p + "-max-sessions", "max-sessions");

        String rootDir = getString(props, getString(props, "auto", "root-dir", "home-dir"),
                p + "-root-dir", p + "-home-dir");
        boolean readOnly = getBoolean(props, getBoolean(props, false, "read-only", "readonly"),
                p + "-read-only", p + "-readonly");
        String shellMode = getString(props, "auto",
                p + "-shell-mode", "shell-mode");
        String authorizedKeysFile = getString(props, getString(props, "", "authorized-keys-file", "authorized-keys"),
                p + "-authorized-keys-file", p + "-authorized-keys");
        String passivePorts = getString(props, "auto",
                p + "-passive-ports", "passive-ports");
        String passiveExternalAddress = getString(props, "",
                p + "-passive-external-address", p + "-passive-external-ip", "passive-external-address");
        boolean allowAnonymous = getBoolean(props, false,
                p + "-allow-anonymous", "allow-anonymous");

        return new ServiceConfig(
                type, enabled, smartPlexRoute, username, password, ip,
                portRaw, explicitPort, maxSessions, rootDir, readOnly, shellMode,
                authorizedKeysFile, passivePorts, passiveExternalAddress, allowAnonymous,
                displayHost, promptSymbol);
    }

    private static boolean tryMigrateLegacyServiceDir(File targetServerFile) {
        File legacyDir = MjtPaths.resolve(LEGACY_SERVICE_DIR);
        if (!legacyDir.isDirectory()) {
            return false;
        }
        File sshFile = findLegacyFile(legacyDir, ServiceType.SSH);
        File sftpFile = findLegacyFile(legacyDir, ServiceType.SFTP);
        File ftpFile = findLegacyFile(legacyDir, ServiceType.FTP);
        if (sshFile == null && sftpFile == null && ftpFile == null) {
            return false;
        }

        Properties sshP = loadProperties(sshFile);
        Properties sftpP = loadProperties(sftpFile);
        Properties ftpP = loadProperties(ftpFile);

        boolean sshEnable = getBoolean(sshP, true, "enabled", "enable");
        boolean sftpEnable = getBoolean(sftpP, true, "enabled", "enable");
        boolean ftpEnable = getBoolean(ftpP, true, "enabled", "enable");

        boolean sshRoute = getBoolean(sshP, true, "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        boolean sftpRoute = getBoolean(sftpP, true, "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        boolean ftpRoute = getBoolean(ftpP, true, "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");

        boolean sharedRoute = sshRoute;
        String sshRouteOverride = (sshRoute == sharedRoute) ? "" : String.valueOf(sshRoute);
        String sftpRouteOverride = (sftpRoute == sharedRoute) ? "" : String.valueOf(sftpRoute);
        String ftpRouteOverride = (ftpRoute == sharedRoute) ? "" : String.valueOf(ftpRoute);

        String sshIp = getString(sshP, "127.0.0.1", "ip", "bind-ip", "host");
        String sftpIp = getString(sftpP, "127.0.0.1", "ip", "bind-ip", "host");
        String ftpIp = getString(ftpP, "127.0.0.1", "ip", "bind-ip", "host");
        String sharedIp = sshIp;

        String content = buildServerConfigContent(
                sshEnable, sftpEnable, ftpEnable,
                sharedRoute, sharedIp, 0,
                getString(sshP, "mjt", "username", "user"),
                nonEmptyOrGenerate(getString(sshP, "", "password", "pass")),
                getString(sshP, "auto", "port", "listen-port"),
                getString(sshP, "auto", "shell-mode"),
                sshRouteOverride,
                sshIp.equals(sharedIp) ? "" : sshIp,
                getString(sshP, "", "authorized-keys-file", "authorized-keys"),
                getString(sftpP, "sftp", "username", "user"),
                nonEmptyOrGenerate(getString(sftpP, "", "password", "pass")),
                getString(sftpP, "auto", "port", "listen-port"),
                getString(sftpP, "auto", "root-dir", "home-dir"),
                getBoolean(sftpP, false, "read-only", "readonly"),
                sftpRouteOverride,
                sftpIp.equals(sharedIp) ? "" : sftpIp,
                getString(sftpP, "", "authorized-keys-file", "authorized-keys"),
                getString(ftpP, "ftp", "username", "user"),
                nonEmptyOrGenerate(getString(ftpP, "", "password", "pass")),
                getString(ftpP, "auto", "port", "listen-port"),
                getString(ftpP, "auto", "root-dir", "home-dir"),
                getBoolean(ftpP, false, "read-only", "readonly"),
                getString(ftpP, "auto", "passive-ports"),
                getString(ftpP, "", "passive-external-address", "passive-external-ip"),
                getBoolean(ftpP, false, "allow-anonymous"),
                ftpRouteOverride,
                ftpIp.equals(sharedIp) ? "" : ftpIp
        );

        try {
            Files.writeString(targetServerFile.toPath(), content, StandardCharsets.UTF_8);
            File oldKey = new File(legacyDir, ".keys/ssh_host_key.ser");
            File newKey = MjtPaths.resolve("config/.keys/ssh_host_key.ser");
            if (oldKey.isFile() && !newKey.exists()) {
                if (newKey.getParentFile() != null) {
                    newKey.getParentFile().mkdirs();
                }
                Files.copy(oldKey.toPath(), newKey.toPath());
            }
            File backupDir = MjtPaths.resolve(LEGACY_SERVICE_DIR + ".bak");
            if (!backupDir.exists()) {
                legacyDir.renameTo(backupDir);
            }
            OutputLogger.success("Đã gộp cấu hình cũ config/service/ sang " + targetServerFile.getPath());
            return true;
        } catch (IOException e) {
            OutputLogger.warning("Không thể di chuyển cấu hình cũ sang " + targetServerFile.getPath() + ": " + e.getMessage());
            return false;
        }
    }

    private static File findLegacyFile(File legacyDir, ServiceType type) {
        for (String name : new String[]{type.getBaseFileName() + ".conf", type.getBaseFileName(), type.getBaseFileName() + ".properties"}) {
            File f = new File(legacyDir, name);
            if (f.isFile()) {
                return f;
            }
        }
        return null;
    }

    private static void createDefaultServerConfig(File file) {
        String content = buildServerConfigContent(
                true, true, true,
                true, "127.0.0.1", 0,
                "mjt", generateSecurePassword(), "auto", "auto", "", "", "",
                "sftp", generateSecurePassword(), "auto", "auto", false, "", "", "",
                "ftp", generateSecurePassword(), "auto", "auto", false, "auto", "", false, "", ""
        );
        try {
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
            OutputLogger.success("Đã tạo tệp cấu hình dịch vụ: " + file.getPath()
                    + " (SSH=mjt, SFTP=sftp, FTP=ftp — xem mật khẩu trong tệp)");
        } catch (IOException e) {
            OutputLogger.error("Không thể ghi tệp " + file.getPath() + ": " + e.getMessage());
        }
    }

    private static String buildServerConfigContent(
            boolean sshEnable, boolean sftpEnable, boolean ftpEnable,
            boolean smartPlexRoute, String ip, int maxSessions,
            String sshUser, String sshPass, String sshPort, String sshShellMode,
            String sshRouteOverride, String sshIpOverride, String sshAuthKeys,
            String sftpUser, String sftpPass, String sftpPort, String sftpRootDir,
            boolean sftpReadOnly, String sftpRouteOverride, String sftpIpOverride, String sftpAuthKeys,
            String ftpUser, String ftpPass, String ftpPort, String ftpRootDir,
            boolean ftpReadOnly, String ftpPassivePorts, String ftpPassiveExternalIp,
            boolean ftpAllowAnon, String ftpRouteOverride, String ftpIpOverride) {

        return "# ==========================================\n"
                + "# MJT BOX - BUILT-IN SERVER CONFIGURATION\n"
                + "# ==========================================\n\n"
                + "# 3 dòng bật/tắt dịch vụ chính (true/false)\n"
                + "ssh-enable=" + sshEnable + "\n"
                + "sftp-enable=" + sftpEnable + "\n"
                + "ftp-enable=" + ftpEnable + "\n\n"
                + "# ==========================================\n"
                + "# CẤU HÌNH MẠNG & SMARTPLEX CHUNG\n"
                + "# ==========================================\n"
                + "# Bật để Smart Multiplexer (SmartPlex) điều phối SSH/SFTP/FTP qua cổng chung của MJT Box.\n"
                + "# - true : Tự nhận diện giao thức và định tuyến từ cổng chung (khuyến nghị).\n"
                + "# - false: Mở trực tiếp theo ip/port bên dưới, không qua Smart Multiplexer.\n"
                + "smart-multiplexer-route=" + smartPlexRoute + "\n\n"
                + "# Địa chỉ bind nội bộ mặc định (luôn là 127.0.0.1; chỉ đổi nếu muốn mở trực tiếp ra ngoài)\n"
                + "ip=" + ip + "\n\n"
                + "# Địa chỉ chữ / tên máy chủ hiển thị trên dấu nhắc SSH (để trống = dùng địa chỉ số ip ở trên)\n"
                + "hostname=\n\n"
                + "# Số phiên đăng nhập đồng thời tối đa (0 = không giới hạn nhiều session)\n"
                + "max-sessions=" + maxSessions + "\n\n"
                + "# ------------------------------------------\n"
                + "# 1. TÀI KHOẢN & TÙY CHỌN SSH\n"
                + "# ------------------------------------------\n"
                + "ssh-username=" + sshUser + "\n"
                + "ssh-password=" + sshPass + "\n"
                + "# Cổng SSH (auto = ưu tiên 22, tự chuyển 2222 nếu thiếu quyền <1024 hoặc cổng bận; hoặc nhập số cổng)\n"
                + "ssh-port=" + sshPort + "\n"
                + "# Chế độ Shell (auto = Linux PRoot nếu đã cài, proot = bắt buộc PRoot, host = shell máy chủ)\n"
                + "ssh-shell-mode=" + sshShellMode + "\n"
                + "# Ghi đè riêng cho SSH nếu cần (để trống = dùng cấu hình chung ở trên)\n"
                + "ssh-smart-multiplexer-route=" + sshRouteOverride + "\n"
                + "ssh-ip=" + sshIpOverride + "\n"
                + "ssh-hostname=\n"
                + "ssh-authorized-keys-file=" + sshAuthKeys + "\n\n"
                + "# ------------------------------------------\n"
                + "# 2. TÀI KHOẢN & TÙY CHỌN SFTP\n"
                + "# ------------------------------------------\n"
                + "sftp-username=" + sftpUser + "\n"
                + "sftp-password=" + sftpPass + "\n"
                + "# Cổng SFTP (auto = dùng chung cổng SSH nếu cùng ip & SmartPlex, hoặc 22/2222 nếu chạy riêng)\n"
                + "sftp-port=" + sftpPort + "\n"
                + "# Thư mục gốc SFTP (auto = workspace MJT Box, rootfs = thư mục PRoot Linux, hoặc đường dẫn cụ thể)\n"
                + "sftp-root-dir=" + sftpRootDir + "\n"
                + "sftp-read-only=" + sftpReadOnly + "\n"
                + "sftp-smart-multiplexer-route=" + sftpRouteOverride + "\n"
                + "sftp-ip=" + sftpIpOverride + "\n"
                + "sftp-authorized-keys-file=" + sftpAuthKeys + "\n\n"
                + "# ------------------------------------------\n"
                + "# 3. TÀI KHOẢN & TÙY CHỌN FTP\n"
                + "# ------------------------------------------\n"
                + "ftp-username=" + ftpUser + "\n"
                + "ftp-password=" + ftpPass + "\n"
                + "# Cổng FTP (auto = ưu tiên 21, tự chuyển 2121 nếu thiếu quyền <1024 hoặc cổng bận)\n"
                + "ftp-port=" + ftpPort + "\n"
                + "ftp-root-dir=" + ftpRootDir + "\n"
                + "ftp-read-only=" + ftpReadOnly + "\n"
                + "# Dải cổng dữ liệu Passive Mode (auto = 21200-21250; lưu ý môi trường 1 cổng cần mở thêm dải này hoặc dùng SFTP)\n"
                + "ftp-passive-ports=" + ftpPassivePorts + "\n"
                + "ftp-passive-external-address=" + ftpPassiveExternalIp + "\n"
                + "ftp-allow-anonymous=" + ftpAllowAnon + "\n"
                + "ftp-smart-multiplexer-route=" + ftpRouteOverride + "\n"
                + "ftp-ip=" + ftpIpOverride + "\n";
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

    private static String nonEmptyOrGenerate(String existing) {
        return (existing != null && !existing.isEmpty()) ? existing : generateSecurePassword();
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
            if (val != null && !val.trim().isEmpty()) {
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

    private static int getNonNegativeInt(Properties props, int fallback, String... keys) {
        for (String key : keys) {
            String val = props.getProperty(key);
            if (val != null && !val.trim().isEmpty()) {
                try {
                    int parsed = Integer.parseInt(val.trim());
                    return Math.max(0, parsed);
                } catch (NumberFormatException ignored) {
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
