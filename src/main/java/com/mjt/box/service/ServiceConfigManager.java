package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.i18n.I18n;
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
 * Quản lý cấu hình dịch vụ tích hợp (SSH / SFTP / FTP) tại config/service.conf.
 * Tự động di chuyển nếu phát hiện cấu hình cũ tại config/server.conf hoặc config/service/.
 */
public class ServiceConfigManager {

    public static final String CONFIG_DIR = "config";
    public static final String SERVICE_CONFIG_FILE = "config/service.conf";
    public static final String SERVER_CONFIG_FILE = SERVICE_CONFIG_FILE;
    private static final String LEGACY_SERVICE_DIR = "config/service";

    private static final String PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int DEFAULT_PASSWORD_LENGTH = 12;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Đảm bảo thư mục config/ và tệp config/service.conf tồn tại.
     */
    public static void ensureConfigLayout() {
        File configDir = MjtPaths.resolve(CONFIG_DIR);
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        File serviceFile = resolveServiceConfigFile();
        if (!serviceFile.exists()) {
            if (!tryMigrateLegacyServerConfig(serviceFile)
                    && !tryMigrateLegacyServiceDir(serviceFile)) {
                createDefaultServiceConfig(serviceFile);
            }
        }
    }

    public static File getCanonicalServerConfigFile() {
        return MjtPaths.resolve(SERVICE_CONFIG_FILE);
    }

    public static File resolveServiceConfigFile() {
        for (String candidate : new String[]{
                SERVICE_CONFIG_FILE,
                "config/service.config",
                "config/service.properties"
        }) {
            File f = MjtPaths.resolve(candidate);
            if (f.isFile()) {
                return f;
            }
        }
        return getCanonicalServerConfigFile();
    }

    public static File resolveServerConfigFile() {
        return resolveServiceConfigFile();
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
        OutputLogger.warning(I18n.t("svc_cfg.invalid_root",
                raw, cfg.getType().getId().toUpperCase(Locale.ROOT)));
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
                OutputLogger.error(I18n.t("svc_cfg.read_err", file.getPath(), e.getMessage()));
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

        String unifiedUser = getString(props, "",
                "username", "user",
                "ssh-username", "ssh-user",
                "sftp-username", "sftp-user",
                "ftp-username", "ftp-user");
        if (unifiedUser.isEmpty()) {
            unifiedUser = "mjt";
        }
        String unifiedPass = getString(props, "",
                "password", "pass",
                "ssh-password", "ssh-pass",
                "sftp-password", "sftp-pass",
                "ftp-password", "ftp-pass");
        String username = unifiedUser;
        String password = unifiedPass;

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
        int explicitPort = parsePort(portRaw, SERVICE_CONFIG_FILE);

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

    private static boolean tryMigrateLegacyServerConfig(File targetServiceFile) {
        File legacyFile = null;
        for (String candidate : new String[]{
                "config/server.conf",
                "config/server.config",
                "config/server",
                "config/server.properties"
        }) {
            File f = MjtPaths.resolve(candidate);
            if (f.isFile()) {
                legacyFile = f;
                break;
            }
        }
        if (legacyFile == null) {
            return false;
        }

        Properties p = loadProperties(legacyFile);
        boolean sshEnable = getBoolean(p, true, "ssh-enable", "ssh-enabled");
        boolean sftpEnable = getBoolean(p, true, "sftp-enable", "sftp-enabled");
        boolean ftpEnable = getBoolean(p, true, "ftp-enable", "ftp-enabled");

        boolean sharedRoute = getBoolean(p, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        String sharedIp = getString(p, "127.0.0.1", "ip", "bind-ip", "host");
        String sharedHostname = getString(p, "", "hostname", "host-name", "display-host", "server-name", "domain");
        int maxSessions = getNonNegativeInt(p, 0, "max-sessions");

        String unifiedUser = getString(p, "",
                "username", "user",
                "ssh-username", "ssh-user",
                "sftp-username", "sftp-user",
                "ftp-username", "ftp-user");
        if (unifiedUser.isEmpty()) {
            unifiedUser = "mjt";
        }
        String unifiedPass = nonEmptyOrGenerate(getString(p, "",
                "password", "pass",
                "ssh-password", "ssh-pass",
                "sftp-password", "sftp-pass",
                "ftp-password", "ftp-pass"));

        String content = buildServiceConfigContent(
                sshEnable, sftpEnable, ftpEnable,
                unifiedUser, unifiedPass,
                sharedRoute, sharedIp, sharedHostname, maxSessions,
                getString(p, "auto", "ssh-port", "ssh-listen-port"),
                getString(p, "auto", "ssh-shell-mode", "shell-mode"),
                rawProperty(p, "ssh-smart-multiplexer-route", "ssh-smartplex-route", "ssh-mjt-box-route", "ssh-multiplex-route"),
                rawProperty(p, "ssh-ip", "ssh-bind-ip", "ssh-host"),
                rawProperty(p, "ssh-hostname", "ssh-host-name", "ssh-display-host", "ssh-domain"),
                getString(p, "", "ssh-authorized-keys-file", "ssh-authorized-keys", "authorized-keys-file"),
                getString(p, "auto", "sftp-port", "sftp-listen-port"),
                getString(p, "auto", "sftp-root-dir", "sftp-home-dir", "root-dir"),
                getBoolean(p, false, "sftp-read-only", "sftp-readonly"),
                rawProperty(p, "sftp-smart-multiplexer-route", "sftp-smartplex-route", "sftp-mjt-box-route", "sftp-multiplex-route"),
                rawProperty(p, "sftp-ip", "sftp-bind-ip", "sftp-host"),
                getString(p, "", "sftp-authorized-keys-file", "sftp-authorized-keys"),
                getString(p, "auto", "ftp-port", "ftp-listen-port"),
                getString(p, "auto", "ftp-root-dir", "ftp-home-dir", "root-dir"),
                getBoolean(p, false, "ftp-read-only", "ftp-readonly"),
                getString(p, "auto", "ftp-passive-ports", "passive-ports"),
                getString(p, "", "ftp-passive-external-address", "ftp-passive-external-ip", "passive-external-address"),
                getBoolean(p, false, "ftp-allow-anonymous", "allow-anonymous"),
                rawProperty(p, "ftp-smart-multiplexer-route", "ftp-smartplex-route", "ftp-mjt-box-route", "ftp-multiplex-route"),
                rawProperty(p, "ftp-ip", "ftp-bind-ip", "ftp-host")
        );

        try {
            Files.writeString(targetServiceFile.toPath(), content, StandardCharsets.UTF_8);
            File backup = new File(legacyFile.getParentFile(), legacyFile.getName() + ".bak");
            if (!backup.exists()) {
                legacyFile.renameTo(backup);
            }
            OutputLogger.success(I18n.t("svc_cfg.migrated_server",
                    legacyFile.getPath(), targetServiceFile.getPath(), unifiedUser));
            return true;
        } catch (IOException e) {
            OutputLogger.warning(I18n.t("svc_cfg.migrate_warn", legacyFile.getPath(), e.getMessage()));
            return false;
        }
    }

    private static String rawProperty(Properties p, String... keys) {
        for (String key : keys) {
            String val = p.getProperty(key);
            if (val != null && !val.trim().isEmpty()) {
                return val.trim();
            }
        }
        return "";
    }

    private static boolean tryMigrateLegacyServiceDir(File targetServiceFile) {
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

        String unifiedUser = getString(sshP, "", "username", "user");
        if (unifiedUser.isEmpty()) unifiedUser = getString(sftpP, "", "username", "user");
        if (unifiedUser.isEmpty()) unifiedUser = getString(ftpP, "", "username", "user");
        if (unifiedUser.isEmpty()) unifiedUser = "mjt";

        String unifiedPass = getString(sshP, "", "password", "pass");
        if (unifiedPass.isEmpty()) unifiedPass = getString(sftpP, "", "password", "pass");
        if (unifiedPass.isEmpty()) unifiedPass = getString(ftpP, "", "password", "pass");
        unifiedPass = nonEmptyOrGenerate(unifiedPass);

        String content = buildServiceConfigContent(
                sshEnable, sftpEnable, ftpEnable,
                unifiedUser, unifiedPass,
                sharedRoute, sharedIp, "", 0,
                getString(sshP, "auto", "port", "listen-port"),
                getString(sshP, "auto", "shell-mode"),
                sshRouteOverride,
                sshIp.equals(sharedIp) ? "" : sshIp,
                "",
                getString(sshP, "", "authorized-keys-file", "authorized-keys"),
                getString(sftpP, "auto", "port", "listen-port"),
                getString(sftpP, "auto", "root-dir", "home-dir"),
                getBoolean(sftpP, false, "read-only", "readonly"),
                sftpRouteOverride,
                sftpIp.equals(sharedIp) ? "" : sftpIp,
                getString(sftpP, "", "authorized-keys-file", "authorized-keys"),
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
            Files.writeString(targetServiceFile.toPath(), content, StandardCharsets.UTF_8);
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
            OutputLogger.success(I18n.t("svc_cfg.merged_dir", targetServiceFile.getPath()));
            return true;
        } catch (IOException e) {
            OutputLogger.warning(I18n.t("svc_cfg.merge_warn", targetServiceFile.getPath(), e.getMessage()));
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

    private static void createDefaultServiceConfig(File file) {
        String content = buildServiceConfigContent(
                true, true, true,
                "mjt", generateSecurePassword(),
                true, "127.0.0.1", "", 0,
                "auto", "auto", "", "", "", "",
                "auto", "auto", false, "", "", "",
                "auto", "auto", false, "auto", "", false, "", ""
        );
        try {
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
            OutputLogger.success(I18n.t("svc_cfg.created", file.getPath()));
        } catch (IOException e) {
            OutputLogger.error(I18n.t("svc_cfg.write_err", file.getPath(), e.getMessage()));
        }
    }

    private static String buildServiceConfigContent(
            boolean sshEnable, boolean sftpEnable, boolean ftpEnable,
            String unifiedUsername, String unifiedPassword,
            boolean smartPlexRoute, String ip, String hostname, int maxSessions,
            String sshPort, String sshShellMode,
            String sshRouteOverride, String sshIpOverride, String sshHostnameOverride, String sshAuthKeys,
            String sftpPort, String sftpRootDir,
            boolean sftpReadOnly, String sftpRouteOverride, String sftpIpOverride, String sftpAuthKeys,
            String ftpPort, String ftpRootDir,
            boolean ftpReadOnly, String ftpPassivePorts, String ftpPassiveExternalIp,
            boolean ftpAllowAnon, String ftpRouteOverride, String ftpIpOverride) {

        return I18n.t("svc_cfg.comments.header")
                + "ssh-enable=" + sshEnable + "\n"
                + "sftp-enable=" + sftpEnable + "\n"
                + "ftp-enable=" + ftpEnable + "\n\n"
                + I18n.t("svc_cfg.comments.auth")
                + "username=" + unifiedUsername + "\n"
                + "password=" + unifiedPassword + "\n\n"
                + I18n.t("svc_cfg.comments.net")
                + "smart-multiplexer-route=" + smartPlexRoute + "\n\n"
                + I18n.t("svc_cfg.comments.ip")
                + "ip=" + ip + "\n\n"
                + I18n.t("svc_cfg.comments.hostname")
                + "hostname=" + hostname + "\n\n"
                + I18n.t("svc_cfg.comments.max_sessions")
                + "max-sessions=" + maxSessions + "\n\n"
                + I18n.t("svc_cfg.comments.ssh_hdr")
                + "ssh-port=" + sshPort + "\n"
                + I18n.t("svc_cfg.comments.shell_mode")
                + "ssh-shell-mode=" + sshShellMode + "\n"
                + I18n.t("svc_cfg.comments.ssh_override")
                + "ssh-smart-multiplexer-route=" + sshRouteOverride + "\n"
                + "ssh-ip=" + sshIpOverride + "\n"
                + "ssh-hostname=" + sshHostnameOverride + "\n"
                + "ssh-authorized-keys-file=" + sshAuthKeys + "\n\n"
                + I18n.t("svc_cfg.comments.sftp_hdr")
                + "sftp-port=" + sftpPort + "\n"
                + I18n.t("svc_cfg.comments.sftp_root")
                + "sftp-root-dir=" + sftpRootDir + "\n"
                + "sftp-read-only=" + sftpReadOnly + "\n"
                + "sftp-smart-multiplexer-route=" + sftpRouteOverride + "\n"
                + "sftp-ip=" + sftpIpOverride + "\n"
                + "sftp-authorized-keys-file=" + sftpAuthKeys + "\n\n"
                + I18n.t("svc_cfg.comments.ftp_hdr")
                + "ftp-port=" + ftpPort + "\n"
                + "ftp-root-dir=" + ftpRootDir + "\n"
                + "ftp-read-only=" + ftpReadOnly + "\n"
                + I18n.t("svc_cfg.comments.ftp_passive")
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
            OutputLogger.warning(I18n.t("svc_cfg.port_out_of_range", portRaw, fileName));
        } catch (NumberFormatException e) {
            OutputLogger.warning(I18n.t("svc_cfg.invalid_port", portRaw, fileName));
        }
        return -1;
    }
}
