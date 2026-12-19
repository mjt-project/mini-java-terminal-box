package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.i18n.I18n;
import com.mjt.box.service.DaemonConfigs.AccountDirectoryConfig;
import com.mjt.box.service.DaemonConfigs.AccountEntry;
import com.mjt.box.service.DaemonConfigs.SftpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SshdDaemonConfig;
import com.mjt.box.ui.OutputLogger;
import org.apache.sshd.common.AttributeRepository.AttributeKey;
import org.apache.sshd.common.channel.ChannelOutputStream;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionListener;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.SignalListener;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.config.keys.AuthorizedKeysAuthenticator;
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.forward.ForwardingFilter;
import org.apache.sshd.server.forward.TcpForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.SftpModuleProperties;
import org.apache.sshd.sftp.server.FileHandle;
import org.apache.sshd.sftp.server.Handle;
import org.apache.sshd.sftp.server.SftpEventListener;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Máy chủ SSH / SFTP tích hợp dựa trên Apache MINA SSHD.
 * Có thể chạy kết hợp SSH + SFTP trên cùng 1 cổng, hoặc chạy tách riêng
 * SSH-only / SFTP-only.
 */
public class EmbeddedSshSftpServer {

    private static final AttributeKey<Boolean> ATTR_ALLOW_SSH = new AttributeKey<>();
    private static final AttributeKey<Boolean> ATTR_ALLOW_SFTP = new AttributeKey<>();
    private static final AttributeKey<AccountEntry> ATTR_ACCOUNT = new AttributeKey<>();

    private final ServiceConfig sshConfig;
    private final ServiceConfig sftpConfig;
    private final SshdDaemonConfig sshdConfig;
    private final SftpDaemonConfig sftpDaemonConfig;
    private final AccountDirectoryConfig accountConfig;
    private final Path hostKeyPath;
    private final Set<Integer> excludedPorts;

    private SshServer sshServer;
    private int actualBoundPort = -1;
    private String actualBoundIp;
    private volatile boolean running = false;

    public EmbeddedSshSftpServer(ServiceConfig sshConfig, ServiceConfig sftpConfig,
            Path hostKeyPath, Set<Integer> excludedPorts) {
        this(sshConfig, sftpConfig,
                ServiceConfigManager.loadSshdDaemonConfig(),
                ServiceConfigManager.loadSftpDaemonConfig(),
                null, hostKeyPath, excludedPorts);
    }

    public EmbeddedSshSftpServer(ServiceConfig sshConfig, ServiceConfig sftpConfig,
            SshdDaemonConfig sshdConfig, SftpDaemonConfig sftpDaemonConfig,
            Path hostKeyPath, Set<Integer> excludedPorts) {
        this(sshConfig, sftpConfig, sshdConfig, sftpDaemonConfig, null, hostKeyPath, excludedPorts);
    }

    public EmbeddedSshSftpServer(ServiceConfig sshConfig, ServiceConfig sftpConfig,
            SshdDaemonConfig sshdConfig, SftpDaemonConfig sftpDaemonConfig,
            AccountDirectoryConfig accountConfig,
            Path hostKeyPath, Set<Integer> excludedPorts) {
        if (sshConfig == null && sftpConfig == null) {
            throw new IllegalArgumentException(I18n.t("ssh.require_one"));
        }
        this.sshConfig = sshConfig;
        this.sftpConfig = sftpConfig;
        this.sshdConfig = sshdConfig != null ? sshdConfig : SshdDaemonConfig.defaults();
        this.sftpDaemonConfig = sftpDaemonConfig != null ? sftpDaemonConfig : SftpDaemonConfig.defaults();
        this.accountConfig = accountConfig;
        this.hostKeyPath = hostKeyPath;
        this.excludedPorts = excludedPorts != null ? excludedPorts : Collections.emptySet();
    }

    public void start() throws IOException {
        ServiceConfig primary = sshConfig != null ? sshConfig : sftpConfig;
        String bindIp = primary.getIp();
        List<Integer> candidates = ServiceConfigManager.resolveCandidatePorts(primary, excludedPorts);

        if (hostKeyPath.getParent() != null) {
            Files.createDirectories(hostKeyPath.getParent());
        }

        IOException lastError = null;
        boolean warnedFallback = false;

        for (int candidatePort : candidates) {
            int portToBind = candidatePort == 0 ? findFreeEphemeralPort(bindIp) : candidatePort;
            SshServer server = buildServerInstance(bindIp, portToBind);
            try {
                server.start();
                this.sshServer = server;
                this.actualBoundPort = server.getPort() > 0 ? server.getPort() : portToBind;
                this.actualBoundIp = bindIp;
                this.running = true;

                if (primary.isPortAuto() && this.actualBoundPort != primary.getType().getStandardPort()) {
                    OutputLogger.info(I18n.t("ssh.port_fallback",
                            describeRole(), primary.getType().getStandardPort(),
                            lastError != null ? simplifyIoError(lastError) : I18n.t("ssh.port_busy"),
                            actualBoundIp, actualBoundPort));
                }
                return;
            } catch (IOException e) {
                lastError = e;
                stopServerQuietly(server);
                if (!primary.isPortAuto()) {
                    throw new IOException(I18n.t("ssh.bind_err",
                            describeRole(), bindIp, portToBind, e.getMessage()), e);
                }
                if (!warnedFallback && candidatePort == primary.getType().getStandardPort()) {
                    warnedFallback = true;
                }
            }
        }

        throw new IOException(I18n.t("ssh.start_fail", describeRole(), bindIp, candidates,
                lastError != null ? lastError.getMessage() : "unknown"), lastError);
    }

    public void stop() {
        this.running = false;
        stopServerQuietly(this.sshServer);
        this.sshServer = null;
    }

    public boolean isRunning() {
        return running && sshServer != null && sshServer.isStarted();
    }

    public int getActualBoundPort() {
        return actualBoundPort;
    }

    public String getActualBoundIp() {
        return actualBoundIp;
    }

    public boolean hasSsh() {
        return sshConfig != null;
    }

    public boolean hasSftp() {
        return sftpConfig != null;
    }

    public String describeRole() {
        if (sshConfig != null && sftpConfig != null) {
            return "SSH+SFTP";
        }
        return sshConfig != null ? "SSH" : "SFTP";
    }

    private SshServer buildServerInstance(String bindIp, int port) {
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost(bindIp);
        server.setPort(port);

        int maxSsh = sshdConfig.getMaxSessionsOverride() > 0
                ? sshdConfig.getMaxSessionsOverride()
                : (sshConfig != null ? sshConfig.getMaxSessions() : 0);
        int maxSftp = sftpDaemonConfig.getMaxSessionsOverride() > 0
                ? sftpDaemonConfig.getMaxSessionsOverride()
                : (sftpConfig != null ? sftpConfig.getMaxSessions() : 0);
        int effectiveMax = (maxSsh > 0 && maxSftp > 0) ? Math.max(maxSsh, maxSftp)
                : (maxSsh > 0 ? maxSsh : (maxSftp > 0 ? maxSftp : 1024));
        CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(server, effectiveMax);
        CoreModuleProperties.MAX_CONCURRENT_CHANNELS.set(server,
                sshdConfig.getMaxConcurrentChannels() > 0 ? sshdConfig.getMaxConcurrentChannels() : Integer.MAX_VALUE);
        CoreModuleProperties.NIO_WORKERS.set(server,
                sshdConfig.getNioWorkers() > 0
                        ? sshdConfig.getNioWorkers()
                        : Math.max(4, Runtime.getRuntime().availableProcessors() * 2));
        CoreModuleProperties.IDLE_TIMEOUT.set(server,
                sshdConfig.getIdleTimeoutSec() > 0
                        ? Duration.ofSeconds(sshdConfig.getIdleTimeoutSec())
                        : Duration.ZERO);
        CoreModuleProperties.AUTH_TIMEOUT.set(server,
                sshdConfig.getLoginGraceTimeSec() > 0
                        ? Duration.ofSeconds(sshdConfig.getLoginGraceTimeSec())
                        : Duration.ZERO);
        CoreModuleProperties.MAX_AUTH_REQUESTS.set(server, sshdConfig.getMaxAuthTries());
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(server,
                sshdConfig.getClientAliveIntervalSec() > 0
                        ? Duration.ofSeconds(sshdConfig.getClientAliveIntervalSec())
                        : Duration.ZERO);
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(server, sshdConfig.getClientAliveCountMax());
        CoreModuleProperties.CHANNEL_OPEN_TIMEOUT.set(server,
                Duration.ofSeconds(sshdConfig.getChannelOpenTimeoutSec()));
        CoreModuleProperties.COMMAND_EXIT_TIMEOUT.set(server,
                Duration.ofSeconds(sshdConfig.getCommandExitTimeoutSec()));
        CoreModuleProperties.TCP_NODELAY.set(server, sshdConfig.isTcpNoDelay());
        CoreModuleProperties.SOCKET_KEEPALIVE.set(server, sshdConfig.isSocketKeepAlive());
        CoreModuleProperties.WINDOW_SIZE.set(server, sshdConfig.getWindowSize());
        CoreModuleProperties.MAX_PACKET_SIZE.set(server, sshdConfig.getMaxPacketSize());
        CoreModuleProperties.FORWARDER_BUFFER_SIZE.set(server, sshdConfig.getForwarderBufferSize());
        CoreModuleProperties.X11_BIND_HOST.set(server, sshdConfig.getX11BindHost());
        CoreModuleProperties.X11_DISPLAY_OFFSET.set(server, sshdConfig.getX11DisplayOffset());
        CoreModuleProperties.X11_MAX_DISPLAYS.set(server, sshdConfig.getX11MaxDisplays());
        if (!sshdConfig.getPreferredAuthentications().isEmpty()) {
            CoreModuleProperties.PREFERRED_AUTHS.set(server, sshdConfig.getPreferredAuthentications());
        }
        if (!sshdConfig.getServerIdentification().isEmpty()) {
            CoreModuleProperties.SERVER_IDENTIFICATION.set(server, sshdConfig.getServerIdentification());
        }
        if (!sshdConfig.getWelcomeBanner().isEmpty()) {
            CoreModuleProperties.WELCOME_BANNER.set(server,
                    sshdConfig.getWelcomeBanner().replace("\\r\\n", "\r\n").replace("\\n", "\r\n"));
        }

        SimpleGeneratorHostKeyProvider keyProvider = new SimpleGeneratorHostKeyProvider(hostKeyPath);
        keyProvider.setAlgorithm(sshdConfig.getHostKeyAlgorithm());
        if (sshdConfig.getHostKeySize() > 0 && "RSA".equalsIgnoreCase(sshdConfig.getHostKeyAlgorithm())) {
            keyProvider.setKeySize(sshdConfig.getHostKeySize());
        } else if (sshdConfig.getHostKeySize() > 0 && "DSA".equalsIgnoreCase(sshdConfig.getHostKeyAlgorithm())) {
            keyProvider.setKeySize(sshdConfig.getHostKeySize());
        }
        try {
            keyProvider.loadKeys(null);
        } catch (Exception ignored) {
        }
        server.setKeyPairProvider(keyProvider);

        configureForwarding(server);
        configureAuthentication(server);
        configureShellAndExec(server);
        configureSftpSubsystem(server);

        server.addSessionListener(new SessionListener() {
            @Override
            public void sessionEvent(Session session, Event event) {
                if (event == Event.Authenticated) {
                    OutputLogger.info(I18n.t("ssh.login",
                            describeRole(), session.getUsername(), session.getRemoteAddress()));
                }
            }
        });

        return server;
    }

    private void configureForwarding(SshServer server) {
        server.setForwardingFilter(new ForwardingFilter() {
            private boolean sessionCanUseSsh(Session session) {
                if (sshConfig == null) {
                    return false;
                }
                if (session == null) {
                    return true;
                }
                Boolean allowSsh = session.getAttribute(ATTR_ALLOW_SSH);
                return allowSsh == null || Boolean.TRUE.equals(allowSsh);
            }

            @Override
            public boolean canForwardAgent(Session session, String requestType) {
                return sessionCanUseSsh(session) && sshdConfig.isAllowAgentForwarding();
            }

            @Override
            public boolean canForwardX11(Session session, String requestType) {
                return sessionCanUseSsh(session) && sshdConfig.isAllowX11Forwarding();
            }

            @Override
            public boolean canListen(SshdSocketAddress address, Session session) {
                if (!sessionCanUseSsh(session)) {
                    return false;
                }
                String bindHost = address != null ? address.getHostName() : "";
                boolean allowed = sshdConfig.isListenBindAllowed(bindHost);
                if (!allowed) {
                    OutputLogger.warning(I18n.t("ssh.forward_denied",
                            describeRole(), "remote-listen", String.valueOf(address)));
                }
                return allowed;
            }

            @Override
            public boolean canConnect(TcpForwardingFilter.Type type, SshdSocketAddress address, Session session) {
                if (!sessionCanUseSsh(session)) {
                    return false;
                }
                if (type == TcpForwardingFilter.Type.Direct && !sshdConfig.allowsLocalTcpForwarding()) {
                    OutputLogger.warning(I18n.t("ssh.forward_denied",
                            describeRole(), "local-direct", String.valueOf(address)));
                    return false;
                }
                if (type == TcpForwardingFilter.Type.Forwarded && !sshdConfig.allowsRemoteTcpForwarding()) {
                    return false;
                }
                if (address == null) {
                    return true;
                }
                boolean permitted = sshdConfig.isPermitOpenAllowed(address.getHostName(), address.getPort());
                if (!permitted) {
                    OutputLogger.warning(I18n.t("ssh.forward_denied",
                            describeRole(), "PermitOpen", address.getHostName() + ":" + address.getPort()));
                }
                return permitted;
            }
        });
    }

    private void configureAuthentication(SshServer server) {
        boolean hasAccountCreds = hasAnyAccountPasswordCredentials();
        if (sshdConfig.isPasswordAuthentication()) {
            if (!hasAccountCreds && sshConfig != null && !sshConfig.hasValidPasswordCredentials()) {
                OutputLogger.warning(I18n.t("ssh.empty_creds_ssh"));
            }
            if (!hasAccountCreds && sftpConfig != null && !sftpConfig.hasValidPasswordCredentials()) {
                OutputLogger.warning(I18n.t("ssh.empty_creds_sftp"));
            }

            server.setPasswordAuthenticator((username, password, session) -> {
                if (username == null || password == null) {
                    return false;
                }
                if (accountConfig != null && !accountConfig.getAccounts().isEmpty()) {
                    for (AccountEntry acc : accountConfig.getAccounts()) {
                        if (matchesAccountCredentials(acc, username, password)) {
                            boolean allowSsh = (sshConfig != null) && acc.isAllowSsh();
                            boolean allowSftp = (sftpConfig != null) && acc.isAllowSftp();
                            if (!allowSsh && !allowSftp) {
                                return false;
                            }
                            session.setAttribute(ATTR_ACCOUNT, acc);
                            session.setAttribute(ATTR_ALLOW_SSH, allowSsh);
                            session.setAttribute(ATTR_ALLOW_SFTP, allowSftp);
                            return true;
                        }
                    }
                    return false;
                }
                boolean matchedSsh = matchesCredentials(sshConfig, username, password);
                boolean matchedSftp = matchesCredentials(sftpConfig, username, password);
                if (!matchedSsh && !matchedSftp) {
                    return false;
                }
                session.setAttribute(ATTR_ALLOW_SSH, matchedSsh);
                session.setAttribute(ATTR_ALLOW_SFTP, matchedSftp || (matchedSsh && sftpConfig != null));
                return true;
            });
        } else {
            server.setPasswordAuthenticator(null);
        }

        if (sshdConfig.isPubkeyAuthentication()) {
            PublickeyAuthenticator sshKeyAuth = buildPublickeyAuth(sshConfig);
            PublickeyAuthenticator sftpKeyAuth = buildPublickeyAuth(sftpConfig);
            Map<String, PublickeyAuthenticator> perAccountKeyAuth = buildAccountKeyAuthenticators();
            if (sshKeyAuth != null || sftpKeyAuth != null || !perAccountKeyAuth.isEmpty()) {
                server.setPublickeyAuthenticator((username, key, session) -> {
                    if (username == null || key == null) {
                        return false;
                    }
                    if (accountConfig != null && !accountConfig.getAccounts().isEmpty()) {
                        AccountEntry acc = accountConfig.findByUsername(username);
                        if (acc == null) {
                            return false;
                        }
                        PublickeyAuthenticator accAuth = perAccountKeyAuth.get(acc.getUsername());
                        boolean authed = (accAuth != null && authenticateKeyDirect(accAuth, username, key, session))
                                || (accAuth == null && sshKeyAuth != null && acc.isAllowSsh()
                                        && authenticateKeyDirect(sshKeyAuth, username, key, session))
                                || (accAuth == null && sftpKeyAuth != null && acc.isAllowSftp()
                                        && authenticateKeyDirect(sftpKeyAuth, username, key, session));
                        if (!authed) {
                            return false;
                        }
                        boolean allowSsh = (sshConfig != null) && acc.isAllowSsh();
                        boolean allowSftp = (sftpConfig != null) && acc.isAllowSftp();
                        if (!allowSsh && !allowSftp) {
                            return false;
                        }
                        session.setAttribute(ATTR_ACCOUNT, acc);
                        session.setAttribute(ATTR_ALLOW_SSH, allowSsh);
                        session.setAttribute(ATTR_ALLOW_SFTP, allowSftp);
                        return true;
                    }
                    boolean matchedSsh = authenticateWithKey(sshKeyAuth, sshConfig, username, key, session);
                    boolean matchedSftp = authenticateWithKey(sftpKeyAuth, sftpConfig, username, key, session);
                    if (!matchedSsh && !matchedSftp) {
                        return false;
                    }
                    session.setAttribute(ATTR_ALLOW_SSH, matchedSsh);
                    session.setAttribute(ATTR_ALLOW_SFTP, matchedSftp || (matchedSsh && sftpConfig != null));
                    return true;
                });
            }
        }
    }

    private boolean hasAnyAccountPasswordCredentials() {
        if (accountConfig == null) {
            return false;
        }
        for (AccountEntry acc : accountConfig.getAccounts()) {
            if (acc.hasValidPasswordCredentials()) {
                return true;
            }
        }
        return false;
    }

    private Map<String, PublickeyAuthenticator> buildAccountKeyAuthenticators() {
        if (accountConfig == null || accountConfig.getAccounts().isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, PublickeyAuthenticator> map = new java.util.HashMap<>();
        for (AccountEntry acc : accountConfig.getAccounts()) {
            if (!acc.getAuthorizedKeysFile().isEmpty()) {
                PublickeyAuthenticator auth = buildPublickeyAuthFromPath(acc.getAuthorizedKeysFile());
                if (auth != null) {
                    map.put(acc.getUsername(), auth);
                }
            }
        }
        return map;
    }

    private static boolean authenticateKeyDirect(PublickeyAuthenticator auth, String username,
            PublicKey key, ServerSession session) {
        if (auth == null) {
            return false;
        }
        try {
            return auth.authenticate(username, key, session);
        } catch (Exception e) {
            return false;
        }
    }

    private void configureShellAndExec(SshServer server) {
        if (sshConfig != null) {
            boolean showShellBanner = sshdConfig.isShowShellBanner();
            server.setShellFactory(channel -> sshdConfig.isPermitTty()
                    ? new MjtProcessCommand(sshConfig, null, showShellBanner)
                    : new RejectSshCommand(I18n.t("ssh.tty_disabled")));
            server.setCommandFactory((channel, command) -> sshdConfig.isPermitExec()
                    ? new MjtProcessCommand(sshConfig, command, showShellBanner)
                    : new RejectSshCommand(I18n.t("ssh.exec_disabled")));
        } else {
            server.setShellFactory(channel -> new RejectSshCommand(I18n.t("ssh.sftp_only_shell")));
            server.setCommandFactory((channel, command) -> new RejectSshCommand(I18n.t("ssh.sftp_only_exec")));
        }
    }

    private void configureSftpSubsystem(SshServer server) {
        if (sftpConfig == null) {
            return;
        }
        if (sftpDaemonConfig.getSftpVersion() > 0) {
            SftpModuleProperties.SFTP_VERSION.set(server, sftpDaemonConfig.getSftpVersion());
        }
        SftpModuleProperties.AUTO_FOLLOW_LINKS.set(server, sftpDaemonConfig.isAutoFollowLinks());
        SftpModuleProperties.MAX_OPEN_HANDLES_PER_SESSION.set(server, sftpDaemonConfig.getMaxOpenHandlesPerSession());
        SftpModuleProperties.MAX_READDATA_PACKET_LENGTH.set(server, sftpDaemonConfig.getMaxReadDataPacketLength());
        SftpModuleProperties.MAX_WRITEDATA_PACKET_LENGTH.set(server, sftpDaemonConfig.getMaxWriteDataPacketLength());
        SftpModuleProperties.READ_BUFFER_SIZE.set(server, sftpDaemonConfig.getReadBufferSize());
        SftpModuleProperties.WRITE_BUFFER_SIZE.set(server, sftpDaemonConfig.getWriteBufferSize());
        SftpModuleProperties.WRITE_CHUNK_SIZE.set(server, sftpDaemonConfig.getWriteChunkSize());
        SftpModuleProperties.COPY_BUF_SIZE.set(server, sftpDaemonConfig.getCopyBufSize());
        SftpModuleProperties.MAX_READDIR_DATA_SIZE.set(server, sftpDaemonConfig.getMaxReaddirDataSize());
        if (sftpDaemonConfig.getPoolSize() > 0) {
            SftpModuleProperties.POOL_SIZE.set(server, sftpDaemonConfig.getPoolSize());
            SftpModuleProperties.POOL_CORE_SIZE.set(server, sftpDaemonConfig.getPoolSize());
        }
        try {
            Charset cs = Charset.forName(sftpDaemonConfig.getNameDecodingCharset());
            SftpModuleProperties.NAME_DECODING_CHARSET.set(server, cs);
        } catch (Exception ignored) {
        }

        Path sftpRoot = ServiceConfigManager.resolveRootPath(sftpConfig);
        VirtualFileSystemFactory fsFactory = new VirtualFileSystemFactory(sftpRoot);
        if (accountConfig != null && sftpDaemonConfig.getRootDirOverride().isEmpty()) {
            for (AccountEntry acc : accountConfig.getAccounts()) {
                if (!acc.getUsername().isEmpty()
                        && !acc.getRootDir().isEmpty()
                        && !"auto".equalsIgnoreCase(acc.getRootDir())) {
                    fsFactory.setUserHomeDir(acc.getUsername(),
                            ServiceConfigManager.resolveRootPath(acc.getRootDir(), "SFTP:" + acc.getUsername()));
                }
            }
        }
        server.setFileSystemFactory(fsFactory);

        SftpSubsystemFactory factory = new SftpSubsystemFactory.Builder().build();
        factory.addSftpEventListener(new SftpEventListener() {
            @Override
            public void initialized(ServerSession session, int version) throws IOException {
                if (!Boolean.TRUE.equals(session.getAttribute(ATTR_ALLOW_SFTP))) {
                    throw new AccessDeniedException(I18n.t("ssh.sftp_denied"));
                }
            }

            @Override
            public void opening(ServerSession session, String remoteHandle, Handle localHandle) throws IOException {
                if (!isSessionReadOnly(session)) {
                    return;
                }
                if (localHandle instanceof FileHandle) {
                    Set<StandardOpenOption> opts = ((FileHandle) localHandle).getOpenOptions();
                    if (isWriteOptionSet(opts)) {
                        throw new AccessDeniedException(I18n.t("ssh.sftp_readonly"));
                    }
                }
            }

            @Override
            public void creating(ServerSession session, Path path, Map<String, ?> attrs) throws IOException {
                rejectIfReadOnly(session);
            }

            @Override
            public void writing(ServerSession session, String remoteHandle, FileHandle localHandle,
                    long offset, byte[] data, int dataOffset, int dataLen) throws IOException {
                rejectIfReadOnly(session);
            }

            @Override
            public void removing(ServerSession session, Path path, boolean isDirectory) throws IOException {
                rejectIfReadOnly(session);
            }

            @Override
            public void moving(ServerSession session, Path srcPath, Path dstPath,
                    java.util.Collection<java.nio.file.CopyOption> opts) throws IOException {
                rejectIfReadOnly(session);
            }

            @Override
            public void linking(ServerSession session, Path source, Path target, boolean symLink) throws IOException {
                rejectIfReadOnly(session);
            }

            @Override
            public void modifyingAttributes(ServerSession session, Path path, Map<String, ?> attrs) throws IOException {
                rejectIfReadOnly(session);
            }

            private boolean isSessionReadOnly(ServerSession session) {
                if (sftpConfig.isReadOnly()) {
                    return true;
                }
                AccountEntry acc = session != null ? session.getAttribute(ATTR_ACCOUNT) : null;
                return acc != null && acc.isReadOnly();
            }

            private void rejectIfReadOnly(ServerSession session) throws AccessDeniedException {
                if (isSessionReadOnly(session)) {
                    throw new AccessDeniedException(I18n.t("ssh.sftp_readonly"));
                }
            }
        });

        server.setSubsystemFactories(Collections.singletonList(factory));
    }

    private static boolean isWriteOptionSet(Set<? extends OpenOption> opts) {
        if (opts == null) {
            return false;
        }
        return opts.contains(StandardOpenOption.WRITE)
                || opts.contains(StandardOpenOption.APPEND)
                || opts.contains(StandardOpenOption.CREATE)
                || opts.contains(StandardOpenOption.CREATE_NEW)
                || opts.contains(StandardOpenOption.TRUNCATE_EXISTING)
                || opts.contains(StandardOpenOption.DELETE_ON_CLOSE);
    }

    private static boolean matchesCredentials(ServiceConfig cfg, String username, String password) {
        if (cfg == null || !cfg.hasValidPasswordCredentials()) {
            return false;
        }
        byte[] u1 = cfg.getUsername().getBytes(StandardCharsets.UTF_8);
        byte[] u2 = username.getBytes(StandardCharsets.UTF_8);
        byte[] p1 = cfg.getPassword().getBytes(StandardCharsets.UTF_8);
        byte[] p2 = password.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(u1, u2) && MessageDigest.isEqual(p1, p2);
    }

    private static boolean matchesAccountCredentials(AccountEntry acc, String username, String password) {
        if (acc == null || !acc.hasValidPasswordCredentials()) {
            return false;
        }
        byte[] u1 = acc.getUsername().getBytes(StandardCharsets.UTF_8);
        byte[] u2 = username.getBytes(StandardCharsets.UTF_8);
        byte[] p1 = acc.getPassword().getBytes(StandardCharsets.UTF_8);
        byte[] p2 = password.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(u1, u2) && MessageDigest.isEqual(p1, p2);
    }

    private static PublickeyAuthenticator buildPublickeyAuth(ServiceConfig cfg) {
        if (cfg == null || cfg.getAuthorizedKeysFile().isEmpty()) {
            return null;
        }
        return buildPublickeyAuthFromPath(cfg.getAuthorizedKeysFile());
    }

    private static PublickeyAuthenticator buildPublickeyAuthFromPath(String relOrAbsPath) {
        if (relOrAbsPath == null || relOrAbsPath.trim().isEmpty()) {
            return null;
        }
        Path authPath = com.mjt.box.config.MjtPaths.resolve(relOrAbsPath.trim()).toPath();
        if (!Files.isRegularFile(authPath)) {
            OutputLogger.warning(I18n.t("ssh.auth_keys_missing", authPath));
            return null;
        }
        return new AuthorizedKeysAuthenticator(authPath);
    }

    private static boolean authenticateWithKey(PublickeyAuthenticator auth, ServiceConfig cfg,
            String username, PublicKey key, ServerSession session) {
        if (auth == null || cfg == null) {
            return false;
        }
        if (!cfg.getUsername().isEmpty() && !cfg.getUsername().equals(username)) {
            return false;
        }
        try {
            return auth.authenticate(username, key, session);
        } catch (Exception e) {
            return false;
        }
    }

    private static int findFreeEphemeralPort(String bindIp) throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(bindIp))) {
            return socket.getLocalPort();
        }
    }

    private static void stopServerQuietly(SshServer server) {
        if (server != null) {
            try {
                server.stop(true);
            } catch (Exception ignored) {
            }
        }
    }

    private static String simplifyIoError(IOException e) {
        String msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return msg;
    }

    /**
     * Lệnh từ chối khi tài khoản hoặc cổng không cho phép SSH shell/exec.
     */
    private static class RejectSshCommand implements Command {
        private final String message;
        private OutputStream out;
        private OutputStream err;
        private ExitCallback exitCallback;

        RejectSshCommand(String message) {
            this.message = message;
        }

        @Override
        public void setInputStream(InputStream in) {
        }

        @Override
        public void setOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void setErrorStream(OutputStream err) {
            this.err = err;
        }

        @Override
        public void setExitCallback(ExitCallback callback) {
            this.exitCallback = callback;
        }

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            OutputStream target = err != null ? err : out;
            if (target != null) {
                target.write(message.getBytes(StandardCharsets.UTF_8));
                target.flush();
            }
            if (exitCallback != null) {
                exitCallback.onExit(1);
            }
        }

        @Override
        public void destroy(ChannelSession channel) {
        }
    }

    /**
     * Cầu nối tiến trình shell/exec trong PRoot Linux hoặc Host vào phiên SSH,
     * kèm lớp chuyển đổi PTY ảo khi chạy shell tương tác qua Java pipe.
     */
    private static class MjtProcessCommand implements Command {
        private final ServiceConfig sshConfig;
        private final String execCommand;
        private final boolean showShellBanner;

        private InputStream in;
        private OutputStream out;
        private OutputStream err;
        private ExitCallback exitCallback;

        private final Object outLock = new Object();
        private final Object inLock = new Object();
        private final Object promptLock = new Object();
        private volatile Process process;
        private volatile OutputStream procIn;
        private volatile boolean destroyed = false;
        private volatile boolean realPtyActive = false;
        private volatile boolean enableJavaPrompt = false;
        private volatile boolean awaitingPrompt = false;
        private volatile boolean sawOutputSinceSubmit = false;
        private volatile boolean lastOutEndedWithNewline = true;
        private volatile long lastSubmitTimeMs = 0L;
        private volatile long lastOutByteTimeMs = 0L;
        private volatile long lastCtrlCTimeMs = 0L;
        private volatile String promptUser = "mjt";
        private volatile String promptHost = "mjt-box";
        private volatile String promptSymbol = "$";
        private volatile Path workspaceRealPath;
        private volatile Path rootfsRealPath;
        private Thread runnerThread;

        MjtProcessCommand(ServiceConfig sshConfig, String execCommand, boolean showShellBanner) {
            this.sshConfig = sshConfig;
            this.execCommand = execCommand;
            this.showShellBanner = showShellBanner;
        }

        @Override
        public void setInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public void setOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void setErrorStream(OutputStream err) {
            this.err = err;
        }

        @Override
        public void setExitCallback(ExitCallback callback) {
            this.exitCallback = callback;
        }

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            ServerSession session = channel.getSession();
            AccountEntry account = session.getAttribute(ATTR_ACCOUNT);
            if (!Boolean.TRUE.equals(session.getAttribute(ATTR_ALLOW_SSH))) {
                OutputStream target = err != null ? err : out;
                if (target != null) {
                    String denyMsg = (account != null && !account.isAllowSsh())
                            ? I18n.t("ssh.user_disabled", account.getUsername())
                            : I18n.t("ssh.shell_denied");
                    target.write(denyMsg.getBytes(StandardCharsets.UTF_8));
                    target.flush();
                }
                if (exitCallback != null) {
                    exitCallback.onExit(1);
                }
                return;
            }

            boolean isInteractiveShell = (execCommand == null);
            boolean ptyRequested = isInteractiveShell
                    && (!env.getPtyModes().isEmpty()
                            || env.getEnv().containsKey(Environment.ENV_TERM)
                            || env.getEnv().containsKey(Environment.ENV_COLUMNS));

            this.promptUser = ProotOrchestrator.sanitizePromptToken(session.getUsername(),
                    ProotOrchestrator.sanitizePromptToken(sshConfig.getUsername(), "mjt"));
            this.promptHost = ProotOrchestrator.sanitizePromptToken(sshConfig.resolvePromptHost(), "mjt-box");
            String effectiveShellMode = (account != null && !"auto".equals(account.getShellMode()))
                    ? account.getShellMode()
                    : sshConfig.getShellMode();

            this.runnerThread = new Thread(() -> runProcess(env, isInteractiveShell, ptyRequested, effectiveShellMode),
                    "MJT-SSH-" + (isInteractiveShell ? "Shell" : "Exec") + "-" + session.getUsername());
            this.runnerThread.setDaemon(true);
            this.runnerThread.start();
        }

        private void runProcess(Environment env, boolean isInteractiveShell, boolean ptyRequested,
                String effectiveShellMode) {
            int exitCode = -1;
            SignalListener signalListener = null;
            Thread promptThread = null;
            try {
                if (out instanceof ChannelOutputStream) {
                    ((ChannelOutputStream) out).setNoDelay(true);
                }

                this.workspaceRealPath = resolveRealOrNormalizedPath(MjtPaths.getBaseDir().toPath());
                String[] activeProfile = !"host".equals(effectiveShellMode)
                        ? ProotOrchestrator.readHealthyActiveProfile()
                        : null;
                if (activeProfile == null && !"host".equals(effectiveShellMode)
                        && !"proot".equals(effectiveShellMode)) {
                    activeProfile = ProotOrchestrator.readStoredHealthyRootfsProfile();
                }
                this.rootfsRealPath = (activeProfile != null)
                        ? resolveRealOrNormalizedPath(MjtPaths.resolve(activeProfile[0]).toPath())
                        : null;
                String activeShell = (activeProfile != null) ? activeProfile[1] : "/bin/sh";
                this.promptSymbol = ProotOrchestrator.resolvePromptSymbol(
                        sshConfig.getPromptSymbol(), activeShell, null);

                ProotOrchestrator.SshProcessSpec spec = ProotOrchestrator.createSshProcessSpec(
                        effectiveShellMode, execCommand, env.getEnv(), ptyRequested,
                        this.promptUser, this.promptHost, sshConfig.getPromptSymbol());
                ProcessBuilder pb = spec.processBuilder;
                if (isInteractiveShell) {
                    pb.redirectErrorStream(true);
                }

                this.process = pb.start();
                if (destroyed) {
                    destroyProcess();
                    return;
                }

                this.realPtyActive = spec.realPty;
                this.procIn = this.process.getOutputStream();

                if (isInteractiveShell) {
                    signalListener = (ch, signal) -> {
                        if (signal == Signal.INT) {
                            handleInterruptSignal();
                        }
                    };
                    env.addSignalListener(signalListener, Signal.INT);
                }

                boolean useVirtualPty = isInteractiveShell && ptyRequested && !spec.realPty;
                boolean crlfOutput = useVirtualPty;
                this.enableJavaPrompt = useVirtualPty && !isWindowsHost();

                if (isInteractiveShell && ptyRequested) {
                    if (showShellBanner) {
                        String banner = buildWelcomeBanner(spec);
                        writeToOut(banner.getBytes(StandardCharsets.UTF_8));
                    }
                    if (this.enableJavaPrompt) {
                        writeToOut(formatFallbackPrompt(this.process).getBytes(StandardCharsets.UTF_8));
                    }
                }

                if (this.enableJavaPrompt) {
                    promptThread = new Thread(this::runPromptLoop, "MJT-SSH-Prompt");
                    promptThread.setDaemon(true);
                    promptThread.start();
                }

                Thread outPump = new Thread(() -> pumpOutput(process.getInputStream(), crlfOutput),
                        "MJT-SSH-Out");
                outPump.setDaemon(true);
                outPump.start();

                Thread errPump = null;
                if (!isInteractiveShell) {
                    errPump = new Thread(() -> pumpError(process.getErrorStream(), err),
                            "MJT-SSH-Err");
                    errPump.setDaemon(true);
                    errPump.start();
                }

                Thread inPump = new Thread(() -> pumpInput(in, this.procIn, useVirtualPty),
                        "MJT-SSH-In");
                inPump.setDaemon(true);
                inPump.start();

                exitCode = process.waitFor();
                synchronized (promptLock) {
                    awaitingPrompt = false;
                    promptLock.notifyAll();
                }
                if (promptThread != null) {
                    promptThread.join(500);
                }
                outPump.join(1500);
                if (errPump != null) {
                    errPump.join(1500);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                try {
                    OutputStream target = err != null ? err : out;
                    if (target != null) {
                        String msg = I18n.t("ssh.exec_err", e.getMessage()) + (ptyRequested ? "\r\n" : "\n");
                        synchronized (outLock) {
                            target.write(msg.getBytes(StandardCharsets.UTF_8));
                            target.flush();
                        }
                    }
                } catch (IOException ignored) {
                }
            } finally {
                if (signalListener != null) {
                    try {
                        env.removeSignalListener(signalListener);
                    } catch (Exception ignored) {
                    }
                }
                synchronized (promptLock) {
                    awaitingPrompt = false;
                    promptLock.notifyAll();
                }
                destroyProcess();
                if (exitCallback != null) {
                    exitCallback.onExit(exitCode);
                }
            }
        }

        private void writeToOut(byte[] data) throws IOException {
            synchronized (outLock) {
                out.write(data);
                out.flush();
            }
        }

        private void writeToOut(int b) throws IOException {
            synchronized (outLock) {
                out.write(b);
                out.flush();
            }
        }

        private static boolean isWindowsHost() {
            return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        }

        private String buildWelcomeBanner(ProotOrchestrator.SshProcessSpec spec) {
            String[] active = ProotOrchestrator.readHealthyActiveProfile();
            boolean usingProot = active != null && !"host".equals(sshConfig.getShellMode());
            boolean usingRootless = spec.ptyMethod != null
                    && (spec.ptyMethod.startsWith("rootless-") || spec.ptyMethod.startsWith("userns-"));
            String envDesc;
            if (usingProot) {
                envDesc = I18n.t("ssh.env.proot", new java.io.File(active[0]).getName());
            } else if (usingRootless) {
                String[] stored = ProotOrchestrator.readStoredHealthyRootfsProfile();
                String label = stored != null ? new java.io.File(stored[0]).getName() : "ubuntu";
                envDesc = I18n.t("ssh.env.rootless", label);
            } else {
                envDesc = I18n.t("ssh.env.host", System.getProperty("os.name"));
            }
            String ptyStatus = spec.realPty
                    ? " | PTY: " + spec.ptyMethod
                    : (isWindowsHost() ? " | Pipe" : I18n.t("ssh.pty.pipe_fallback"));
            return I18n.t("ssh.banner", envDesc + ptyStatus);
        }

        private void pumpOutput(InputStream src, boolean crlf) {
            byte[] buf = new byte[4096];
            int prev = -1;
            try {
                int read;
                while ((read = src.read(buf)) != -1) {
                    byte[] payload;
                    if (!crlf) {
                        payload = new byte[read];
                        System.arraycopy(buf, 0, payload, 0, read);
                    } else {
                        ByteArrayOutputStream converted = new ByteArrayOutputStream(read + 16);
                        for (int i = 0; i < read; i++) {
                            int b = buf[i] & 0xFF;
                            if (b == '\n' && prev != '\r') {
                                converted.write('\r');
                            }
                            converted.write(b);
                            prev = b;
                        }
                        payload = converted.toByteArray();
                    }
                    synchronized (outLock) {
                        out.write(payload);
                        out.flush();
                        if (payload.length > 0) {
                            lastOutByteTimeMs = System.currentTimeMillis();
                            sawOutputSinceSubmit = true;
                            byte last = payload[payload.length - 1];
                            lastOutEndedWithNewline = (last == '\n' || last == '\r');
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        private static void pumpError(InputStream src, OutputStream dst) {
            byte[] buf = new byte[4096];
            try {
                int read;
                while ((read = src.read(buf)) != -1) {
                    dst.write(buf, 0, read);
                    dst.flush();
                }
            } catch (IOException ignored) {
            }
        }

        private void runPromptLoop() {
            while (!destroyed) {
                Process p = this.process;
                if (p == null || !p.isAlive()) {
                    break;
                }
                if (awaitingPrompt) {
                    long now = System.currentTimeMillis();
                    if (now - lastSubmitTimeMs >= 95L
                            && now - lastOutByteTimeMs >= 95L
                            && !hasActiveForegroundChild(p)) {
                        try {
                            synchronized (outLock) {
                                if (awaitingPrompt && !destroyed && p.isAlive() && !hasActiveForegroundChild(p)) {
                                    awaitingPrompt = false;
                                    String prompt = ((sawOutputSinceSubmit && !lastOutEndedWithNewline) ? "\r\n" : "")
                                            + formatFallbackPrompt(p);
                                    out.write(prompt.getBytes(StandardCharsets.UTF_8));
                                    out.flush();
                                    lastOutEndedWithNewline = false;
                                }
                            }
                        } catch (IOException ignored) {
                            break;
                        }
                    }
                }
                synchronized (promptLock) {
                    if (destroyed) {
                        break;
                    }
                    try {
                        promptLock.wait(55L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        private static boolean isShellCommandName(ProcessHandle ph) {
            String cmd = ph.info().command().orElse("");
            int slash = Math.max(cmd.lastIndexOf('/'), cmd.lastIndexOf('\\'));
            String base = (slash >= 0 ? cmd.substring(slash + 1) : cmd).toLowerCase(Locale.ROOT);
            return "sh".equals(base) || "ash".equals(base) || "bash".equals(base)
                    || "dash".equals(base) || "zsh".equals(base) || "mksh".equals(base);
        }

        private static List<ProcessHandle> findForegroundTargets(Process p) {
            if (p == null || !p.isAlive()) {
                return Collections.emptyList();
            }
            ProcessHandle root = p.toHandle();
            String rootCmd = root.info().command().orElse("");
            int slash = Math.max(rootCmd.lastIndexOf('/'), rootCmd.lastIndexOf('\\'));
            String rootBase = (slash >= 0 ? rootCmd.substring(slash + 1) : rootCmd).toLowerCase(Locale.ROOT);
            if (!isWindowsHost() && rootBase.contains("proot")) {
                List<ProcessHandle> direct = root.children().collect(Collectors.toList());
                ProcessHandle loginShell = null;
                for (ProcessHandle ch : direct) {
                    if (isShellCommandName(ch)) {
                        loginShell = ch;
                        break;
                    }
                }
                if (loginShell != null) {
                    return loginShell.descendants().collect(Collectors.toList());
                }
                return Collections.emptyList();
            }
            return root.descendants().collect(Collectors.toList());
        }

        private static boolean hasActiveForegroundChild(Process p) {
            return !findForegroundTargets(p).isEmpty();
        }

        private static boolean interruptForegroundJobs(Process p, boolean forceEscalate) {
            List<ProcessHandle> targets = findForegroundTargets(p);
            if (targets.isEmpty()) {
                return false;
            }
            // Đảo ngược thứ tự để gửi tín hiệu từ tiến trình con sâu nhất trở lên
            Collections.reverse(targets);
            if (isWindowsHost()) {
                for (ProcessHandle ph : targets) {
                    try {
                        if (forceEscalate) {
                            ph.destroyForcibly();
                        } else {
                            ph.destroy();
                        }
                    } catch (Exception ignored) {
                    }
                }
                return true;
            }

            List<String> killCmd = new ArrayList<>();
            killCmd.add("kill");
            killCmd.add(forceEscalate ? "-TERM" : "-INT");
            for (ProcessHandle ph : targets) {
                killCmd.add(Long.toString(ph.pid()));
            }
            boolean killSucceeded = false;
            try {
                Process kp = new ProcessBuilder(killCmd).redirectErrorStream(true).start();
                if (kp.waitFor(2, TimeUnit.SECONDS) && kp.exitValue() == 0) {
                    killSucceeded = true;
                }
            } catch (Exception ignored) {
            }
            if (!killSucceeded || forceEscalate) {
                for (ProcessHandle ph : targets) {
                    try {
                        if (forceEscalate) {
                            ph.destroyForcibly();
                        } else {
                            ph.destroy();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            return true;
        }

        private void handleInterruptSignal() {
            OutputStream pi = this.procIn;
            Process p = this.process;
            if (pi == null || p == null || !p.isAlive()) {
                return;
            }
            if (this.realPtyActive) {
                try {
                    synchronized (inLock) {
                        pi.write(0x03);
                        pi.flush();
                    }
                } catch (IOException ignored) {
                }
                return;
            }
            long now = System.currentTimeMillis();
            boolean escalate = (now - this.lastCtrlCTimeMs) < 1500L;
            this.lastCtrlCTimeMs = now;
            interruptForegroundJobs(p, escalate);
        }

        private void pumpInput(InputStream clientIn, OutputStream procIn, boolean virtualPtyMode) {
            try {
                if (!virtualPtyMode) {
                    byte[] buf = new byte[4096];
                    int read;
                    while ((read = clientIn.read(buf)) != -1) {
                        synchronized (inLock) {
                            procIn.write(buf, 0, read);
                            procIn.flush();
                        }
                    }
                    synchronized (inLock) {
                        procIn.close();
                    }
                    return;
                }

                List<Byte> lineBuf = new ArrayList<>();
                List<String> history = new ArrayList<>();
                int historyIdx = 0;
                boolean lastWasCr = false;
                int b;
                while ((b = clientIn.read()) != -1) {
                    if (b == '\r') {
                        lastWasCr = true;
                        historyIdx = recordAndFlushLine(lineBuf, history, procIn);
                    } else if (b == '\n') {
                        if (lastWasCr) {
                            lastWasCr = false;
                        } else {
                            historyIdx = recordAndFlushLine(lineBuf, history, procIn);
                        }
                    } else if (b == 0x7F || b == 0x08) {
                        lastWasCr = false;
                        if (!lineBuf.isEmpty()) {
                            // Xóa trọn vẹn 1 ký tự UTF-8 cuối cùng khỏi bộ đệm dòng
                            while (!lineBuf.isEmpty()) {
                                int removed = lineBuf.remove(lineBuf.size() - 1) & 0xFF;
                                if ((removed & 0xC0) != 0x80) {
                                    break;
                                }
                            }
                            writeToOut(new byte[] { '\b', ' ', '\b' });
                        }
                    } else if (b == 0x03) {
                        lastWasCr = false;
                        lineBuf.clear();
                        historyIdx = history.size();
                        long now = System.currentTimeMillis();
                        boolean escalate = (now - this.lastCtrlCTimeMs) < 1500L;
                        this.lastCtrlCTimeMs = now;

                        writeToOut(new byte[] { '^', 'C', '\r', '\n' });
                        boolean killedJob = interruptForegroundJobs(this.process, escalate);
                        if (!killedJob && this.enableJavaPrompt) {
                            synchronized (promptLock) {
                                this.awaitingPrompt = false;
                            }
                            writeToOut(formatFallbackPrompt(this.process).getBytes(StandardCharsets.UTF_8));
                        } else if (this.enableJavaPrompt) {
                            synchronized (promptLock) {
                                this.sawOutputSinceSubmit = true;
                                this.lastOutEndedWithNewline = true;
                                this.lastSubmitTimeMs = now;
                                this.lastOutByteTimeMs = now;
                                this.awaitingPrompt = true;
                                promptLock.notifyAll();
                            }
                        }
                    } else if (b == 0x1C) {
                        lastWasCr = false;
                        lineBuf.clear();
                        writeToOut(new byte[] { '^', '\\', '\r', '\n' });
                        interruptForegroundJobs(this.process, true);
                    } else if (b == 0x0C) {
                        lastWasCr = false;
                        byte[] current = toByteArray(lineBuf);
                        synchronized (outLock) {
                            out.write("\u001b[2J\u001b[H".getBytes(StandardCharsets.UTF_8));
                            if (this.enableJavaPrompt) {
                                out.write(formatFallbackPrompt(this.process).getBytes(StandardCharsets.UTF_8));
                            }
                            if (current.length > 0) {
                                out.write(current);
                            }
                            out.flush();
                        }
                    } else if (b == 0x04) {
                        lastWasCr = false;
                        if (lineBuf.isEmpty()) {
                            synchronized (inLock) {
                                procIn.close();
                            }
                            break;
                        }
                    } else if (b == 0x1B) {
                        lastWasCr = false;
                        String seq = readEscapeSequence(clientIn);
                        if ("[A".equals(seq) || "OA".equals(seq)) {
                            if (historyIdx > 0) {
                                historyIdx--;
                                replaceLineBuffer(lineBuf, history.get(historyIdx));
                            }
                        } else if ("[B".equals(seq) || "OB".equals(seq)) {
                            if (historyIdx < history.size() - 1) {
                                historyIdx++;
                                replaceLineBuffer(lineBuf, history.get(historyIdx));
                            } else if (historyIdx == history.size() - 1) {
                                historyIdx = history.size();
                                replaceLineBuffer(lineBuf, "");
                            }
                        }
                    } else if (b == '\t') {
                        lastWasCr = false;
                        lineBuf.add((byte) ' ');
                        writeToOut(' ');
                    } else if (b >= 0x20) {
                        lastWasCr = false;
                        lineBuf.add((byte) b);
                        writeToOut(b);
                    }
                }
            } catch (IOException ignored) {
            } finally {
                try {
                    synchronized (inLock) {
                        procIn.close();
                    }
                } catch (IOException ignored) {
                }
            }
        }

        private int recordAndFlushLine(List<Byte> lineBuf, List<String> history, OutputStream procIn)
                throws IOException {
            byte[] rawBytes = toByteArray(lineBuf);
            String cmdStr = new String(rawBytes, StandardCharsets.UTF_8);
            if (!cmdStr.trim().isEmpty()) {
                if (history.isEmpty() || !history.get(history.size() - 1).equals(cmdStr)) {
                    history.add(cmdStr);
                    if (history.size() > 100) {
                        history.remove(0);
                    }
                }
            }
            flushLineToProcess(lineBuf, procIn);
            return history.size();
        }

        private void replaceLineBuffer(List<Byte> lineBuf, String nextText) throws IOException {
            int visibleChars = countUtf8Chars(lineBuf);
            lineBuf.clear();
            ByteArrayOutputStream outSeq = new ByteArrayOutputStream(visibleChars * 3 + nextText.length() + 4);
            for (int i = 0; i < visibleChars; i++) {
                outSeq.write('\b');
                outSeq.write(' ');
                outSeq.write('\b');
            }
            byte[] nextBytes = nextText.getBytes(StandardCharsets.UTF_8);
            for (byte nb : nextBytes) {
                lineBuf.add(nb);
            }
            outSeq.write(nextBytes);
            if (outSeq.size() > 0) {
                writeToOut(outSeq.toByteArray());
            }
        }

        private static int countUtf8Chars(List<Byte> bytes) {
            int count = 0;
            for (byte b : bytes) {
                if ((b & 0xC0) != 0x80) {
                    count++;
                }
            }
            return count;
        }

        private static byte[] toByteArray(List<Byte> bytes) {
            byte[] arr = new byte[bytes.size()];
            for (int i = 0; i < bytes.size(); i++) {
                arr[i] = bytes.get(i);
            }
            return arr;
        }

        private void flushLineToProcess(List<Byte> lineBuf, OutputStream procIn)
                throws IOException {
            writeToOut(new byte[] { '\r', '\n' });
            byte[] data = new byte[lineBuf.size() + 1];
            for (int i = 0; i < lineBuf.size(); i++) {
                data[i] = lineBuf.get(i);
            }
            data[lineBuf.size()] = '\n';
            lineBuf.clear();
            long now = System.currentTimeMillis();
            if (this.enableJavaPrompt) {
                synchronized (promptLock) {
                    this.lastSubmitTimeMs = now;
                    this.lastOutByteTimeMs = now;
                    this.sawOutputSinceSubmit = false;
                    this.lastOutEndedWithNewline = true;
                    this.awaitingPrompt = true;
                    promptLock.notifyAll();
                }
            }
            synchronized (inLock) {
                procIn.write(data);
                procIn.flush();
            }
        }

        private static Path resolveRealOrNormalizedPath(Path path) {
            if (path == null) {
                return null;
            }
            try {
                return path.toRealPath();
            } catch (Exception ignored) {
                return path.toAbsolutePath().normalize();
            }
        }

        private String formatFallbackPrompt(Process p) {
            return promptUser + "@" + promptHost + ":" + resolveFallbackCwd(p) + promptSymbol + " ";
        }

        private String resolveFallbackCwd(Process p) {
            if (p == null || !p.isAlive() || isWindowsHost()) {
                return "~";
            }
            try {
                ProcessHandle root = p.toHandle();
                ProcessHandle shellHandle = root;
                String rootCmd = root.info().command().orElse("");
                int slash = Math.max(rootCmd.lastIndexOf('/'), rootCmd.lastIndexOf('\\'));
                String rootBase = (slash >= 0 ? rootCmd.substring(slash + 1) : rootCmd).toLowerCase(Locale.ROOT);
                if (rootBase.contains("proot")) {
                    for (ProcessHandle ch : root.children().collect(Collectors.toList())) {
                        if (isShellCommandName(ch)) {
                            shellHandle = ch;
                            break;
                        }
                    }
                }
                Path procCwdLink = Paths.get("/proc/" + shellHandle.pid() + "/cwd");
                if (!Files.isSymbolicLink(procCwdLink)) {
                    return "~";
                }
                Path cwd = resolveRealOrNormalizedPath(Files.readSymbolicLink(procCwdLink));
                if (cwd == null) {
                    return "~";
                }
                // Kiểm tra rootfs trước vì rootfs thường nằm bên trong thư mục MJT Box
                // (workspaceRealPath)
                if (rootfsRealPath != null && cwd.startsWith(rootfsRealPath)) {
                    String rel = rootfsRealPath.relativize(cwd).toString().replace('\\', '/');
                    return rel.isEmpty() ? "/" : "/" + rel;
                }
                if (workspaceRealPath != null && cwd.startsWith(workspaceRealPath)) {
                    String rel = workspaceRealPath.relativize(cwd).toString().replace('\\', '/');
                    return rel.isEmpty() ? "~" : "~/" + rel;
                }
                return cwd.toString().replace('\\', '/');
            } catch (Exception ignored) {
                return "~";
            }
        }

        private static String readEscapeSequence(InputStream in) throws IOException {
            int waited = 0;
            while (in.available() <= 0 && waited < 35) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "";
                }
                waited += 5;
            }
            if (in.available() <= 0) {
                return "";
            }
            int next = in.read();
            if (next < 0) {
                return "";
            }
            StringBuilder seq = new StringBuilder();
            seq.append((char) next);
            if (next == '[' || next == 'O') {
                for (int step = 0; step < 16; step++) {
                    int w = 0;
                    while (in.available() <= 0 && w < 20) {
                        try {
                            Thread.sleep(5);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return seq.toString();
                        }
                        w += 5;
                    }
                    if (in.available() <= 0) {
                        break;
                    }
                    int c = in.read();
                    if (c < 0) {
                        break;
                    }
                    seq.append((char) c);
                    if (c >= 0x40 && c <= 0x7E) {
                        break;
                    }
                }
            }
            return seq.toString();
        }

        @Override
        public void destroy(ChannelSession channel) {
            this.destroyed = true;
            destroyProcess();
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (runnerThread != null) {
                runnerThread.interrupt();
            }
        }

        private void destroyProcess() {
            Process p = this.process;
            if (p != null && p.isAlive()) {
                try {
                    p.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
                } catch (Exception ignored) {
                }
                p.destroy();
                try {
                    if (!p.waitFor(1, TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    p.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
