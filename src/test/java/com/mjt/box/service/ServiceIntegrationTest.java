package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.ServiceEndpoint;
import com.mjt.box.network.SimpleJsonParser;
import com.mjt.box.network.VirtualNetworkManager;
import org.apache.sshd.client.SshClient;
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
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
    void initializesConfigDirectoryLayoutWithoutServiceInNetworkConfig() throws Exception {
        MjtPaths.init(tempDir.toFile());

        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();

        Path configDir = tempDir.resolve("config");
        Path serviceDir = configDir.resolve("service");
        Path netConfigFile = configDir.resolve("network-config.json");
        Path sshFile = serviceDir.resolve("ssh-config.conf");
        Path sftpFile = serviceDir.resolve("sftp-config.conf");
        Path ftpFile = serviceDir.resolve("ftp-config.conf");

        assertTrue(Files.isDirectory(configDir));
        assertTrue(Files.isDirectory(serviceDir));
        assertTrue(Files.isRegularFile(netConfigFile));
        assertTrue(Files.isRegularFile(sshFile));
        assertTrue(Files.isRegularFile(sftpFile));
        assertTrue(Files.isRegularFile(ftpFile));

        String netJson = Files.readString(netConfigFile, StandardCharsets.UTF_8);
        Map<String, Object> parsedNet = SimpleJsonParser.parseObject(netJson);
        assertFalse(parsedNet.containsKey("service"), "network-config.json must not contain 'service'");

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
    void migratesLegacyNetworkConfigAndStripsServiceBlock() throws Exception {
        MjtPaths.init(tempDir.toFile());

        String legacy = "{\n"
                + "  \"enabled\": true,\n"
                + "  \"smart_multiplexer\": { \"enabled\": true, \"listen_port\": 29999 },\n"
                + "  \"service\": { \"ssh\": { \"enabled\": true, \"ip\": \"127.0.0.1\", \"listen_port\": 22 } }\n"
                + "}\n";
        Files.writeString(tempDir.resolve("network-config.json"), legacy, StandardCharsets.UTF_8);

        NetworkConfig loaded = NetworkConfig.load();
        assertEquals(29999, loaded.getSmartMultiplexerPort());
        assertTrue(loaded.getShellServices().isEmpty());

        Path migrated = tempDir.resolve("config/network-config.json");
        assertTrue(Files.isRegularFile(migrated));
        Map<String, Object> parsed = SimpleJsonParser.parseObject(Files.readString(migrated, StandardCharsets.UTF_8));
        assertFalse(parsed.containsKey("service"));
    }

    @Test
    void supportsAliasKeysForEnableAndSmartPlexRoute() throws Exception {
        MjtPaths.init(tempDir.toFile());
        ServiceConfigManager.ensureConfigLayout();

        Path sshFile = tempDir.resolve("config/service/ssh-config.conf");
        Files.writeString(sshFile,
                "enable=false\nmjt-box-route=false\nusername=u1\npassword=p1\nip=127.0.0.1\nport=2244\n",
                StandardCharsets.UTF_8);

        ServiceConfig ssh = ServiceConfigManager.load(ServiceType.SSH);
        assertFalse(ssh.isEnabled());
        assertFalse(ssh.isSmartPlexRoute());
        assertEquals("u1", ssh.getUsername());
        assertEquals("p1", ssh.getPassword());
        assertEquals(2244, ssh.getExplicitPort());
        assertFalse(ssh.isPortAuto());
    }

    @Test
    void runsSshSftpAndFtpThroughSmartMultiplexerEndToEnd() throws Exception {
        MjtPaths.init(tempDir.toFile());
        ServiceConfigManager.ensureConfigLayout();

        int sshPort = findFreePort();
        int ftpPort = findFreePort();
        int muxPort = findFreePort();
        int passiveLow = findFreePort();
        int passiveHigh = passiveLow + 5;

        Files.writeString(tempDir.resolve("config/service/ssh-config.conf"),
                "enabled=true\nsmart-multiplexer-route=true\nusername=mjt\npassword=SecretSsh123\nip=127.0.0.1\nport="
                        + sshPort + "\nshell-mode=host\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("config/service/sftp-config.conf"),
                "enabled=true\nsmart-multiplexer-route=true\nusername=sftpuser\npassword=SecretSftp123\nip=127.0.0.1\nport=auto\nroot-dir=auto\nread-only=false\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("config/service/ftp-config.conf"),
                "enabled=true\nsmart-multiplexer-route=true\nusername=ftpuser\npassword=SecretFtp123\nip=127.0.0.1\nport="
                        + ftpPort + "\nroot-dir=auto\nread-only=false\npassive-ports=" + passiveLow + "-" + passiveHigh + "\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("config/network-config.json"),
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

        // 1. Test SSH Exec & SFTP upload/download through SmartMultiplexer port
        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.start();

            try (ClientSession sshSession = client.connect("mjt", "127.0.0.1", activeMuxPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                sshSession.addPasswordIdentity("SecretSsh123");
                sshSession.auth().verify(5, TimeUnit.SECONDS);

                ByteArrayOutputStream stdout = new ByteArrayOutputStream();
                ByteArrayOutputStream stderr = new ByteArrayOutputStream();
                try (ClientChannel exec = sshSession.createExecChannel("echo MJT_SSH_OK")) {
                    exec.setOut(stdout);
                    exec.setErr(stderr);
                    exec.open().verify(5, TimeUnit.SECONDS);
                    exec.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TimeUnit.SECONDS.toMillis(8));
                }
                assertTrue(stdout.toString(StandardCharsets.UTF_8).contains("MJT_SSH_OK"),
                        "Expected echo output via SmartMultiplexer SSH, got: " + stdout + " err=" + stderr);
            }

            // 2. Test SFTP-only account cannot run SSH exec, but can upload/read files over SFTP via SmartMultiplexer
            try (ClientSession sftpSession = client.connect("sftpuser", "127.0.0.1", activeMuxPort)
                    .verify(5, TimeUnit.SECONDS).getSession()) {
                sftpSession.addPasswordIdentity("SecretSftp123");
                sftpSession.auth().verify(5, TimeUnit.SECONDS);

                try (ClientChannel blockedExec = sftpSession.createExecChannel("echo SHOULD_FAIL")) {
                    blockedExec.open().verify(5, TimeUnit.SECONDS);
                    blockedExec.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TimeUnit.SECONDS.toMillis(5));
                    Integer exitStatus = blockedExec.getExitStatus();
                    assertNotNull(exitStatus);
                    assertNotEquals(0, exitStatus);
                }

                try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(sftpSession)) {
                    byte[] payload = "hello from mjt sftp".getBytes(StandardCharsets.UTF_8);
                    try (var out = sftp.write("sftp-upload.txt")) {
                        out.write(payload);
                    }
                    try (var in = sftp.read("sftp-upload.txt")) {
                        byte[] readBack = in.readAllBytes();
                        assertArrayEquals(payload, readBack);
                    }
                }
            }
        }

        // 3. Test FTP login & PASV LIST through SmartMultiplexer port
        try (Socket ftpControl = new Socket()) {
            ftpControl.connect(new InetSocketAddress("127.0.0.1", activeMuxPort), 5000);
            ftpControl.setSoTimeout(5000);

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(ftpControl.getInputStream(), StandardCharsets.US_ASCII));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(ftpControl.getOutputStream(), StandardCharsets.US_ASCII));

            String greeting = reader.readLine();
            assertNotNull(greeting);
            assertTrue(greeting.startsWith("220"), "Expected 220 FTP greeting via SmartMultiplexer, got: " + greeting);

            writer.write("USER ftpuser\r\n");
            writer.flush();
            String userResp = reader.readLine();
            assertTrue(userResp.startsWith("331"), "Expected 331, got: " + userResp);

            writer.write("PASS SecretFtp123\r\n");
            writer.flush();
            String passResp = reader.readLine();
            assertTrue(passResp.startsWith("230"), "Expected 230 login success, got: " + passResp);

            writer.write("PASV\r\n");
            writer.flush();
            String pasvResp = reader.readLine();
            assertTrue(pasvResp.startsWith("227"), "Expected 227 PASV, got: " + pasvResp);
            int pasvPort = parsePasvPort(pasvResp);

            try (Socket dataSocket = new Socket("127.0.0.1", pasvPort)) {
                dataSocket.setSoTimeout(5000);
                writer.write("NLST\r\n");
                writer.flush();
                String openData = reader.readLine();
                assertTrue(openData.startsWith("150") || openData.startsWith("125"),
                        "Expected 150/125 data connection, got: " + openData);

                String listing = new String(dataSocket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(listing.contains("sftp-upload.txt"), "Expected sftp-upload.txt in FTP listing: " + listing);

                String transferDone = reader.readLine();
                assertTrue(transferDone.startsWith("226"), "Expected 226 transfer complete, got: " + transferDone);
            }

            writer.write("QUIT\r\n");
            writer.flush();
        }
    }

    @Test
    void respectsSmartPlexRouteFalseAndReadOnlySftp() throws Exception {
        MjtPaths.init(tempDir.toFile());
        ServiceConfigManager.ensureConfigLayout();

        int sshPort = findFreePort();
        int sftpPort = findFreePort();
        int ftpPort = findFreePort();

        Files.writeString(tempDir.resolve("config/service/ssh-config.conf"),
                "enabled=true\nsmart-multiplexer-route=false\nusername=mjt\npassword=DirectPass1\nip=127.0.0.1\nport="
                        + sshPort + "\nshell-mode=host\n",
                StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("config/service/sftp-config.conf"),
                "enabled=true\nsmart-multiplexer-route=false\nusername=sftp\npassword=DirectPass2\nip=127.0.0.1\nport="
                        + sftpPort + "\nread-only=true\n",
                StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("config/service/ftp-config.conf"),
                "enabled=true\nsmart-multiplexer-route=false\nusername=ftp\npassword=DirectPass3\nip=127.0.0.1\nport="
                        + ftpPort + "\n",
                StandardCharsets.UTF_8);

        Files.writeString(tempDir.resolve("sample.txt"), "read-only-check", StandardCharsets.UTF_8);

        serviceManager = new ServiceManager();
        serviceManager.start();

        assertTrue(serviceManager.getSmartMuxShellEndpoints().isEmpty(),
                "Services with smart-multiplexer-route=false must not register on SmartMultiplexer");

        // Direct SFTP connection works for reading, blocks writing when read-only=true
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
