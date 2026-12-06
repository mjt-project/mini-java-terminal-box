package com.mjt.box.service;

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
    private final Set<Integer> excludedPorts;

    private FtpServer ftpServer;
    private int actualBoundPort = -1;
    private String actualBoundIp;
    private volatile boolean running = false;

    public EmbeddedFtpServer(ServiceConfig config, Set<Integer> excludedPorts) {
        this.config = config;
        this.excludedPorts = excludedPorts != null ? excludedPorts : Collections.emptySet();
    }

    public void start() throws IOException {
        if (!config.hasValidPasswordCredentials() && !config.isAllowAnonymous()) {
            OutputLogger.warning("Cấu hình FTP đang để trống username hoặc password; đăng nhập mật khẩu cho FTP sẽ bị chặn.");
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
                    OutputLogger.info(String.format(
                            "Dịch vụ [FTP]: Cổng tiêu chuẩn %d không khả dụng (%s) → tự động chuyển sang %s:%d",
                            config.getType().getStandardPort(),
                            lastError != null ? simplifyError(lastError) : "đang bận",
                            actualBoundIp, actualBoundPort));
                }
                return;
            } catch (Exception e) {
                lastError = e;
                stopServerQuietly(candidateServer);
                if (!config.isPortAuto()) {
                    throw new IOException("Không thể mở FTP tại " + bindIp + ":" + portToBind + ": " + e.getMessage(), e);
                }
            }
        }

        throw new IOException("Không thể khởi động máy chủ FTP trên " + bindIp
                + " (đã thử các cổng: " + candidates + "): "
                + (lastError != null ? lastError.getMessage() : "unknown"), lastError);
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
        int maxLogins = config.getMaxSessions() > 0 ? config.getMaxSessions() : 100;
        connCfg.setMaxLogins(maxLogins);
        connCfg.setMaxThreads(64);
        connCfg.setMaxLoginFailures(10);
        connCfg.setLoginFailureDelay(200);
        connCfg.setAnonymousLoginEnabled(config.isAllowAnonymous());
        connCfg.setMaxAnonymousLogins(20);
        serverFactory.setConnectionConfig(connCfg.createConnectionConfig());

        ListenerFactory listenerFactory = new ListenerFactory();
        listenerFactory.setPort(port);
        if (!"0.0.0.0".equals(bindIp)) {
            listenerFactory.setServerAddress(bindIp);
        }

        DataConnectionConfigurationFactory dataCfg = new DataConnectionConfigurationFactory();
        String passivePorts = "auto".equalsIgnoreCase(config.getPassivePorts())
                ? DEFAULT_PASSIVE_PORTS
                : config.getPassivePorts();
        dataCfg.setPassivePorts(passivePorts);
        String extAddr = resolveResolvableExternalAddress(config);
        if (extAddr != null && !extAddr.isEmpty()) {
            dataCfg.setPassiveExternalAddress(extAddr);
            dataCfg.setPassiveAddress("0.0.0.0");
            dataCfg.setPassiveIpCheck(false);
        } else if (config.isSmartPlexRoute() || "0.0.0.0".equals(bindIp)) {
            dataCfg.setPassiveAddress("0.0.0.0");
            dataCfg.setPassiveIpCheck(false);
        } else {
            dataCfg.setPassiveAddress(bindIp);
            dataCfg.setPassiveIpCheck(false);
        }
        listenerFactory.setDataConnectionConfiguration(dataCfg.createDataConnectionConfiguration());

        Listener listener = listenerFactory.createListener();
        serverFactory.addListener("default", listener);

        NativeFileSystemFactory fsFactory = new NativeFileSystemFactory();
        fsFactory.setCreateHome(true);
        serverFactory.setFileSystem(fsFactory);

        serverFactory.setUserManager(new MjtFtpUserManager(config, rootDir));

        serverFactory.setFtplets(Collections.singletonMap("mjtLogger", new DefaultFtplet() {
            @Override
            public FtpletResult onLogin(FtpSession session, FtpRequest request) throws FtpException, IOException {
                if (session.getUser() != null) {
                    OutputLogger.info(String.format("[FTP] Tài khoản '%s' đã đăng nhập từ %s",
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
     * Trình quản lý người dùng FTP trong bộ nhớ, đọc trực tiếp từ config/service.conf.
     */
    private static class MjtFtpUserManager implements UserManager {

        private final ServiceConfig cfg;
        private final Path rootDir;

        MjtFtpUserManager(ServiceConfig cfg, Path rootDir) {
            this.cfg = cfg;
            this.rootDir = rootDir;
        }

        private BaseUser buildConfiguredUser(String name, boolean writeAllowed) {
            BaseUser user = new BaseUser();
            user.setName(name);
            user.setEnabled(true);
            user.setHomeDirectory(rootDir.toAbsolutePath().toString());
            user.setMaxIdleTime(300);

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
            if (cfg.hasValidPasswordCredentials() && cfg.getUsername().equals(username)) {
                return buildConfiguredUser(cfg.getUsername(), !cfg.isReadOnly());
            }
            if (cfg.isAllowAnonymous() && "anonymous".equalsIgnoreCase(username)) {
                return buildConfiguredUser("anonymous", false);
            }
            return null;
        }

        @Override
        public String[] getAllUserNames() {
            List<String> names = new ArrayList<>();
            if (cfg.hasValidPasswordCredentials()) {
                names.add(cfg.getUsername());
            }
            if (cfg.isAllowAnonymous()) {
                names.add("anonymous");
            }
            return names.toArray(new String[0]);
        }

        @Override
        public void delete(String username) throws FtpException {
            throw new FtpException("MJT FTP không hỗ trợ xóa tài khoản trực tuyến; hãy sửa config/service.conf.");
        }

        @Override
        public void save(User user) throws FtpException {
            throw new FtpException("MJT FTP không hỗ trợ ghi tài khoản trực tuyến; hãy sửa config/service.conf.");
        }

        @Override
        public boolean doesExist(String username) {
            return getUserByName(username) != null;
        }

        @Override
        public User authenticate(Authentication authentication) throws AuthenticationFailedException {
            if (authentication instanceof AnonymousAuthentication) {
                if (cfg.isAllowAnonymous()) {
                    return buildConfiguredUser("anonymous", false);
                }
                throw new AuthenticationFailedException("FTP không cho phép đăng nhập ẩn danh.");
            }
            if (authentication instanceof UsernamePasswordAuthentication) {
                UsernamePasswordAuthentication up = (UsernamePasswordAuthentication) authentication;
                String user = up.getUsername();
                String pass = up.getPassword();
                if (user != null && pass != null && cfg.hasValidPasswordCredentials()) {
                    byte[] u1 = cfg.getUsername().getBytes(StandardCharsets.UTF_8);
                    byte[] u2 = user.getBytes(StandardCharsets.UTF_8);
                    byte[] p1 = cfg.getPassword().getBytes(StandardCharsets.UTF_8);
                    byte[] p2 = pass.getBytes(StandardCharsets.UTF_8);
                    if (MessageDigest.isEqual(u1, u2) && MessageDigest.isEqual(p1, p2)) {
                        return buildConfiguredUser(cfg.getUsername(), !cfg.isReadOnly());
                    }
                }
            }
            throw new AuthenticationFailedException("Sai tên đăng nhập hoặc mật khẩu FTP.");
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
