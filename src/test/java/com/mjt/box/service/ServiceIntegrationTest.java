package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.ServiceEndpoint;
import com.mjt.box.network.SimpleJsonParser;
import com.mjt.box.network.VirtualNetworkManager;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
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
    void initializesConfigDirectoryWithNetworkJsonAndServerConf() throws Exception {
        MjtPaths.init(tempDir.toFile());

        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();

        Path configDir = tempDir.resolve("config");
        Path netConfigFile = configDir.resolve("network.json");
        Path serverFile = configDir.resolve("server.conf");

        assertTrue(Files.isDirectory(configDir));
        assertTrue(Files.isRegularFile(netConfigFile));
        assertTrue(Files.isRegularFile(serverFile));
        assertFalse(Files.exists(configDir.resolve("service")), "Should use single config/server.conf instead of config/service/");

        String netJson = Files.readString(netConfigFile, StandardCharsets.UTF_8);
        Map<String, Object> parsedNet = SimpleJsonParser.parseObject(netJson);
        assertFalse(parsedNet.containsKey("service"), "network.json must not contain 'service'");

        String serverText = Files.readString(serverFile, StandardCharsets.UTF_8);
        assertTrue(serverText.contains("ssh-enable=true"));
        assertTrue(serverText.contains("sftp-enable=true"));
        assertTrue(serverText.contains("ftp-enable=true"));

        Map<ServiceType, ServiceConfig> all = ServiceConfigManager.loadAll();
        for (ServiceType t : ServiceType.values()) {
            ServiceConfig cfg = all.get(t);
            assertNotNull(cfg);
            assertTrue(cfg.isEnabled());
            assertTrue(cfg.isSmartPlexRoute());
            assertEquals("127.0.0.1", cfg.getIp());
            assertTrue(cfg.isPortAuto());
            assertTrue(cfg.hasValidPasswordCredentials());
        }
    }

    @Test
    void migratesLegacyNetworkAndServiceDirToNewLayout() throws Exception {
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
        assertTrue(Files.isRegularFile(tempDir.resolve("config/server.conf")));
        assertEquals("oldssh", migratedSvc.get(ServiceType.SSH).getUsername());
        assertEquals("OldPass1", migratedSvc.get(ServiceType.SSH).getPassword());
        assertEquals(2240, migratedSvc.get(ServiceType.SSH).getExplicitPort());
        assertFalse(migratedSvc.get(ServiceType.SFTP).isEnabled());
        assertTrue(migratedSvc.get(ServiceType.FTP).isEnabled());
        assertFalse(migratedSvc.get(ServiceType.FTP).isSmartPlexRoute());
        assertEquals(2140, migratedSvc.get(ServiceType.FTP).getExplicitPort());
    }

    @Test
    void supportsAliasesAndPerServiceOverridesInServerConf() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));
        Files.writeString(tempDir.resolve("config/server.conf"),
                "ssh-enable=false\n"
                        + "sftp-enable=true\n"
                        + "ftp-enable=true\n"
                        + "mjt-box-route=true\n"
                        + "ip=127.0.0.1\n"
                        + "ssh-username=u1\nssh-password=p1\nssh-port=2244\n"
                        + "sftp-username=u2\nsftp-password=p2\n"
                        + "ftp-username=u3\nftp-password=p3\nftp-smartplex-route=false\n",
                StandardCharsets.UTF_8);

        Map<ServiceType, ServiceConfig> all = ServiceConfigManager.loadAll();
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

        Files.writeString(tempDir.resolve("config/server.conf"),
                "ssh-enable=true\n"
                        + "sftp-enable=true\n"
                        + "ftp-enable=true\n"
                        + "smart-multiplexer-route=true\n"
                        + "ip=127.0.0.1\n"
                        + "max-sessions=0\n"
                        + "ssh-username=mjt\nssh-password=SecretSsh123\nssh-port=" + sshPort + "\nssh-shell-mode=host\n"
                        + "sftp-username=sftpuser\nsftp-password=SecretSftp123\nsftp-port=auto\nsftp-root-dir=auto\nsftp-read-only=false\n"
                        + "ftp-username=ftpuser\nftp-password=SecretFtp123\nftp-port=" + ftpPort + "\nftp-root-dir=auto\nftp-passive-ports=" + passiveLow + "-" + passiveHigh + "\n",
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
                sess.addPasswordIdentity("SecretSsh123");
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
                reconnect.addPasswordIdentity("SecretSsh123");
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
            try (ClientSession sftpSess1 = client.connect("sftpuser", "127.0.0.1", activeMuxPort)
                    .verify(5, TimeUnit.SECONDS).getSession();
                 ClientSession sftpSess2 = client.connect("sftpuser", "127.0.0.1", activeMuxPort)
                         .verify(5, TimeUnit.SECONDS).getSession()) {
                sftpSess1.addPasswordIdentity("SecretSftp123");
                sftpSess1.auth().verify(5, TimeUnit.SECONDS);
                sftpSess2.addPasswordIdentity("SecretSftp123");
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

        // 3. Multiple sequential/concurrent FTP sessions through SmartMultiplexer
        for (int i = 0; i < 2; i++) {
            verifyFtpLoginAndList(activeMuxPort, "ftpuser", "SecretFtp123", "sftp-upload.txt");
        }
    }

    @Test
    void respectsSmartPlexRouteFalseAndReadOnlySftp() throws Exception {
        MjtPaths.init(tempDir.toFile());
        Files.createDirectories(tempDir.resolve("config"));

        int sshPort = findFreePort();
        int sftpPort = findFreePort();
        int ftpPort = findFreePort();

        Files.writeString(tempDir.resolve("config/server.conf"),
                "ssh-enable=true\n"
                        + "sftp-enable=true\n"
                        + "ftp-enable=true\n"
                        + "smart-multiplexer-route=false\n"
                        + "ip=127.0.0.1\n"
                        + "ssh-username=mjt\nssh-password=DirectPass1\nssh-port=" + sshPort + "\nssh-shell-mode=host\n"
                        + "sftp-username=sftp\nsftp-password=DirectPass2\nsftp-port=" + sftpPort + "\nsftp-read-only=true\n"
                        + "ftp-username=ftp\nftp-password=DirectPass3\nftp-port=" + ftpPort + "\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("sample.txt"), "read-only-check", StandardCharsets.UTF_8);

        serviceManager = new ServiceManager();
        serviceManager.start();

        assertTrue(serviceManager.getSmartMuxShellEndpoints().isEmpty(),
                "Services with smart-multiplexer-route=false must not register on SmartMultiplexer");

        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.start();
            try (ClientSession sftpSession = client.connect("sftp", "127.0.0.1", sftpPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                sftpSession.addPasswordIdentity("DirectPass2");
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
                writer.write("NLST\r\n");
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
