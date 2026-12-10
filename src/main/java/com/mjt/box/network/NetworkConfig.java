package com.mjt.box.network;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.i18n.I18n;
import com.mjt.box.ui.OutputLogger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Quản lý cấu hình mạng ảo MJT v4 tại config/network-config.json.
 *
 * Cấu trúc phân tầng rõ ràng:
 *   - smart_multiplexer: Cổng lắng nghe chung (TCP + UDP) & timeout kiểm tra
 *   - ai_assistant: Mini AI Offline (100% miễn phí) + Online fallback tùy chọn
 *   - tcp: Tầng 2 (nhóm dịch vụ web với web_main/path/auto + dịch vụ phẳng) + Tầng 3 (minecraft_pc, minecraft_pe, ...)
 *   - udp: Dịch vụ UDP (web_port QUIC, minecraft_pe 19132, ...) chạy song song trên cổng Multiplexer
 *
 * Lưu ý: Cấu hình dịch vụ SSH / SFTP / FTP đã được tách riêng sang thư mục config/service/.
 * Vẫn giữ tương thích ngược với các cấu hình cũ (web_ports/other_ports, port_forwarding, minecraft_router).
 */
public class NetworkConfig {

    public static final String CONFIG_FILE = "config/network.json";
    public static final String PREVIOUS_CONFIG_FILE = "config/network-config.json";
    public static final String LEGACY_CONFIG_FILE = "network-config.json";

    // ===== Cấu hình chung =====
    private boolean enabled;
    private String bindAddress;
    private boolean autoReload;

    // ===== SMART MULTIPLEXER =====
    private boolean smartMultiplexerEnabled;
    private boolean sharePaperPort;
    private int smartMultiplexerPort;
    private String publicHost;
    private int publicPort;
    private int sshCheckTimeoutMs;
    private int webCheckTimeoutMs;

    // ===== NHÓM DỊCH VỤ PHÂN CẤP MỚI =====
    private List<ServiceEndpoint> shellServices;     // service.ssh, sftp, ftp...
    private List<ServiceEndpoint> tcpWebServices;    // tcp.web_port.*
    private List<ServiceEndpoint> tcpOtherServices;  // tcp.minecraft_pc, minecraft_pe...
    private List<ServiceEndpoint> udpWebServices;    // udp.web_port.*
    private List<ServiceEndpoint> udpOtherServices;  // udp.minecraft_pe, ...

    // ===== MINI AI ASSISTANT =====
    private boolean aiEnabled;
    private boolean aiOnlineEnabled;
    private String aiOnlineApiUrl;
    private String aiOnlineApiKey;
    private String aiOnlineModel;

    // ===== TƯƠNG THÍCH NGƯỢC =====
    private List<PortMapping> mappings;
    private boolean minecraftRouterEnabled;
    private String minecraftRouterType;
    private int minecraftRouterPort;
    private Map<String, Integer> minecraftRoutes;
    private List<Integer> minecraftUdpTargets;
    private int minecraftDefaultPort;

    public NetworkConfig() {
        this.enabled = false;
        this.bindAddress = "0.0.0.0";
        this.autoReload = true;

        this.smartMultiplexerEnabled = true;
        this.sharePaperPort = true;
        this.smartMultiplexerPort = 25565;
        this.publicHost = "auto";
        this.publicPort = -1;
        this.sshCheckTimeoutMs = 2000;
        this.webCheckTimeoutMs = 2500;

        this.shellServices = new ArrayList<>();
        this.tcpWebServices = new ArrayList<>();
        this.tcpOtherServices = new ArrayList<>();
        this.udpWebServices = new ArrayList<>();
        this.udpOtherServices = new ArrayList<>();

        this.aiEnabled = true;
        this.aiOnlineEnabled = false;
        this.aiOnlineApiUrl = "";
        this.aiOnlineApiKey = "";
        this.aiOnlineModel = "gpt-4o-mini";

        this.mappings = new ArrayList<>();
        this.minecraftRouterEnabled = false;
        this.minecraftRouterType = "tcp";
        this.minecraftRouterPort = 25000;
        this.minecraftRoutes = new LinkedHashMap<>();
        this.minecraftUdpTargets = new ArrayList<>();
        this.minecraftDefaultPort = 25565;
    }

    public static File ensureConfigFile() {
        File configFile = MjtPaths.resolve(CONFIG_FILE);
        File parent = configFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        if (!configFile.exists()) {
            File prevFile = MjtPaths.resolve(PREVIOUS_CONFIG_FILE);
            File legacyFile = MjtPaths.resolve(LEGACY_CONFIG_FILE);
            if (prevFile.isFile()) {
                migrateLegacyConfig(prevFile, configFile, PREVIOUS_CONFIG_FILE + ".bak");
            } else if (legacyFile.isFile()) {
                migrateLegacyConfig(legacyFile, configFile, LEGACY_CONFIG_FILE + ".bak");
            } else {
                OutputLogger.warning(I18n.t("netcfg.not_found", CONFIG_FILE));
                createDefaultConfig();
            }
        }
        return configFile;
    }

    public static NetworkConfig load() {
        File configFile = ensureConfigFile();
        return loadFromExistingFile(configFile);
    }

    private static void migrateLegacyConfig(File legacyFile, File targetFile, String backupFileName) {
        try {
            String raw = Files.readString(legacyFile.toPath(), StandardCharsets.UTF_8);
            Map<String, Object> root = SimpleJsonParser.parseObject(raw);
            boolean hadService = root.remove("service") != null;
            String migratedJson = toPrettyJson(root, 0) + "\n";
            Files.writeString(targetFile.toPath(), migratedJson, StandardCharsets.UTF_8);

            File backup = new File(legacyFile.getParentFile(), backupFileName);
            if (!backup.exists()) {
                legacyFile.renameTo(backup);
            }
            OutputLogger.success(I18n.t("netcfg.migrated", targetFile.getPath(),
                    hadService ? I18n.t("netcfg.migrated_svc_note") : ""));
        } catch (Exception e) {
            OutputLogger.warning(I18n.t("netcfg.migrate_fail",
                    legacyFile.getPath(), e.getMessage(), CONFIG_FILE));
            createDefaultConfig();
        }
    }

    private static NetworkConfig loadFromExistingFile(File configFile) {
        try {
            String json = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
            return parse(json);
        } catch (Exception e) {
            OutputLogger.error(I18n.t("netcfg.read_err", e.getMessage()));
            return new NetworkConfig();
        }
    }

    public static String getConfigFilePath() {
        return MjtPaths.resolve(CONFIG_FILE).getPath();
    }

    // ==========================================
    // PHÂN TÍCH JSON CÓ CẤU TRÚC
    // ==========================================

    private static NetworkConfig parse(String rawJson) {
        Map<String, Object> root = SimpleJsonParser.parseObject(rawJson);
        NetworkConfig config = new NetworkConfig();

        config.enabled = getBool(root, "enabled", config.enabled);
        config.bindAddress = getStr(root, "bind_address", config.bindAddress);
        config.autoReload = getBool(root, "auto_reload", config.autoReload);

        // ===== 1. Smart Multiplexer =====
        Map<String, Object> muxMap = getMap(root, "smart_multiplexer");
        if (muxMap != null) {
            config.smartMultiplexerEnabled = getBool(muxMap, "enabled", config.smartMultiplexerEnabled);
            config.sharePaperPort = getBool(muxMap, "share_paper_port", config.sharePaperPort);
            config.smartMultiplexerPort = getPort(muxMap, "listen_port", config.smartMultiplexerPort);
            config.publicHost = getStr(muxMap, "public_host", config.publicHost);
            config.publicPort = isAutoValue(muxMap.get("public_port")) ? -1 : getPort(muxMap, "public_port", -1);
            config.sshCheckTimeoutMs = getInt(muxMap, "ssh_check_timeout_ms", config.sshCheckTimeoutMs);
            config.webCheckTimeoutMs = getInt(muxMap, "web_check_timeout_ms", config.webCheckTimeoutMs);

            // Tương thích ngược nếu còn mảng cổng trong smart_multiplexer
            addLegacyPorts(getIntList(muxMap, "shell_ports"), ServiceEndpoint.Category.SHELL, "tcp",
                    "legacy-shell", config.shellServices);
            addLegacyPorts(getIntList(muxMap, "web_ports"), ServiceEndpoint.Category.WEB, "tcp",
                    "legacy-web", config.tcpWebServices);
            addLegacyPorts(getIntList(muxMap, "minecraft_pe"), ServiceEndpoint.Category.OTHER, "tcp",
                    "minecraft_pe", config.tcpOtherServices);
            addLegacyPorts(getIntList(muxMap, "other_ports"), ServiceEndpoint.Category.OTHER, "tcp",
                    "legacy-other", config.tcpOtherServices);
        }

        // ===== 2. Mục 'service' đã được tách sang config/service/ =====
        if (root.containsKey("service")) {
            OutputLogger.info(I18n.t("netcfg.service_moved", CONFIG_FILE));
        }

        // ===== 3. AI Assistant =====
        Map<String, Object> aiMap = getMap(root, "ai_assistant");
        if (aiMap != null) {
            config.aiEnabled = getBool(aiMap, "enabled", config.aiEnabled);
            config.aiOnlineEnabled = getBool(aiMap, "online_enabled", config.aiOnlineEnabled);
            config.aiOnlineApiUrl = getStr(aiMap, "online_api_url", config.aiOnlineApiUrl);
            config.aiOnlineApiKey = getStr(aiMap, "online_api_key", config.aiOnlineApiKey);
            config.aiOnlineModel = getStr(aiMap, "online_model", config.aiOnlineModel);
        }

        // ===== 4. TCP Section (web_port + minecraft_pc/pe + dịch vụ khác) =====
        Map<String, Object> tcpMap = getMap(root, "tcp");
        if (tcpMap != null) {
            parseTransportSection(tcpMap, "tcp", config.tcpWebServices,
                    config.tcpOtherServices, config.udpWebServices, config.udpOtherServices);
        }

        // ===== 5. UDP Section (web_port QUIC + minecraft_pe + dịch vụ UDP khác) =====
        Map<String, Object> udpMap = getMap(root, "udp");
        if (udpMap != null) {
            parseTransportSection(udpMap, "udp", config.udpWebServices,
                    config.udpOtherServices, config.tcpWebServices, config.tcpOtherServices);
        }

        // Giải quyết "listen_port": "auto" theo dịch vụ cha / tên dịch vụ / web_main cho Web TCP & UDP
        resolveWebAutoPorts(config.tcpWebServices);
        resolveWebAutoPorts(config.udpWebServices);

        // ===== 6. Legacy Port Forwarding =====
        List<Object> pfList = getList(root, "port_forwarding");
        if (pfList != null) {
            for (Object o : pfList) {
                Map<String, Object> m = asMap(o);
                if (m == null) continue;
                config.mappings.add(new PortMapping(
                        getStr(m, "name", "mapping"),
                        getInt(m, "public_port", 0),
                        getInt(m, "internal_port", 0),
                        getStr(m, "protocol", "tcp"),
                        getBool(m, "enabled", false)));
            }
        }

        // ===== 7. Legacy Minecraft Router =====
        Map<String, Object> mcMap = getMap(root, "minecraft_router");
        if (mcMap != null) {
            config.minecraftRouterEnabled = getBool(mcMap, "enabled", false);
            config.minecraftRouterType = getStr(mcMap, "type", "tcp").trim().toLowerCase(Locale.ROOT);
            config.minecraftRouterPort = getPort(mcMap, "listen_port", 25000);
            config.minecraftDefaultPort = getPort(mcMap, "default_port", 25565);

            List<Object> routes = getList(mcMap, "routes");
            if (routes != null) {
                for (Object o : routes) {
                    Map<String, Object> r = asMap(o);
                    if (r == null) continue;
                    String host = getStr(r, "hostname", "");
                    int targetPort = getInt(r, "target_port", -1);
                    String rType = getStr(r, "type", config.minecraftRouterType).trim().toLowerCase(Locale.ROOT);
                    if (targetPort <= 0) continue;
                    boolean isUdp = rType.contains("udp") || "both".equals(rType);
                    boolean isTcp = rType.contains("tcp") || "both".equals(rType) || rType.isEmpty();
                    if (isTcp && !host.isEmpty()) config.minecraftRoutes.put(host, targetPort);
                    if (isUdp && !config.minecraftUdpTargets.contains(targetPort)) {
                        config.minecraftUdpTargets.add(targetPort);
                    }
                }
            }
        }

        return config;
    }

    /**
     * Phân tích một khối "tcp" hoặc "udp" gồm dịch vụ web lồng nhóm (vd: web_a -> sub_weba, about),
     * dịch vụ web phẳng (vd: vscode), khối web_port truyền thống và các dịch vụ TCP/UDP khác.
     */
    private static void parseTransportSection(Map<String, Object> section, String defaultTransport,
                                              List<ServiceEndpoint> primaryWeb, List<ServiceEndpoint> primaryOther,
                                              List<ServiceEndpoint> crossWeb, List<ServiceEndpoint> crossOther) {
        for (Map.Entry<String, Object> entry : SimpleJsonParser.entriesOf(section)) {
            String key = entry.getKey();
            Map<String, Object> valMap = asMap(entry.getValue());
            if (valMap == null) continue;

            if ("web_port".equalsIgnoreCase(key) || "web_ports".equalsIgnoreCase(key)) {
                parseWebContainer(valMap, "", defaultTransport, true, primaryWeb, crossWeb);
            } else if (isWebGroupContainer(valMap)) {
                parseWebContainer(valMap, key, defaultTransport, true, primaryWeb, crossWeb);
            } else if (isDirectWebLeaf(key, valMap)) {
                parseWebLeaf(key, "", valMap, defaultTransport, true, primaryWeb, crossWeb);
            } else {
                // Bất kỳ dịch vụ phi-web nào khác trong tcp / udp (minecraft_pc, minecraft_pe, custom...)
                boolean defaultEnabled = !(MjtPaths.isPluginMode() && isMinecraftEndpointKey(key));
                if (!getBool(valMap, "enabled", defaultEnabled)) continue;
                String rawType = getStr(valMap, "type", defaultTransport).trim().toLowerCase(Locale.ROOT);
                boolean portAuto = isAutoValue(valMap.get("listen_port"));
                int port = portAuto ? -1 : getPort(valMap, "listen_port", -1);
                if (port <= 0) port = getPort(valMap, "port", -1);
                String ip = getStr(valMap, "ip", "127.0.0.1");
                if (port <= 0 && !portAuto) continue;

                ServiceEndpoint ep = new ServiceEndpoint(
                        key, ServiceEndpoint.Category.OTHER, true,
                        ip, port, portAuto, defaultTransport, false, "/");
                primaryOther.add(ep);

                if ("both".equals(rawType) || "tcp/udp".equals(rawType) || "tcp+udp".equals(rawType)) {
                    crossOther.add(ep);
                }
            }
        }
    }

    private static boolean isWebGroupContainer(Map<String, Object> valMap) {
        for (Map.Entry<String, Object> child : SimpleJsonParser.entriesOf(valMap)) {
            if (child.getValue() instanceof Map) {
                return true;
            }
        }
        return !valMap.containsKey("listen_port") && !valMap.containsKey("port");
    }

    private static boolean isDirectWebLeaf(String key, Map<String, Object> valMap) {
        if (valMap.containsKey("path") || valMap.containsKey("web_main")) {
            return true;
        }
        String rawType = getStr(valMap, "type", "").trim().toLowerCase(Locale.ROOT);
        if (rawType.contains("http") || rawType.contains("ws")) {
            return true;
        }
        String lowerKey = key != null ? key.trim().toLowerCase(Locale.ROOT) : "";
        return lowerKey.startsWith("web");
    }

    private static void parseWebContainer(Map<String, Object> container, String parentService,
                                          String defaultTransport, boolean parentEnabled,
                                          List<ServiceEndpoint> primaryWeb, List<ServiceEndpoint> crossWeb) {
        boolean containerEnabled = parentEnabled && getBool(container, "enabled", true);
        boolean addedAny = false;

        for (Map.Entry<String, Object> child : SimpleJsonParser.entriesOf(container)) {
            Map<String, Object> childMap = asMap(child.getValue());
            if (childMap == null) continue;

            if (hasChildObject(childMap)) {
                parseWebContainer(childMap, child.getKey(), defaultTransport, containerEnabled, primaryWeb, crossWeb);
            } else {
                parseWebLeaf(child.getKey(), parentService, childMap, defaultTransport, containerEnabled, primaryWeb, crossWeb);
            }
            addedAny = true;
        }

        if (!addedAny && parentService != null && !parentService.isEmpty() && !containerEnabled) {
            primaryWeb.add(new ServiceEndpoint(
                    "", parentService, ServiceEndpoint.Category.WEB, false,
                    "127.0.0.1", -1, false, defaultTransport, false, "/"));
        }
    }

    private static boolean hasChildObject(Map<String, Object> map) {
        for (Map.Entry<String, Object> child : SimpleJsonParser.entriesOf(map)) {
            if (child.getValue() instanceof Map) {
                return true;
            }
        }
        return false;
    }

    private static void parseWebLeaf(String name, String parentService, Map<String, Object> w,
                                     String defaultTransport, boolean parentEnabled,
                                     List<ServiceEndpoint> primaryWeb, List<ServiceEndpoint> crossWeb) {
        boolean effectiveEnabled = parentEnabled && getBool(w, "enabled", true);
        String rawType = getStr(w, "type", defaultTransport).trim().toLowerCase(Locale.ROOT);
        boolean portAuto = isAutoValue(w.get("listen_port"));
        int port = portAuto ? -1 : getPort(w, "listen_port", -1);
        if (port <= 0 && !portAuto) {
            port = getPort(w, "port", -1);
        }
        String ip = getStr(w, "ip", "127.0.0.1");
        boolean webMain = getBool(w, "web_main", false);
        String path = getStr(w, "path", "/");

        ServiceEndpoint ep = new ServiceEndpoint(
                name, parentService, ServiceEndpoint.Category.WEB, effectiveEnabled,
                ip, port, portAuto, defaultTransport, webMain, path);
        primaryWeb.add(ep);

        if ("both".equals(rawType) || "tcp/udp".equals(rawType) || "tcp+udp".equals(rawType)) {
            crossWeb.add(ep);
        }
    }

    /**
     * Giải quyết "listen_port": "auto" dựa theo dịch vụ cha (vd: web_a), tên dịch vụ và web_main.
     */
    private static void resolveWebAutoPorts(List<ServiceEndpoint> webList) {
        if (webList == null || webList.isEmpty()) return;

        Map<String, ServiceEndpoint> parentAnchor = new LinkedHashMap<>();
        Map<String, ServiceEndpoint> fallbackParentMainAnchor = new LinkedHashMap<>();
        Map<String, ServiceEndpoint> sameNameAnchor = new LinkedHashMap<>();
        ServiceEndpoint globalMain = null;

        for (ServiceEndpoint ep : webList) {
            if (ep.getPort() <= 0) continue;

            if (ep.isWebMain() && !ep.getParentService().isEmpty()) {
                fallbackParentMainAnchor.putIfAbsent(
                        ep.getParentService().toLowerCase(Locale.ROOT), ep);
            }

            if (!ep.isEnabled()) continue;

            if (ep.isWebMain() && globalMain == null) {
                globalMain = ep;
            }
            if (!ep.getParentService().isEmpty()) {
                String pKey = ep.getParentService().toLowerCase(Locale.ROOT);
                ServiceEndpoint existing = parentAnchor.get(pKey);
                if (existing == null || (!existing.isWebMain() && ep.isWebMain())) {
                    parentAnchor.put(pKey, ep);
                }
            } else if (!ep.getName().isEmpty()) {
                String nKey = ep.getName().toLowerCase(Locale.ROOT);
                ServiceEndpoint existing = sameNameAnchor.get(nKey);
                if (existing == null || (!existing.isWebMain() && ep.isWebMain())) {
                    sameNameAnchor.put(nKey, ep);
                }
            }
        }

        for (ServiceEndpoint ep : webList) {
            if (!ep.isEnabled() || ep.getPort() > 0) continue;

            ServiceEndpoint anchor = null;
            if (!ep.getParentService().isEmpty()) {
                String pKey = ep.getParentService().toLowerCase(Locale.ROOT);
                anchor = parentAnchor.get(pKey);
                if (anchor == null) {
                    anchor = fallbackParentMainAnchor.get(pKey);
                }
            }
            if (anchor == null && ep.getParentService().isEmpty() && !ep.getName().isEmpty()) {
                anchor = sameNameAnchor.get(ep.getName().toLowerCase(Locale.ROOT));
            }
            if (anchor == null) {
                anchor = globalMain;
            }

            if (anchor != null && anchor.getPort() > 0) {
                ep.setResolvedPort(anchor.getPort());
                if ("127.0.0.1".equals(ep.getIp()) && !"127.0.0.1".equals(anchor.getIp())) {
                    ep.setResolvedIp(anchor.getIp());
                }
            }
        }
    }

    private static void addLegacyPorts(List<Integer> ports, ServiceEndpoint.Category cat,
                                       String transport, String prefix, List<ServiceEndpoint> dest) {
        for (int p : ports) {
            if (p <= 0) continue;
            boolean exists = dest.stream().anyMatch(e -> e.getPort() == p && "127.0.0.1".equals(e.getIp()));
            if (!exists) {
                dest.add(new ServiceEndpoint(prefix + "-" + p, cat, true, "127.0.0.1",
                        p, false, transport, dest.isEmpty() && cat == ServiceEndpoint.Category.WEB, "/"));
            }
        }
    }

    private static boolean isMinecraftEndpointKey(String key) {
        if (key == null) return false;
        String lower = key.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("minecraft") || lower.contains("nethernet");
    }

    // ==========================================
    // TẠO CẤU HÌNH MẪU CHUẨN JSON
    // ==========================================

    public static void createDefaultConfig() {
        boolean defaultMcEnabled = !MjtPaths.isPluginMode();
        String defaultJson = "{\n" +
                "  \"enabled\": true,\n" +
                "  \"bind_address\": \"0.0.0.0\",\n" +
                "  \"auto_reload\": true,\n" +
                "\n" +
                "  \"smart_multiplexer\": {\n" +
                "    \"enabled\": true,\n" +
                "    \"share_paper_port\": true,\n" +
                "    \"listen_port\": 25565,\n" +
                "    \"public_host\": \"auto\",\n" +
                "    \"public_port\": \"auto\",\n" +
                "    \"ssh_check_timeout_ms\": 2000,\n" +
                "    \"web_check_timeout_ms\": 2500\n" +
                "  },\n" +
                "\n" +
                "  \"ai_assistant\": {\n" +
                "    \"enabled\": true,\n" +
                "    \"online_enabled\": false,\n" +
                "    \"online_api_url\": \"\",\n" +
                "    \"online_api_key\": \"\",\n" +
                "    \"online_model\": \"gpt-4o-mini\"\n" +
                "  },\n" +
                "\n" +
                "  \"tcp\": {\n" +
                "    \"web_a\": {\n" +
                "      \"sub_weba\": {\n" +
                "        \"enabled\": true,\n" +
                "        \"web_main\": true,\n" +
                "        \"type\": \"tcp\",\n" +
                "        \"ip\": \"127.0.0.1\",\n" +
                "        \"listen_port\": 8081,\n" +
                "        \"path\": \"/\"\n" +
                "      },\n" +
                "      \"about\": {\n" +
                "        \"enabled\": true,\n" +
                "        \"web_main\": false,\n" +
                "        \"type\": \"tcp\",\n" +
                "        \"listen_port\": \"auto\",\n" +
                "        \"path\": \"/about\"\n" +
                "      }\n" +
                "    },\n" +
                "    \"vscode\": {\n" +
                "      \"enabled\": false,\n" +
                "      \"web_main\": false,\n" +
                "      \"type\": \"tcp\",\n" +
                "      \"ip\": \"127.0.0.1\",\n" +
                "      \"listen_port\": 3000,\n" +
                "      \"path\": \"/\"\n" +
                "    },\n" +
                "    \"minecraft_pc\": {\n" +
                "      \"enabled\": " + defaultMcEnabled + ",\n" +
                "      \"type\": \"tcp\",\n" +
                "      \"ip\": \"127.0.0.1\",\n" +
                "      \"listen_port\": 25566\n" +
                "    },\n" +
                "    \"minecraft_pe\": {\n" +
                "      \"enabled\": " + defaultMcEnabled + ",\n" +
                "      \"type\": \"tcp\",\n" +
                "      \"ip\": \"127.0.0.1\",\n" +
                "      \"listen_port\": 19132\n" +
                "    }\n" +
                "  },\n" +
                "\n" +
                "  \"udp\": {\n" +
                "    \"web_port\": {},\n" +
                "    \"minecraft_pe\": {\n" +
                "      \"enabled\": " + defaultMcEnabled + ",\n" +
                "      \"type\": \"udp\",\n" +
                "      \"ip\": \"127.0.0.1\",\n" +
                "      \"listen_port\": 19132\n" +
                "    }\n" +
                "  }\n" +
                "}\n";

        File outFile = MjtPaths.resolve(CONFIG_FILE);
        if (outFile.getParentFile() != null) {
            outFile.getParentFile().mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(defaultJson.getBytes(StandardCharsets.UTF_8));
            OutputLogger.success(I18n.t("netcfg.created", outFile.getPath()));
        } catch (IOException e) {
            OutputLogger.error(I18n.t("netcfg.write_err", e.getMessage()));
        }
    }

    // ==========================================
    // TIỆN ÍCH TRÍCH XUẤT JSON AN TOÀN
    // ==========================================

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return (obj instanceof Map) ? (Map<String, Object>) obj : null;
    }

    private static Map<String, Object> getMap(Map<String, Object> map, String key) {
        return asMap(map.get(key));
    }

    @SuppressWarnings("unchecked")
    private static List<Object> getList(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return (v instanceof List) ? (List<Object>) v : null;
    }

    private static List<Integer> getIntList(Map<String, Object> map, String key) {
        List<Integer> res = new ArrayList<>();
        List<Object> list = getList(map, key);
        if (list != null) {
            for (Object item : list) {
                if (item instanceof Number) {
                    res.add(((Number) item).intValue());
                } else if (item instanceof String) {
                    try { res.add(Integer.parseInt(((String) item).trim())); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return res;
    }

    private static boolean getBool(Map<String, Object> map, String key, boolean fallback) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean(((String) v).trim());
        return fallback;
    }

    private static String getStr(Map<String, Object> map, String key, String fallback) {
        Object v = map.get(key);
        return v != null ? String.valueOf(v) : fallback;
    }

    private static int getInt(Map<String, Object> map, String key, int fallback) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static int getPort(Map<String, Object> map, String key, int fallback) {
        return getInt(map, key, fallback);
    }

    private static boolean isAutoValue(Object v) {
        return v instanceof String && "auto".equalsIgnoreCase(((String) v).trim());
    }

    @SuppressWarnings("unchecked")
    private static String toPrettyJson(Object val, int indent) {
        String pad = "  ".repeat(Math.max(0, indent));
        String childPad = "  ".repeat(Math.max(0, indent + 1));
        if (val == null) {
            return "null";
        }
        if (val instanceof Boolean || val instanceof Number) {
            return String.valueOf(val);
        }
        if (val instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) val;
            List<Map.Entry<String, Object>> entries = SimpleJsonParser.entriesOf(map);
            if (entries.isEmpty()) return "{}";
            StringBuilder sb = new StringBuilder("{\n");
            int i = 0;
            for (Map.Entry<String, Object> entry : entries) {
                sb.append(childPad).append('"').append(escapeJson(entry.getKey())).append("\": ")
                        .append(toPrettyJson(entry.getValue(), indent + 1));
                if (++i < entries.size()) sb.append(',');
                sb.append('\n');
            }
            sb.append(pad).append('}');
            return sb.toString();
        }
        if (val instanceof List) {
            List<Object> list = (List<Object>) val;
            if (list.isEmpty()) return "[]";
            StringBuilder sb = new StringBuilder("[\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append(childPad).append(toPrettyJson(list.get(i), indent + 1));
                if (i + 1 < list.size()) sb.append(',');
                sb.append('\n');
            }
            sb.append(pad).append(']');
            return sb.toString();
        }
        return "\"" + escapeJson(String.valueOf(val)) + "\"";
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    // ==========================================
    // GETTERS
    // ==========================================

    public boolean isEnabled() { return enabled; }
    public String getBindAddress() { return bindAddress; }
    public void setBindAddress(String bindAddress) { this.bindAddress = bindAddress; }
    public boolean isAutoReload() { return autoReload; }

    public boolean isSmartMultiplexerEnabled() { return smartMultiplexerEnabled; }
    public boolean isSharePaperPort() { return sharePaperPort; }
    public void setSharePaperPort(boolean sharePaperPort) { this.sharePaperPort = sharePaperPort; }
    public int getSmartMultiplexerPort() { return smartMultiplexerPort; }
    public void setSmartMultiplexerPort(int smartMultiplexerPort) { this.smartMultiplexerPort = smartMultiplexerPort; }
    public String getPublicHost() { return publicHost; }
    public int getPublicPort() { return publicPort; }
    public void setPublicPort(int publicPort) { this.publicPort = publicPort; }
    public int getSshCheckTimeoutMs() { return sshCheckTimeoutMs; }
    public int getWebCheckTimeoutMs() { return webCheckTimeoutMs; }

    public List<ServiceEndpoint> getShellServices() { return shellServices; }
    public void setShellServices(List<ServiceEndpoint> shellServices) {
        this.shellServices = shellServices != null ? new ArrayList<>(shellServices) : new ArrayList<>();
    }
    public List<ServiceEndpoint> getTcpWebServices() { return tcpWebServices; }
    public List<ServiceEndpoint> getTcpOtherServices() { return tcpOtherServices; }
    public List<ServiceEndpoint> getUdpWebServices() { return udpWebServices; }
    public List<ServiceEndpoint> getUdpOtherServices() { return udpOtherServices; }

    public boolean isAiEnabled() { return aiEnabled; }
    public boolean isAiOnlineEnabled() { return aiOnlineEnabled; }
    public String getAiOnlineApiUrl() { return aiOnlineApiUrl; }
    public String getAiOnlineApiKey() { return aiOnlineApiKey; }
    public String getAiOnlineModel() { return aiOnlineModel; }

    public List<PortMapping> getMappings() { return mappings; }
    public boolean isMinecraftRouterEnabled() { return minecraftRouterEnabled; }
    public String getMinecraftRouterType() { return minecraftRouterType; }
    public int getMinecraftRouterPort() { return minecraftRouterPort; }
    public void setMinecraftRouterPort(int minecraftRouterPort) { this.minecraftRouterPort = minecraftRouterPort; }
    public Map<String, Integer> getMinecraftRoutes() { return minecraftRoutes; }
    public List<Integer> getMinecraftUdpTargets() { return minecraftUdpTargets; }
    public int getMinecraftDefaultPort() { return minecraftDefaultPort; }
}
