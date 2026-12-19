package com.mjt.box.service;

import com.mjt.box.cli.MjtCliEngine;
import com.mjt.box.cli.MjtCliEngine.CliResult;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MinecraftPlayerAccessManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.config.ProotConfigManager.ProotConfig;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.engine.RootlessRuntimeEngine;
import com.mjt.box.engine.RootlessRuntimeEngine.ExecutionBackend;
import com.mjt.box.engine.RootlessRuntimeEngine.PreloadSessionSpec;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.ServiceEndpoint;
import com.mjt.box.network.SimpleJsonParser;
import com.mjt.box.network.VirtualNetworkManager;
import com.mjt.box.network.multiplexer.ProtocolType;
import com.mjt.box.paper.PaperPortBridge;
import com.mjt.box.paper.PaperPortBridge.SniffAction;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.provision.ProotReleaseResolver;
import com.mjt.box.provision.ProotReleaseResolver.ProotReleaseInfo;
import com.mjt.box.registry.DistroManager;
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
import org.junit.jupiter.api.*;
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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.engine.Assertions.*;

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
                MjtPaths.setPluginMode(false);
                MjtPaths.init(new File("."));
        }

        @Test
        void initializesConfigDirectoryWithNetworkJsonAndServiceDir() throws Exception {
                MjtPaths.init(tempDir.toFile());

                ServiceConfigManager.ensureConfigLayout();
                NetworkConfig.ensureConfigFile();

                Path configDir = tempDir.resolve("config");
                Path netConfigFile = configDir.resolve("network.json");

                assertTrue(Files.isDirectory(configDir));
                assertTrue(Files.isRegularFile(netConfigFile));
                assertFalse(Files.exists(configDir.resolve("service.conf")),
                                "Obsolete config/service.conf must not be created");
                assertFalse(Files.exists(configDir.resolve("server.conf")),
                                "Obsolete config/server.conf must not exist");
                assertTrue(Files.isDirectory(configDir.resolve("service")),
                                "Should initialize config/service/ daemon config directory");
                Path sshdFile = configDir.resolve("service/sshd.conf");
                Path sftpFile = configDir.resolve("service/sftp.conf");
                Path ftpFile = configDir.resolve("service/ftp.conf");
                Path accountFile = configDir.resolve("service/account.conf");
                assertTrue(Files.isRegularFile(accountFile), "config/service/account.conf must exist");
                assertTrue(Files.isRegularFile(sshdFile), "config/service/sshd.conf must exist");
                assertTrue(Files.isRegularFile(sftpFile), "config/service/sftp.conf must exist");
                assertTrue(Files.isRegularFile(ftpFile), "config/service/ftp.conf must exist");
                String sshdText = Files.readString(sshdFile, StandardCharsets.UTF_8);
                assertTrue(sshdText.contains("Ip=127.0.0.1"));
                assertTrue(sshdText.contains("Port=auto"));
                assertTrue(sshdText.contains("SmartMultiplexerRoute=true"));
                assertTrue(sshdText.contains("AllowTcpForwarding=all"));
                String sftpText = Files.readString(sftpFile, StandardCharsets.UTF_8);
                assertTrue(sftpText.contains("Ip=127.0.0.1"));
                assertTrue(sftpText.contains("Port=auto"));
                String ftpText = Files.readString(ftpFile, StandardCharsets.UTF_8);
                assertTrue(ftpText.contains("Ip=127.0.0.1"));
                assertTrue(ftpText.contains("PassivePorts=auto"));

                String netJson = Files.readString(netConfigFile, StandardCharsets.UTF_8);
                Map<String, Object> parsedNet = SimpleJsonParser.parseObject(netJson);
                assertFalse(parsedNet.containsKey("service"), "network.json must not contain 'service'");

                String accountText = Files.readString(accountFile, StandardCharsets.UTF_8);
                assertTrue(accountText.contains("ssh=true"));
                assertTrue(accountText.contains("sftp=true"));
                assertTrue(accountText.contains("ftp=false"));
                assertTrue(accountText.contains("username=mjt"));
                assertTrue(accountText.contains("password="));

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
                assertFalse(SimpleJsonParser.parseObject(Files.readString(migratedNet, StandardCharsets.UTF_8))
                                .containsKey("service"));

                Map<ServiceType, ServiceConfig> migratedSvc = ServiceConfigManager.loadAll();
                assertFalse(Files.exists(tempDir.resolve("config/service.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/account.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/sshd.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/sftp.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/ftp.conf")));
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

                // Migrate legacy .mjt-profile -> .mjt-box/profile, rootfs -> .mjt-box/roots/,
                // proot -> .mjt-box/proot/bin/proot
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
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/account.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/sshd.conf")));
                assertFalse(Files.exists(tempDir.resolve("config/service.conf")),
                                "Obsolete config/service.conf must not remain after migration");
                assertFalse(Files.exists(tempDir.resolve("config/server.conf")),
                                "Obsolete config/server.conf must be deleted after migration");
                assertFalse(Files.exists(tempDir.resolve("config/server.conf.bak")),
                                "No leftover server.conf.bak should remain in config/");

                // Verify leftover server.conf and service.conf are migrated & deleted even when
                // config/service/ already exists
                Files.writeString(tempDir.resolve("config/server.conf"), "stale=1\n", StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service.conf"), "stale=1\nssh-port=2244\n",
                                StandardCharsets.UTF_8);
                ServiceConfigManager.ensureConfigLayout();
                assertFalse(Files.exists(tempDir.resolve("config/server.conf")),
                                "ensureConfigLayout must purge leftover config/server.conf");
                assertFalse(Files.exists(tempDir.resolve("config/service.conf")),
                                "ensureConfigLayout must purge leftover config/service.conf");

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
                Files.createDirectories(tempDir.resolve("config/service"));

                int sshPort = findFreePort();
                int ftpPort = findFreePort();
                int muxPort = findFreePort();
                int passiveLow = findFreePort();
                int passiveHigh = passiveLow + 10;

                Files.writeString(tempDir.resolve("config/service/account.conf"),
                                "ssh=true\nsftp=true\nftp=true\nusername=mjt\npassword=SecretUnified123\n"
                                                + "root-dir=auto\nread-only=false\nshell-mode=host\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                "Ip=127.0.0.1\nPort=" + sshPort
                                                + "\nSmartMultiplexerRoute=true\nMaxSessions=0\nShellMode=host\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sftp.conf"),
                                "Ip=127.0.0.1\nPort=auto\nSmartMultiplexerRoute=true\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/ftp.conf"),
                                "Ip=127.0.0.1\nPort=" + ftpPort + "\nSmartMultiplexerRoute=true\nPassivePorts="
                                                + passiveLow + "-" + passiveHigh + "\n",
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

                        // 2. Concurrent SFTP upload + second SFTP session reading it simultaneously
                        // (same unified credentials)
                        try (ClientSession sftpSess1 = client.connect("mjt", "127.0.0.1", activeMuxPort)
                                        .verify(5, TimeUnit.SECONDS).getSession();
                                        ClientSession sftpSess2 = client.connect("mjt", "127.0.0.1", activeMuxPort)
                                                        .verify(5, TimeUnit.SECONDS).getSession()) {
                                sftpSess1.addPasswordIdentity("SecretUnified123");
                                sftpSess1.auth().verify(5, TimeUnit.SECONDS);
                                sftpSess2.addPasswordIdentity("SecretUnified123");
                                sftpSess2.auth().verify(5, TimeUnit.SECONDS);

                                try (SftpClient sftp1 = SftpClientFactory.instance().createSftpClient(sftpSess1);
                                                SftpClient sftp2 = SftpClientFactory.instance()
                                                                .createSftpClient(sftpSess2)) {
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

                // 3. Sequential FTP sessions (MLSD & PASV like FileZilla) through
                // SmartMultiplexer with same unified credentials
                for (int i = 0; i < 2; i++) {
                        verifyFtpLoginAndList(activeMuxPort, "mjt", "SecretUnified123", "sftp-upload.txt");
                }
        }

        @Test
        void respectsSmartPlexRouteFalseAndReadOnlySftp() throws Exception {
                MjtPaths.init(tempDir.toFile());
                Files.createDirectories(tempDir.resolve("config/service"));

                int sshPort = findFreePort();
                int sftpPort = findFreePort();
                int ftpPort = findFreePort();

                Files.writeString(tempDir.resolve("config/service/account.conf"),
                                "ssh=true\nsftp=true\nftp=true\nusername=mjt\npassword=DirectUnifiedPass\nshell-mode=host\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                "Ip=127.0.0.1\nPort=" + sshPort + "\nSmartMultiplexerRoute=false\nShellMode=host\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sftp.conf"),
                                "Ip=127.0.0.1\nPort=" + sftpPort + "\nSmartMultiplexerRoute=false\nReadOnly=true\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/ftp.conf"),
                                "Ip=127.0.0.1\nPort=" + ftpPort + "\nSmartMultiplexerRoute=false\n",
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
                                                assertEquals("read-only-check",
                                                                new String(in.readAllBytes(), StandardCharsets.UTF_8));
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
                Files.createDirectories(tempDir.resolve("config/service"));

                int sshPort = findFreePort();
                Files.writeString(tempDir.resolve("config/service/account.conf"),
                                "ssh=true\nsftp=false\nftp=false\nusername=mjt\npassword=PtyPass123\nshell-mode=host\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                "Ip=127.0.0.1\nPort=" + sshPort + "\nSmartMultiplexerRoute=false\nShellMode=host\n",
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
                                // HIST_MARKER should appear in command output at least twice (original +
                                // Up-arrow replay)
                                int first = captured.indexOf("HIST_MARKER");
                                int second = first >= 0 ? captured.indexOf("HIST_MARKER", first + 1) : -1;
                                assertTrue(second > first, "Up-Arrow history recall failed: " + captured);
                                assertTrue(captured.contains("^C"), "Expected Ctrl+C echo: " + captured);
                                assertTrue(captured.contains("AFTER_CTRL_C"),
                                                "Shell unresponsive after Ctrl+C: " + captured);
                                shell.close();
                        }
                }
        }

        @Test
        void createsSshProcessSpecWithDefaultTermAndPtyRequestedFlag() throws Exception {
                MjtPaths.init(tempDir.toFile());
                ProotOrchestrator.SshProcessSpec noTermSpec = ProotOrchestrator.createSshProcessSpec("host", null,
                                Collections.emptyMap(), false);
                assertFalse(noTermSpec.realPty, "ptyRequested=false must not allocate PTY");
                assertEquals("pipe", noTermSpec.ptyMethod);
                assertEquals("xterm-256color", noTermSpec.processBuilder.environment().get("TERM"));

                ProotOrchestrator.SshProcessSpec sizedSpec = ProotOrchestrator.createSshProcessSpec("host", "echo ok",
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
                Files.createDirectories(tempDir.resolve("config/service"));
                boolean win = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");

                // 1. Không cấu hình Hostname trong config/service/sshd.conf -> mặc định là
                // 'mjt-box'
                Files.writeString(tempDir.resolve("config/service/account.conf"),
                                "ssh=true\nusername=admin\npassword=Pass123\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                "Ip=127.0.0.1\nHostname=\n",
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

                // 2. Có thêm Hostname tùy chỉnh trong config/service/sshd.conf -> dùng hostname
                // đó
                Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                "Ip=127.0.0.1\nHostname=mc.example.com\n",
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
                        try (var os = ex.getResponseBody()) {
                                os.write(b);
                        }
                });
                exampleBackend.createContext("/about", ex -> {
                        String resp = "ABOUT_OK:" + ex.getRequestURI();
                        byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, b.length);
                        try (var os = ex.getResponseBody()) {
                                os.write(b);
                        }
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
                                try (var os = ex.getResponseBody()) {
                                        os.write(nf);
                                }
                                return;
                        }
                        String resp = "VSCODE_OK:" + ex.getRequestURI();
                        byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, b.length);
                        try (var os = ex.getResponseBody()) {
                                os.write(b);
                        }
                });
                vscodeBackend.start();

                int examplePort = exampleBackend.getAddress().getPort();
                int vscodePort = vscodeBackend.getAddress().getPort();
                int offlinePort = findFreePort();
                int muxPort = findFreePort();

                try {
                        Files.createDirectories(tempDir.resolve("config/service"));
                        Files.writeString(tempDir.resolve("config/service/account.conf"),
                                        "ssh=false\nsftp=false\nftp=false\nusername=mjt\npassword=UnusedPass1\n",
                                        StandardCharsets.UTF_8);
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

                        // 1. /vscode/ -> routes to vscode backend (automatically falls back from
                        // /vscode to / when app serves at root)
                        String r1 = sendRawHttpGet("127.0.0.1", port, "/vscode/?folder=/workspace");
                        assertTrue(r1.contains("VSCODE_OK:/?folder=/workspace"),
                                        "Expected vscode response, got: " + r1);

                        // 2. /web_home/ -> routes strictly to web_home backend at configured path /home
                        String r2 = sendRawHttpGet("127.0.0.1", port, "/web_home/");
                        assertTrue(r2.contains("HOME_OK:/home"), "Expected web_home response, got: " + r2);

                        // 3. /web_home/home/sub?x=1 -> full <service>/<path> format forwards
                        // /home/sub?x=1
                        String r3 = sendRawHttpGet("127.0.0.1", port, "/web_home/home/sub?x=1");
                        assertTrue(r3.contains("HOME_OK:/home/sub?x=1"),
                                        "Expected full path web_home response, got: " + r3);

                        // 4. /web_about/ and /web_about/about/team -> resolved via web_main auto port
                        String r4a = sendRawHttpGet("127.0.0.1", port, "/web_about/");
                        assertTrue(r4a.contains("ABOUT_OK:/about"), "Expected web_about response, got: " + r4a);
                        String r4b = sendRawHttpGet("127.0.0.1", port, "/web_about/about/team");
                        assertTrue(r4b.contains("ABOUT_OK:/about/team"),
                                        "Expected web_about subpath response, got: " + r4b);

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
                                try (var os = ex.getResponseBody()) {
                                        os.write(nf);
                                }
                                return;
                        }
                        String resp = "WEB_MAIN_8081:" + ex.getRequestURI();
                        byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, b.length);
                        try (var os = ex.getResponseBody()) {
                                os.write(b);
                        }
                });
                webMainBackend.start();

                // Backend 2 (port2 ~ 8083): phục vụ "/about"
                HttpServer aboutBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                aboutBackend.createContext("/about", ex -> {
                        String resp = "SUB_ABOUT_8083:" + ex.getRequestURI();
                        byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, b.length);
                        try (var os = ex.getResponseBody()) {
                                os.write(b);
                        }
                });
                aboutBackend.start();

                // Backend 3 (vscode ~ 3000): phục vụ "/"
                HttpServer vscodeBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                vscodeBackend.createContext("/", ex -> {
                        String resp = "VSCODE_ROOT:" + ex.getRequestURI();
                        byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, b.length);
                        try (var os = ex.getResponseBody()) {
                                os.write(b);
                        }
                });
                vscodeBackend.start();

                int port8081 = webMainBackend.getAddress().getPort();
                int port8083 = aboutBackend.getAddress().getPort();
                int port3000 = vscodeBackend.getAddress().getPort();
                int muxPort = findFreePort();

                try {
                        Files.createDirectories(tempDir.resolve("config/service"));
                        Files.writeString(tempDir.resolve("config/service/account.conf"),
                                        "ssh=false\nsftp=false\nftp=false\nusername=mjt\npassword=UnusedPass1\n",
                                        StandardCharsets.UTF_8);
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

                        // 3. /web_a/sub_weba/about -> bỏ qua bản ghi enabled=false (8081) và chọn bản
                        // ghi trùng tên (8083) path=/about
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

                        // 6. Các trường hợp bắt buộc trả về 404 Not Found: /, /404, sub_web disabled,
                        // path=/404, group disabled, leaf disabled
                        String rRoot = sendRawHttpGet("127.0.0.1", port, "/");
                        assertTrue(rRoot.contains("404 Not Found"), "Root / must return 404, got: " + rRoot);

                        String r404 = sendRawHttpGet("127.0.0.1", port, "/404");
                        assertTrue(r404.contains("404 Not Found"), "/404 must return 404, got: " + r404);

                        String rDisabledSub = sendRawHttpGet("127.0.0.1", port, "/web_a/disabled_sub");
                        assertTrue(rDisabledSub.contains("404 Not Found"),
                                        "Disabled sub_web must return 404, got: " + rDisabledSub);

                        String rForced404 = sendRawHttpGet("127.0.0.1", port, "/web_a/forced_404");
                        assertTrue(rForced404.contains("404 Not Found"),
                                        "path=/404 must return 404, got: " + rForced404);

                        String rDisabledGroup = sendRawHttpGet("127.0.0.1", port, "/disabled_group/");
                        assertTrue(rDisabledGroup.contains("404 Not Found"),
                                        "Disabled group must return 404, got: " + rDisabledGroup);

                        String rDisabledGroupChild = sendRawHttpGet("127.0.0.1", port, "/disabled_group/index");
                        assertTrue(rDisabledGroupChild.contains("404 Not Found"),
                                        "Disabled group sub-route must return 404, got: " + rDisabledGroupChild);

                        String rDisabledLeaf = sendRawHttpGet("127.0.0.1", port, "/disabled_vscode/");
                        assertTrue(rDisabledLeaf.contains("404 Not Found"),
                                        "Disabled leaf service must return 404, got: " + rDisabledLeaf);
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
                        String req = "GET " + uri + " HTTP/1.1\r\nHost: " + host + ":" + port
                                        + "\r\nConnection: close\r\n\r\n";
                        sock.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                        sock.getOutputStream().flush();
                        return new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                }
        }

        private static void verifyFtpLoginAndList(int port, String user, String pass, String expectedFile)
                        throws IOException {
                try (Socket ftpControl = new Socket()) {
                        ftpControl.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                        ftpControl.setSoTimeout(5000);

                        BufferedReader reader = new BufferedReader(
                                        new InputStreamReader(ftpControl.getInputStream(), StandardCharsets.US_ASCII));
                        BufferedWriter writer = new BufferedWriter(
                                        new OutputStreamWriter(ftpControl.getOutputStream(),
                                                        StandardCharsets.US_ASCII));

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

                                String listing = new String(dataSocket.getInputStream().readAllBytes(),
                                                StandardCharsets.UTF_8);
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
                        while (mEn.find())
                                enPh.add(mEn.group());

                        Set<String> viPh = new HashSet<>();
                        Matcher mVi = placeholderPat.matcher(viProps.getProperty(key, ""));
                        while (mVi.find())
                                viPh.add(mVi.group());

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
                        Path generalConf = tempDir.resolve("config/general.conf");
                        Path prootConf = tempDir.resolve("config/proot-config.conf");
                        assertTrue(Files.isRegularFile(generalConf), "config/general.conf must exist");
                        assertTrue(Files.isRegularFile(prootConf), "config/proot-config.conf must exist");

                        ConfigManager.updateLanguageSetting("en");
                        String updatedConf = Files.readString(generalConf, StandardCharsets.UTF_8);
                        assertTrue(updatedConf.contains("language=en"));

                        // Second preload simulates next startup -> saved language persists (ask once!)
                        ConfigManager.preloadSilent();
                        assertEquals("en", I18n.normalizeLocale(ConfigManager.get("language", "ask")));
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
                                                                BufferedReader br = new BufferedReader(
                                                                                new InputStreamReader(
                                                                                                conn.getInputStream(),
                                                                                                StandardCharsets.UTF_8));
                                                                BufferedWriter bw = new BufferedWriter(
                                                                                new OutputStreamWriter(
                                                                                                conn.getOutputStream(),
                                                                                                StandardCharsets.UTF_8))) {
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

                        Files.createDirectories(tempDir.resolve("config/service"));
                        Files.writeString(tempDir.resolve("config/service/account.conf"),
                                        "ssh=true\nsftp=false\nftp=false\nusername=mjt\npassword=SecretFwd123\nshell-mode=host\n",
                                        StandardCharsets.UTF_8);
                        Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                        "Ip=127.0.0.1\nPort=" + sshPort
                                                        + "\nSmartMultiplexerRoute=true\nShellMode=host\n",
                                        StandardCharsets.UTF_8);

                        Files.writeString(tempDir.resolve("config/network.json"),
                                        "{\n"
                                                        + "  \"enabled\": true,\n"
                                                        + "  \"bind_address\": \"127.0.0.1\",\n"
                                                        + "  \"auto_reload\": false,\n"
                                                        + "  \"smart_multiplexer\": { \"enabled\": true, \"listen_port\": "
                                                        + muxPort + " },\n"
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
                                try (ClientSession sess = client
                                                .connect("mjt", "127.0.0.1", networkManager.getActiveMultiplexerPort())
                                                .verify(5, TimeUnit.SECONDS).getSession()) {
                                        sess.addPasswordIdentity("SecretFwd123");
                                        sess.auth().verify(5, TimeUnit.SECONDS);

                                        SshdSocketAddress localBound = sess.startLocalPortForwarding(
                                                        new SshdSocketAddress("127.0.0.1", 0),
                                                        new SshdSocketAddress("127.0.0.1", backendPort));
                                        assertTrue(localBound.getPort() > 0);

                                        try (Socket fwdSock = new Socket("127.0.0.1", localBound.getPort())) {
                                                fwdSock.setSoTimeout(4000);
                                                BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                                                                fwdSock.getOutputStream(), StandardCharsets.UTF_8));
                                                BufferedReader br = new BufferedReader(new InputStreamReader(
                                                                fwdSock.getInputStream(), StandardCharsets.UTF_8));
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
                                ServerSocket blockedServer = new ServerSocket(0, 10,
                                                java.net.InetAddress.getByName("127.0.0.1"))) {
                        int allowedPort = allowedServer.getLocalPort();
                        int blockedPort = blockedServer.getLocalPort();

                        Thread allowedThread = new Thread(() -> {
                                try {
                                        while (!allowedServer.isClosed()) {
                                                try (Socket conn = allowedServer.accept();
                                                                BufferedReader br = new BufferedReader(
                                                                                new InputStreamReader(
                                                                                                conn.getInputStream(),
                                                                                                StandardCharsets.UTF_8));
                                                                BufferedWriter bw = new BufferedWriter(
                                                                                new OutputStreamWriter(
                                                                                                conn.getOutputStream(),
                                                                                                StandardCharsets.UTF_8))) {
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

                        Files.writeString(tempDir.resolve("config/service/account.conf"),
                                        "ssh=true\nsftp=false\nftp=false\nusername=mjt\npassword=PolicyPass123\nshell-mode=host\n",
                                        StandardCharsets.UTF_8);

                        Path sshdConf = tempDir.resolve("config/service/sshd.conf");
                        Files.writeString(sshdConf,
                                        "Ip=127.0.0.1\nPort=" + sshPort
                                                        + "\nSmartMultiplexerRoute=false\nShellMode=host\n"
                                                        + "AllowTcpForwarding=local\n"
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
                                                BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                                                                fwdSock.getOutputStream(), StandardCharsets.UTF_8));
                                                BufferedReader br = new BufferedReader(new InputStreamReader(
                                                                fwdSock.getInputStream(), StandardCharsets.UTF_8));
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
                                                blockedSock.getOutputStream()
                                                                .write("NOPE\n".getBytes(StandardCharsets.UTF_8));
                                                blockedSock.getOutputStream().flush();
                                                int nextByte = -1;
                                                try {
                                                        nextByte = blockedSock.getInputStream().read();
                                                } catch (IOException expected) {
                                                        nextByte = -1;
                                                }
                                                assertEquals(-1, nextByte,
                                                                "Disallowed PermitOpen target must fail / EOF");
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
                                                                "Expected PermitTTY=no rejection message, got: "
                                                                                + shellMsg);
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

                Files.writeString(tempDir.resolve("config/service/sshd.conf"),
                                "Ip=127.0.0.1\nPort=" + sshPort + "\nSmartMultiplexerRoute=false\nShellMode=host\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/sftp.conf"),
                                "Ip=127.0.0.1\nPort=auto\nSmartMultiplexerRoute=false\n",
                                StandardCharsets.UTF_8);
                Files.writeString(tempDir.resolve("config/service/ftp.conf"),
                                "Ip=127.0.0.1\nPort=" + ftpPort + "\nSmartMultiplexerRoute=false\nPassivePorts="
                                                + passiveLow + "-" + passiveHigh + "\n",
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
                                                assertEquals("hello-subroot",
                                                                new String(in.readAllBytes(), StandardCharsets.UTF_8));
                                        }
                                        try (var out = rootSftp.write("created_by_root.txt")) {
                                                out.write("ok".getBytes(StandardCharsets.UTF_8));
                                        }
                                        assertTrue(Files.isRegularFile(subRoot.resolve("created_by_root.txt")));
                                }
                        }

                        // 2. 'sftp_only' user can read over SFTP, cannot write (read-only), and cannot
                        // open SSH shell
                        try (ClientSession sftpOnlySess = client.connect("sftp_only", "127.0.0.1", sshPort)
                                        .verify(5, TimeUnit.SECONDS).getSession()) {
                                sftpOnlySess.addPasswordIdentity("OnlySftp11");
                                sftpOnlySess.auth().verify(5, TimeUnit.SECONDS);

                                try (SftpClient roSftp = SftpClientFactory.instance().createSftpClient(sftpOnlySess)) {
                                        try (var in = roSftp.read("root_only.txt")) {
                                                assertEquals("top-secret",
                                                                new String(in.readAllBytes(), StandardCharsets.UTF_8));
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
                                        assertTrue(text.contains("account.conf"),
                                                        "Expected SSH denial referencing account.conf, got: " + text);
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

        @Test
        void managesProotConfigChannelsAndGitHubVersionResolution() throws Exception {
                MjtPaths.init(tempDir.toFile());
                // Seed legacy mjt.conf to verify automatic migration into general.conf +
                // proot-config.conf
                Files.writeString(tempDir.resolve("mjt.conf"),
                                "language=en\nforce-architecture=aarch64\nauto-boot-os=ubuntu-22.04\nproot-seccomp=false\n",
                                StandardCharsets.UTF_8);

                ConfigManager.loadConfig();
                Path generalPath = tempDir.resolve("config/general.conf");
                Path prootPath = tempDir.resolve("config/proot-config.conf");
                assertTrue(Files.isRegularFile(generalPath));
                assertTrue(Files.isRegularFile(prootPath));
                assertEquals("en", ConfigManager.get("language", ""));
                assertEquals("aarch64", ConfigManager.get("force-architecture", ""));

                ProotConfig pCfg = ProotConfigManager.getConfig();
                assertEquals("auto", pCfg.getVersion());
                assertEquals("stable", pCfg.getChannel());
                assertEquals("github", pCfg.getSource());
                assertEquals("ubuntu-22.04", pCfg.getAutoBootOs());
                assertEquals("false", pCfg.getProotSeccomp());

                String sampleReleases = "[\n"
                                + "  {\n"
                                + "    \"tag_name\": \"v5.5.0\",\n"
                                + "    \"prerelease\": false,\n"
                                + "    \"draft\": false,\n"
                                + "    \"published_at\": \"2026-10-02T19:45:09Z\",\n"
                                + "    \"assets\": [\n"
                                + "      { \"name\": \"proot\", \"browser_download_url\": \"https://github.com/proot-me/proot/releases/download/v5.5.0/proot\" },\n"
                                + "      { \"name\": \"SHA256SUMS\", \"browser_download_url\": \"https://github.com/proot-me/proot/releases/download/v5.5.0/SHA256SUMS\" }\n"
                                + "    ]\n"
                                + "  },\n"
                                + "  {\n"
                                + "    \"tag_name\": \"v5.6.0-beta.1\",\n"
                                + "    \"prerelease\": true,\n"
                                + "    \"draft\": false,\n"
                                + "    \"published_at\": \"2026-11-15T10:00:00Z\",\n"
                                + "    \"assets\": [\n"
                                + "      { \"name\": \"proot-x86_64-static\", \"browser_download_url\": \"https://github.com/proot-me/proot/releases/download/v5.6.0-beta.1/proot-x86_64-static\" }\n"
                                + "    ]\n"
                                + "  },\n"
                                + "  {\n"
                                + "    \"tag_name\": \"v5.4.1\",\n"
                                + "    \"prerelease\": false,\n"
                                + "    \"draft\": false,\n"
                                + "    \"assets\": [\n"
                                + "      { \"name\": \"proot\", \"browser_download_url\": \"https://github.com/proot-me/proot/releases/download/v5.4.1/proot\" }\n"
                                + "    ]\n"
                                + "  }\n"
                                + "]";

                // 1. Stable channel picks v5.5.0 from GitHub over older 5.4.1 and newer beta
                ProotReleaseInfo stableRel = ProotReleaseResolver.selectReleaseFromGitHubJson(
                                sampleReleases, "[]", "{}",
                                new ProotConfig("auto", "stable", "github", "", true, false, "", true, "auto"),
                                "x86_64");
                assertNotNull(stableRel);
                assertEquals("5.5.0", stableRel.getVersion());
                assertEquals("github", stableRel.getSource());
                assertEquals("https://github.com/proot-me/proot/releases/download/v5.5.0/proot",
                                stableRel.getDownloadUrl());
                assertTrue(ProotReleaseResolver.compareVersions(stableRel.getVersion(), "5.4.0-r2") > 0);
                assertEquals(0, ProotReleaseResolver.compareVersions("5.5.0", "5.5.0-25dc6a31"),
                                "Official PRoot release commit suffix (-25dc6a31) must match v5.5.0 without false update warning");
                assertTrue(ProotReleaseResolver.compareVersions("5.5.0", "5.5.0-beta.1") > 0);

                // 2. Beta channel resolves v5.6.0-beta.1
                ProotReleaseInfo betaRel = ProotReleaseResolver.selectReleaseFromGitHubJson(
                                sampleReleases, "[]", "{}",
                                new ProotConfig("auto", "beta", "github", "", true, false, "", true, "auto"),
                                "x86_64");
                assertNotNull(betaRel);
                assertEquals("5.6.0-beta.1", betaRel.getVersion());

                // 3. Nightly / Dev channel uses master commit hash + GitLab CI x86_64 fallback
                String sampleCommit = "{\"sha\":\"abcdef1234567890\",\"commit\":{\"committer\":{\"date\":\"2026-12-09T12:00:00Z\"}}}";
                ProotReleaseInfo nightlyRel = ProotReleaseResolver.selectReleaseFromGitHubJson(
                                sampleReleases, "[]", sampleCommit,
                                new ProotConfig("auto", "nightly", "github", "", true, false, "", true, "auto"),
                                "x86_64");
                assertNotNull(nightlyRel);
                assertEquals("5.5.0-nightly+abcdef1", nightlyRel.getVersion());

                // 4. Pinned version picks 5.4.1 explicitly
                ProotReleaseInfo pinnedRel = ProotReleaseResolver.selectReleaseFromGitHubJson(
                                sampleReleases, "[]", "{}",
                                new ProotConfig("5.4.1", "stable", "github", "", true, false, "", true, "auto"),
                                "x86_64");
                assertNotNull(pinnedRel);
                assertEquals("5.4.1", pinnedRel.getVersion());

                // 5. Custom download link expands placeholders and recognizes GitHub priority
                // vs custom mirror
                ProotConfig customGh = new ProotConfig("5.5.0", "stable", "github",
                                "https://github.com/custom/proot/releases/download/{tag}/proot-{arch}", true, false, "",
                                true, "auto");
                ProotReleaseInfo expandedGh = ProotReleaseResolver.buildCustomReleaseInfo(customGh, "aarch64", "stable",
                                stableRel);
                assertEquals("https://github.com/custom/proot/releases/download/v5.5.0/proot-aarch64",
                                expandedGh.getDownloadUrl());
                assertEquals("custom (github)", expandedGh.getSource());
        }

        @Test
        void executesMjtboxCliAcrossStartupPromptsAndProotIpc() throws Exception {
                String previousLocale = I18n.getCurrentLocale();
                try {
                        MjtPaths.init(tempDir.toFile());
                        I18n.setLocale("en");
                        ConfigManager.loadConfig();
                        ServiceConfigManager.ensureConfigLayout();
                        NetworkConfig.ensureConfigFile();

                        // 1. CLI execution during ConsoleMenu language startup prompt before answering
                        // '1'
                        ByteArrayOutputStream menuOut = new ByteArrayOutputStream();
                        String chosenLang = ConsoleMenu.selectLanguage(
                                        new ByteArrayInputStream(
                                                        "mjtbox version\n1\n".getBytes(StandardCharsets.UTF_8)),
                                        new PrintStream(menuOut, true, StandardCharsets.UTF_8));
                        assertEquals("en", chosenLang);
                        String renderedMenu = menuOut.toString(StandardCharsets.UTF_8);
                        assertTrue(renderedMenu.contains("MJT Box"),
                                        "Startup prompt must execute 'mjtbox version' inline");

                        // 2. Setting get/set and PRoot config subcommands via mjtbox CLI
                        CliResult setChan = MjtCliEngine.executeLine("mjtbox proot channel nightly", "test",
                                        "standalone");
                        assertEquals(0, setChan.getExitCode());
                        assertEquals("nightly", ProotConfigManager.getConfig().getChannel());

                        CliResult setLang = MjtCliEngine.executeLine("mjtbox setting set language vi", "test",
                                        "standalone");
                        assertEquals(0, setLang.getExitCode());
                        assertEquals("vi", I18n.getCurrentLocale());
                        assertTrue(Files.readString(tempDir.resolve("config/general.conf"), StandardCharsets.UTF_8)
                                        .contains("language=vi"));

                        CliResult setUrl = MjtCliEngine.executeLine(
                                        "mjtbox proot custom-url https://github.com/proot-me/proot/releases/download/{tag}/proot",
                                        "test", "standalone");
                        assertEquals(0, setUrl.getExitCode());
                        assertEquals("https://github.com/proot-me/proot/releases/download/{tag}/proot",
                                        ProotConfigManager.getConfig().getCustomDownloadUrl());

                        CliResult getUrl = MjtCliEngine.executeLine("mjtbox setting get proot.custom-download-url",
                                        "test", "standalone");
                        assertEquals(0, getUrl.getExitCode());
                        assertTrue(getUrl.getOutput().contains("github.com/proot-me/proot"));

                        CliResult setSshPort = MjtCliEngine.executeLine("mjtbox setting set sshd.port 2245", "test",
                                        "standalone");
                        assertEquals(0, setSshPort.getExitCode());
                        assertTrue(Files.readString(tempDir.resolve("config/service/sshd.conf"), StandardCharsets.UTF_8)
                                        .contains("Port=2245"));
                        assertFalse(Files.exists(tempDir.resolve("config/service.conf")));
                        CliResult getSshPort = MjtCliEngine.executeLine("mjtbox setting get ssh-port", "test",
                                        "standalone");
                        assertEquals(0, getSshPort.getExitCode());
                        assertTrue(getSshPort.getOutput().contains("2245"));

                        // 3. Guest PRoot scripts + IPC bridge execution
                        Path fakeRootfs = tempDir.resolve(".mjt-box/roots/ubuntu-22.04-fs");
                        Files.createDirectories(fakeRootfs.resolve("usr/local/bin"));
                        MjtCliEngine.installGuestCliScripts(fakeRootfs.toFile());
                        Path guestScript = fakeRootfs.resolve("usr/local/bin/mjtbox");
                        assertTrue(Files.isRegularFile(guestScript));
                        String guestScriptBody = Files.readString(guestScript, StandardCharsets.UTF_8);
                        assertTrue(guestScriptBody.contains("setup-confirm-reinstall"));
                        assertTrue(guestScriptBody.contains("setup-select-distro"));
                        assertTrue(guestScriptBody.contains("-ge 6000"));
                        assertFalse(Files.exists(fakeRootfs.resolve("usr/local/bin/mjt-restart")));

                        MjtCliEngine.startIpcServer();
                        try {
                                assertTrue(Files.isRegularFile(tempDir.resolve(MjtCliEngine.ALIVE_MARKER)));
                                Path reqFile = tempDir.resolve(MjtCliEngine.REQUESTS_DIR).resolve("testcli_1.req");
                                Path respFile = tempDir.resolve(MjtCliEngine.RESPONSES_DIR).resolve("testcli_1.resp");
                                Files.writeString(reqFile,
                                                "ORIGIN=console\nMODE=standalone\nARG=setting\nARG=get\nARG=proot-channel\n",
                                                StandardCharsets.UTF_8);

                                long deadline = System.currentTimeMillis() + 5000L;
                                while (!Files.isRegularFile(respFile) && System.currentTimeMillis() < deadline) {
                                        Thread.sleep(50);
                                }
                                assertTrue(Files.isRegularFile(respFile),
                                                "IPC daemon must respond to PRoot CLI request");
                                String respText = Files.readString(respFile, StandardCharsets.UTF_8);
                                assertTrue(respText.contains("EXIT=0"));
                                assertTrue(respText.contains("proot.proot-channel=nightly"));
                        } finally {
                                MjtCliEngine.stopIpcServer();
                        }
                } finally {
                        I18n.setLocale(previousLocale);
                }
        }

        @Test
        void detectsContainerPtraceBlockAndParsesKernelDiagnostics() {
                String sampleError = "exit=1 [proot error: ptrace(TRACEME): Operation not permitted\n"
                                + "proot error: execve(\"/usr/bin/bash\"): Operation not permitted]";
                assertTrue(ProotOrchestrator.isPtraceDeniedError(sampleError));
                assertFalse(ProotOrchestrator.isPtraceDeniedError("exit=127 [proot: not found]"));

                String sampleProcStatus = "Name:\tjava\n"
                                + "NoNewPrivs:\t1\n"
                                + "CapEff:\t00000000a80425fb\n"
                                + "Seccomp:\t2\n";
                String diag = ProotOrchestrator.parseKernelPtraceDiagnostics(sampleProcStatus, "1");
                assertTrue(diag.contains("NoNewPrivs=1"));
                assertTrue(diag.contains("Seccomp=2"));
                assertTrue(diag.contains("CapEff=00000000a80425fb"));
                assertTrue(diag.contains("yama_ptrace_scope=1"));
        }

        @Test
        void pluginModeDisablesMinecraftEndpointsByDefaultUnlessExplicitlyEnabled() throws Exception {
                MjtPaths.init(tempDir.toFile());
                MjtPaths.setPluginMode(true);

                NetworkConfig.ensureConfigFile();
                String generatedJson = Files.readString(tempDir.resolve("config/network.json"), StandardCharsets.UTF_8);
                NetworkConfig defaultPluginCfg = NetworkConfig.load();

                assertTrue(defaultPluginCfg.isSharePaperPort(),
                                "Plugin mode should enable share_paper_port by default");
                assertTrue(generatedJson.contains("\"minecraft_pc\""),
                                "Generated network.json should contain minecraft_pc section");
                assertTrue(generatedJson.contains("\"minecraft_pe\""),
                                "Generated network.json should contain minecraft_pe section");
                assertNull(findEndpointByName(defaultPluginCfg.getTcpOtherServices(), "minecraft_pc"),
                                "minecraft_pc must default to enabled=false (excluded) when running as Plugin");
                assertNull(findEndpointByName(defaultPluginCfg.getTcpOtherServices(), "minecraft_pe"),
                                "TCP minecraft_pe must default to enabled=false (excluded) when running as Plugin");
                assertNull(findEndpointByName(defaultPluginCfg.getUdpOtherServices(), "minecraft_pe"),
                                "UDP minecraft_pe must default to enabled=false (excluded) when running as Plugin");

                // Omitted "enabled" flag in plugin mode still stays disabled; explicit
                // "enabled": true turns it on
                Path netFile = tempDir.resolve("config/network.json");
                Files.writeString(netFile, "{\n"
                                + "  \"enabled\": true,\n"
                                + "  \"smart_multiplexer\": {\n"
                                + "    \"enabled\": true,\n"
                                + "    \"share_paper_port\": true,\n"
                                + "    \"listen_port\": 25565\n"
                                + "  },\n"
                                + "  \"tcp\": {\n"
                                + "    \"minecraft_pc\": {\n"
                                + "      \"enabled\": true,\n"
                                + "      \"type\": \"tcp\",\n"
                                + "      \"ip\": \"127.0.0.1\",\n"
                                + "      \"listen_port\": 25566\n"
                                + "    }\n"
                                + "  },\n"
                                + "  \"udp\": {\n"
                                + "    \"minecraft_pe\": {\n"
                                + "      \"type\": \"udp\",\n"
                                + "      \"ip\": \"127.0.0.1\",\n"
                                + "      \"listen_port\": 19132\n"
                                + "    }\n"
                                + "  }\n"
                                + "}\n", StandardCharsets.UTF_8);

                NetworkConfig reloaded = NetworkConfig.load();
                ServiceEndpoint enabledPc = findEndpointByName(reloaded.getTcpOtherServices(), "minecraft_pc");
                assertNotNull(enabledPc, "Explicit \"enabled\": true must activate minecraft_pc in Plugin mode");
                assertTrue(enabledPc.isEnabled());
                assertNull(findEndpointByName(reloaded.getUdpOtherServices(), "minecraft_pe"),
                                "Omitted \"enabled\" on minecraft_pe must stay disabled in Plugin mode");

                // In standalone mode, the same omitted "enabled" flag defaults to true
                MjtPaths.setPluginMode(false);
                NetworkConfig standaloneReload = NetworkConfig.load();
                ServiceEndpoint standalonePe = findEndpointByName(standaloneReload.getUdpOtherServices(),
                                "minecraft_pe");
                assertNotNull(standalonePe,
                                "Omitted \"enabled\" on minecraft_pe should default to true in Standalone mode");
                assertTrue(standalonePe.isEnabled());
        }

        private static ServiceEndpoint findEndpointByName(List<ServiceEndpoint> endpoints, String name) {
                if (endpoints == null || name == null) {
                        return null;
                }
                for (ServiceEndpoint ep : endpoints) {
                        if (name.equalsIgnoreCase(ep.getName())) {
                                return ep;
                        }
                }
                return null;
        }

        @Test
        void paperPortBridgeClassifiesInitialPacketsForPort25565Sharing() throws Exception {
                byte[] empty = new byte[0];
                assertEquals(SniffAction.NEED_MORE_BYTES, PaperPortBridge.evaluateInitialBytes(empty, 0, false));
                assertEquals(SniffAction.PASS_TO_MINECRAFT, PaperPortBridge.evaluateInitialBytes(empty, 0, true));

                byte[] legacyPing = new byte[] { (byte) 0xFE, 0x01 };
                assertEquals(SniffAction.PASS_TO_MINECRAFT,
                                PaperPortBridge.evaluateInitialBytes(legacyPing, legacyPing.length, false));

                byte[] modernHandshake = new byte[] {
                                0x10, 0x00,
                                (byte) 0xFD, 0x05,
                                0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't',
                                0x63, (byte) 0xDD,
                                0x02
                };
                assertEquals(SniffAction.PASS_TO_MINECRAFT,
                                PaperPortBridge.evaluateInitialBytes(modernHandshake, modernHandshake.length, false));

                byte[] sshBanner = "SSH-2.0-OpenSSH_9.0\r\n".getBytes(StandardCharsets.US_ASCII);
                assertEquals(SniffAction.RELAY_TO_SMARTPLEX,
                                PaperPortBridge.evaluateInitialBytes(sshBanner, sshBanner.length, false));

                byte[] httpGet = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                assertEquals(SniffAction.RELAY_TO_SMARTPLEX,
                                PaperPortBridge.evaluateInitialBytes(httpGet, httpGet.length, false));

                byte[] tlsHello = new byte[] { 0x16, 0x03, 0x01, 0x00, 0x20 };
                assertEquals(SniffAction.RELAY_TO_SMARTPLEX,
                                PaperPortBridge.evaluateInitialBytes(tlsHello, tlsHello.length, false));

                byte[] partialUnknown = new byte[] { 0x01, 0x02 };
                assertEquals(SniffAction.NEED_MORE_BYTES,
                                PaperPortBridge.evaluateInitialBytes(partialUnknown, partialUnknown.length, false));
                assertEquals(SniffAction.RELAY_TO_SMARTPLEX,
                                PaperPortBridge.evaluateInitialBytes(partialUnknown, partialUnknown.length, true));

                // Extended BungeeCord IP-forwarding Minecraft 1.14+ handshake (> 255 byte host
                // field), both chunked & complete
                byte[] bungeeAddr = ("play.example.com\0" + "198.51.100.42\0"
                                + "0123456789abcdef0123456789abcdef\0"
                                + "[{\"name\":\"textures\",\"value\":\"" + "A".repeat(320) + "\"}]")
                                .getBytes(StandardCharsets.UTF_8);
                byte[] bungeeHandshake = buildMinecraftHandshakePacket(477, bungeeAddr, 25565, 2); // protocol 477 = MC
                                                                                                   // 1.14
                byte[] firstChunk = java.util.Arrays.copyOf(bungeeHandshake, 32);
                assertEquals(SniffAction.NEED_MORE_BYTES,
                                PaperPortBridge.evaluateInitialBytes(firstChunk, firstChunk.length, false));
                assertEquals(SniffAction.PASS_TO_MINECRAFT,
                                PaperPortBridge.evaluateInitialBytes(bungeeHandshake, bungeeHandshake.length, false));
        }

        @Test
        void pluginYmlTargetsMinecraft114PlusAndMjtboxCommandOnly() throws Exception {
                try (InputStream is = ServiceIntegrationTest.class.getResourceAsStream("/plugin.yml")) {
                        assertNotNull(is, "plugin.yml must exist on classpath");
                        String yml = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                        assertTrue(yml.contains("api-version: '1.14'"), "plugin.yml must target api-version 1.14+");
                        assertTrue(yml.contains("load: POSTWORLD"),
                                        "plugin.yml must use load: POSTWORLD for ViaVersion compatibility");
                        assertTrue(yml.contains("ViaVersion"), "plugin.yml must softdepend ViaVersion");
                        assertTrue(yml.contains("mjtbox:"), "plugin.yml must register mjtbox command");
                        assertTrue(yml.contains("mjtbox.admin:"), "plugin.yml must define mjtbox.admin permission");
                        assertFalse(yml.contains("\n  mjt:\n"), "plugin.yml must not register removed /mjt command");
                        assertFalse(yml.contains("mjt.admin"),
                                        "plugin.yml must not define removed mjt.admin permission");
                }
        }

        private static byte[] buildMinecraftHandshakePacket(int protocolVersion, byte[] addressBytes,
                        int port, int nextState) throws IOException {
                ByteArrayOutputStream payload = new ByteArrayOutputStream();
                writeVarInt(payload, 0x00);
                writeVarInt(payload, protocolVersion);
                writeVarInt(payload, addressBytes.length);
                payload.write(addressBytes);
                payload.write((port >>> 8) & 0xFF);
                payload.write(port & 0xFF);
                writeVarInt(payload, nextState);
                byte[] body = payload.toByteArray();

                ByteArrayOutputStream packet = new ByteArrayOutputStream();
                writeVarInt(packet, body.length);
                packet.write(body);
                return packet.toByteArray();
        }

        private static void writeVarInt(ByteArrayOutputStream out, int value) {
                int v = value;
                while ((v & ~0x7F) != 0) {
                        out.write((v & 0x7F) | 0x80);
                        v >>>= 7;
                }
                out.write(v);
        }

        @Test
        void reportsBeta030VersionAndReleaseLabel() {
                assertEquals("0.3.0", DistroManager.getMjtBoxVersion());
                assertEquals("beta v0.3.0", DistroManager.getMjtBoxReleaseLabel());
        }

        @Test
        void supportsMjtboxSetupDetectionWipeAndSelection() throws Exception {
                MjtPaths.init(tempDir.toFile());
                ConfigManager.loadConfig();
                ServiceConfigManager.ensureConfigLayout();
                StartupScriptManager.ensureStartupFile();
                MjtCliEngine.installHostBinScripts();

                assertFalse(DistroProvisioner.hasInstalledRootfs(), "Fresh workspace should have no installed rootfs");

                // Help lists `mjtbox setup` and `mjtbox setup` is dispatched cleanly (never
                // Unknown subcommand)
                CliResult helpRes = MjtCliEngine.executeLine("mjtbox help", "test", "standalone");
                assertEquals(0, helpRes.getExitCode());
                assertTrue(helpRes.getOutput().contains("setup"));

                CliResult cancelRes = MjtCliEngine.executeLine("mjtbox setup cancel", "test", "standalone");
                assertEquals(0, cancelRes.getExitCode());
                assertFalse(cancelRes.getOutput().contains("Unknown mjtbox subcommand"));

                CliResult dispatchSetupRes = MjtCliEngine.executeLine("mjtbox setup ubuntu", "test", "standalone");
                assertFalse(dispatchSetupRes.getOutput().contains("Unknown mjtbox subcommand"));

                // Distro selection supports numeric index and family aliases
                assertEquals(DistroManager.getAvailableDistros().get(0).getId(),
                                DistroProvisioner.resolveDistroSelection("1").getId());
                assertTrue(DistroProvisioner.resolveDistroSelection("ubuntu").getId().startsWith("ubuntu"));

                // Interactive Yes/No prompt handles affirmative and negative answers without
                // closing stream
                assertTrue(ConsoleMenu.askYesNo("Confirm? ",
                                new ByteArrayInputStream("yes\n".getBytes(StandardCharsets.UTF_8)),
                                new PrintStream(new ByteArrayOutputStream())));
                assertFalse(ConsoleMenu.askYesNo("Confirm? ",
                                new ByteArrayInputStream("n\n".getBytes(StandardCharsets.UTF_8)),
                                new PrintStream(new ByteArrayOutputStream())));

                // Seed existing rootfs + PRoot + config files, then wipe ONLY PRoot & rootfs
                Path rootfs = tempDir.resolve(".mjt-box/roots/ubuntu-22.04-fs");
                Files.createDirectories(rootfs.resolve("etc"));
                Files.writeString(rootfs.resolve("etc/marker"), "old-rootfs", StandardCharsets.UTF_8);
                Path profile = tempDir.resolve(".mjt-box/profile");
                Files.writeString(profile, ".mjt-box/roots/ubuntu-22.04-fs|/bin/bash", StandardCharsets.UTF_8);
                Path prootBin = tempDir.resolve(".mjt-box/proot/bin/proot");
                Files.createDirectories(prootBin.getParent());
                Files.writeString(prootBin, "old-proot", StandardCharsets.UTF_8);
                Path prootVer = tempDir.resolve(".mjt-box/proot-version");
                Files.writeString(prootVer, "version=5.3.0|source=alpine|channel=stable", StandardCharsets.UTF_8);

                assertTrue(DistroProvisioner.hasInstalledRootfs());
                assertTrue(DistroProvisioner.describeInstalledRootfs().contains("ubuntu-22.04-fs"));

                DistroProvisioner.wipeProotAndRootfs();

                assertFalse(DistroProvisioner.hasInstalledRootfs(), "Wipe must remove all rootfs entries");
                assertFalse(Files.exists(rootfs), "Old rootfs directory must be deleted");
                assertFalse(Files.exists(profile), "Old .mjt-box/profile must be deleted");
                assertFalse(Files.exists(prootBin), "Old PRoot binary must be deleted");
                assertFalse(Files.exists(prootVer), "Old proot-version marker must be deleted");

                // Critical user data & configs MUST stay intact
                assertTrue(Files.isRegularFile(tempDir.resolve("config/general.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("config/service/account.conf")));
                assertTrue(Files.isRegularFile(tempDir.resolve("startup-commands.sh")));
                assertTrue(Files.isRegularFile(tempDir.resolve(".mjt-box/bin/mjtbox")));
        }

        @Test
        void enforcesMinecraftPlayerAccessWhitelistAndCliAccessCommands() throws Exception {
                MjtPaths.init(tempDir.toFile());
                ConfigManager.loadConfig();
                ServiceConfigManager.ensureConfigLayout();
                MinecraftPlayerAccessManager.ensureConfigFile();

                Path accessFile = tempDir.resolve(MinecraftPlayerAccessManager.ACCESS_CONFIG_FILE);
                assertTrue(Files.isRegularFile(accessFile), "config/minecraft-player-access.json must be auto-created");

                UUID steveUuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
                UUID alexUuid = UUID.fromString("853c80ef-3c37-49fd-aa49-938b674adae6");
                UUID notchUuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaa0");

                // Empty file fails closed for all in-game players
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Steve", steveUuid, "10.0.0.5"),
                                "Empty whitelist must deny in-game players");

                CliResult showEmpty = MjtCliEngine.executeLine("mjtbox access show", "test", "standalone");
                assertEquals(0, showEmpty.getExitCode());
                assertEquals(0, MinecraftPlayerAccessManager.loadAll().size());

                // Add full player record: name + UUID + IP
                CliResult addSteve = MjtCliEngine.executeLine(
                                "mjtbox access add Steve " + steveUuid + " 10.0.0.5", "test", "standalone");
                assertEquals(0, addSteve.getExitCode());

                String rawJson = Files.readString(accessFile, StandardCharsets.UTF_8);
                assertTrue(rawJson.contains("\"Steve\""), "JSON key should use player name");
                assertTrue(rawJson.contains("\"uuid\": \"" + steveUuid + "\""), "JSON entry should store UUID");
                assertTrue(rawJson.contains("\"ip\": \"10.0.0.5\""), "JSON entry should store IP");

                // Matching checks
                assertTrue(MinecraftPlayerAccessManager.isPlayerAuthorized("Steve", steveUuid, "10.0.0.5"));
                assertTrue(MinecraftPlayerAccessManager.isPlayerAuthorized("steve", steveUuid, "10.0.0.5"),
                                "Name lookup must handle case differences cleanly");
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Steve", alexUuid, "10.0.0.5"),
                                "Mismatched UUID must be rejected");
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Steve", steveUuid, "10.0.0.99"),
                                "Mismatched IP must be rejected");
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Alex", steveUuid, "10.0.0.5"),
                                "Unlisted player name must be rejected even if UUID/IP match another entry");

                // Add player without IP pinning -> allows that player+UUID from any IP
                CliResult addAlex = MjtCliEngine.executeLine(
                                "mjtbox access add Alex " + alexUuid, "test", "standalone");
                assertEquals(0, addAlex.getExitCode());
                assertTrue(MinecraftPlayerAccessManager.isPlayerAuthorized("Alex", alexUuid, "192.0.2.44"));
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Alex", steveUuid, "192.0.2.44"));

                // Add via pipe syntax (`name|uuid|ip`) as used by Paper online resolver
                CliResult addNotch = MjtCliEngine.executeLine(
                                "mjtbox access add Notch|" + notchUuid + "|198.51.100.7", "test", "plugin");
                assertEquals(0, addNotch.getExitCode());
                assertTrue(MinecraftPlayerAccessManager.isPlayerAuthorized("Notch", notchUuid, "198.51.100.7"));

                // Show lists all three
                CliResult showAll = MjtCliEngine.executeLine("mjtbox access show", "test", "standalone");
                assertEquals(0, showAll.getExitCode());
                assertTrue(showAll.getOutput().contains("Steve"));
                assertTrue(showAll.getOutput().contains("Alex"));
                assertTrue(showAll.getOutput().contains("Notch"));

                // Remove by IP, by UUID, and by player name
                CliResult rmByIp = MjtCliEngine.executeLine("mjtbox access remove 10.0.0.5", "test", "standalone");
                assertEquals(0, rmByIp.getExitCode());
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Steve", steveUuid, "10.0.0.5"));

                CliResult rmByUuid = MjtCliEngine.executeLine("mjtbox access remove " + alexUuid, "test", "standalone");
                assertEquals(0, rmByUuid.getExitCode());
                assertFalse(MinecraftPlayerAccessManager.isPlayerAuthorized("Alex", alexUuid, "192.0.2.44"));

                CliResult rmByName = MjtCliEngine.executeLine("mjtbox access remove Notch", "test", "standalone");
                assertEquals(0, rmByName.getExitCode());
                assertEquals(0, MinecraftPlayerAccessManager.loadAll().size());

                // Check port-bridge translation key no longer carries duplicate [MJTBox] prefix
                I18n.setLocale(I18n.LANG_EN);
                I18n.ensureLangFiles();
                assertFalse(I18n.t("paper.port_bridge_active", 25565, 25565).startsWith("[MJTBox]"));
        }

        @Test
        void rootlessRuntimeEngineProvisionsGuestParamsAndParsesDebArchives() throws Exception {
                MjtPaths.init(tempDir.toFile());
                ProotOrchestrator.resetRuntimeStateForTests();
                ConfigManager.loadConfig();
                ProotConfigManager.reloadSilent();

                assertEquals("auto", ProotConfigManager.getConfig().getExecutionBackend());
                CliResult setBackend = MjtCliEngine.executeLine("mjtbox proot backend rootless", "test", "standalone");
                assertEquals(0, setBackend.getExitCode());
                assertEquals("rootless", ProotConfigManager.getConfig().getExecutionBackend());
                CliResult getBackend = MjtCliEngine.executeLine("mjtbox setting get execution-backend", "test",
                                "standalone");
                assertTrue(getBackend.getOutput().endsWith("execution-backend=rootless"));

                // Verify self-provided rootless guest files (resolv.conf, hosts, tmp,
                // APT::Sandbox::User "root")
                Path rootfs = tempDir.resolve(".mjt-box/roots/ubuntu-22.04-fs");
                Path etc = rootfs.resolve("etc");
                Files.createDirectories(etc);
                Files.createDirectories(rootfs.resolve("lib/x86_64-linux-gnu"));
                Path fakeLoader = rootfs.resolve("lib/x86_64-linux-gnu/ld-2.35.so");
                Files.writeString(fakeLoader, "elf", StandardCharsets.UTF_8);
                Path usrBin = rootfs.resolve("usr/bin");
                Files.createDirectories(usrBin);
                Path bashBin = usrBin.resolve("bash");
                Files.writeString(bashBin, "bash", StandardCharsets.UTF_8);
                try {
                        Files.createDirectories(rootfs.resolve("lib64"));
                        Files.createSymbolicLink(rootfs.resolve("lib64/ld-linux-x86-64.so.2"),
                                        java.nio.file.Paths.get("/lib/x86_64-linux-gnu/ld-2.35.so"));
                        Files.createSymbolicLink(rootfs.resolve("bin"), java.nio.file.Paths.get("usr/bin"));
                } catch (Exception ignored) {
                        Files.writeString(rootfs.resolve("lib64/ld-linux-x86-64.so.2"), "elf", StandardCharsets.UTF_8);
                        Files.createDirectories(rootfs.resolve("bin"));
                        Files.writeString(rootfs.resolve("bin/bash"), "bash", StandardCharsets.UTF_8);
                }

                RootlessRuntimeEngine.prepareSelfProvidedGuestParams(rootfs.toFile(), ".mjt-box/roots/ubuntu-22.04-fs",
                                tempDir.toFile());

                assertTrue(Files.isDirectory(rootfs.resolve("tmp")));
                assertTrue(Files.isDirectory(rootfs.resolve("dev/shm")));
                assertTrue(Files.isRegularFile(etc.resolve("resolv.conf")));
                assertTrue(Files.readString(etc.resolve("resolv.conf")).contains("nameserver"));
                assertTrue(Files.readString(etc.resolve("hosts")).contains("127.0.0.1 localhost"));
                Path aptCfg = rootfs.resolve("etc/apt/apt.conf.d/99-mjt-rootless");
                assertTrue(Files.isRegularFile(aptCfg));
                assertTrue(Files.readString(aptCfg).contains("APT::Sandbox::User \"root\";"));

                // Safe intra-rootfs path resolution never escapes rootfs
                assertNotNull(RootlessRuntimeEngine.findRootfsElfLoader(rootfs.toFile(), "x86_64"));
                assertNotNull(RootlessRuntimeEngine.resolvePathInsideRootfs(rootfs.toFile(), "/bin/bash"));
                assertNull(RootlessRuntimeEngine.resolvePathInsideRootfs(rootfs.toFile(), "../../etc/passwd"),
                                "Path traversal outside rootfs must return null");

                // Official Debian/Ubuntu package URL resolution & pool fallback
                String sampleHtml = "<a href=\"http://archive.ubuntu.com/ubuntu/pool/universe/f/fakechroot/libfakechroot_2.20.1+ds-2_amd64.deb\">mirror</a>";
                assertEquals("pool/universe/f/fakechroot/libfakechroot_2.20.1+ds-2_amd64.deb",
                                RootlessRuntimeEngine.parsePackageDownloadPathFromHtml(sampleHtml, "libfakechroot",
                                                "amd64"));
                String poolHtml = "<a href=\"libfakeroot_1.24-1_amd64.deb\">old</a>"
                                + "<a href=\"libfakeroot_1.28-1ubuntu1_amd64.deb\">jammy</a>"
                                + "<a href=\"libfakeroot_1.33-1_amd64.deb\">noble</a>";
                assertEquals("libfakeroot_1.28-1ubuntu1_amd64.deb",
                                RootlessRuntimeEngine.selectBestPoolDebFilename(poolHtml, "libfakeroot", "amd64",
                                                "jammy"));

                // UNIX ar (.deb) payload extraction in pure Java
                byte[] payload = "synthetic-tar-bytes".getBytes(StandardCharsets.US_ASCII);
                ByteArrayOutputStream arOut = new ByteArrayOutputStream();
                arOut.write("!<arch>\n".getBytes(StandardCharsets.US_ASCII));
                String hdr = String.format("%-16s%-12s%-6s%-6s%-8s%-10d`\n",
                                "data.tar.zst/", "0", "0", "0", "100644", payload.length);
                arOut.write(hdr.getBytes(StandardCharsets.US_ASCII));
                arOut.write(payload);
                if (payload.length % 2 != 0) {
                        arOut.write('\n');
                }
                Path fakeDeb = tempDir.resolve("sample.deb");
                Files.write(fakeDeb, arOut.toByteArray());
                Path extractDir = tempDir.resolve("extract-deb");
                Files.createDirectories(extractDir);
                File extractedTar = RootlessRuntimeEngine.extractDebDataArchive(fakeDeb.toFile(), extractDir.toFile());
                assertNotNull(extractedTar);
                assertEquals("synthetic-tar-bytes", Files.readString(extractedTar.toPath(), StandardCharsets.US_ASCII));

                // PreloadSessionSpec environment isolation for direct vs host-python3 PTY
                // wrapper
                PreloadSessionSpec spec = new PreloadSessionSpec(
                                tempDir.resolve(".mjt-box/rootless/ubuntu-jammy-amd64").toString(),
                                fakeLoader.toString(),
                                bashBin.toString(),
                                "/tmp/libfakechroot.so",
                                "/tmp/libfakeroot-tcp.so",
                                "/tmp/faked-tcp",
                                "45123",
                                rootfs.toString(),
                                tempDir.toString(),
                                "/tmp/libs",
                                "/tmp/libfakeroot-tcp.so:/tmp/libfakechroot.so",
                                "/dev:/proc:/sys",
                                "/sbin/ldconfig=/bin/true");
                Map<String, String> ptyEnv = new java.util.HashMap<>();
                spec.applyEnvironment(ptyEnv, true, "/workspace", "/usr/bin:/bin");
                assertNull(ptyEnv.get("LD_PRELOAD"), "PTY wrapper must defer LD_PRELOAD via MJT_GUEST_LD_PRELOAD");
                assertEquals("/tmp/libfakeroot-tcp.so:/tmp/libfakechroot.so", ptyEnv.get("MJT_GUEST_LD_PRELOAD"));
                assertEquals("45123", ptyEnv.get("FAKEROOTKEY"));
                assertEquals("/tmp", ptyEnv.get("TMPDIR"));
                assertEquals("rootless", ptyEnv.get("MJT_EXEC_BACKEND"));
                assertEquals(ExecutionBackend.ROOTLESS_PRELOAD.getId(), ptyEnv.get("MJT_EXEC_BACKEND"));

                // Verify host /usr/bin/script wrapper isolates host environment from guest
                // GLIBC LD_LIBRARY_PATH / LD_PRELOAD
                Map<String, String> hostScriptEnv = new java.util.HashMap<>();
                spec.applyEnvironment(hostScriptEnv, false, "/workspace", "/usr/bin:/bin");
                List<String> isolatedTarget = ProotOrchestrator.buildIsolatedScriptTargetCommand(
                                spec.buildCommand(Collections.emptyList()),
                                java.util.Arrays.asList(bashBin.toString(), "-i"),
                                hostScriptEnv,
                                false);
                assertEquals("env", isolatedTarget.get(0));
                assertTrue(isolatedTarget.contains("LD_PRELOAD=/tmp/libfakeroot-tcp.so:/tmp/libfakechroot.so"));
                assertTrue(isolatedTarget.contains("LD_LIBRARY_PATH=/tmp/libs"));
                ProotOrchestrator.stripGuestLoaderVars(hostScriptEnv);
                assertNull(hostScriptEnv.get("LD_PRELOAD"));
                assertNull(hostScriptEnv.get("LD_LIBRARY_PATH"));
                assertNull(hostScriptEnv.get("FAKECHROOT_BASE"));
                assertNull(hostScriptEnv.get("FAKEROOTKEY"));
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
