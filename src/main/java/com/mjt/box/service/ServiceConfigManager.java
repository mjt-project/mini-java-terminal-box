package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.i18n.I18n;
import com.mjt.box.service.DaemonConfigs.AccountDirectoryConfig;
import com.mjt.box.service.DaemonConfigs.AccountEntry;
import com.mjt.box.service.DaemonConfigs.FtpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SftpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SshdDaemonConfig;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Manages built-in SSH / SFTP / FTP configuration across {@code config/service.conf}
 * and per-daemon/account files inside {@code config/service/}.
 */
public class ServiceConfigManager {

    public static final String CONFIG_DIR = "config";
    public static final String SERVICE_CONFIG_FILE = "config/service.conf";
    public static final String SERVER_CONFIG_FILE = SERVICE_CONFIG_FILE;
    public static final String SERVICE_DIR = "config/service";
    public static final String ACCOUNT_CONFIG_FILE = "config/service/account.conf";
    public static final String SSHD_CONFIG_FILE = "config/service/sshd.conf";
    public static final String SFTP_CONFIG_FILE = "config/service/sftp.conf";
    public static final String FTP_CONFIG_FILE = "config/service/ftp.conf";
    private static final String LEGACY_SERVICE_DIR = SERVICE_DIR;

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
        ensureDaemonConfigsLayout();
    }

    /**
     * Ensures {@code config/service/sshd.conf}, {@code sftp.conf}, and {@code ftp.conf} exist.
     */
    public static void ensureDaemonConfigsLayout() {
        File serviceDir = MjtPaths.resolve(SERVICE_DIR);
        if (!serviceDir.exists()) {
            serviceDir.mkdirs();
        }
        ensureAccountConfigFile(MjtPaths.resolve(ACCOUNT_CONFIG_FILE));
        ensureDaemonFile(MjtPaths.resolve(SSHD_CONFIG_FILE), buildDefaultSshdContent());
        ensureDaemonFile(MjtPaths.resolve(SFTP_CONFIG_FILE), buildDefaultSftpContent());
        ensureDaemonFile(MjtPaths.resolve(FTP_CONFIG_FILE), buildDefaultFtpContent());
    }

    private static void ensureAccountConfigFile(File accountFile) {
        if (accountFile.exists()) {
            return;
        }
        Properties svcProps = loadProperties(resolveServiceConfigFile());
        boolean sshOn = getBoolean(svcProps, true, "ssh-enable", "ssh-enabled", "ssh");
        boolean sftpOn = getBoolean(svcProps, true, "sftp-enable", "sftp-enabled", "sftp");
        boolean ftpOn = getBoolean(svcProps, false, "ftp-enable", "ftp-enabled", "ftp", "fpt");
        String user = getString(svcProps, "mjt",
                "username", "user",
                "ssh-username", "ssh-user",
                "sftp-username", "sftp-user",
                "ftp-username", "ftp-user");
        if (user.isEmpty()) {
            user = "mjt";
        }
        String pass = nonEmptyOrGenerate(getString(svcProps, "",
                "password", "pass",
                "ssh-password", "ssh-pass",
                "sftp-password", "sftp-pass",
                "ftp-password", "ftp-pass"));
        String authKeys = getString(svcProps, "",
                "ssh-authorized-keys-file", "sftp-authorized-keys-file", "authorized-keys-file", "authorized-keys");

        String content = I18n.t("svc_cfg.daemon.account_template",
                sshOn, sftpOn, ftpOn, user, pass, authKeys);
        try {
            if (accountFile.getParentFile() != null && !accountFile.getParentFile().exists()) {
                accountFile.getParentFile().mkdirs();
            }
            Files.writeString(accountFile.toPath(), content, StandardCharsets.UTF_8);
            OutputLogger.success(I18n.t("svc_cfg.account_created",
                    accountFile.getPath(), sshOn, sftpOn, ftpOn, user));
        } catch (IOException e) {
            OutputLogger.error(I18n.t("svc_cfg.write_err", accountFile.getPath(), e.getMessage()));
        }
    }

    private static void ensureDaemonFile(File file, String defaultContent) {
        if (file.exists()) {
            return;
        }
        try {
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.writeString(file.toPath(), defaultContent, StandardCharsets.UTF_8);
            OutputLogger.success(I18n.t("svc_cfg.daemon_created", file.getPath()));
        } catch (IOException e) {
            OutputLogger.error(I18n.t("svc_cfg.write_err", file.getPath(), e.getMessage()));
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
        Properties svcProps = loadProperties(resolveServerConfigFile());
        AccountDirectoryConfig accountCfg = loadAccountConfig(svcProps);
        SshdDaemonConfig sshdCfg = loadSshdDaemonConfig();
        SftpDaemonConfig sftpCfg = loadSftpDaemonConfig();
        FtpDaemonConfig ftpCfg = loadFtpDaemonConfig();
        Map<ServiceType, ServiceConfig> result = new EnumMap<>(ServiceType.class);
        for (ServiceType type : ServiceType.values()) {
            result.put(type, buildServiceConfig(type, svcProps, accountCfg, sshdCfg, sftpCfg, ftpCfg));
        }
        return result;
    }

    public static ServiceConfig load(ServiceType type) {
        return loadAll().get(type);
    }

    public static AccountDirectoryConfig loadAccountConfig() {
        return loadAccountConfig(loadProperties(resolveServerConfigFile()));
    }

    private static AccountDirectoryConfig loadAccountConfig(Properties svcProps) {
        File accountFile = MjtPaths.resolve(ACCOUNT_CONFIG_FILE);
        Properties accRawProps = loadProperties(accountFile);
        Map<String, String> m = normalizeMap(accRawProps);

        boolean fallbackSsh = getBoolean(svcProps, true, "ssh-enable", "ssh-enabled", "ssh");
        boolean fallbackSftp = getBoolean(svcProps, true, "sftp-enable", "sftp-enabled", "sftp");
        boolean fallbackFtp = getBoolean(svcProps, false, "ftp-enable", "ftp-enabled", "ftp", "fpt");

        Boolean sshParsed = firstNonNullBool(m, "ssh", "sshenable", "sshenabled");
        Boolean sftpParsed = firstNonNullBool(m, "sftp", "sftpenable", "sftpenabled");
        Boolean ftpParsed = firstNonNullBool(m, "ftp", "ftpenable", "ftpenabled", "fpt");

        boolean sshEnabled = sshParsed != null ? sshParsed : fallbackSsh;
        boolean sftpEnabled = sftpParsed != null ? sftpParsed : fallbackSftp;
        boolean ftpEnabled = ftpParsed != null ? ftpParsed : fallbackFtp;

        String fallbackUser = getString(svcProps, "mjt",
                "username", "user",
                "ssh-username", "ssh-user",
                "sftp-username", "sftp-user",
                "ftp-username", "ftp-user");
        if (fallbackUser.isEmpty()) {
            fallbackUser = "mjt";
        }
        String fallbackPass = getString(svcProps, "",
                "password", "pass",
                "ssh-password", "ssh-pass",
                "sftp-password", "sftp-pass",
                "ftp-password", "ftp-pass");
        String fallbackAuthKeys = getString(svcProps, "",
                "ssh-authorized-keys-file", "sftp-authorized-keys-file", "authorized-keys-file", "authorized-keys");
        String fallbackRootDir = getString(svcProps, "auto", "root-dir", "home-dir");
        boolean fallbackReadOnly = getBoolean(svcProps, false, "read-only", "readonly");
        String fallbackShellMode = getString(svcProps, "auto", "ssh-shell-mode", "shell-mode");

        String primaryUser = getNormStr(m, "username", getNormStr(m, "user", fallbackUser));
        if (primaryUser.isEmpty()) {
            primaryUser = "mjt";
        }
        String primaryPass = getNormRaw(m, "password", getNormRaw(m, "pass", fallbackPass));
        boolean primarySsh = firstNonNullBoolOrDefault(m, true, "allowssh", "primaryssh");
        boolean primarySftp = firstNonNullBoolOrDefault(m, true, "allowsftp", "primarysftp");
        boolean primaryFtp = firstNonNullBoolOrDefault(m, true, "allowftp", "primaryftp");
        boolean primaryRo = firstNonNullBoolOrDefault(m, fallbackReadOnly, "readonly", "primaryreadonly");
        String primaryRoot = getNormStr(m, "rootdir", getNormStr(m, "homedir", fallbackRootDir));
        String primaryAuthKeys = getNormStr(m, "authorizedkeysfile", getNormStr(m, "authorizedkeys", fallbackAuthKeys));
        String primaryShellMode = getNormStr(m, "shellmode", fallbackShellMode);

        List<AccountEntry> accounts = new ArrayList<>();
        accounts.add(new AccountEntry(
                primaryUser, primaryPass,
                primarySsh, primarySftp, primaryFtp,
                primaryRo, primaryRoot, primaryAuthKeys, primaryShellMode));

        // Parse extra multi-account sections: user.<id>.<field> or account.<id>.<field>
        Map<String, Map<String, String>> extraGroups = new LinkedHashMap<>();
        for (String key : accRawProps.stringPropertyNames()) {
            String trimmedKey = key.trim();
            String lowerKey = trimmedKey.toLowerCase(Locale.ROOT);
            String remainder = null;
            if (lowerKey.startsWith("user.")) {
                remainder = trimmedKey.substring(5);
            } else if (lowerKey.startsWith("account.")) {
                remainder = trimmedKey.substring(8);
            }
            if (remainder == null) {
                continue;
            }
            int dot = remainder.indexOf('.');
            if (dot <= 0 || dot >= remainder.length() - 1) {
                continue;
            }
            String userId = remainder.substring(0, dot).trim();
            String field = remainder.substring(dot + 1).replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
            extraGroups.computeIfAbsent(userId, k -> new HashMap<>())
                    .put(field, accRawProps.getProperty(key, ""));
        }

        for (Map.Entry<String, Map<String, String>> entry : extraGroups.entrySet()) {
            Map<String, String> uMap = entry.getValue();
            String uName = getNormStr(uMap, "username", getNormStr(uMap, "user", entry.getKey()));
            String uPass = getNormRaw(uMap, "password", getNormRaw(uMap, "pass", ""));
            String uAuthKeys = getNormStr(uMap, "authorizedkeysfile", getNormStr(uMap, "authorizedkeys", ""));
            if (uName.isEmpty() || (uPass.isEmpty() && uAuthKeys.isEmpty())) {
                continue;
            }
            boolean uSsh = firstNonNullBoolOrDefault(uMap, true, "ssh", "allowssh", "enabled");
            boolean uSftp = firstNonNullBoolOrDefault(uMap, true, "sftp", "allowsftp", "enabled");
            boolean uFtp = firstNonNullBoolOrDefault(uMap, true, "ftp", "allowftp", "enabled");
            boolean uRo = firstNonNullBoolOrDefault(uMap, false, "readonly");
            String uRoot = getNormStr(uMap, "rootdir", getNormStr(uMap, "homedir", "auto"));
            String uShell = getNormStr(uMap, "shellmode", "auto");
            accounts.add(new AccountEntry(uName, uPass, uSsh, uSftp, uFtp, uRo, uRoot, uAuthKeys, uShell));
        }

        return new AccountDirectoryConfig(sshEnabled, sftpEnabled, ftpEnabled, accounts);
    }

    public static SshdDaemonConfig loadSshdDaemonConfig() {
        Map<String, String> m = loadNormalizedProperties(MjtPaths.resolve(SSHD_CONFIG_FILE));
        SshdDaemonConfig def = SshdDaemonConfig.defaults();
        return new SshdDaemonConfig(
                getNormStr(m, "allowtcpforwarding", def.getAllowTcpForwarding()),
                getNormStr(m, "permitopen", def.getPermitOpen()),
                getNormStr(m, "gatewayports", def.getGatewayPorts()),
                getNormBool(m, "allowagentforwarding", def.isAllowAgentForwarding()),
                getNormBool(m, "allowx11forwarding", def.isAllowX11Forwarding()),
                getNormStr(m, "x11bindhost", def.getX11BindHost()),
                getNormNonNegInt(m, "x11displayoffset", def.getX11DisplayOffset()),
                getNormPositiveInt(m, "x11maxdisplays", def.getX11MaxDisplays()),
                getNormBool(m, "passwordauthentication", def.isPasswordAuthentication()),
                getNormBool(m, "pubkeyauthentication", def.isPubkeyAuthentication()),
                getNormStr(m, "authorizedkeysfile", def.getAuthorizedKeysFile()),
                getNormStr(m, "preferredauthentications", def.getPreferredAuthentications()),
                getNormPositiveInt(m, "maxauthtries", def.getMaxAuthTries()),
                getNormNonNegInt(m, "logingracetime", def.getLoginGraceTimeSec()),
                getNormBool(m, "permittty", def.isPermitTty()),
                getNormBool(m, "permitexec", def.isPermitExec()),
                getNormStr(m, "shellmode", def.getShellModeOverride()),
                getNormStr(m, "hostname", def.getHostnameOverride()),
                getNormStr(m, "promptsymbol", def.getPromptSymbolOverride()),
                getNormNonNegInt(m, "maxsessions", def.getMaxSessionsOverride()),
                getNormNonNegInt(m, "maxconcurrentchannels", def.getMaxConcurrentChannels()),
                getNormNonNegInt(m, "clientaliveinterval", def.getClientAliveIntervalSec()),
                getNormPositiveInt(m, "clientalivecountmax", def.getClientAliveCountMax()),
                getNormNonNegInt(m, "idletimeout", def.getIdleTimeoutSec()),
                getNormPositiveInt(m, "channelopentimeout", def.getChannelOpenTimeoutSec()),
                getNormPositiveInt(m, "commandexittimeout", def.getCommandExitTimeoutSec()),
                getNormBool(m, "tcpnodelay", def.isTcpNoDelay()),
                getNormBool(m, "socketkeepalive", def.isSocketKeepAlive()),
                getNormNonNegInt(m, "nioworkers", def.getNioWorkers()),
                getNormPositiveLong(m, "windowsize", def.getWindowSize()),
                getNormPositiveLong(m, "maxpacketsize", def.getMaxPacketSize()),
                getNormPositiveInt(m, "forwarderbuffersize", def.getForwarderBufferSize()),
                getNormStr(m, "hostkeyalgorithm", def.getHostKeyAlgorithm()),
                getNormNonNegInt(m, "hostkeysize", def.getHostKeySize()),
                getNormStr(m, "hostkeyfile", def.getHostKeyFile()),
                getNormStr(m, "serveridentification", def.getServerIdentification()),
                getNormRaw(m, "welcomebanner", def.getWelcomeBanner()),
                getNormBool(m, "showshellbanner", def.isShowShellBanner())
        );
    }

    public static SftpDaemonConfig loadSftpDaemonConfig() {
        Map<String, String> m = loadNormalizedProperties(MjtPaths.resolve(SFTP_CONFIG_FILE));
        SftpDaemonConfig def = SftpDaemonConfig.defaults();
        String verRaw = getNormStr(m, "sftpversion", "auto");
        int sftpVersion = "auto".equalsIgnoreCase(verRaw) ? 0 : parseSafePositiveInt(verRaw, 0);
        return new SftpDaemonConfig(
                sftpVersion,
                getNormBool(m, "autofollowlinks", def.isAutoFollowLinks()),
                getNormPositiveInt(m, "maxopenhandlespersession", def.getMaxOpenHandlesPerSession()),
                getNormPositiveInt(m, "maxreaddatapacketlength", def.getMaxReadDataPacketLength()),
                getNormPositiveInt(m, "maxwritedatapacketlength", def.getMaxWriteDataPacketLength()),
                getNormPositiveInt(m, "readbuffersize", def.getReadBufferSize()),
                getNormPositiveInt(m, "writebuffersize", def.getWriteBufferSize()),
                getNormPositiveInt(m, "writechunksize", def.getWriteChunkSize()),
                getNormPositiveInt(m, "copybufsize", def.getCopyBufSize()),
                getNormPositiveInt(m, "maxreaddirdatasize", def.getMaxReaddirDataSize()),
                getNormNonNegInt(m, "poolsize", def.getPoolSize()),
                getNormStr(m, "namedecodingcharset", def.getNameDecodingCharset()),
                getNormStr(m, "rootdir", def.getRootDirOverride()),
                getNormNullableBool(m, "readonly"),
                getNormNonNegInt(m, "maxsessions", def.getMaxSessionsOverride()),
                getNormStr(m, "authorizedkeysfile", def.getAuthorizedKeysFileOverride())
        );
    }

    public static FtpDaemonConfig loadFtpDaemonConfig() {
        Map<String, String> m = loadNormalizedProperties(MjtPaths.resolve(FTP_CONFIG_FILE));
        FtpDaemonConfig def = FtpDaemonConfig.defaults();
        return new FtpDaemonConfig(
                getNormNonNegInt(m, "maxlogins", def.getMaxLogins()),
                getNormPositiveInt(m, "maxthreads", def.getMaxThreads()),
                getNormPositiveInt(m, "maxloginfailures", def.getMaxLoginFailures()),
                getNormNonNegInt(m, "loginfailuredelayms", def.getLoginFailureDelayMs()),
                getNormNonNegInt(m, "maxanonymouslogins", def.getMaxAnonymousLogins()),
                getNormNonNegInt(m, "idletimeoutsec", def.getIdleTimeoutSec()),
                getNormNonNegInt(m, "dataidletimeoutsec", def.getDataIdleTimeoutSec()),
                getNormBool(m, "activeenabled", def.isActiveEnabled()),
                getNormBool(m, "passiveipcheck", def.isPassiveIpCheck()),
                getNormStr(m, "passiveports", def.getPassivePortsOverride()),
                getNormStr(m, "passiveexternaladdress", def.getPassiveExternalAddressOverride()),
                getNormNullableBool(m, "allowanonymous"),
                getNormStr(m, "rootdir", def.getRootDirOverride()),
                getNormNullableBool(m, "readonly")
        );
    }

    /**
     * Generates a combined modification fingerprint across {@code config/service.conf}
     * and {@code config/service/*} for Hot-Reload.
     */
    public static String computeFingerprint() {
        return fileStamp(resolveServerConfigFile()) + "|"
                + fileStamp(MjtPaths.resolve(ACCOUNT_CONFIG_FILE)) + "|"
                + fileStamp(MjtPaths.resolve(SSHD_CONFIG_FILE)) + "|"
                + fileStamp(MjtPaths.resolve(SFTP_CONFIG_FILE)) + "|"
                + fileStamp(MjtPaths.resolve(FTP_CONFIG_FILE));
    }

    private static String fileStamp(File f) {
        return (f != null && f.exists()) ? (f.lastModified() + ":" + f.length()) : "-1:-1";
    }

    /**
     * Giải quyết thư mục gốc cho SFTP / FTP theo cấu hình root-dir (auto, rootfs, hoặc đường dẫn tùy chỉnh).
     */
    public static Path resolveRootPath(ServiceConfig cfg) {
        String raw = cfg != null ? cfg.getRootDir() : "auto";
        String label = cfg != null ? cfg.getType().getId().toUpperCase(Locale.ROOT) : "SERVICE";
        return resolveRootPath(raw, label);
    }

    public static Path resolveRootPath(String raw, String label) {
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
        OutputLogger.warning(I18n.t("svc_cfg.invalid_root", raw, label));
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

    private static ServiceConfig buildServiceConfig(ServiceType type, Properties props,
                                                    AccountDirectoryConfig accountCfg,
                                                    SshdDaemonConfig sshdCfg, SftpDaemonConfig sftpCfg,
                                                    FtpDaemonConfig ftpCfg) {
        String p = type.getId();
        boolean enabled;
        if (accountCfg != null) {
            switch (type) {
                case SSH:
                    enabled = accountCfg.isSshEnabled();
                    break;
                case SFTP:
                    enabled = accountCfg.isSftpEnabled();
                    break;
                case FTP:
                default:
                    enabled = accountCfg.isFtpEnabled();
                    break;
            }
        } else {
            boolean defaultEnable = (type != ServiceType.FTP);
            enabled = getBoolean(props, defaultEnable, p + "-enable", p + "-enabled", p);
        }

        boolean globalRoute = getBoolean(props, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        boolean smartPlexRoute = getBoolean(props, globalRoute,
                p + "-smart-multiplexer-route", p + "-smartplex-route", p + "-mjt-box-route", p + "-multiplex-route");

        AccountEntry primaryAcc = accountCfg != null ? accountCfg.getPrimaryAccount() : null;
        String username = primaryAcc != null && !primaryAcc.getUsername().isEmpty()
                ? primaryAcc.getUsername()
                : getString(props, "mjt",
                        "username", "user",
                        "ssh-username", "ssh-user",
                        "sftp-username", "sftp-user",
                        "ftp-username", "ftp-user");
        if (username.isEmpty()) {
            username = "mjt";
        }
        String password = primaryAcc != null && !primaryAcc.getPassword().isEmpty()
                ? primaryAcc.getPassword()
                : getString(props, "",
                        "password", "pass",
                        "ssh-password", "ssh-pass",
                        "sftp-password", "sftp-pass",
                        "ftp-password", "ftp-pass");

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

        String accRootDir = primaryAcc != null ? primaryAcc.getRootDir() : "auto";
        String rootDir = getString(props, accRootDir, p + "-root-dir", p + "-home-dir", "root-dir", "home-dir");
        boolean accRo = primaryAcc != null && primaryAcc.isReadOnly();
        boolean readOnly = getBoolean(props, getBoolean(props, accRo, "read-only", "readonly"),
                p + "-read-only", p + "-readonly");
        String accShellMode = primaryAcc != null ? primaryAcc.getShellMode() : "auto";
        String shellMode = getString(props, accShellMode, p + "-shell-mode", "shell-mode");
        String accAuthKeys = primaryAcc != null ? primaryAcc.getAuthorizedKeysFile() : "";
        String authorizedKeysFile = getString(props, accAuthKeys,
                p + "-authorized-keys-file", p + "-authorized-keys", "authorized-keys-file", "authorized-keys");
        String passivePorts = getString(props, "auto",
                p + "-passive-ports", "passive-ports");
        String passiveExternalAddress = getString(props, "",
                p + "-passive-external-address", p + "-passive-external-ip", "passive-external-address");
        boolean allowAnonymous = getBoolean(props, false,
                p + "-allow-anonymous", "allow-anonymous");

        if (type == ServiceType.SSH && sshdCfg != null) {
            if (!sshdCfg.getShellModeOverride().isEmpty() && !"auto".equals(sshdCfg.getShellModeOverride())) {
                shellMode = sshdCfg.getShellModeOverride();
            }
            if (!sshdCfg.getHostnameOverride().isEmpty()) {
                displayHost = sshdCfg.getHostnameOverride();
            }
            if (!sshdCfg.getPromptSymbolOverride().isEmpty() && !"auto".equalsIgnoreCase(sshdCfg.getPromptSymbolOverride())) {
                promptSymbol = sshdCfg.getPromptSymbolOverride();
            }
            if (!sshdCfg.getAuthorizedKeysFile().isEmpty()) {
                authorizedKeysFile = sshdCfg.getAuthorizedKeysFile();
            }
            if (sshdCfg.getMaxSessionsOverride() > 0) {
                maxSessions = sshdCfg.getMaxSessionsOverride();
            }
        } else if (type == ServiceType.SFTP && sftpCfg != null) {
            if (!sftpCfg.getRootDirOverride().isEmpty()) {
                rootDir = sftpCfg.getRootDirOverride();
            }
            if (sftpCfg.getReadOnlyOverride() != null) {
                readOnly = sftpCfg.getReadOnlyOverride();
            }
            if (!sftpCfg.getAuthorizedKeysFileOverride().isEmpty()) {
                authorizedKeysFile = sftpCfg.getAuthorizedKeysFileOverride();
            }
            if (sftpCfg.getMaxSessionsOverride() > 0) {
                maxSessions = sftpCfg.getMaxSessionsOverride();
            }
        } else if (type == ServiceType.FTP && ftpCfg != null) {
            if (!ftpCfg.getRootDirOverride().isEmpty()) {
                rootDir = ftpCfg.getRootDirOverride();
            }
            if (ftpCfg.getReadOnlyOverride() != null) {
                readOnly = ftpCfg.getReadOnlyOverride();
            }
            if (!ftpCfg.getPassivePortsOverride().isEmpty()) {
                passivePorts = ftpCfg.getPassivePortsOverride();
            }
            if (!ftpCfg.getPassiveExternalAddressOverride().isEmpty()) {
                passiveExternalAddress = ftpCfg.getPassiveExternalAddressOverride();
            }
            if (ftpCfg.getAllowAnonymousOverride() != null) {
                allowAnonymous = ftpCfg.getAllowAnonymousOverride();
            }
        }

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
        String content = buildServiceNetworkConfigContent(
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

    private static String buildServiceNetworkConfigContent(
            boolean smartPlexRoute, String ip, String hostname, int maxSessions,
            String sshPort, String sshShellMode,
            String sshRouteOverride, String sshIpOverride, String sshHostnameOverride, String sshAuthKeys,
            String sftpPort, String sftpRootDir,
            boolean sftpReadOnly, String sftpRouteOverride, String sftpIpOverride, String sftpAuthKeys,
            String ftpPort, String ftpRootDir,
            boolean ftpReadOnly, String ftpPassivePorts, String ftpPassiveExternalIp,
            boolean ftpAllowAnon, String ftpRouteOverride, String ftpIpOverride) {

        return I18n.t("svc_cfg.comments.header")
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

    private static String buildDefaultSshdContent() {
        SshdDaemonConfig d = SshdDaemonConfig.defaults();
        return I18n.t("svc_cfg.daemon.sshd_template",
                d.getAllowTcpForwarding(),
                d.getPermitOpen(),
                d.getGatewayPorts(),
                d.isAllowAgentForwarding() ? "yes" : "no",
                d.isAllowX11Forwarding() ? "yes" : "no",
                d.getX11BindHost(),
                d.getX11DisplayOffset(),
                d.getX11MaxDisplays(),
                d.isPasswordAuthentication() ? "yes" : "no",
                d.isPubkeyAuthentication() ? "yes" : "no",
                d.getAuthorizedKeysFile(),
                d.getPreferredAuthentications(),
                d.getMaxAuthTries(),
                d.getLoginGraceTimeSec(),
                d.isPermitTty() ? "yes" : "no",
                d.isPermitExec() ? "yes" : "no",
                d.getShellModeOverride(),
                d.getHostnameOverride(),
                d.getPromptSymbolOverride(),
                d.getMaxSessionsOverride(),
                d.getMaxConcurrentChannels(),
                d.getClientAliveIntervalSec(),
                d.getClientAliveCountMax(),
                d.getIdleTimeoutSec(),
                d.getChannelOpenTimeoutSec(),
                d.getCommandExitTimeoutSec(),
                d.isTcpNoDelay(),
                d.isSocketKeepAlive(),
                d.getNioWorkers(),
                d.getWindowSize(),
                d.getMaxPacketSize(),
                d.getForwarderBufferSize(),
                d.getHostKeyAlgorithm(),
                d.getHostKeySize(),
                d.getHostKeyFile(),
                d.getServerIdentification(),
                d.getWelcomeBanner(),
                d.isShowShellBanner() ? "yes" : "no");
    }

    private static String buildDefaultSftpContent() {
        SftpDaemonConfig d = SftpDaemonConfig.defaults();
        return I18n.t("svc_cfg.daemon.sftp_template",
                d.getSftpVersion() > 0 ? String.valueOf(d.getSftpVersion()) : "auto",
                d.isAutoFollowLinks(),
                d.getMaxOpenHandlesPerSession(),
                d.getMaxReadDataPacketLength(),
                d.getMaxWriteDataPacketLength(),
                d.getReadBufferSize(),
                d.getWriteBufferSize(),
                d.getWriteChunkSize(),
                d.getCopyBufSize(),
                d.getMaxReaddirDataSize(),
                d.getPoolSize(),
                d.getNameDecodingCharset(),
                d.getRootDirOverride(),
                d.getReadOnlyOverride() != null ? String.valueOf(d.getReadOnlyOverride()) : "",
                d.getMaxSessionsOverride() > 0 ? String.valueOf(d.getMaxSessionsOverride()) : "",
                d.getAuthorizedKeysFileOverride());
    }

    private static String buildDefaultFtpContent() {
        FtpDaemonConfig d = FtpDaemonConfig.defaults();
        return I18n.t("svc_cfg.daemon.ftp_template",
                d.getMaxLogins(),
                d.getMaxThreads(),
                d.getMaxLoginFailures(),
                d.getLoginFailureDelayMs(),
                d.getMaxAnonymousLogins(),
                d.getIdleTimeoutSec(),
                d.getDataIdleTimeoutSec(),
                d.isActiveEnabled(),
                d.isPassiveIpCheck(),
                d.getPassivePortsOverride(),
                d.getPassiveExternalAddressOverride(),
                d.getAllowAnonymousOverride() != null ? String.valueOf(d.getAllowAnonymousOverride()) : "",
                d.getRootDirOverride(),
                d.getReadOnlyOverride() != null ? String.valueOf(d.getReadOnlyOverride()) : "");
    }

    private static Map<String, String> loadNormalizedProperties(File file) {
        return normalizeMap(loadProperties(file));
    }

    private static Map<String, String> normalizeMap(Properties props) {
        Map<String, String> out = new HashMap<>();
        for (String name : props.stringPropertyNames()) {
            String norm = name.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
            out.put(norm, props.getProperty(name, ""));
        }
        return out;
    }

    private static Boolean firstNonNullBool(Map<String, String> map, String... keys) {
        for (String key : keys) {
            Boolean parsed = getNormNullableBool(map, key);
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    private static boolean firstNonNullBoolOrDefault(Map<String, String> map, boolean fallback, String... keys) {
        Boolean parsed = firstNonNullBool(map, keys);
        return parsed != null ? parsed : fallback;
    }

    private static String getNormStr(Map<String, String> map, String key, String fallback) {
        String val = map.get(key);
        if (val == null || val.trim().isEmpty()) {
            return fallback;
        }
        return val.trim();
    }

    private static String getNormRaw(Map<String, String> map, String key, String fallback) {
        String val = map.get(key);
        return (val == null || val.isEmpty()) ? fallback : val;
    }

    private static boolean getNormBool(Map<String, String> map, String key, boolean fallback) {
        Boolean parsed = getNormNullableBool(map, key);
        return parsed != null ? parsed : fallback;
    }

    private static Boolean getNormNullableBool(Map<String, String> map, String key) {
        String val = map.get(key);
        if (val == null || val.trim().isEmpty()) {
            return null;
        }
        String norm = val.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(norm) || "1".equals(norm) || "yes".equals(norm) || "on".equals(norm)) {
            return Boolean.TRUE;
        }
        if ("false".equals(norm) || "0".equals(norm) || "no".equals(norm) || "off".equals(norm)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static int getNormNonNegInt(Map<String, String> map, String key, int fallback) {
        String val = map.get(key);
        if (val == null || val.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Math.max(0, Integer.parseInt(val.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int getNormPositiveInt(Map<String, String> map, String key, int fallback) {
        return parseSafePositiveInt(map.get(key), fallback);
    }

    private static int parseSafePositiveInt(String val, int fallback) {
        if (val == null || val.trim().isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long getNormPositiveLong(Map<String, String> map, String key, long fallback) {
        String val = map.get(key);
        if (val == null || val.trim().isEmpty()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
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
