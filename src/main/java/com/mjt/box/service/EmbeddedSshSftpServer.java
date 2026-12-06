package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.ui.OutputLogger;
import org.apache.sshd.common.AttributeRepository.AttributeKey;
import org.apache.sshd.common.channel.ChannelOutputStream;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionListener;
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
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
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
 * Có thể chạy kết hợp SSH + SFTP trên cùng 1 cổng, hoặc chạy tách riêng SSH-only / SFTP-only.
 */
public class EmbeddedSshSftpServer {

    private static final AttributeKey<Boolean> ATTR_ALLOW_SSH = new AttributeKey<>();
    private static final AttributeKey<Boolean> ATTR_ALLOW_SFTP = new AttributeKey<>();

    private final ServiceConfig sshConfig;
    private final ServiceConfig sftpConfig;
    private final Path hostKeyPath;
    private final Set<Integer> excludedPorts;

    private SshServer sshServer;
    private int actualBoundPort = -1;
    private String actualBoundIp;
    private volatile boolean running = false;

    public EmbeddedSshSftpServer(ServiceConfig sshConfig, ServiceConfig sftpConfig,
                                 Path hostKeyPath, Set<Integer> excludedPorts) {
        if (sshConfig == null && sftpConfig == null) {
            throw new IllegalArgumentException("Phải cung cấp ít nhất một cấu hình SSH hoặc SFTP.");
        }
        this.sshConfig = sshConfig;
        this.sftpConfig = sftpConfig;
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
                    OutputLogger.info(String.format(
                            "Dịch vụ [%s]: Cổng tiêu chuẩn %d không khả dụng (%s) → tự động chuyển sang %s:%d",
                            describeRole(), primary.getType().getStandardPort(),
                            lastError != null ? simplifyIoError(lastError) : "đang bận",
                            actualBoundIp, actualBoundPort));
                }
                return;
            } catch (IOException e) {
                lastError = e;
                stopServerQuietly(server);
                if (!primary.isPortAuto()) {
                    throw new IOException("Không thể mở " + describeRole() + " tại "
                            + bindIp + ":" + portToBind + ": " + e.getMessage(), e);
                }
                if (!warnedFallback && candidatePort == primary.getType().getStandardPort()) {
                    warnedFallback = true;
                }
            }
        }

        throw new IOException("Không thể khởi động máy chủ " + describeRole()
                + " trên " + bindIp + " (đã thử các cổng: " + candidates + "): "
                + (lastError != null ? lastError.getMessage() : "unknown"), lastError);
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

        int maxSsh = sshConfig != null ? sshConfig.getMaxSessions() : 0;
        int maxSftp = sftpConfig != null ? sftpConfig.getMaxSessions() : 0;
        int effectiveMax = (maxSsh > 0 && maxSftp > 0) ? Math.max(maxSsh, maxSftp)
                : (maxSsh > 0 ? maxSsh : (maxSftp > 0 ? maxSftp : 1024));
        CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(server, effectiveMax);
        CoreModuleProperties.MAX_CONCURRENT_CHANNELS.set(server, Integer.MAX_VALUE);
        CoreModuleProperties.NIO_WORKERS.set(server, Math.max(4, Runtime.getRuntime().availableProcessors() * 2));
        CoreModuleProperties.IDLE_TIMEOUT.set(server, Duration.ofMinutes(30));
        CoreModuleProperties.AUTH_TIMEOUT.set(server, Duration.ofMinutes(5));
        CoreModuleProperties.TCP_NODELAY.set(server, true);
        CoreModuleProperties.SOCKET_KEEPALIVE.set(server, true);

        SimpleGeneratorHostKeyProvider keyProvider = new SimpleGeneratorHostKeyProvider(hostKeyPath);
        keyProvider.setAlgorithm("RSA");
        keyProvider.setKeySize(2048);
        try {
            keyProvider.loadKeys(null);
        } catch (Exception ignored) {
        }
        server.setKeyPairProvider(keyProvider);

        configureAuthentication(server);
        configureShellAndExec(server);
        configureSftpSubsystem(server);

        server.addSessionListener(new SessionListener() {
            @Override
            public void sessionEvent(Session session, Event event) {
                if (event == Event.Authenticated) {
                    OutputLogger.info(String.format("[%s] Tài khoản '%s' đã đăng nhập từ %s",
                            describeRole(), session.getUsername(), session.getRemoteAddress()));
                }
            }
        });

        return server;
    }

    private void configureAuthentication(SshServer server) {
        if (sshConfig != null && !sshConfig.hasValidPasswordCredentials()) {
            OutputLogger.warning("Cấu hình SSH đang để trống username hoặc password; đăng nhập mật khẩu cho SSH sẽ bị chặn.");
        }
        if (sftpConfig != null && !sftpConfig.hasValidPasswordCredentials()) {
            OutputLogger.warning("Cấu hình SFTP đang để trống username hoặc password; đăng nhập mật khẩu cho SFTP sẽ bị chặn.");
        }

        server.setPasswordAuthenticator((username, password, session) -> {
            if (username == null || password == null) {
                return false;
            }
            boolean matchedSsh = matchesCredentials(sshConfig, username, password);
            boolean matchedSftp = matchesCredentials(sftpConfig, username, password);
            if (!matchedSsh && !matchedSftp) {
                return false;
            }
            session.setAttribute(ATTR_ALLOW_SSH, matchedSsh);
            // Tài khoản SSH có thể dùng cả SFTP nếu SFTP chạy chung trên cổng này; tài khoản SFTP riêng chỉ mở SFTP.
            session.setAttribute(ATTR_ALLOW_SFTP, matchedSftp || (matchedSsh && sftpConfig != null));
            return true;
        });

        PublickeyAuthenticator sshKeyAuth = buildPublickeyAuth(sshConfig);
        PublickeyAuthenticator sftpKeyAuth = buildPublickeyAuth(sftpConfig);
        if (sshKeyAuth != null || sftpKeyAuth != null) {
            server.setPublickeyAuthenticator((username, key, session) -> {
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

    private void configureShellAndExec(SshServer server) {
        if (sshConfig != null) {
            server.setShellFactory(channel -> new MjtProcessCommand(sshConfig, null));
            server.setCommandFactory((channel, command) -> new MjtProcessCommand(sshConfig, command));
        } else {
            server.setShellFactory(channel -> new RejectSshCommand(
                    "Dịch vụ trên cổng này chỉ bật SFTP (SSH Shell hiện đang tắt).\r\n"));
            server.setCommandFactory((channel, command) -> new RejectSshCommand(
                    "Dịch vụ trên cổng này chỉ bật SFTP (SSH Exec hiện đang tắt).\r\n"));
        }
    }

    private void configureSftpSubsystem(SshServer server) {
        if (sftpConfig == null) {
            return;
        }
        Path sftpRoot = ServiceConfigManager.resolveRootPath(sftpConfig);
        server.setFileSystemFactory(new VirtualFileSystemFactory(sftpRoot));

        SftpSubsystemFactory factory = new SftpSubsystemFactory.Builder().build();
        factory.addSftpEventListener(new SftpEventListener() {
            @Override
            public void initialized(ServerSession session, int version) throws IOException {
                if (!Boolean.TRUE.equals(session.getAttribute(ATTR_ALLOW_SFTP))) {
                    throw new AccessDeniedException("Tài khoản này không được cấp quyền SFTP.");
                }
            }

            @Override
            public void opening(ServerSession session, String remoteHandle, Handle localHandle) throws IOException {
                if (!sftpConfig.isReadOnly()) {
                    return;
                }
                if (localHandle instanceof FileHandle) {
                    Set<StandardOpenOption> opts = ((FileHandle) localHandle).getOpenOptions();
                    if (isWriteOptionSet(opts)) {
                        throw new AccessDeniedException("SFTP đang ở chế độ chỉ đọc (read-only=true).");
                    }
                }
            }

            @Override
            public void creating(ServerSession session, Path path, Map<String, ?> attrs) throws IOException {
                rejectIfReadOnly();
            }

            @Override
            public void writing(ServerSession session, String remoteHandle, FileHandle localHandle,
                                long offset, byte[] data, int dataOffset, int dataLen) throws IOException {
                rejectIfReadOnly();
            }

            @Override
            public void removing(ServerSession session, Path path, boolean isDirectory) throws IOException {
                rejectIfReadOnly();
            }

            @Override
            public void moving(ServerSession session, Path srcPath, Path dstPath,
                               java.util.Collection<java.nio.file.CopyOption> opts) throws IOException {
                rejectIfReadOnly();
            }

            @Override
            public void linking(ServerSession session, Path source, Path target, boolean symLink) throws IOException {
                rejectIfReadOnly();
            }

            @Override
            public void modifyingAttributes(ServerSession session, Path path, Map<String, ?> attrs) throws IOException {
                rejectIfReadOnly();
            }

            private void rejectIfReadOnly() throws AccessDeniedException {
                if (sftpConfig.isReadOnly()) {
                    throw new AccessDeniedException("SFTP đang ở chế độ chỉ đọc (read-only=true).");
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

    private static PublickeyAuthenticator buildPublickeyAuth(ServiceConfig cfg) {
        if (cfg == null || cfg.getAuthorizedKeysFile().isEmpty()) {
            return null;
        }
        Path authPath = com.mjt.box.config.MjtPaths.resolve(cfg.getAuthorizedKeysFile()).toPath();
        if (!Files.isRegularFile(authPath)) {
            OutputLogger.warning("Không tìm thấy file authorized-keys-file: " + authPath);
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

        @Override public void setInputStream(InputStream in) {}
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) { this.err = err; }
        @Override public void setExitCallback(ExitCallback callback) { this.exitCallback = callback; }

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
        private volatile String promptHost = "127.0.0.1";
        private volatile String promptSymbol = "$";
        private volatile Path workspaceRealPath;
        private volatile Path rootfsRealPath;
        private Thread runnerThread;

        MjtProcessCommand(ServiceConfig sshConfig, String execCommand) {
            this.sshConfig = sshConfig;
            this.execCommand = execCommand;
        }

        @Override public void setInputStream(InputStream in) { this.in = in; }
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) { this.err = err; }
        @Override public void setExitCallback(ExitCallback callback) { this.exitCallback = callback; }

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            ServerSession session = channel.getSession();
            if (!Boolean.TRUE.equals(session.getAttribute(ATTR_ALLOW_SSH))) {
                OutputStream target = err != null ? err : out;
                if (target != null) {
                    target.write("Tài khoản này chỉ được cấp quyền SFTP, không có quyền mở SSH Shell.\r\n"
                            .getBytes(StandardCharsets.UTF_8));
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
            this.promptHost = ProotOrchestrator.sanitizePromptToken(sshConfig.resolvePromptHost(), "127.0.0.1");

            this.runnerThread = new Thread(() -> runProcess(env, isInteractiveShell, ptyRequested),
                    "MJT-SSH-" + (isInteractiveShell ? "Shell" : "Exec") + "-" + session.getUsername());
            this.runnerThread.setDaemon(true);
            this.runnerThread.start();
        }

        private void runProcess(Environment env, boolean isInteractiveShell, boolean ptyRequested) {
            int exitCode = -1;
            SignalListener signalListener = null;
            Thread promptThread = null;
            try {
                if (out instanceof ChannelOutputStream) {
                    ((ChannelOutputStream) out).setNoDelay(true);
                }

                this.workspaceRealPath = resolveRealOrNormalizedPath(MjtPaths.getBaseDir().toPath());
                String[] activeProfile = !"host".equals(sshConfig.getShellMode())
                        ? ProotOrchestrator.readHealthyActiveProfile()
                        : null;
                this.rootfsRealPath = (activeProfile != null)
                        ? resolveRealOrNormalizedPath(MjtPaths.resolve(activeProfile[0]).toPath())
                        : null;
                String activeShell = (activeProfile != null) ? activeProfile[1] : "/bin/sh";
                this.promptSymbol = ProotOrchestrator.resolvePromptSymbol(
                        sshConfig.getPromptSymbol(), activeShell, null);

                ProotOrchestrator.SshProcessSpec spec = ProotOrchestrator.createSshProcessSpec(
                        sshConfig.getShellMode(), execCommand, env.getEnv(), ptyRequested,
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
                    String banner = buildWelcomeBanner(spec);
                    writeToOut(banner.getBytes(StandardCharsets.UTF_8));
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
                        String msg = "[MJT-SSH] Lỗi thực thi: " + e.getMessage() + (ptyRequested ? "\r\n" : "\n");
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
            String envDesc = usingProot
                    ? "Linux PRoot (" + new java.io.File(active[0]).getName() + ")"
                    : "Host Shell (" + System.getProperty("os.name") + ")";
            String ptyStatus = spec.realPty
                    ? " | PTY: " + spec.ptyMethod
                    : (isWindowsHost() ? " | Pipe" : " | Pipe-Fallback — Ctrl+C để ngắt lệnh");
            return "MJT Box SSH [" + envDesc + ptyStatus + "] — nhập 'exit' để thoát.\r\n";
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
                            writeToOut(new byte[]{'\b', ' ', '\b'});
                        }
                    } else if (b == 0x03) {
                        lastWasCr = false;
                        lineBuf.clear();
                        historyIdx = history.size();
                        long now = System.currentTimeMillis();
                        boolean escalate = (now - this.lastCtrlCTimeMs) < 1500L;
                        this.lastCtrlCTimeMs = now;

                        writeToOut(new byte[]{'^', 'C', '\r', '\n'});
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
                        writeToOut(new byte[]{'^', '\\', '\r', '\n'});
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
            writeToOut(new byte[]{'\r', '\n'});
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
                // Kiểm tra rootfs trước vì rootfs thường nằm bên trong thư mục MJT Box (workspaceRealPath)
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
