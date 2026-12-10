package com.mjt.box.service;

import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.ServiceEndpoint;
import com.mjt.box.network.SimpleJsonParser;
import com.mjt.box.network.VirtualNetworkManager;
import com.mjt.box.network.multiplexer.ProtocolType;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.service.DaemonConfigs.AccountDirectoryConfig;
import com.mjt.box.ui.ConsoleMenu;
import com.sun.net.httpserver.HttpServer;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ServiceIntegrationTest {

    @TempDir
    Path tempDir;

    private ServiceManager serviceManager;
    private VirtualNetworkManager networkManager;

    @AfterEach
    void tearDown() {
        if (networkManager != null) {
            networkManager.stop();
            networkManager = null;
        }
        if (serviceManager != null) {
            serviceManager.stop();
            serviceManager = null;
        }
        MjtPaths.init(new File("."));
    }

    @Test
    void initializesConfigDirectoryWithNetworkJsonAndServiceConf() throws Exception {
        MjtPaths.init(tempDir.toFile());

        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();

        Path configDir = tempDir.resolve("config");
        Path netConfigFile = configDir.resolve("network.json");
        Path serviceFile = configDir.resolve("service.conf");

        assertTrue(Files.isDirectory(configDir));
        assertTrue(Files.isRegularFile(netConfigFile));
        assertTrue(Files.isRegularFile(serviceFile));
        assertTrue(Files.isDirectory(configDir.resolve("service")), "Should initialize config/service/ daemon config directory");
        Path sshdFile = configDir.resolve("service/sshd.conf");
        Path sftpFile = configDir.resolve("service/sftp.conf");
        Path ftpFile = configDir.resolve("service/ftp.conf");
        Path accountFile = configDir.resolve("service/account.conf");
        assertTrue(Files.isRegularFile(accountFile), "config/service/account.conf must exist");
        assertTrue(Files.isRegularFile(sshdFile), "config/service/sshd.conf must exist");
        assertTrue(Files.isRegularFile(sftpFile), "config/service/sftp.conf must exist");
        assertTrue(Files.isRegularFile(ftpFile), "config/service/ftp.conf must exist");
        assertTrue(Files.readString(sshdFile, StandardCharsets.UTF_8).contains("AllowTcpForwarding=all"));
        assertFalse(Files.exists(configDir.resolve("server.conf")), "Canonical config file must be config/service.conf");

        String netJson = Files.readString(netConfigFile, StandardCharsets.UTF_8);
        Map<String, Object> parsedNet = SimpleJsonParser.parseObject(netJson);
        assertFalse(parsedNet.containsKey("service"), "network.json must not contain 'service'");

        String accountText = Files.readString(accountFile, StandardCharsets.UTF_8);
        assertTrue(accountText.contains("ssh=true"));
        assertTrue(accountText.contains("sftp=true"));
        assertTrue(accountText.contains("ftp=false"));
        assertTrue(accountText.contains("username=mjt"));
        assertTrue(accountText.contains("password="));

        String serviceText = Files.readString(serviceFile, StandardCharsets.UTF_8);
        assertFalse(serviceText.contains("sftp-username="), "Credentials must not be duplicated in service.conf");
        assertFalse(serviceText.contains("ftp-username="), "Credentials must not be duplicated in service.conf");

        Map<ServiceType, ServiceConfig> all = ServiceConfigManager.loadAll();
        AccountDirectoryConfig accCfg = ServiceConfigManager.loadAccountConfig();
        assertTrue(accCfg.isSshEnabled());
        assertTrue(accCfg.isSftpEnabled());
        assertFalse(accCfg.isFtpEnabled(), "FTP must be disabled by default in account.conf");

        String expectedUser = all.get(ServiceType.SSH).getUsername();
        String expectedPass = all.get(ServiceType.SSH).getPassword();
        for (ServiceType t : ServiceType.values()) {
            ServiceConfig cfg = all.get(t);
            assertNotNull(cfg);
            assertEquals(t != ServiceType.FTP, cfg.isEnabled());
            assertTrue(cfg.isSmartPlexRoute());
            assertEquals("127.0.0.1", cfg.getIp());
            assertTrue(cfg.isPortAuto());
            assertTrue(cfg.hasValidPasswordCredentials());
            assertEquals(expectedUser, cfg.getUsername(), "All services must share unified username");
            assertEquals(expectedPass, cfg.getPassword(), "All services must share unified password");
        }
    }

    @Test
    void migratesLegacyLayoutsAndConsolidatesMjtDirectory() throws Exception {
        MjtPaths.init(tempDir.toFile());

        String legacyNet = "{\n"
                + "  \"enabled\": true,\n"
                + "  \"smart_multiplexer\": { \"enabled\": true, \"listen_port\": 29999 },\n"
                + "  \"service\": { \"ssh\": { \"enabled\": true, \"ip\": \"127.0.0.1\", \"listen_port\": 22 } }\n"
                + "}\n";
        Files.writeString(tempDir.resolve("network-config.json"), legacyNet, StandardCharsets.UTF_8);

        Path legacyServiceDir = tempDir.resolve("config/service");
        Files.createDirectories(legacyServiceDir);
        Files.writeString(legacyServiceDir.resolve("ssh-config.conf"),
                "enabled=true\nsmart-multiplexer-route=true\nusername=oldssh\npassword=OldPass1\nip=127.0.0.1\nport=2240\n",
                StandardCharsets.UTF_8);
        Files.writeString(legacyServiceDir.resolve("sftp-config.conf"),
                "enabled=false\nsmart-multiplexer-route=true\nusername=oldsftp\npassword=OldPass2\nip=127.0.0.1\nport=auto\n",
                StandardCharsets.UTF_8);
        Files.writeString(legacyServiceDir.resolve("ftp-config.conf"),
                "enabled=true\nsmart-multiplexer-route=false\nusername=oldftp\npassword=OldPass3\nip=127.0.0.1\nport=2140\n",
                StandardCharsets.UTF_8);

        NetworkConfig loadedNet = NetworkConfig.load();
        assertEquals(29999, loadedNet.getSmartMultiplexerPort());
        assertTrue(loadedNet.getShellServices().isEmpty());
        Path migratedNet = tempDir.resolve("config/network.json");
        assertTrue(Files.isRegularFile(migratedNet));
        assertFalse(SimpleJsonParser.parseObject(Files.readString(migratedNet, StandardCharsets.UTF_8)).containsKey("service"));

        Map<ServiceType, ServiceConfig> migratedSvc = ServiceConfigManager.loadAll();
        assertTrue(Files.isRegularFile(tempDir.resolve("config/service.conf")));
        assertEquals("oldssh", migratedSvc.get(ServiceType.SSH).getUsername());
        assertEquals("oldssh", migratedSvc.get(ServiceType.SFTP).getUsername());
        assertEquals("oldssh", migratedSvc.get(ServiceType.FTP).getUsername());
        assertEquals("OldPass1", migratedSvc.get(ServiceType.SSH).getPassword());
        assertEquals("OldPass1", migratedSvc.get(ServiceType.FTP).getPassword());
        assertEquals(2240, migratedSvc.get(ServiceType.SSH).getExplicitPort());
        assertFalse(migratedSvc.get(ServiceType.SFTP).isEnabled());
        assertTrue(migratedSvc.get(ServiceType.FTP).isEnabled());
        assertFalse(migratedSvc.get(ServiceType.FTP).isSmartPlexRoute());
        assertEquals(2140, migratedSvc.get(ServiceType.FTP).getExplicitPort());

        // Migrate legacy .mjt-profile -> .mjt-box/profile, rootfs -> .mjt-box/roots/, proot -> .mjt-box/proot/bin/proot
        Path legacyProfile = tempDir.resolve(".mjt-profile");
        Files.writeString(legacyProfile, "ubuntu-22.04-fs|/bin/bash", StandardCharsets.UTF_8);
        java.io.File resolvedProfile = MjtPaths.resolveProfileFile();
        assertTrue(resolvedProfile.toPath().normalize().endsWith(Path.of(".mjt-box", "profile")));
        assertTrue(Files.isRegularFile(resolvedProfile.toPath()));
        assertFalse(Files.exists(legacyProfile));
        assertTrue(StartupScriptManager.getRestartMarkerFile().toPath().normalize()
                .endsWith(Path.of(".mjt-box", "restart-request")));

        Path legacyRootfs = tempDir.resolve("ubuntu-22.04-fs");
        Files.createDirectories(legacyRootfs.resolve("etc"));
        Files.createDirectories(legacyRootfs.resolve("bin"));
        Files.writeString(legacyRootfs.resolve("bin/bash"), "stub", StandardCharsets.UTF_8);
        String migratedRootfs = MjtPaths.normalizeAndMigrateRootfsPath("ubuntu-22.04-fs");
        assertEquals(".mjt-box/roots/ubuntu-22.04-fs", migratedRootfs);
        assertTrue(Files.isDirectory(tempDir.resolve(".mjt-box/roots/ubuntu-22.04-fs")));
        assertFalse(Files.exists(legacyRootfs));

        Path legacyProot = tempDir.resolve("proot");
        Files.writeString(legacyProot, "proot-stub", StandardCharsets.UTF_8);
        java.io.File prootBin = DistroProvisioner.resolveProotExecutable(false);
        assertTrue(prootBin.toPath().normalize().endsWith(Path.of(".mjt-box", "proot", "bin", "proot")));
        assertTrue(Files.isRegularFile(prootBin.toPath()));
        assertFalse(Files.exists(legacyProot));
    }

    @Test
    void enforcesUnifiedCredentialsAndMigratesLegacyServerConf() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));
        Files.writeString(tempDir.resolve("config/server.conf"),
                "ssh-enable=false\n"
                        + "sftp-enable=true\n"
                        + "ftp-enable=true\n"
                        + "mjt-box-route=true\n"
                        + "ip=127.0.0.1\n"
                        + "username=mainuser\npassword=MainPass!1\n"
                        + "ssh-username=u1\nssh-password=p1\nssh-port=2244\n"
                        + "sftp-username=u2\nsftp-password=p2\n"
                        + "ftp-username=u3\nftp-password=p3\nftp-smartplex-route=false\n",
                StandardCharsets.UTF_8);

        Map<ServiceType, ServiceConfig> all = ServiceConfigManager.loadAll();
        assertTrue(Files.isRegularFile(tempDir.resolve("config/service.conf")));
        assertTrue(Files.isRegularFile(tempDir.resolve("config/server.conf.bak")));

        for (ServiceType t : ServiceType.values()) {
            assertEquals("mainuser", all.get(t).getUsername());
            assertEquals("MainPass!1", all.get(t).getPassword());
        }
        assertFalse(all.get(ServiceType.SSH).isEnabled());
        assertEquals(2244, all.get(ServiceType.SSH).getExplicitPort());
        assertTrue(all.get(ServiceType.SFTP).isEnabled());
        assertTrue(all.get(ServiceType.SFTP).isSmartPlexRoute());
        assertTrue(all.get(ServiceType.FTP).isEnabled());
        assertFalse(all.get(ServiceType.FTP).isSmartPlexRoute());
    }

    @Test
    void runsConcurrentAndSequentialSshSftpFtpSessionsThroughSmartMultiplexer() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        int sshPort = findFreePort();
        int ftpPort = findFreePort();
        int muxPort = findFreePort();
        int passiveLow = findFreePort();
        int passiveHigh = passiveLow + 10;

        Files.writeString(tempDir.resolve("config/service.conf"),
                "ssh-enable=true\n"
                        + "sftp-enable=true\n"
                        + "ftp-enable=true\n"
                        + "smart-multiplexer-route=true\n"
                        + "ip=127.0.0.1\n"
                        + "max-sessions=0\n"
                        + "username=mjt\npassword=SecretUnified123\n"
                        + "ssh-port=" + sshPort + "\nssh-shell-mode=host\n"
                        + "sftp-port=auto\nsftp-root-dir=auto\nsftp-read-only=false\n"
                        + "ftp-port=" + ftpPort + "\nftp-root-dir=auto\nftp-passive-ports=" + passiveLow + "-" + passiveHigh + "\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("config/network.json"),
                "{\n"
                        + "  \"enabled\": true,\n"
                        + "  \"bind_address\": \"127.0.0.1\",\n"
                        + "  \"auto_reload\": false,\n"
                        + "  \"smart_multiplexer\": {\n"
                        + "    \"enabled\": true,\n"
                        + "    \"listen_port\": " + muxPort + ",\n"
                        + "    \"ssh_check_timeout_ms\": 2000,\n"
                        + "    \"web_check_timeout_ms\": 1500\n"
                        + "  },\n"
                        + "  \"ai_assistant\": { \"enabled\": false },\n"
                        + "  \"tcp\": {},\n"
                        + "  \"udp\": {}\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        serviceManager = new ServiceManager();
        serviceManager.start();

        List<ServiceEndpoint> muxShells = serviceManager.getSmartMuxShellEndpoints();
        assertEquals(2, muxShells.size(), "Expected combined ssh+sftp and ftp endpoints");

        NetworkConfig netConfig = NetworkConfig.load();
        networkManager = new VirtualNetworkManager(netConfig, serviceManager);
        networkManager.start();

        int activeMuxPort = networkManager.getActiveMultiplexerPort();
        assertEquals(muxPort, activeMuxPort);

        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.start();

            // 1. Open 3 simultaneous SSH sessions + reconnect after closing
            List<ClientSession> concurrentSessions = new ArrayList<>();
            List<ChannelShell> concurrentShells = new ArrayList<>();
            List<PipedOutputStream> writers = new ArrayList<>();
            List<ByteArrayOutputStream> outputs = new ArrayList<>();

            for (int i = 0; i < 3; i++) {
                ClientSession sess = client.connect("mjt", "127.0.0.1", activeMuxPort)
                        .verify(5, TimeUnit.SECONDS).getSession();
                sess.addPasswordIdentity("SecretUnified123");
                sess.auth().verify(5, TimeUnit.SECONDS);
                concurrentSessions.add(sess);

                ChannelShell shell = sess.createShellChannel();
                shell.setPtyType("xterm-256color");
                PipedOutputStream w = new PipedOutputStream();
                PipedInputStream inPipe = new PipedInputStream(w);
                ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                shell.setIn(inPipe);
                shell.setOut(outBuf);
                shell.setErr(outBuf);
                shell.open().verify(5, TimeUnit.SECONDS);
                concurrentShells.add(shell);
                writers.add(w);
                outputs.add(outBuf);
            }

            Thread.sleep(400);
            for (int i = 0; i < 3; i++) {
                writers.get(i).write(("echo MULTI_" + i + "\r").getBytes(StandardCharsets.US_ASCII));
                writers.get(i).flush();
            }
            Thread.sleep(700);
            for (int i = 0; i < 3; i++) {
                writers.get(i).write("exit\r".getBytes(StandardCharsets.US_ASCII));
                writers.get(i).flush();
                concurrentShells.get(i).waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 5000);
                String text = outputs.get(i).toString(StandardCharsets.UTF_8);
                assertTrue(text.contains("MULTI_" + i), "Session " + i + " output missing: " + text);
                concurrentShells.get(i).close();
                concurrentSessions.get(i).close();
            }

            // Reconnect immediately as a new SSH session + exec
            try (ClientSession reconnect = client.connect("mjt", "127.0.0.1", activeMuxPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                reconnect.addPasswordIdentity("SecretUnified123");
                reconnect.auth().verify(5, TimeUnit.SECONDS);
                ByteArrayOutputStream stdout = new ByteArrayOutputStream();
                try (ClientChannel exec = reconnect.createExecChannel("echo RECONNECT_OK")) {
                    exec.setOut(stdout);
                    exec.open().verify(5, TimeUnit.SECONDS);
                    exec.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 5000);
                }
                assertTrue(stdout.toString(StandardCharsets.UTF_8).contains("RECONNECT_OK"));
            }

            // 2. Concurrent SFTP upload + second SFTP session reading it simultaneously (same unified credentials)
            try (ClientSession sftpSess1 = client.connect("mjt", "127.0.0.1", activeMuxPort)
                    .verify(5, TimeUnit.SECONDS).getSession();
                 ClientSession sftpSess2 = client.connect("mjt", "127.0.0.1", activeMuxPort)
                         .verify(5, TimeUnit.SECONDS).getSession()) {
                sftpSess1.addPasswordIdentity("SecretUnified123");
                sftpSess1.auth().verify(5, TimeUnit.SECONDS);
                sftpSess2.addPasswordIdentity("SecretUnified123");
                sftpSess2.auth().verify(5, TimeUnit.SECONDS);

                try (SftpClient sftp1 = SftpClientFactory.instance().createSftpClient(sftpSess1);
                     SftpClient sftp2 = SftpClientFactory.instance().createSftpClient(sftpSess2)) {
                    byte[] payload = "multi-session-sftp".getBytes(StandardCharsets.UTF_8);
                    try (var out = sftp1.write("sftp-upload.txt")) {
                        out.write(payload);
                    }
                    try (var in = sftp2.read("sftp-upload.txt")) {
                        assertArrayEquals(payload, in.readAllBytes());
                    }
                }
            }
        }

        // 3. Sequential FTP sessions (MLSD & PASV like FileZilla) through SmartMultiplexer with same unified credentials
        for (int i = 0; i < 2; i++) {
            verifyFtpLoginAndList(activeMuxPort, "mjt", "SecretUnified123", "sftp-upload.txt");
        }
    }

    @Test
    void respectsSmartPlexRouteFalseAndReadOnlySftp() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        int sshPort = findFreePort();
        int sftpPort = findFreePort();
        int ftpPort = findFreePort();

        Files.writeString(tempDir.resolve("config/service.conf"),
                "ssh-enable=true\n"
                        + "sftp-enable=true\n"
                        + "ftp-enable=true\n"
                        + "smart-multiplexer-route=false\n"
                        + "ip=127.0.0.1\n"
                        + "username=mjt\npassword=DirectUnifiedPass\n"
                        + "ssh-port=" + sshPort + "\nssh-shell-mode=host\n"
                        + "sftp-port=" + sftpPort + "\nsftp-read-only=true\n"
                        + "ftp-port=" + ftpPort + "\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("sample.txt"), "read-only-check", StandardCharsets.UTF_8);

        serviceManager = new ServiceManager();
        serviceManager.start();

        assertTrue(serviceManager.getSmartMuxShellEndpoints().isEmpty(),
                "Services with smart-multiplexer-route=false must not register on SmartMultiplexer");

        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.start();
            try (ClientSession sftpSession = client.connect("mjt", "127.0.0.1", sftpPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                sftpSession.addPasswordIdentity("DirectUnifiedPass");
                sftpSession.auth().verify(5, TimeUnit.SECONDS);

                try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(sftpSession)) {
                    try (var in = sftp.read("sample.txt")) {
                        assertEquals("read-only-check", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                    assertThrows(IOException.class, () -> {
                        try (var out = sftp.write("blocked.txt")) {
                            out.write("nope".getBytes(StandardCharsets.UTF_8));
                        }
                    });
                }
            }
        }
    }

    @Test
    void supportsCtrlCInterruptHistoryAndScreenClearInVirtualPty() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        int sshPort = findFreePort();
        Files.writeString(tempDir.resolve("config/service.conf"),
                "ssh-enable=true\n"
                        + "sftp-enable=false\n"
                        + "ftp-enable=false\n"
                        + "smart-multiplexer-route=false\n"
                        + "ip=127.0.0.1\n"
                        + "username=mjt\npassword=PtyPass123\nssh-port=" + sshPort + "\nssh-shell-mode=host\n",
                StandardCharsets.UTF_8);

        serviceManager = new ServiceManager();
        serviceManager.start();

        boolean win = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.start();
            try (ClientSession sess = client.connect("mjt", "127.0.0.1", sshPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                sess.addPasswordIdentity("PtyPass123");
                sess.auth().verify(5, TimeUnit.SECONDS);

                ChannelShell shell = sess.createShellChannel();
                shell.setPtyType("xterm-256color");
                shell.setPtyColumns(120);
                shell.setPtyLines(40);
                PipedOutputStream inWriter = new PipedOutputStream();
                PipedInputStream inPipe = new PipedInputStream(inWriter);
                ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                shell.setIn(inPipe);
                shell.setOut(outBuf);
                shell.setErr(outBuf);
                shell.open().verify(5, TimeUnit.SECONDS);

                Thread.sleep(500);

                // 1. Run echo HIST_MARKER and recall it via fragmented Up-Arrow (\x1B then [A)
                inWriter.write("echo HIST_MARKER\r".getBytes(StandardCharsets.US_ASCII));
                inWriter.flush();
                Thread.sleep(450);

                inWriter.write(0x1B);
                inWriter.flush();
                Thread.sleep(8);
                inWriter.write("[A\r".getBytes(StandardCharsets.US_ASCII));
                inWriter.flush();
                Thread.sleep(450);

                // 2. Start long-running foreground child, then stop it via Ctrl+C (0x03)
                String longCmd = win ? "ping -n 30 127.0.0.1\r" : "sleep 30\r";
                inWriter.write(longCmd.getBytes(StandardCharsets.US_ASCII));
                inWriter.flush();
                Thread.sleep(600);

                inWriter.write(0x03);
                inWriter.flush();
                Thread.sleep(500);

                // 3. Ctrl+L screen clear + verify shell is responsive after Ctrl+C
                inWriter.write(0x0C);
                inWriter.write("echo AFTER_CTRL_C\r".getBytes(StandardCharsets.US_ASCII));
                inWriter.flush();
                Thread.sleep(500);

                inWriter.write("exit\r".getBytes(StandardCharsets.US_ASCII));
                inWriter.flush();
                shell.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 5000);

                String captured = outBuf.toString(StandardCharsets.UTF_8);
                assertTrue(captured.contains("MJT Box SSH"), "Missing banner: " + captured);
                // HIST_MARKER should appear in command output at least twice (original + Up-arrow replay)
                int first = captured.indexOf("HIST_MARKER");
                int second = first >= 0 ? captured.indexOf("HIST_MARKER", first + 1) : -1;
                assertTrue(second > first, "Up-Arrow history recall failed: " + captured);
                assertTrue(captured.contains("^C"), "Expected Ctrl+C echo: " + captured);
                assertTrue(captured.contains("AFTER_CTRL_C"), "Shell unresponsive after Ctrl+C: " + captured);
                shell.close();
            }
        }
    }

    @Test
    void createsSshProcessSpecWithDefaultTermAndPtyRequestedFlag() throws Exception {
        MjtPaths.init(tempDir.toFile());
        ProotOrchestrator.SshProcessSpec noTermSpec =
                ProotOrchestrator.createSshProcessSpec("host", null, Collections.emptyMap(), false);
        assertFalse(noTermSpec.realPty, "ptyRequested=false must not allocate PTY");
        assertEquals("pipe", noTermSpec.ptyMethod);
        assertEquals("xterm-256color", noTermSpec.processBuilder.environment().get("TERM"));

        ProotOrchestrator.SshProcessSpec sizedSpec =
                ProotOrchestrator.createSshProcessSpec("host", "echo ok",
                        Map.of("TERM", "vt100", "COLUMNS", "132", "LINES", "48"), true);
        assertFalse(sizedSpec.realPty);
        assertEquals("exec", sizedSpec.ptyMethod);
        assertEquals("vt100", sizedSpec.processBuilder.environment().get("TERM"));
        assertEquals("132", sizedSpec.processBuilder.environment().get("COLUMNS"));
        assertEquals("48", sizedSpec.processBuilder.environment().get("LINES"));
    }

    @Test
    void usesMjtBoxAsDefaultSshPromptHostAndSupportsCustomHostname() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));
        boolean win = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");

        // 1. Không cấu hình hostname -> mặc định là 'mjt-box' (không hiển thị ip=127.0.0.1)
        Files.writeString(tempDir.resolve("config/service.conf"),
                "ssh-enable=true\nip=127.0.0.1\nusername=admin\npassword=Pass123\n",
                StandardCharsets.UTF_8);
        ServiceConfig defaultCfg = ServiceConfigManager.load(ServiceType.SSH);
        assertEquals("mjt-box", defaultCfg.resolvePromptHost());

        ProotOrchestrator.SshProcessSpec defaultSpec = ProotOrchestrator.createSshProcessSpec(
                "host", null, Collections.emptyMap(), true,
                defaultCfg.getUsername(), defaultCfg.resolvePromptHost(), "auto");
        if (win) {
            String winPrompt = defaultSpec.processBuilder.environment().get("PROMPT");
            assertNotNull(winPrompt);
            assertTrue(winPrompt.startsWith("admin@mjt-box:$P$G"),
                    "Expected default PROMPT host 'mjt-box', got: " + winPrompt);
        } else {
            String ps1 = defaultSpec.processBuilder.environment().get("PS1");
            assertNotNull(ps1);
            assertTrue(ps1.startsWith("admin@mjt-box:"),
                    "Expected default PS1 host 'mjt-box', got: " + ps1);
        }

        // 2. Có thêm hostname tùy chỉnh trong config/service.config -> dùng hostname đó
        Files.deleteIfExists(tempDir.resolve("config/service.conf"));
        Files.writeString(tempDir.resolve("config/service.config"),
                "ssh-enable=true\nip=127.0.0.1\nhostname=mc.example.com\nusername=admin\npassword=Pass123\n",
                StandardCharsets.UTF_8);
        ServiceConfig namedCfg = ServiceConfigManager.load(ServiceType.SSH);
        assertEquals("mc.example.com", namedCfg.resolvePromptHost());

        ProotOrchestrator.SshProcessSpec spec = ProotOrchestrator.createSshProcessSpec(
                "host", null, Collections.emptyMap(), true,
                namedCfg.getUsername(), namedCfg.resolvePromptHost(), "auto");
        if (win) {
            String winPrompt = spec.processBuilder.environment().get("PROMPT");
            assertNotNull(winPrompt);
            assertTrue(winPrompt.startsWith("admin@mc.example.com:$P$G"),
                    "Unexpected Windows PROMPT: " + winPrompt);
        } else {
            String ps1 = spec.processBuilder.environment().get("PS1");
            assertNotNull(ps1);
            assertTrue(ps1.startsWith("admin@mc.example.com:"),
                    "Unexpected POSIX PS1: " + ps1);
        }
    }

    @Test
    void routesTcpWebPortByServiceNameAndConfiguredPath() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        // Backend 1 (Example_1): serves /home, /about, /about/team
        HttpServer exampleBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        exampleBackend.createContext("/home", ex -> {
            String resp = "HOME_OK:" + ex.getRequestURI();
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        exampleBackend.createContext("/about", ex -> {
            String resp = "ABOUT_OK:" + ex.getRequestURI();
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        exampleBackend.start();

        // Backend 2 (vscode): serves / (plus /login redirect test on /vscode/redir)
        HttpServer vscodeBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vscodeBackend.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            if ("/vscode/redir".equals(p)) {
                ex.getResponseHeaders().add("Location", "/login");
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            if (!"/".equals(p) && !p.startsWith("/assets/")) {
                byte[] nf = "404".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(404, nf.length);
                try (var os = ex.getResponseBody()) { os.write(nf); }
                return;
            }
            String resp = "VSCODE_OK:" + ex.getRequestURI();
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        vscodeBackend.start();

        int examplePort = exampleBackend.getAddress().getPort();
        int vscodePort = vscodeBackend.getAddress().getPort();
        int offlinePort = findFreePort();
        int muxPort = findFreePort();

        try {
            Files.writeString(tempDir.resolve("config/service.conf"),
                    "ssh-enable=false\nsftp-enable=false\nftp-enable=false\n", StandardCharsets.UTF_8);
            Files.writeString(tempDir.resolve("config/network.json"),
                    "{\n"
                            + "  \"enabled\": true,\n"
                            + "  \"bind_address\": \"127.0.0.1\",\n"
                            + "  \"auto_reload\": false,\n"
                            + "  \"smart_multiplexer\": {\n"
                            + "    \"enabled\": true,\n"
                            + "    \"listen_port\": " + muxPort + "\n"
                            + "  },\n"
                            + "  \"ai_assistant\": { \"enabled\": false },\n"
                            + "  \"tcp\": {\n"
                            + "    \"web_port\": {\n"
                            + "      \"web_home\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": true,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + examplePort + ",\n"
                            + "        \"path\": \"/home\"\n"
                            + "      },\n"
                            + "      \"web_about\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": false,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"listen_port\": \"auto\",\n"
                            + "        \"path\": \"/about\"\n"
                            + "      },\n"
                            + "      \"vscode\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": false,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + vscodePort + ",\n"
                            + "        \"path\": \"/vscode\"\n"
                            + "      },\n"
                            + "      \"offline_app\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": false,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + offlinePort + ",\n"
                            + "        \"path\": \"/\"\n"
                            + "      }\n"
                            + "    }\n"
                            + "  },\n"
                            + "  \"udp\": {}\n"
                            + "}\n",
                    StandardCharsets.UTF_8);

            serviceManager = new ServiceManager();
            serviceManager.start();
            networkManager = new VirtualNetworkManager(NetworkConfig.load(), serviceManager);
            networkManager.start();
            int port = networkManager.getActiveMultiplexerPort();

            // 1. /vscode/ -> routes to vscode backend (automatically falls back from /vscode to / when app serves at root)
            String r1 = sendRawHttpGet("127.0.0.1", port, "/vscode/?folder=/workspace");
            assertTrue(r1.contains("VSCODE_OK:/?folder=/workspace"), "Expected vscode response, got: " + r1);

            // 2. /web_home/ -> routes strictly to web_home backend at configured path /home
            String r2 = sendRawHttpGet("127.0.0.1", port, "/web_home/");
            assertTrue(r2.contains("HOME_OK:/home"), "Expected web_home response, got: " + r2);

            // 3. /web_home/home/sub?x=1 -> full <service>/<path> format forwards /home/sub?x=1
            String r3 = sendRawHttpGet("127.0.0.1", port, "/web_home/home/sub?x=1");
            assertTrue(r3.contains("HOME_OK:/home/sub?x=1"), "Expected full path web_home response, got: " + r3);

            // 4. /web_about/ and /web_about/about/team -> resolved via web_main auto port
            String r4a = sendRawHttpGet("127.0.0.1", port, "/web_about/");
            assertTrue(r4a.contains("ABOUT_OK:/about"), "Expected web_about response, got: " + r4a);
            String r4b = sendRawHttpGet("127.0.0.1", port, "/web_about/about/team");
            assertTrue(r4b.contains("ABOUT_OK:/about/team"), "Expected web_about subpath response, got: " + r4b);

            // 5. Location header rewrite on redirect inside named service
            String r5 = sendRawHttpGet("127.0.0.1", port, "/vscode/vscode/redir");
            assertTrue(r5.contains("302") && r5.contains("Location: /vscode/login"),
                    "Expected rewritten Location header, got: " + r5);

            // 6. Offline named service returns 502 instead of leaking to web_home
            String r6 = sendRawHttpGet("127.0.0.1", port, "/offline_app/");
            assertTrue(r6.contains("502 Bad Gateway") && !r6.contains("HOME_OK"),
                    "Expected isolated 502 Bad Gateway, got: " + r6);
        } finally {
            exampleBackend.stop(0);
            vscodeBackend.stop(0);
        }
    }

    @Test
    void routesGroupedTcpWebWithDuplicateKeysWebMainRedirectAndNotFound() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        // Backend 1 (port1 ~ 8081): chỉ phục vụ "/"
        HttpServer webMainBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webMainBackend.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if (!"/".equals(path)) {
                byte[] nf = "404".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(404, nf.length);
                try (var os = ex.getResponseBody()) { os.write(nf); }
                return;
            }
            String resp = "WEB_MAIN_8081:" + ex.getRequestURI();
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        webMainBackend.start();

        // Backend 2 (port2 ~ 8083): phục vụ "/about"
        HttpServer aboutBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        aboutBackend.createContext("/about", ex -> {
            String resp = "SUB_ABOUT_8083:" + ex.getRequestURI();
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        aboutBackend.start();

        // Backend 3 (vscode ~ 3000): phục vụ "/"
        HttpServer vscodeBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vscodeBackend.createContext("/", ex -> {
            String resp = "VSCODE_ROOT:" + ex.getRequestURI();
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        vscodeBackend.start();

        int port8081 = webMainBackend.getAddress().getPort();
        int port8083 = aboutBackend.getAddress().getPort();
        int port3000 = vscodeBackend.getAddress().getPort();
        int muxPort = findFreePort();

        try {
            Files.writeString(tempDir.resolve("config/service.conf"),
                    "ssh-enable=false\nsftp-enable=false\nftp-enable=false\n", StandardCharsets.UTF_8);
            Files.writeString(tempDir.resolve("config/network.json"),
                    "{\n"
                            + "  \"enabled\": true,\n"
                            + "  \"bind_address\": \"127.0.0.1\",\n"
                            + "  \"auto_reload\": false,\n"
                            + "  \"smart_multiplexer\": {\n"
                            + "    \"enabled\": true,\n"
                            + "    \"listen_port\": " + muxPort + "\n"
                            + "  },\n"
                            + "  \"ai_assistant\": { \"enabled\": false },\n"
                            + "  \"tcp\": {\n"
                            + "    \"web_a\": {\n"
                            + "      \"sub_weba\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": true, # ONLY one web is Webmain of this web service\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + port8081 + ",\n"
                            + "        \"path\": \"/\"\n"
                            + "      },\n"
                            + "      \"sub_weba\": {\n"
                            + "        \"enabled\": false,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + port8081 + ",\n"
                            + "        \"path\": \"/about\"\n"
                            + "      },\n"
                            + "      \"sub_weba\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + port8083 + ",\n"
                            + "        \"path\": \"/about\"\n"
                            + "      }\n"
                            + "      \"about\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": false,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"listen_port\": \"auto\", # equal with web_main port\n"
                            + "        \"path\": \"/\"\n"
                            + "      },\n"
                            + "      \"disabled_sub\": {\n"
                            + "        \"enabled\": false,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"listen_port\": \"auto\",\n"
                            + "        \"path\": \"/\"\n"
                            + "      },\n"
                            + "      \"forced_404\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"listen_port\": \"auto\",\n"
                            + "        \"path\": \"/404\"\n"
                            + "      }\n"
                            + "    },\n"
                            + "    \"disabled_group\": {\n"
                            + "      \"enabled\": false,\n"
                            + "      \"index\": {\n"
                            + "        \"enabled\": true,\n"
                            + "        \"web_main\": true,\n"
                            + "        \"type\": \"tcp\",\n"
                            + "        \"ip\": \"127.0.0.1\",\n"
                            + "        \"listen_port\": " + port8081 + ",\n"
                            + "        \"path\": \"/\"\n"
                            + "      }\n"
                            + "    },\n"
                            + "    \"vscode\": {\n"
                            + "      \"enabled\": true,\n"
                            + "      \"web_main\": false,\n"
                            + "      \"type\": \"tcp\",\n"
                            + "      \"ip\": \"127.0.0.1\",\n"
                            + "      \"listen_port\": " + port3000 + ",\n"
                            + "      \"path\": \"/\"\n"
                            + "    },\n"
                            + "    \"disabled_vscode\": {\n"
                            + "      \"enabled\": false,\n"
                            + "      \"web_main\": false,\n"
                            + "      \"type\": \"tcp\",\n"
                            + "      \"ip\": \"127.0.0.1\",\n"
                            + "      \"listen_port\": " + port3000 + ",\n"
                            + "      \"path\": \"/\"\n"
                            + "    }\n"
                            + "  },\n"
                            + "  \"udp\": {}\n"
                            + "}\n",
                    StandardCharsets.UTF_8);

            serviceManager = new ServiceManager();
            serviceManager.start();
            networkManager = new VirtualNetworkManager(NetworkConfig.load(), serviceManager);
            networkManager.start();
            int port = networkManager.getActiveMultiplexerPort();

            // 1. /web_a/ -> 302 redirect sang /web_a/sub_weba (web_main=true)
            String rGroupRoot = sendRawHttpGet("127.0.0.1", port, "/web_a/");
            assertTrue(rGroupRoot.contains("302") && rGroupRoot.contains("Location: /web_a/sub_weba"),
                    "Expected 302 redirect to /web_a/sub_weba, got: " + rGroupRoot);

            // 2. /web_a/sub_weba -> phục vụ trang web_main (port 8081 path /)
            String rSubMain = sendRawHttpGet("127.0.0.1", port, "/web_a/sub_weba");
            assertTrue(rSubMain.contains("WEB_MAIN_8081:/"),
                    "Expected WEB_MAIN_8081:/, got: " + rSubMain);

            // 3. /web_a/sub_weba/about -> bỏ qua bản ghi enabled=false (8081) và chọn bản ghi trùng tên (8083) path=/about
            String rSubAbout = sendRawHttpGet("127.0.0.1", port, "/web_a/sub_weba/about");
            assertTrue(rSubAbout.contains("SUB_ABOUT_8083:/about"),
                    "Expected SUB_ABOUT_8083:/about, got: " + rSubAbout);

            // 4. /web_a/about -> kế thừa cổng 8081 của web_main nhờ listen_port="auto"
            String rAutoAbout = sendRawHttpGet("127.0.0.1", port, "/web_a/about");
            assertTrue(rAutoAbout.contains("WEB_MAIN_8081:/"),
                    "Expected auto port inherited from web_main, got: " + rAutoAbout);

            // 5. /vscode/ -> định tuyến trực tiếp vào khối phẳng "vscode" trong "tcp"
            String rVscode = sendRawHttpGet("127.0.0.1", port, "/vscode/?folder=/workspace");
            assertTrue(rVscode.contains("VSCODE_ROOT:/?folder=/workspace"),
                    "Expected VSCODE_ROOT:/?folder=/workspace, got: " + rVscode);

            // 6. Các trường hợp bắt buộc trả về 404 Not Found: /, /404, sub_web disabled, path=/404, group disabled, leaf disabled
            String rRoot = sendRawHttpGet("127.0.0.1", port, "/");
            assertTrue(rRoot.contains("404 Not Found"), "Root / must return 404, got: " + rRoot);

            String r404 = sendRawHttpGet("127.0.0.1", port, "/404");
            assertTrue(r404.contains("404 Not Found"), "/404 must return 404, got: " + r404);

            String rDisabledSub = sendRawHttpGet("127.0.0.1", port, "/web_a/disabled_sub");
            assertTrue(rDisabledSub.contains("404 Not Found"), "Disabled sub_web must return 404, got: " + rDisabledSub);

            String rForced404 = sendRawHttpGet("127.0.0.1", port, "/web_a/forced_404");
            assertTrue(rForced404.contains("404 Not Found"), "path=/404 must return 404, got: " + rForced404);

            String rDisabledGroup = sendRawHttpGet("127.0.0.1", port, "/disabled_group/");
            assertTrue(rDisabledGroup.contains("404 Not Found"), "Disabled group must return 404, got: " + rDisabledGroup);

            String rDisabledGroupChild = sendRawHttpGet("127.0.0.1", port, "/disabled_group/index");
            assertTrue(rDisabledGroupChild.contains("404 Not Found"), "Disabled group sub-route must return 404, got: " + rDisabledGroupChild);

            String rDisabledLeaf = sendRawHttpGet("127.0.0.1", port, "/disabled_vscode/");
            assertTrue(rDisabledLeaf.contains("404 Not Found"), "Disabled leaf service must return 404, got: " + rDisabledLeaf);
        } finally {
            webMainBackend.stop(0);
            aboutBackend.stop(0);
            vscodeBackend.stop(0);
        }
    }

    private static String sendRawHttpGet(String host, int port, String uri) throws IOException {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(host, port), 4000);
            sock.setSoTimeout(4000);
            String req = "GET " + uri + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\nConnection: close\r\n\r\n";
            sock.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            return new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void verifyFtpLoginAndList(int port, String user, String pass, String expectedFile) throws IOException {
        try (Socket ftpControl = new Socket()) {
            ftpControl.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            ftpControl.setSoTimeout(5000);

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(ftpControl.getInputStream(), StandardCharsets.US_ASCII));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(ftpControl.getOutputStream(), StandardCharsets.US_ASCII));

            String greeting = reader.readLine();
            assertNotNull(greeting);
            assertTrue(greeting.startsWith("220"), "Expected 220 FTP greeting, got: " + greeting);

            writer.write("USER " + user + "\r\n");
            writer.flush();
            assertTrue(reader.readLine().startsWith("331"));

            writer.write("PASS " + pass + "\r\n");
            writer.flush();
            assertTrue(reader.readLine().startsWith("230"));

            writer.write("PASV\r\n");
            writer.flush();
            int pasvPort = parsePasvPort(reader.readLine());

            try (Socket dataSocket = new Socket("127.0.0.1", pasvPort)) {
                dataSocket.setSoTimeout(5000);
                writer.write("MLSD\r\n");
                writer.flush();
                String openData = reader.readLine();
                assertTrue(openData.startsWith("150") || openData.startsWith("125"));

                String listing = new String(dataSocket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(listing.contains(expectedFile));

                assertTrue(reader.readLine().startsWith("226"));
            }

            writer.write("QUIT\r\n");
            writer.flush();
        }
    }

    @Test
    void bilingualTranslationBundlesHaveMatchingKeysAndRuntimeOverrides() throws Exception {
        Properties enProps = new Properties();
        Properties viProps = new Properties();
        try (InputStream enIn = I18n.class.getResourceAsStream("/lang/en.properties");
             InputStream viIn = I18n.class.getResourceAsStream("/lang/vi.properties")) {
            assertNotNull(enIn, "Bundled /lang/en.properties must exist");
            assertNotNull(viIn, "Bundled /lang/vi.properties must exist");
            enProps.load(new InputStreamReader(enIn, StandardCharsets.UTF_8));
            viProps.load(new InputStreamReader(viIn, StandardCharsets.UTF_8));
        }

        assertFalse(enProps.isEmpty(), "en.properties must not be empty");
        assertEquals(enProps.stringPropertyNames(), viProps.stringPropertyNames(),
                "en.properties and vi.properties must define identical translation keys");

        Pattern placeholderPat = Pattern.compile("\\{\\d+\\}");
        for (String key : enProps.stringPropertyNames()) {
            Set<String> enPh = new HashSet<>();
            Matcher mEn = placeholderPat.matcher(enProps.getProperty(key, ""));
            while (mEn.find()) enPh.add(mEn.group());

            Set<String> viPh = new HashSet<>();
            Matcher mVi = placeholderPat.matcher(viProps.getProperty(key, ""));
            while (mVi.find()) viPh.add(mVi.group());

            assertEquals(enPh, viPh, "Placeholder mismatch for translation key: " + key);
        }

        String previousLocale = I18n.getCurrentLocale();
        try {
            MjtPaths.init(tempDir.toFile());
            I18n.ensureLangFiles();

            Path langDir = tempDir.resolve("config").resolve("lang");
            Path extEn = langDir.resolve("en.properties");
            Path extVi = langDir.resolve("vi.properties");
            assertTrue(Files.isDirectory(langDir), "config/lang directory must be created");
            assertTrue(Files.isRegularFile(extEn), "config/lang/en.properties must be exported");
            assertTrue(Files.isRegularFile(extVi), "config/lang/vi.properties must be exported");

            String updatedEn = Files.readString(extEn, StandardCharsets.UTF_8)
                    + "\napp.summary.section=CUSTOM EN OVERVIEW\n";
            Files.writeString(extEn, updatedEn, StandardCharsets.UTF_8);

            I18n.setLocale("en");
            assertEquals("CUSTOM EN OVERVIEW", I18n.t("app.summary.section"));

            I18n.setLocale("vi");
            assertNotEquals("CUSTOM EN OVERVIEW", I18n.t("app.summary.section"));
        } finally {
            I18n.setLocale(previousLocale);
        }
    }

    @Test
    void startupLanguageSelectorAndRuntimeSwitchingWorkEndToEnd() throws Exception {
        String previousLocale = I18n.getCurrentLocale();
        try {
            MjtPaths.init(tempDir.toFile());
            I18n.ensureLangFiles();

            ByteArrayOutputStream out1 = new ByteArrayOutputStream();
            String selectedEn = ConsoleMenu.selectLanguage(
                    new ByteArrayInputStream("abc\n1\n".getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(out1, true, StandardCharsets.UTF_8));
            assertEquals("en", selectedEn);
            String promptText = out1.toString(StandardCharsets.UTF_8);
            assertTrue(promptText.contains("Please select a language"));
            assertTrue(promptText.contains("Vui lòng chọn ngôn ngữ"));
            assertTrue(promptText.contains("1. English"));
            assertTrue(promptText.contains("2. Tiếng Việt"));

            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            String selectedVi = ConsoleMenu.selectLanguage(
                    new ByteArrayInputStream("2\n".getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(out2, true, StandardCharsets.UTF_8));
            assertEquals("vi", selectedVi);

            I18n.setLocale("en");
            assertEquals("SYSTEM READY OVERVIEW", I18n.t("app.summary.section"));
            assertEquals("Unknown (Fallback)", ProtocolType.UNKNOWN.getDescription());

            I18n.setLocale("vi");
            assertEquals("TỔNG QUAN HỆ THỐNG SẴN SÀNG", I18n.t("app.summary.section"));
            assertEquals("Không xác định (Fallback)", ProtocolType.UNKNOWN.getDescription());

            ConfigManager.loadConfig();
            String confText = Files.readString(tempDir.resolve("mjt.conf"), StandardCharsets.UTF_8);
            assertTrue(confText.contains("language=ask"));

            ConfigManager.updateLanguageSetting("en");
            String updatedConf = Files.readString(tempDir.resolve("mjt.conf"), StandardCharsets.UTF_8);
            assertTrue(updatedConf.contains("language=en"));
            assertEquals("en", ConfigManager.get("language", ""));
        } finally {
            I18n.setLocale(previousLocale);
        }
    }

    @Test
    void supportsLocalTcpPortForwardingOverSshThroughSmartMultiplexer() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        int sshPort = findFreePort();
        int muxPort = findFreePort();

        try (ServerSocket echoServer = new ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))) {
            int backendPort = echoServer.getLocalPort();
            Thread echoThread = new Thread(() -> {
                try {
                    while (!echoServer.isClosed()) {
                        try (Socket conn = echoServer.accept();
                             BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                             BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(conn.getOutputStream(), StandardCharsets.UTF_8))) {
                            String line = br.readLine();
                            if (line != null) {
                                bw.write("VNC_PONG:" + line + "\n");
                                bw.flush();
                            }
                        } catch (IOException ignored) {
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "Test-Echo-Backend");
            echoThread.setDaemon(true);
            echoThread.start();

            Files.writeString(tempDir.resolve("config/service.conf"),
                    "ssh-enable=true\n"
                            + "sftp-enable=false\n"
                            + "ftp-enable=false\n"
                            + "smart-multiplexer-route=true\n"
                            + "ip=127.0.0.1\n"
                            + "username=mjt\npassword=SecretFwd123\n"
                            + "ssh-port=" + sshPort + "\nssh-shell-mode=host\n",
                    StandardCharsets.UTF_8);

            Files.writeString(tempDir.resolve("config/network.json"),
                    "{\n"
                            + "  \"enabled\": true,\n"
                            + "  \"bind_address\": \"127.0.0.1\",\n"
                            + "  \"auto_reload\": false,\n"
                            + "  \"smart_multiplexer\": { \"enabled\": true, \"listen_port\": " + muxPort + " },\n"
                            + "  \"ai_assistant\": { \"enabled\": false },\n"
                            + "  \"tcp\": {},\n"
                            + "  \"udp\": {}\n"
                            + "}\n",
                    StandardCharsets.UTF_8);

            serviceManager = new ServiceManager();
            serviceManager.start();
            networkManager = new VirtualNetworkManager(NetworkConfig.load(), serviceManager);
            networkManager.start();

            assertTrue(Files.isRegularFile(tempDir.resolve("config/service/sshd.conf")));

            try (SshClient client = SshClient.setUpDefaultClient()) {
                client.start();
                try (ClientSession sess = client.connect("mjt", "127.0.0.1", networkManager.getActiveMultiplexerPort())
                        .verify(5, TimeUnit.SECONDS).getSession()) {
                    sess.addPasswordIdentity("SecretFwd123");
                    sess.auth().verify(5, TimeUnit.SECONDS);

                    SshdSocketAddress localBound = sess.startLocalPortForwarding(
                            new SshdSocketAddress("127.0.0.1", 0),
                            new SshdSocketAddress("127.0.0.1", backendPort));
                    assertTrue(localBound.getPort() > 0);

                    try (Socket fwdSock = new Socket("127.0.0.1", localBound.getPort())) {
                        fwdSock.setSoTimeout(4000);
                        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(fwdSock.getOutputStream(), StandardCharsets.UTF_8));
                        BufferedReader br = new BufferedReader(new InputStreamReader(fwdSock.getInputStream(), StandardCharsets.UTF_8));
                        bw.write("PING_5901\n");
                        bw.flush();
                        assertEquals("VNC_PONG:PING_5901", br.readLine());
                    } finally {
                        sess.stopLocalPortForwarding(localBound);
                    }
                }
            }
        }
    }

    @Test
    void enforcesSshdConfForwardingPermitOpenAndTtyPoliciesWithHotReload() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config/service"));

        int sshPort = findFreePort();

        try (ServerSocket allowedServer = new ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"));
             ServerSocket blockedServer = new ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))) {
            int allowedPort = allowedServer.getLocalPort();
            int blockedPort = blockedServer.getLocalPort();

            Thread allowedThread = new Thread(() -> {
                try {
                    while (!allowedServer.isClosed()) {
                        try (Socket conn = allowedServer.accept();
                             BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                             BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(conn.getOutputStream(), StandardCharsets.UTF_8))) {
                            String line = br.readLine();
                            if (line != null) {
                                bw.write("ALLOWED:" + line + "\n");
                                bw.flush();
                            }
                        } catch (IOException ignored) {
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "Test-Allowed-Backend");
            allowedThread.setDaemon(true);
            allowedThread.start();

            Files.writeString(tempDir.resolve("config/service.conf"),
                    "ssh-enable=true\n"
                            + "sftp-enable=false\n"
                            + "ftp-enable=false\n"
                            + "smart-multiplexer-route=false\n"
                            + "ip=127.0.0.1\n"
                            + "username=mjt\npassword=PolicyPass123\n"
                            + "ssh-port=" + sshPort + "\nssh-shell-mode=host\n",
                    StandardCharsets.UTF_8);

            Path sshdConf = tempDir.resolve("config/service/sshd.conf");
            Files.writeString(sshdConf,
                    "AllowTcpForwarding=local\n"
                            + "PermitOpen=127.0.0.1:" + allowedPort + "\n"
                            + "PermitTTY=no\n"
                            + "PermitExec=yes\n",
                    StandardCharsets.UTF_8);

            serviceManager = new ServiceManager();
            serviceManager.start();

            try (SshClient client = SshClient.setUpDefaultClient()) {
                client.start();
                try (ClientSession sess = client.connect("mjt", "127.0.0.1", sshPort)
                        .verify(5, TimeUnit.SECONDS).getSession()) {
                    sess.addPasswordIdentity("PolicyPass123");
                    sess.auth().verify(5, TimeUnit.SECONDS);

                    SshdSocketAddress allowedBound = sess.startLocalPortForwarding(
                            new SshdSocketAddress("127.0.0.1", 0),
                            new SshdSocketAddress("127.0.0.1", allowedPort));
                    try (Socket fwdSock = new Socket("127.0.0.1", allowedBound.getPort())) {
                        fwdSock.setSoTimeout(4000);
                        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(fwdSock.getOutputStream(), StandardCharsets.UTF_8));
                        BufferedReader br = new BufferedReader(new InputStreamReader(fwdSock.getInputStream(), StandardCharsets.UTF_8));
                        bw.write("OK\n");
                        bw.flush();
                        assertEquals("ALLOWED:OK", br.readLine());
                    } finally {
                        sess.stopLocalPortForwarding(allowedBound);
                    }

                    SshdSocketAddress blockedBound = sess.startLocalPortForwarding(
                            new SshdSocketAddress("127.0.0.1", 0),
                            new SshdSocketAddress("127.0.0.1", blockedPort));
                    try (Socket blockedSock = new Socket("127.0.0.1", blockedBound.getPort())) {
                        blockedSock.setSoTimeout(2000);
                        blockedSock.getOutputStream().write("NOPE\n".getBytes(StandardCharsets.UTF_8));
                        blockedSock.getOutputStream().flush();
                        int nextByte = -1;
                        try {
                            nextByte = blockedSock.getInputStream().read();
                        } catch (IOException expected) {
                            nextByte = -1;
                        }
                        assertEquals(-1, nextByte, "Disallowed PermitOpen target must fail / EOF");
                    } finally {
                        sess.stopLocalPortForwarding(blockedBound);
                    }

                    try (ChannelShell shell = sess.createShellChannel()) {
                        ByteArrayOutputStream shellOut = new ByteArrayOutputStream();
                        shell.setOut(shellOut);
                        shell.setErr(shellOut);
                        shell.open().verify(5, TimeUnit.SECONDS);
                        shell.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 3000);
                        String shellMsg = shellOut.toString(StandardCharsets.UTF_8);
                        assertTrue(shellMsg.contains("PermitTTY=no"),
                                "Expected PermitTTY=no rejection message, got: " + shellMsg);
                    }
                }
            }

            Thread.sleep(50);
            Files.writeString(sshdConf,
                    "AllowTcpForwarding=no\nPermitOpen=any\nPermitTTY=yes\n",
                    StandardCharsets.UTF_8);
            assertTrue(serviceManager.reloadIfChanged(),
                    "Editing config/service/sshd.conf must trigger ServiceManager hot-reload");
        }
    }

    @Test
    void managesAccountConfServiceSwitchesMultiUserPermissionsAndHotReload() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config/service"));
        Path subRoot = tempDir.resolve("subroot");
        Files.createDirectories(subRoot);
        Files.writeString(tempDir.resolve("root_only.txt"), "top-secret", StandardCharsets.UTF_8);
        Files.writeString(subRoot.resolve("hello.txt"), "hello-subroot", StandardCharsets.UTF_8);

        int sshPort = findFreePort();
        int ftpPort = findFreePort();
        int passiveLow = findFreePort();
        int passiveHigh = passiveLow + 8;

        Files.writeString(tempDir.resolve("config/service.conf"),
                "smart-multiplexer-route=false\n"
                        + "ip=127.0.0.1\n"
                        + "ssh-port=" + sshPort + "\nssh-shell-mode=host\n"
                        + "sftp-port=auto\n"
                        + "ftp-port=" + ftpPort + "\nftp-passive-ports=" + passiveLow + "-" + passiveHigh + "\n",
                StandardCharsets.UTF_8);

        Path accountConf = tempDir.resolve("config/service/account.conf");
        Files.writeString(accountConf,
                "ssh=true\n"
                        + "sftp=true\n"
                        + "ftp=true\n"
                        + "username=mjt\n"
                        + "password=MainSecret12\n"
                        + "allow-ssh=true\nallow-sftp=true\nallow-ftp=true\n"
                        + "read-only=false\nroot-dir=auto\n"
                        + "user.root.password=RootSecret99\n"
                        + "user.root.ssh=true\n"
                        + "user.root.sftp=true\n"
                        + "user.root.ftp=true\n"
                        + "user.root.read-only=false\n"
                        + "user.root.root-dir=subroot\n"
                        + "user.sftp_only.password=OnlySftp11\n"
                        + "user.sftp_only.ssh=false\n"
                        + "user.sftp_only.sftp=true\n"
                        + "user.sftp_only.ftp=false\n"
                        + "user.sftp_only.read-only=true\n"
                        + "user.sftp_only.root-dir=auto\n",
                StandardCharsets.UTF_8);

        serviceManager = new ServiceManager();
        serviceManager.start();

        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.start();

            // 1. Extra user 'root' can log in via SSH and sees custom 'subroot' in SFTP
            try (ClientSession rootSess = client.connect("root", "127.0.0.1", sshPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                rootSess.addPasswordIdentity("RootSecret99");
                rootSess.auth().verify(5, TimeUnit.SECONDS);

                try (SftpClient rootSftp = SftpClientFactory.instance().createSftpClient(rootSess)) {
                    try (var in = rootSftp.read("hello.txt")) {
                        assertEquals("hello-subroot", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                    try (var out = rootSftp.write("created_by_root.txt")) {
                        out.write("ok".getBytes(StandardCharsets.UTF_8));
                    }
                    assertTrue(Files.isRegularFile(subRoot.resolve("created_by_root.txt")));
                }
            }

            // 2. 'sftp_only' user can read over SFTP, cannot write (read-only), and cannot open SSH shell
            try (ClientSession sftpOnlySess = client.connect("sftp_only", "127.0.0.1", sshPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                sftpOnlySess.addPasswordIdentity("OnlySftp11");
                sftpOnlySess.auth().verify(5, TimeUnit.SECONDS);

                try (SftpClient roSftp = SftpClientFactory.instance().createSftpClient(sftpOnlySess)) {
                    try (var in = roSftp.read("root_only.txt")) {
                        assertEquals("top-secret", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                    assertThrows(IOException.class, () -> {
                        try (var out = roSftp.write("blocked_ro.txt")) {
                            out.write("nope".getBytes(StandardCharsets.UTF_8));
                        }
                    });
                }

                try (ChannelShell deniedShell = sftpOnlySess.createShellChannel()) {
                    ByteArrayOutputStream shellOut = new ByteArrayOutputStream();
                    deniedShell.setOut(shellOut);
                    deniedShell.setErr(shellOut);
                    deniedShell.open().verify(5, TimeUnit.SECONDS);
                    deniedShell.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 3000);
                    String text = shellOut.toString(StandardCharsets.UTF_8);
                    assertTrue(text.contains("account.conf"), "Expected SSH denial referencing account.conf, got: " + text);
                }
            }
        }

        // 3. FTP allows 'root' inside subroot and rejects 'sftp_only'
        verifyFtpLoginAndList(ftpPort, "root", "RootSecret99", "hello.txt");

        // 4. Editing account.conf toggles & hot-reloading updates ServiceManager
        Thread.sleep(50);
        Files.writeString(accountConf,
                "ssh=false\nsftp=true\nftp=false\nusername=mjt\npassword=MainSecret12\n",
                StandardCharsets.UTF_8);
        assertTrue(serviceManager.reloadIfChanged(), "Editing account.conf must trigger hot-reload");
        assertFalse(ServiceConfigManager.load(ServiceType.SSH).isEnabled());
        assertTrue(ServiceConfigManager.load(ServiceType.SFTP).isEnabled());
        assertFalse(ServiceConfigManager.load(ServiceType.FTP).isEnabled());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static int parsePasvPort(String pasvLine) {
        Matcher m = Pattern.compile("\\((\\d+,\\d+,\\d+,\\d+),(\\d+),(\\d+)\\)").matcher(pasvLine);
        assertTrue(m.find(), "Cannot parse PASV response: " + pasvLine);
        int p1 = Integer.parseInt(m.group(2));
        int p2 = Integer.parseInt(m.group(3));
        return (p1 << 8) | p2;
    }
}
