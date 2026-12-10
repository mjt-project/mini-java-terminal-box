package com.mjt.box.service;

import com.mjt.box.config.ConfigManager;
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
 * Manages built-in SSH / SFTP / FTP configuration exclusively under {@code config/service/}:
 * {@code account.conf}, {@code sshd.conf}, {@code sftp.conf}, and {@code ftp.conf}.
 * Automatically migrates and removes legacy {@code config/service.conf*} and {@code config/server.conf*} files.
 */
public class ServiceConfigManager {

    public static final String CONFIG_DIR = "config";
    public static final String SERVICE_DIR = "config/service";
    public static final String ACCOUNT_CONFIG_FILE = "config/service/account.conf";
    public static final String SSHD_CONFIG_FILE = "config/service/sshd.conf";
    public static final String SFTP_CONFIG_FILE = "config/service/sftp.conf";
    public static final String FTP_CONFIG_FILE = "config/service/ftp.conf";

    private static final String[] LEGACY_SERVER_FILES = {
            "config/server.conf",
            "config/server.conf.bak",
            "config/server.config",
            "config/server",
            "config/server.properties"
    };

    private static final String[] LEGACY_SERVICE_FILES = {
            "config/service.conf",
            "config/service.conf.bak",
            "config/service.config",
            "config/service.properties"
    };

    private static final String[] LEGACY_SSH_DIR_FILES = { "ssh-config.conf", "ssh-config", "ssh-config.properties", "ssh.conf" };
    private static final String[] LEGACY_SFTP_DIR_FILES = { "sftp-config.conf", "sftp-config", "sftp-config.properties" };
    private static final String[] LEGACY_FTP_DIR_FILES = { "ftp-config.conf", "ftp-config", "ftp-config.properties" };

    private static final String PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int DEFAULT_PASSWORD_LENGTH = 12;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Ensures {@code config/service/} and its 4 configuration files exist,
     * migrating and removing any obsolete {@code config/service.conf*} or {@code config/server.conf*} files.
     */
    public static synchronized void ensureConfigLayout() {
        File configDir = MjtPaths.resolve(CONFIG_DIR);
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        File serviceDir = MjtPaths.resolve(SERVICE_DIR);
        if (!serviceDir.exists()) {
            serviceDir.mkdirs();
        }

        // 1. Gather any legacy configuration files before deleting them
        Properties legacyRootProps = new Properties();
        List<File> foundLegacyRootFiles = new ArrayList<>();
        collectLegacyProperties(LEGACY_SERVER_FILES, legacyRootProps, foundLegacyRootFiles);
        collectLegacyProperties(LEGACY_SERVICE_FILES, legacyRootProps, foundLegacyRootFiles);

        List<File> foundLegacyDirFiles = new ArrayList<>();
        Properties legacySshDir = loadLegacyDirGroup(serviceDir, LEGACY_SSH_DIR_FILES, foundLegacyDirFiles);
        Properties legacySftpDir = loadLegacyDirGroup(serviceDir, LEGACY_SFTP_DIR_FILES, foundLegacyDirFiles);
        Properties legacyFtpDir = loadLegacyDirGroup(serviceDir, LEGACY_FTP_DIR_FILES, foundLegacyDirFiles);
        migrateLegacyHostKey(serviceDir);

        boolean hasLegacy = !foundLegacyRootFiles.isEmpty() || !foundLegacyDirFiles.isEmpty();

        // 2. Ensure account.conf, sshd.conf, sftp.conf, ftp.conf exist and receive migrated settings
        File accountFile = MjtPaths.resolve(ACCOUNT_CONFIG_FILE);
        ensureAccountConfigFile(accountFile, legacyRootProps, legacySshDir, legacySftpDir, legacyFtpDir);

        ensureSshdConfigFile(MjtPaths.resolve(SSHD_CONFIG_FILE), hasLegacy, legacyRootProps, legacySshDir);
        ensureSftpConfigFile(MjtPaths.resolve(SFTP_CONFIG_FILE), hasLegacy, legacyRootProps, legacySftpDir);
        ensureFtpConfigFile(MjtPaths.resolve(FTP_CONFIG_FILE), hasLegacy, legacyRootProps, legacyFtpDir);

        // 3. Purge legacy files once safely written into config/service/
        purgeLegacyFiles(foundLegacyDirFiles);
        purgeLegacyFiles(foundLegacyRootFiles);
    }

    private static void collectLegacyProperties(String[] candidates, Properties into, List<File> foundFiles) {
        for (String rel : candidates) {
            File f = MjtPaths.resolve(rel);
            if (f.isFile()) {
                foundFiles.add(f);
                Properties p = loadProperties(f);
                for (String name : p.stringPropertyNames()) {
                    into.setProperty(name, p.getProperty(name, ""));
                }
            }
        }
    }

    private static Properties loadLegacyDirGroup(File serviceDir, String[] names, List<File> foundFiles) {
        Properties props = new Properties();
        for (String name : names) {
            File f = new File(serviceDir, name);
            if (f.isFile()) {
                foundFiles.add(f);
                Properties p = loadProperties(f);
                for (String key : p.stringPropertyNames()) {
                    props.setProperty(key, p.getProperty(key, ""));
                }
            }
        }
        return props;
    }

    private static void migrateLegacyHostKey(File serviceDir) {
        File oldKey = new File(serviceDir, ".keys/ssh_host_key.ser");
        File newKey = MjtPaths.resolve("config/.keys/ssh_host_key.ser");
        if (oldKey.isFile()) {
            try {
                if (!newKey.exists()) {
                    if (newKey.getParentFile() != null) {
                        newKey.getParentFile().mkdirs();
                    }
                    Files.copy(oldKey.toPath(), newKey.toPath());
                }
                Files.deleteIfExists(oldKey.toPath());
                File oldKeysDir = oldKey.getParentFile();
                if (oldKeysDir != null && oldKeysDir.isDirectory()) {
                    String[] list = oldKeysDir.list();
                    if (list == null || list.length == 0) {
                        oldKeysDir.delete();
                    }
                }
            } catch (IOException e) {
                OutputLogger.warning(I18n.t("svc_cfg.migrate_warn", oldKey.getPath(), e.getMessage()));
            }
        }
    }

    private static void purgeLegacyFiles(List<File> files) {
        for (File obsolete : files) {
            if (!obsolete.isFile()) {
                continue;
            }
            try {
                if (Files.deleteIfExists(obsolete.toPath())) {
                    OutputLogger.info(I18n.t("svc_cfg.server_removed", obsolete.getPath()));
                }
            } catch (IOException e) {
                OutputLogger.warning(I18n.t("svc_cfg.migrate_warn", obsolete.getPath(), e.getMessage()));
            }
        }
    }

    private static void ensureAccountConfigFile(
            File accountFile, Properties rootProps,
            Properties sshDirProps, Properties sftpDirProps, Properties ftpDirProps) {
        if (accountFile.isFile()) {
            return;
        }
        boolean sshDefault = sshDirProps.isEmpty() ? true : getBoolean(sshDirProps, true, "enabled", "enable");
        boolean sftpDefault = sftpDirProps.isEmpty() ? true : getBoolean(sftpDirProps, true, "enabled", "enable");
        boolean ftpDefault = ftpDirProps.isEmpty() ? false : getBoolean(ftpDirProps, false, "enabled", "enable");

        boolean sshOn = getBoolean(rootProps, sshDefault, "ssh-enable", "ssh-enabled", "ssh");
        boolean sftpOn = getBoolean(rootProps, sftpDefault, "sftp-enable", "sftp-enabled", "sftp");
        boolean ftpOn = getBoolean(rootProps, ftpDefault, "ftp-enable", "ftp-enabled", "ftp", "fpt");

        String user = getString(rootProps, "",
                "username", "user", "ssh-username", "ssh-user", "sftp-username", "sftp-user", "ftp-username", "ftp-user");
        if (user.isEmpty()) user = getString(sshDirProps, "", "username", "user");
        if (user.isEmpty()) user = getString(sftpDirProps, "", "username", "user");
        if (user.isEmpty()) user = getString(ftpDirProps, "", "username", "user");
        if (user.isEmpty()) user = "mjt";

        String pass = getString(rootProps, "",
                "password", "pass", "ssh-password", "ssh-pass", "sftp-password", "sftp-pass", "ftp-password", "ftp-pass");
        if (pass.isEmpty()) pass = getString(sshDirProps, "", "password", "pass");
        if (pass.isEmpty()) pass = getString(sftpDirProps, "", "password", "pass");
        if (pass.isEmpty()) pass = getString(ftpDirProps, "", "password", "pass");
        pass = nonEmptyOrGenerate(pass);

        String authKeys = getString(rootProps, "",
                "authorized-keys-file", "authorized-keys", "ssh-authorized-keys-file", "sftp-authorized-keys-file");
        if (authKeys.isEmpty()) authKeys = getString(sshDirProps, "", "authorized-keys-file", "authorized-keys");
        if (authKeys.isEmpty()) authKeys = getString(sftpDirProps, "", "authorized-keys-file", "authorized-keys");

        boolean readOnly = getBoolean(rootProps, false, "read-only", "readonly");
        String rootDir = getString(rootProps, "auto", "root-dir", "home-dir");
        String shellMode = getString(rootProps, "auto", "ssh-shell-mode", "shell-mode");
        if ("auto".equalsIgnoreCase(shellMode) && !sshDirProps.isEmpty()) {
            shellMode = getString(sshDirProps, "auto", "shell-mode");
        }

        String content = I18n.t("svc_cfg.daemon.account_template",
                sshOn, sftpOn, ftpOn, user, pass, authKeys, readOnly, rootDir, shellMode);
        writeDaemonFile(accountFile, content, I18n.t("svc_cfg.account_created",
                accountFile.getPath(), sshOn, sftpOn, ftpOn, user));
    }

    private static void ensureSshdConfigFile(
            File sshdFile, boolean hasLegacy, Properties rootProps, Properties dirProps) {
        String globalIp = getString(rootProps, "127.0.0.1", "ip", "bind-ip", "host");
        boolean globalRoute = getBoolean(rootProps, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        if (!dirProps.isEmpty()) {
            globalRoute = getBoolean(dirProps, globalRoute,
                    "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        }

        String ip = firstNonEmpty(
                rawProperty(rootProps, "ssh-ip", "ssh-bind-ip", "ssh-host"),
                rawProperty(dirProps, "ip", "bind-ip", "host"),
                globalIp);
        String port = firstNonEmpty(
                rawProperty(rootProps, "ssh-port", "ssh-listen-port"),
                rawProperty(dirProps, "port", "listen-port"),
                "auto");
        boolean route = getBoolean(rootProps, globalRoute,
                "ssh-smart-multiplexer-route", "ssh-smartplex-route", "ssh-mjt-box-route", "ssh-multiplex-route");
        String shellMode = firstNonEmpty(
                rawProperty(rootProps, "ssh-shell-mode", "shell-mode"),
                rawProperty(dirProps, "shell-mode"),
                "");
        String hostname = firstNonEmpty(
                rawProperty(rootProps, "ssh-hostname", "ssh-host-name", "ssh-display-host", "ssh-server-name", "ssh-domain"),
                rawProperty(rootProps, "hostname", "host-name", "display-host", "server-name", "domain"),
                "");
        String promptSymbol = firstNonEmpty(
                rawProperty(rootProps, "ssh-prompt-symbol", "prompt-symbol"),
                "", "");
        int maxSessions = getNonNegativeInt(rootProps, 0, "ssh-max-sessions", "max-sessions");
        String authKeys = firstNonEmpty(
                rawProperty(rootProps, "ssh-authorized-keys-file", "ssh-authorized-keys"),
                rawProperty(dirProps, "authorized-keys-file", "authorized-keys"),
                "");

        if (!sshdFile.isFile()) {
            String content = buildSshdContent(ip, port, route, shellMode, hostname, promptSymbol, maxSessions, authKeys);
            writeDaemonFile(sshdFile, content, I18n.t("svc_cfg.daemon_created", sshdFile.getPath()));
            return;
        }
        if (hasLegacy) {
            Map<String, String> patch = new LinkedHashMap<>();
            patch.put("Ip", ip);
            patch.put("Port", port);
            patch.put("SmartMultiplexerRoute", String.valueOf(route));
            if (!hostname.isEmpty()) patch.put("Hostname", hostname);
            if (!promptSymbol.isEmpty()) patch.put("PromptSymbol", promptSymbol);
            if (!shellMode.isEmpty() && !"auto".equalsIgnoreCase(shellMode)) patch.put("ShellMode", shellMode);
            if (maxSessions > 0) patch.put("MaxSessions", String.valueOf(maxSessions));
            if (!authKeys.isEmpty()) patch.put("AuthorizedKeysFile", authKeys);
            patchExistingDaemonFile(sshdFile, patch);
        }
    }

    private static void ensureSftpConfigFile(
            File sftpFile, boolean hasLegacy, Properties rootProps, Properties dirProps) {
        String globalIp = getString(rootProps, "127.0.0.1", "ip", "bind-ip", "host");
        boolean globalRoute = getBoolean(rootProps, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        if (!dirProps.isEmpty()) {
            globalRoute = getBoolean(dirProps, globalRoute,
                    "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        }

        String ip = firstNonEmpty(
                rawProperty(rootProps, "sftp-ip", "sftp-bind-ip", "sftp-host"),
                rawProperty(dirProps, "ip", "bind-ip", "host"),
                globalIp);
        String port = firstNonEmpty(
                rawProperty(rootProps, "sftp-port", "sftp-listen-port"),
                rawProperty(dirProps, "port", "listen-port"),
                "auto");
        boolean route = getBoolean(rootProps, globalRoute,
                "sftp-smart-multiplexer-route", "sftp-smartplex-route", "sftp-mjt-box-route", "sftp-multiplex-route");
        String rootDir = firstNonEmpty(
                rawProperty(rootProps, "sftp-root-dir", "sftp-home-dir"),
                rawProperty(dirProps, "root-dir", "home-dir"),
                "");
        if ("auto".equalsIgnoreCase(rootDir)) rootDir = "";
        String readOnlyRaw = firstNonEmpty(
                rawProperty(rootProps, "sftp-read-only", "sftp-readonly"),
                rawProperty(dirProps, "read-only", "readonly"),
                "");
        int maxSessions = getNonNegativeInt(rootProps, 0, "sftp-max-sessions", "max-sessions");
        String authKeys = firstNonEmpty(
                rawProperty(rootProps, "sftp-authorized-keys-file", "sftp-authorized-keys"),
                rawProperty(dirProps, "authorized-keys-file", "authorized-keys"),
                "");

        if (!sftpFile.isFile()) {
            String content = buildSftpContent(ip, port, route, rootDir, readOnlyRaw, maxSessions, authKeys);
            writeDaemonFile(sftpFile, content, I18n.t("svc_cfg.daemon_created", sftpFile.getPath()));
            return;
        }
        if (hasLegacy) {
            Map<String, String> patch = new LinkedHashMap<>();
            patch.put("Ip", ip);
            patch.put("Port", port);
            patch.put("SmartMultiplexerRoute", String.valueOf(route));
            if (!rootDir.isEmpty()) patch.put("RootDir", rootDir);
            if (!readOnlyRaw.isEmpty()) patch.put("ReadOnly", readOnlyRaw);
            if (maxSessions > 0) patch.put("MaxSessions", String.valueOf(maxSessions));
            if (!authKeys.isEmpty()) patch.put("AuthorizedKeysFile", authKeys);
            patchExistingDaemonFile(sftpFile, patch);
        }
    }

    private static void ensureFtpConfigFile(
            File ftpFile, boolean hasLegacy, Properties rootProps, Properties dirProps) {
        String globalIp = getString(rootProps, "127.0.0.1", "ip", "bind-ip", "host");
        boolean globalRoute = getBoolean(rootProps, true,
                "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        if (!dirProps.isEmpty()) {
            globalRoute = getBoolean(dirProps, globalRoute,
                    "smart-multiplexer-route", "smartplex-route", "mjt-box-route", "multiplex-route");
        }

        String ip = firstNonEmpty(
                rawProperty(rootProps, "ftp-ip", "ftp-bind-ip", "ftp-host"),
                rawProperty(dirProps, "ip", "bind-ip", "host"),
                globalIp);
        String port = firstNonEmpty(
                rawProperty(rootProps, "ftp-port", "ftp-listen-port"),
                rawProperty(dirProps, "port", "listen-port"),
                "auto");
        boolean route = getBoolean(rootProps, globalRoute,
                "ftp-smart-multiplexer-route", "ftp-smartplex-route", "ftp-mjt-box-route", "ftp-multiplex-route");
        int maxSessions = getNonNegativeInt(rootProps, 0, "ftp-max-sessions", "max-sessions");
        String passivePorts = firstNonEmpty(
                rawProperty(rootProps, "ftp-passive-ports", "passive-ports"),
                rawProperty(dirProps, "passive-ports"),
                "auto");
        String passiveExtIp = firstNonEmpty(
                rawProperty(rootProps, "ftp-passive-external-address", "ftp-passive-external-ip", "passive-external-address"),
                rawProperty(dirProps, "passive-external-address", "passive-external-ip"),
                "");
        String allowAnonRaw = firstNonEmpty(
                rawProperty(rootProps, "ftp-allow-anonymous", "allow-anonymous"),
                rawProperty(dirProps, "allow-anonymous"),
                "false");
        String rootDir = firstNonEmpty(
                rawProperty(rootProps, "ftp-root-dir", "ftp-home-dir"),
                rawProperty(dirProps, "root-dir", "home-dir"),
                "");
        if ("auto".equalsIgnoreCase(rootDir)) rootDir = "";
        String readOnlyRaw = firstNonEmpty(
                rawProperty(rootProps, "ftp-read-only", "ftp-readonly"),
                rawProperty(dirProps, "read-only", "readonly"),
                "");

        if (!ftpFile.isFile()) {
            String content = buildFtpContent(
                    ip, port, route, maxSessions, passivePorts, passiveExtIp, allowAnonRaw, rootDir, readOnlyRaw);
            writeDaemonFile(ftpFile, content, I18n.t("svc_cfg.daemon_created", ftpFile.getPath()));
            return;
        }
        if (hasLegacy) {
            Map<String, String> patch = new LinkedHashMap<>();
            patch.put("Ip", ip);
            patch.put("Port", port);
            patch.put("SmartMultiplexerRoute", String.valueOf(route));
            if (maxSessions > 0) patch.put("MaxSessions", String.valueOf(maxSessions));
            if (!"auto".equalsIgnoreCase(passivePorts)) patch.put("PassivePorts", passivePorts);
            if (!passiveExtIp.isEmpty()) patch.put("PassiveExternalAddress", passiveExtIp);
            if ("true".equalsIgnoreCase(allowAnonRaw)) patch.put("AllowAnonymous", "true");
            if (!rootDir.isEmpty()) patch.put("RootDir", rootDir);
            if (!readOnlyRaw.isEmpty()) patch.put("ReadOnly", readOnlyRaw);
            patchExistingDaemonFile(ftpFile, patch);
        }
    }

    private static void patchExistingDaemonFile(File file, Map<String, String> updates) {
        Map<String, String> existing = loadNormalizedProperties(file);
        for (Map.Entry<String, String> entry : updates.entrySet()) {
            String normKey = entry.getKey().replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
            String cur = existing.get(normKey);
            boolean missingOrZeroDefault = (cur == null || cur.trim().isEmpty()
                    || ("maxsessions".equals(normKey) && "0".equals(cur.trim())));
            if (missingOrZeroDefault) {
                try {
                    ConfigManager.updateOrAddProperty(file, entry.getKey(), entry.getValue());
                } catch (IOException e) {
                    OutputLogger.warning(I18n.t("svc_cfg.migrate_warn", file.getPath(), e.getMessage()));
                }
            }
        }
    }

    private static void writeDaemonFile(File file, String content, String successMessage) {
        try {
            if (file.getParentFile() != null && !file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
            OutputLogger.success(successMessage);
        } catch (IOException e) {
            OutputLogger.error(I18n.t("svc_cfg.write_err", file.getPath(), e.getMessage()));
        }
    }

    public static Map<ServiceType, ServiceConfig> loadAll() {
        ensureConfigLayout();
        AccountDirectoryConfig accountCfg = loadAccountConfig();
        SshdDaemonConfig sshdCfg = loadSshdDaemonConfig();
        SftpDaemonConfig sftpCfg = loadSftpDaemonConfig();
        FtpDaemonConfig ftpCfg = loadFtpDaemonConfig();
        Map<ServiceType, ServiceConfig> result = new EnumMap<>(ServiceType.class);
        for (ServiceType type : ServiceType.values()) {
            result.put(type, buildServiceConfig(type, accountCfg, sshdCfg, sftpCfg, ftpCfg));
        }
        return result;
    }

    public static ServiceConfig load(ServiceType type) {
        return loadAll().get(type);
    }

    public static AccountDirectoryConfig loadAccountConfig() {
        File accountFile = MjtPaths.resolve(ACCOUNT_CONFIG_FILE);
        Properties accRawProps = loadProperties(accountFile);
        Map<String, String> m = normalizeMap(accRawProps);

        boolean sshEnabled = firstNonNullBoolOrDefault(m, true, "ssh", "sshenable", "sshenabled");
        boolean sftpEnabled = firstNonNullBoolOrDefault(m, true, "sftp", "sftpenable", "sftpenabled");
        boolean ftpEnabled = firstNonNullBoolOrDefault(m, false, "ftp", "ftpenable", "ftpenabled", "fpt");

        String primaryUser = getNormStr(m, "username", getNormStr(m, "user", "mjt"));
        if (primaryUser.isEmpty()) {
            primaryUser = "mjt";
        }
        String primaryPass = getNormRaw(m, "password", getNormRaw(m, "pass", ""));
        boolean primarySsh = firstNonNullBoolOrDefault(m, true, "allowssh", "primaryssh");
        boolean primarySftp = firstNonNullBoolOrDefault(m, true, "allowsftp", "primarysftp");
        boolean primaryFtp = firstNonNullBoolOrDefault(m, true, "allowftp", "primaryftp");
        boolean primaryRo = firstNonNullBoolOrDefault(m, false, "readonly", "primaryreadonly");
        String primaryRoot = getNormStr(m, "rootdir", getNormStr(m, "homedir", "auto"));
        String primaryAuthKeys = getNormStr(m, "authorizedkeysfile", getNormStr(m, "authorizedkeys", ""));
        String primaryShellMode = getNormStr(m, "shellmode", "auto");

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
                getFirstNormStr(m, def.getIp(), "ip", "bindip", "host"),
                getFirstNormStr(m, def.getPortRaw(), "port", "listenport"),
                firstNonNullBoolOrDefault(m, def.isSmartMultiplexerRoute(),
                        "smartmultiplexerroute", "smartplexroute", "mjtboxroute", "multiplexroute"),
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
                getFirstNormStr(m, def.getIp(), "ip", "bindip", "host"),
                getFirstNormStr(m, def.getPortRaw(), "port", "listenport"),
                firstNonNullBoolOrDefault(m, def.isSmartMultiplexerRoute(),
                        "smartmultiplexerroute", "smartplexroute", "mjtboxroute", "multiplexroute"),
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
                getFirstNormStr(m, def.getIp(), "ip", "bindip", "host"),
                getFirstNormStr(m, def.getPortRaw(), "port", "listenport"),
                firstNonNullBoolOrDefault(m, def.isSmartMultiplexerRoute(),
                        "smartmultiplexerroute", "smartplexroute", "mjtboxroute", "multiplexroute"),
                getNormNonNegInt(m, "maxsessions", def.getMaxSessions()),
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
     * Generates a combined modification fingerprint across {@code config/service/} for Hot-Reload.
     */
    public static String computeFingerprint() {
        return fileStamp(MjtPaths.resolve(ACCOUNT_CONFIG_FILE)) + "|"
                + fileStamp(MjtPaths.resolve(SSHD_CONFIG_FILE)) + "|"
                + fileStamp(MjtPaths.resolve(SFTP_CONFIG_FILE)) + "|"
                + fileStamp(MjtPaths.resolve(FTP_CONFIG_FILE));
    }

    private static String fileStamp(File f) {
        return (f != null && f.exists()) ? (f.lastModified() + ":" + f.length()) : "-1:-1";
    }

    /**
     * Resolves the filesystem root for SFTP / FTP according to root-dir ({@code auto}, {@code rootfs}, or custom path).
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
     * Builds candidate bind ports in order: standard port (if auto) -> fallbacks -> ephemeral (0).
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

    private static ServiceConfig buildServiceConfig(
            ServiceType type, AccountDirectoryConfig accountCfg,
            SshdDaemonConfig sshdCfg, SftpDaemonConfig sftpCfg, FtpDaemonConfig ftpCfg) {
        AccountEntry primaryAcc = accountCfg != null ? accountCfg.getPrimaryAccount() : null;
        String username = (primaryAcc != null && !primaryAcc.getUsername().isEmpty())
                ? primaryAcc.getUsername() : "mjt";
        String password = (primaryAcc != null) ? primaryAcc.getPassword() : "";

        boolean enabled;
        boolean smartPlexRoute;
        String ip;
        String portRaw;
        int maxSessions;
        String sourceFile;
        String rootDir = primaryAcc != null ? primaryAcc.getRootDir() : "auto";
        boolean readOnly = primaryAcc != null && primaryAcc.isReadOnly();
        String shellMode = primaryAcc != null ? primaryAcc.getShellMode() : "auto";
        String authorizedKeysFile = primaryAcc != null ? primaryAcc.getAuthorizedKeysFile() : "";
        String passivePorts = "auto";
        String passiveExternalAddress = "";
        boolean allowAnonymous = false;
        String displayHost = "";
        String promptSymbol = "auto";

        if (type == ServiceType.SSH) {
            enabled = accountCfg == null || accountCfg.isSshEnabled();
            smartPlexRoute = sshdCfg.isSmartMultiplexerRoute();
            ip = sshdCfg.getIp();
            portRaw = sshdCfg.getPortRaw();
            maxSessions = sshdCfg.getMaxSessionsOverride();
            sourceFile = SSHD_CONFIG_FILE;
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
        } else if (type == ServiceType.SFTP) {
            enabled = accountCfg == null || accountCfg.isSftpEnabled();
            smartPlexRoute = sftpCfg.isSmartMultiplexerRoute();
            ip = sftpCfg.getIp();
            portRaw = sftpCfg.getPortRaw();
            maxSessions = sftpCfg.getMaxSessionsOverride();
            sourceFile = SFTP_CONFIG_FILE;
            if (!sftpCfg.getRootDirOverride().isEmpty()) {
                rootDir = sftpCfg.getRootDirOverride();
            }
            if (sftpCfg.getReadOnlyOverride() != null) {
                readOnly = sftpCfg.getReadOnlyOverride();
            }
            if (!sftpCfg.getAuthorizedKeysFileOverride().isEmpty()) {
                authorizedKeysFile = sftpCfg.getAuthorizedKeysFileOverride();
            }
        } else {
            enabled = accountCfg != null && accountCfg.isFtpEnabled();
            smartPlexRoute = ftpCfg.isSmartMultiplexerRoute();
            ip = ftpCfg.getIp();
            portRaw = ftpCfg.getPortRaw();
            maxSessions = ftpCfg.getMaxSessions();
            sourceFile = FTP_CONFIG_FILE;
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

        int explicitPort = parsePort(portRaw, sourceFile);
        return new ServiceConfig(
                type, enabled, smartPlexRoute, username, password, ip,
                portRaw, explicitPort, maxSessions, rootDir, readOnly, shellMode,
                authorizedKeysFile, passivePorts, passiveExternalAddress, allowAnonymous,
                displayHost, promptSymbol);
    }

    private static String buildSshdContent(
            String ip, String port, boolean smartMuxRoute,
            String shellMode, String hostname, String promptSymbol, int maxSessions, String authKeys) {
        SshdDaemonConfig d = SshdDaemonConfig.defaults();
        return I18n.t("svc_cfg.daemon.sshd_template",
                ip,
                port,
                smartMuxRoute,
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
                authKeys != null ? authKeys : "",
                d.getPreferredAuthentications(),
                d.getMaxAuthTries(),
                d.getLoginGraceTimeSec(),
                d.isPermitTty() ? "yes" : "no",
                d.isPermitExec() ? "yes" : "no",
                shellMode != null ? shellMode : "",
                hostname != null ? hostname : "",
                promptSymbol != null ? promptSymbol : "",
                maxSessions,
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

    private static String buildSftpContent(
            String ip, String port, boolean smartMuxRoute,
            String rootDir, String readOnlyRaw, int maxSessions, String authKeys) {
        SftpDaemonConfig d = SftpDaemonConfig.defaults();
        return I18n.t("svc_cfg.daemon.sftp_template",
                ip,
                port,
                smartMuxRoute,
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
                rootDir != null ? rootDir : "",
                readOnlyRaw != null ? readOnlyRaw : "",
                maxSessions,
                authKeys != null ? authKeys : "");
    }

    private static String buildFtpContent(
            String ip, String port, boolean smartMuxRoute, int maxSessions,
            String passivePorts, String passiveExtIp, String allowAnonRaw,
            String rootDir, String readOnlyRaw) {
        FtpDaemonConfig d = FtpDaemonConfig.defaults();
        return I18n.t("svc_cfg.daemon.ftp_template",
                ip,
                port,
                smartMuxRoute,
                maxSessions,
                d.getMaxLogins(),
                d.getMaxThreads(),
                d.getMaxLoginFailures(),
                d.getLoginFailureDelayMs(),
                d.getMaxAnonymousLogins(),
                d.getIdleTimeoutSec(),
                d.getDataIdleTimeoutSec(),
                d.isActiveEnabled(),
                d.isPassiveIpCheck(),
                (passivePorts == null || passivePorts.trim().isEmpty()) ? "auto" : passivePorts.trim(),
                passiveExtIp != null ? passiveExtIp : "",
                (allowAnonRaw == null || allowAnonRaw.trim().isEmpty()) ? "false" : allowAnonRaw.trim(),
                rootDir != null ? rootDir : "",
                readOnlyRaw != null ? readOnlyRaw : "");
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

    private static String firstNonEmpty(String first, String second, String fallback) {
        if (first != null && !first.trim().isEmpty()) return first.trim();
        if (second != null && !second.trim().isEmpty()) return second.trim();
        return fallback;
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

    private static String getFirstNormStr(Map<String, String> map, String fallback, String... keys) {
        for (String key : keys) {
            String val = map.get(key);
            if (val != null && !val.trim().isEmpty()) {
                return val.trim();
            }
        }
        return fallback;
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
