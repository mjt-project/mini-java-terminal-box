package com.mjt.box.service;

import com.mjt.box.i18n.I18n;
import com.mjt.box.service.DaemonConfigs.AccountDirectoryConfig;
import com.mjt.box.service.DaemonConfigs.AccountEntry;
import com.mjt.box.service.DaemonConfigs.FtpDaemonConfig;
import com.mjt.box.ui.OutputLogger;
import org.apache.ftpserver.ConnectionConfigFactory;
import org.apache.ftpserver.DataConnectionConfigurationFactory;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.filesystem.nativefs.NativeFileSystemFactory;
import org.apache.ftpserver.ftplet.Authentication;
import org.apache.ftpserver.ftplet.AuthenticationFailedException;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.ftplet.DefaultFtplet;
import org.apache.ftpserver.ftplet.FtpException;
import org.apache.ftpserver.ftplet.FtpReply;
import org.apache.ftpserver.ftplet.FtpRequest;
import org.apache.ftpserver.ftplet.FtpSession;
import org.apache.ftpserver.ftplet.FtpletResult;
import org.apache.ftpserver.ftplet.User;
import org.apache.ftpserver.ftplet.UserManager;
import org.apache.ftpserver.listener.Listener;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.usermanager.AnonymousAuthentication;
import org.apache.ftpserver.usermanager.UsernamePasswordAuthentication;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.ConcurrentLoginPermission;
import org.apache.ftpserver.usermanager.impl.TransferRatePermission;
import org.apache.ftpserver.usermanager.impl.WritePermission;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Máy chủ FTP tích hợp dựa trên Apache FtpServer.
 */
public class EmbeddedFtpServer {

    private static final String DEFAULT_PASSIVE_PORTS = "21200-21250";

    private final ServiceConfig config;
    private final FtpDaemonConfig ftpDaemonConfig;
    private final AccountDirectoryConfig accountConfig;
    private final Set<Integer> excludedPorts;

    private FtpServer ftpServer;
    private int actualBoundPort = -1;
    private String actualBoundIp;
    private volatile boolean running = false;

    public EmbeddedFtpServer(ServiceConfig config, Set<Integer> excludedPorts) {
        this(config, ServiceConfigManager.loadFtpDaemonConfig(), null, excludedPorts);
    }

    public EmbeddedFtpServer(ServiceConfig config, FtpDaemonConfig ftpDaemonConfig, Set<Integer> excludedPorts) {
        this(config, ftpDaemonConfig, null, excludedPorts);
    }

    public EmbeddedFtpServer(ServiceConfig config, FtpDaemonConfig ftpDaemonConfig,
                             AccountDirectoryConfig accountConfig, Set<Integer> excludedPorts) {
        this.config = config;
        this.ftpDaemonConfig = ftpDaemonConfig != null ? ftpDaemonConfig : FtpDaemonConfig.defaults();
        this.accountConfig = accountConfig;
        this.excludedPorts = excludedPorts != null ? excludedPorts : Collections.emptySet();
    }

    public void start() throws IOException {
        if (!config.hasValidPasswordCredentials() && !config.isAllowAnonymous()) {
            OutputLogger.warning(I18n.t("ftp.empty_creds"));
        }

        String bindIp = config.getIp();
        Path rootDir = ServiceConfigManager.resolveRootPath(config);
        List<Integer> candidates = ServiceConfigManager.resolveCandidatePorts(config, excludedPorts);

        Exception lastError = null;
        for (int candidatePort : candidates) {
            int portToBind = candidatePort == 0 ? findFreeEphemeralPort(bindIp) : candidatePort;
            FtpServer candidateServer = null;
            try {
                candidateServer = buildServerInstance(bindIp, portToBind, rootDir);
                candidateServer.start();
                this.ftpServer = candidateServer;
                this.actualBoundPort = portToBind;
                this.actualBoundIp = bindIp;
                this.running = true;

                if (config.isPortAuto() && this.actualBoundPort != config.getType().getStandardPort()) {
                    OutputLogger.info(I18n.t("ftp.port_fallback",
                            config.getType().getStandardPort(),
                            lastError != null ? simplifyError(lastError) : I18n.t("ssh.port_busy"),
                            actualBoundIp, actualBoundPort));
                }
                return;
            } catch (Exception e) {
                lastError = e;
                stopServerQuietly(candidateServer);
                if (!config.isPortAuto()) {
                    throw new IOException(I18n.t("ftp.bind_err", bindIp, portToBind, e.getMessage()), e);
                }
            }
        }

        throw new IOException(I18n.t("ftp.start_fail", bindIp, candidates,
                lastError != null ? lastError.getMessage() : "unknown"), lastError);
    }

    public void stop() {
        this.running = false;
        stopServerQuietly(this.ftpServer);
        this.ftpServer = null;
    }

    public boolean isRunning() {
        return running && ftpServer != null && !ftpServer.isStopped();
    }

    public int getActualBoundPort() {
        return actualBoundPort;
    }

    public String getActualBoundIp() {
        return actualBoundIp;
    }

    private FtpServer buildServerInstance(String bindIp, int port, Path rootDir) {
        FtpServerFactory serverFactory = new FtpServerFactory();

        ConnectionConfigFactory connCfg = new ConnectionConfigFactory();
        int maxLogins = config.getMaxSessions() > 0 ? config.getMaxSessions() : ftpDaemonConfig.getMaxLogins();
        connCfg.setMaxLogins(maxLogins);
        connCfg.setMaxThreads(ftpDaemonConfig.getMaxThreads());
        connCfg.setMaxLoginFailures(ftpDaemonConfig.getMaxLoginFailures());
        connCfg.setLoginFailureDelay(ftpDaemonConfig.getLoginFailureDelayMs());
        connCfg.setAnonymousLoginEnabled(config.isAllowAnonymous());
        connCfg.setMaxAnonymousLogins(ftpDaemonConfig.getMaxAnonymousLogins());
        serverFactory.setConnectionConfig(connCfg.createConnectionConfig());

        ListenerFactory listenerFactory = new ListenerFactory();
        listenerFactory.setPort(port);
        if (ftpDaemonConfig.getIdleTimeoutSec() > 0) {
            listenerFactory.setIdleTimeout(ftpDaemonConfig.getIdleTimeoutSec());
        }
        if (!"0.0.0.0".equals(bindIp)) {
            listenerFactory.setServerAddress(bindIp);
        }

        DataConnectionConfigurationFactory dataCfg = new DataConnectionConfigurationFactory();
        dataCfg.setIdleTime(ftpDaemonConfig.getDataIdleTimeoutSec());
        dataCfg.setActiveEnabled(ftpDaemonConfig.isActiveEnabled());
        String passivePorts = "auto".equalsIgnoreCase(config.getPassivePorts())
                ? DEFAULT_PASSIVE_PORTS
                : config.getPassivePorts();
        dataCfg.setPassivePorts(passivePorts);
        String extAddr = resolveResolvableExternalAddress(config);
        if (extAddr != null && !extAddr.isEmpty()) {
            dataCfg.setPassiveExternalAddress(extAddr);
            dataCfg.setPassiveAddress("0.0.0.0");
            dataCfg.setPassiveIpCheck(ftpDaemonConfig.isPassiveIpCheck());
        } else if (config.isSmartPlexRoute() || "0.0.0.0".equals(bindIp)) {
            dataCfg.setPassiveAddress("0.0.0.0");
            dataCfg.setPassiveIpCheck(ftpDaemonConfig.isPassiveIpCheck());
        } else {
            dataCfg.setPassiveAddress(bindIp);
            dataCfg.setPassiveIpCheck(ftpDaemonConfig.isPassiveIpCheck());
        }
        listenerFactory.setDataConnectionConfiguration(dataCfg.createDataConnectionConfiguration());

        Listener listener = listenerFactory.createListener();
        serverFactory.addListener("default", listener);

        NativeFileSystemFactory fsFactory = new NativeFileSystemFactory();
        fsFactory.setCreateHome(true);
        serverFactory.setFileSystem(fsFactory);

        serverFactory.setUserManager(new MjtFtpUserManager(config, ftpDaemonConfig, accountConfig, rootDir));

        serverFactory.setFtplets(Collections.singletonMap("mjtLogger", new DefaultFtplet() {
            @Override
            public FtpletResult onLogin(FtpSession session, FtpRequest request) throws FtpException, IOException {
                if (session.getUser() != null) {
                    OutputLogger.info(I18n.t("ftp.login",
                            session.getUser().getName(), session.getClientAddress()));
                }
                return super.onLogin(session, request);
            }
        }));

        return serverFactory.createServer();
    }

    private static String resolveResolvableExternalAddress(ServiceConfig cfg) {
        String candidate = cfg.getPassiveExternalAddress();
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = cfg.getDisplayHost();
        }
        if (candidate == null || candidate.trim().isEmpty()) {
            return null;
        }
        String trimmed = candidate.trim();
        if ("localhost".equalsIgnoreCase(trimmed) || "127.0.0.1".equals(trimmed)
                || "0.0.0.0".equals(trimmed) || "auto".equalsIgnoreCase(trimmed)) {
            return null;
        }
        try {
            return InetAddress.getByName(trimmed).getHostAddress();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int findFreeEphemeralPort(String bindIp) throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(bindIp))) {
            return socket.getLocalPort();
        }
    }

    private static void stopServerQuietly(FtpServer server) {
        if (server != null && !server.isStopped()) {
            try {
                server.stop();
            } catch (Exception ignored) {
            }
        }
    }

    private static String simplifyError(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? root.getClass().getSimpleName() : msg;
    }

    /**
     * Trình quản lý người dùng FTP trong bộ nhớ, đọc từ config/service/ (account.conf & ftp.conf).
     */
    private static class MjtFtpUserManager implements UserManager {

        private final ServiceConfig cfg;
        private final FtpDaemonConfig ftpDaemonConfig;
        private final AccountDirectoryConfig accountConfig;
        private final Path rootDir;

        MjtFtpUserManager(ServiceConfig cfg, FtpDaemonConfig ftpDaemonConfig,
                          AccountDirectoryConfig accountConfig, Path rootDir) {
            this.cfg = cfg;
            this.ftpDaemonConfig = ftpDaemonConfig;
            this.accountConfig = accountConfig;
            this.rootDir = rootDir;
        }

        private Path resolveAccountRoot(AccountEntry acc) {
            if (ftpDaemonConfig != null && !ftpDaemonConfig.getRootDirOverride().isEmpty()) {
                return rootDir;
            }
            if (acc != null && !acc.getRootDir().isEmpty() && !"auto".equalsIgnoreCase(acc.getRootDir())) {
                return ServiceConfigManager.resolveRootPath(acc.getRootDir(), "FTP:" + acc.getUsername());
            }
            return rootDir;
        }

        private BaseUser buildConfiguredUser(String name, Path homePath, boolean writeAllowed) {
            BaseUser user = new BaseUser();
            user.setName(name);
            user.setEnabled(true);
            user.setHomeDirectory(homePath.toAbsolutePath().toString());
            user.setMaxIdleTime(ftpDaemonConfig != null && ftpDaemonConfig.getIdleTimeoutSec() > 0
                    ? ftpDaemonConfig.getIdleTimeoutSec() : 300);

            List<Authority> authorities = new ArrayList<>();
            int maxLogins = cfg.getMaxSessions();
            authorities.add(new ConcurrentLoginPermission(maxLogins, maxLogins));
            authorities.add(new TransferRatePermission(0, 0));
            if (writeAllowed) {
                authorities.add(new WritePermission());
            }
            user.setAuthorities(authorities);
            return user;
        }

        @Override
        public User getUserByName(String username) {
            if (username == null) {
                return null;
            }
            if (accountConfig != null && !accountConfig.getAccounts().isEmpty()) {
                for (AccountEntry acc : accountConfig.getAccounts()) {
                    if (acc.isAllowFtp() && acc.hasValidPasswordCredentials() && acc.getUsername().equals(username)) {
                        return buildConfiguredUser(acc.getUsername(), resolveAccountRoot(acc),
                                !cfg.isReadOnly() && !acc.isReadOnly());
                    }
                }
            } else if (cfg.hasValidPasswordCredentials() && cfg.getUsername().equals(username)) {
                return buildConfiguredUser(cfg.getUsername(), rootDir, !cfg.isReadOnly());
            }
            if (cfg.isAllowAnonymous() && "anonymous".equalsIgnoreCase(username)) {
                return buildConfiguredUser("anonymous", rootDir, false);
            }
            return null;
        }

        @Override
        public String[] getAllUserNames() {
            List<String> names = new ArrayList<>();
            if (accountConfig != null && !accountConfig.getAccounts().isEmpty()) {
                for (AccountEntry acc : accountConfig.getAccounts()) {
                    if (acc.isAllowFtp() && acc.hasValidPasswordCredentials()) {
                        names.add(acc.getUsername());
                    }
                }
            } else if (cfg.hasValidPasswordCredentials()) {
                names.add(cfg.getUsername());
            }
            if (cfg.isAllowAnonymous()) {
                names.add("anonymous");
            }
            return names.toArray(new String[0]);
        }

        @Override
        public void delete(String username) throws FtpException {
            throw new FtpException(I18n.t("ftp.no_delete"));
        }

        @Override
        public void save(User user) throws FtpException {
            throw new FtpException(I18n.t("ftp.no_save"));
        }

        @Override
        public boolean doesExist(String username) {
            return getUserByName(username) != null;
        }

        @Override
        public User authenticate(Authentication authentication) throws AuthenticationFailedException {
            if (authentication instanceof AnonymousAuthentication) {
                if (cfg.isAllowAnonymous()) {
                    return buildConfiguredUser("anonymous", rootDir, false);
                }
                throw new AuthenticationFailedException(I18n.t("ftp.no_anon"));
            }
            if (authentication instanceof UsernamePasswordAuthentication) {
                UsernamePasswordAuthentication up = (UsernamePasswordAuthentication) authentication;
                String user = up.getUsername();
                String pass = up.getPassword();
                if (user != null && pass != null) {
                    if (accountConfig != null && !accountConfig.getAccounts().isEmpty()) {
                        for (AccountEntry acc : accountConfig.getAccounts()) {
                            if (acc.isAllowFtp() && acc.hasValidPasswordCredentials()) {
                                byte[] u1 = acc.getUsername().getBytes(StandardCharsets.UTF_8);
                                byte[] u2 = user.getBytes(StandardCharsets.UTF_8);
                                byte[] p1 = acc.getPassword().getBytes(StandardCharsets.UTF_8);
                                byte[] p2 = pass.getBytes(StandardCharsets.UTF_8);
                                if (MessageDigest.isEqual(u1, u2) && MessageDigest.isEqual(p1, p2)) {
                                    return buildConfiguredUser(acc.getUsername(), resolveAccountRoot(acc),
                                            !cfg.isReadOnly() && !acc.isReadOnly());
                                }
                            }
                        }
                    } else if (cfg.hasValidPasswordCredentials()) {
                        byte[] u1 = cfg.getUsername().getBytes(StandardCharsets.UTF_8);
                        byte[] u2 = user.getBytes(StandardCharsets.UTF_8);
                        byte[] p1 = cfg.getPassword().getBytes(StandardCharsets.UTF_8);
                        byte[] p2 = pass.getBytes(StandardCharsets.UTF_8);
                        if (MessageDigest.isEqual(u1, u2) && MessageDigest.isEqual(p1, p2)) {
                            return buildConfiguredUser(cfg.getUsername(), rootDir, !cfg.isReadOnly());
                        }
                    }
                }
            }
            throw new AuthenticationFailedException(I18n.t("ftp.bad_creds"));
        }

        @Override
        public String getAdminName() {
            return cfg.getUsername();
        }

        @Override
        public boolean isAdmin(String username) {
            return cfg.hasValidPasswordCredentials() && cfg.getUsername().equals(username);
        }
    }
}
