package com.mjt.box.network;

import com.mjt.box.i18n.I18n;
import com.mjt.box.network.multiplexer.MiniAiEngine;
import com.mjt.box.network.multiplexer.SmartMultiplexer;
import com.mjt.box.service.ServiceConfigManager;
import com.mjt.box.service.ServiceManager;
import com.mjt.box.ui.OutputLogger;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Bộ quản lý mạng ảo MJT (MJT Virtual Network Manager).
 *
 * Chức năng chính:
 *   1. Smart Multiplexer: Điều phối TCP + UDP theo cấu hình phân cấp:
 *      - Tầng 1 (service): ssh, sftp, ftp (chờ phản hồi 2 giây)
 *      - Tầng 2 (tcp.web_port): path routing + group + web_main + listen_port=auto
 *      - Tầng 3 (tcp other): Round-Robin + Mini AI (minecraft_pc, minecraft_pe...)
 *      - Luồng UDP: tự động mở cùng cổng khi mục "udp" có dịch vụ bật
 *   2. Port Forwarding & Minecraft Router (tương thích ngược).
 *   3. Hot-Reload: Tự động theo dõi network-config.json và cập nhật realtime.
 */
public class VirtualNetworkManager {

    private NetworkConfig config;
    private final ServiceManager serviceManager;
    private volatile Consumer<NetworkConfig> configTransformer;
    private MiniAiEngine miniAi;
    private SmartMultiplexer smartMultiplexer;
    private final List<TcpForwarder> tcpForwarders = new ArrayList<>();
    private final List<UdpForwarder> udpForwarders = new ArrayList<>();
    private MinecraftRouter minecraftRouter;

    private volatile boolean started = false;
    private Thread hotReloadThread;
    private volatile boolean hotReloadRunning = false;

    public VirtualNetworkManager(NetworkConfig config) {
        this(config, null);
    }

    public VirtualNetworkManager(NetworkConfig config, ServiceManager serviceManager) {
        this.config = config;
        this.serviceManager = serviceManager;
    }

    public void setConfigTransformer(Consumer<NetworkConfig> configTransformer) {
        this.configTransformer = configTransformer;
    }

    public void start() {
        syncShellServices(this.config);
        Consumer<NetworkConfig> transformer = this.configTransformer;
        if (transformer != null) {
            transformer.accept(this.config);
        }

        if (!config.isEnabled()) {
            OutputLogger.info(I18n.t("net.disabled", NetworkConfig.CONFIG_FILE));
            return;
        }

        OutputLogger.section(I18n.t("net.section.title"), NetworkConfig.CONFIG_FILE);

        int successCount = 0;
        int failCount = 0;

        // ===== 1. KHỞI ĐỘNG MINI AI + SMART MULTIPLEXER =====
        if (config.isSmartMultiplexerEnabled()) {
            this.miniAi = new MiniAiEngine(
                config.isAiEnabled(),
                config.isAiOnlineEnabled(),
                config.getAiOnlineApiUrl(),
                config.getAiOnlineApiKey(),
                config.getAiOnlineModel()
            );

            OutputLogger.info(I18n.t("net.miniai.prefix", config.isAiEnabled()
                ? (config.isAiOnlineEnabled() ? I18n.t("net.miniai.hybrid") : I18n.t("net.miniai.offline"))
                : I18n.t("net.miniai.off")));

            try {
                this.smartMultiplexer = new SmartMultiplexer(
                    "SmartMultiplexer",
                    config.getSmartMultiplexerPort(),
                    config.getBindAddress(),
                    config.getShellServices(),
                    config.getTcpWebServices(),
                    config.getTcpOtherServices(),
                    config.getUdpWebServices(),
                    config.getUdpOtherServices(),
                    config.getSshCheckTimeoutMs(),
                    config.getWebCheckTimeoutMs(),
                    miniAi
                );
                smartMultiplexer.setPublicEndpointOverride(config.getPublicHost(), config.getPublicPort());
                smartMultiplexer.start();
                successCount++;
            } catch (IOException e) {
                OutputLogger.error(I18n.t("net.mux.fail", config.getSmartMultiplexerPort(), e.getMessage()));
                failCount++;
            }
        }

        // ===== 2. PORT FORWARDING ĐỘC LẬP (NẾU CÓ) =====
        for (PortMapping mapping : config.getMappings()) {
            if (!mapping.isEnabled()) {
                OutputLogger.info(I18n.t("net.mapping.disabled", mapping.getName()));
                continue;
            }
            if (mapping.isTcp()) {
                try {
                    TcpForwarder tcp = new TcpForwarder(
                        mapping.getName(),
                        mapping.getPublicPort(),
                        mapping.getInternalPort(),
                        config.getBindAddress()
                    );
                    tcp.start();
                    tcpForwarders.add(tcp);
                    successCount++;
                } catch (IOException e) {
                    OutputLogger.error(I18n.t("net.mapping.tcp_fail",
                        mapping.getName(), mapping.getPublicPort(), e.getMessage()));
                    failCount++;
                }
            }
            if (mapping.isUdp()) {
                try {
                    UdpForwarder udp = new UdpForwarder(
                        mapping.getName(),
                        mapping.getPublicPort(),
                        mapping.getInternalPort(),
                        config.getBindAddress()
                    );
                    udp.start();
                    udpForwarders.add(udp);
                    successCount++;
                } catch (IOException e) {
                    OutputLogger.error(I18n.t("net.mapping.udp_fail",
                        mapping.getName(), mapping.getPublicPort(), e.getMessage()));
                    failCount++;
                }
            }
        }

        // ===== 3. MINECRAFT ROUTER RIÊNG BIỆT (NẾU BẬT Ở CONFIG CŨ) =====
        if (config.isMinecraftRouterEnabled()) {
            if (startMinecraftRouter(config)) {
                successCount++;
            } else {
                failCount++;
            }
        }

        // ===== BÁO CÁO KẾT QUẢ =====
        OutputLogger.lightRule();
        if (successCount > 0) {
            OutputLogger.success(I18n.t("net.ready", successCount,
                failCount > 0 ? I18n.t("net.ready.fail_suffix", failCount) : ""));
        } else if (failCount > 0) {
            OutputLogger.error(I18n.t("net.none_started"));
        } else {
            OutputLogger.warning(I18n.t("net.none_enabled"));
        }

        this.started = true;

        if (config.isAutoReload()) {
            startHotReload();
        }
    }

    private boolean startMinecraftRouter(NetworkConfig cfg) {
        int muxPort = (smartMultiplexer != null && smartMultiplexer.isRunning())
                ? smartMultiplexer.getActualBoundPort() : -1;
        // Nếu SmartMultiplexer đã mở UDP trên cùng cổng, bỏ qua mở trùng UDP
        String effectiveType = cfg.getMinecraftRouterType();
        if (smartMultiplexer != null && smartMultiplexer.isUdpActive()
                && cfg.getMinecraftRouterPort() == smartMultiplexer.getActualBoundPort()
                && effectiveType.contains("udp")) {
            OutputLogger.info(I18n.t("net.mc.udp_mux", muxPort));
            return true;
        }
        try {
            this.minecraftRouter = new MinecraftRouter(
                cfg.getMinecraftRouterPort(),
                cfg.getBindAddress(),
                effectiveType,
                cfg.getMinecraftRoutes(),
                cfg.getMinecraftUdpTargets(),
                cfg.getMinecraftDefaultPort(),
                muxPort
            );
            minecraftRouter.start();
            return true;
        } catch (IOException e) {
            OutputLogger.error(I18n.t("net.mc.fail",
                cfg.getMinecraftRouterType(), cfg.getMinecraftRouterPort(), e.getMessage()));
            this.minecraftRouter = null;
            return false;
        }
    }

    private void syncShellServices(NetworkConfig targetConfig) {
        if (targetConfig == null || serviceManager == null) {
            return;
        }
        List<ServiceEndpoint> merged = new ArrayList<>(serviceManager.getSmartMuxShellEndpoints());
        Set<String> seenKeys = new LinkedHashSet<>();
        for (ServiceEndpoint ep : merged) {
            seenKeys.add(ep.getTargetKey());
        }
        for (ServiceEndpoint legacy : targetConfig.getShellServices()) {
            if (seenKeys.add(legacy.getTargetKey())) {
                merged.add(legacy);
            }
        }
        targetConfig.setShellServices(merged);
    }

    private void startHotReload() {
        final File configFile = new File(NetworkConfig.getConfigFilePath());
        if (!configFile.exists()) return;

        this.hotReloadRunning = true;

        this.hotReloadThread = new Thread(() -> {
            long lastModified = configFile.lastModified();
            long lastSize = configFile.length();
            String lastServiceFp = ServiceConfigManager.computeFingerprint();
            String lastGeneralFp = com.mjt.box.config.ConfigManager.computeFingerprint();

            OutputLogger.info(I18n.t("net.hotreload.watching",
                NetworkConfig.CONFIG_FILE, ServiceConfigManager.SERVICE_DIR + "/"));

            while (hotReloadRunning) {
                try {
                    int intervalSec = com.mjt.box.config.ConfigManager.getHotReloadIntervalSeconds();
                    Thread.sleep(Math.max(1, intervalSec) * 1000L);
                } catch (InterruptedException e) {
                    break;
                }

                long currentModified = configFile.lastModified();
                long currentSize = configFile.length();
                String currentServiceFp = ServiceConfigManager.computeFingerprint();
                String currentGeneralFp = com.mjt.box.config.ConfigManager.computeFingerprint();

                boolean netChanged = (currentModified != lastModified || currentSize != lastSize);
                boolean svcChanged = !currentServiceFp.equals(lastServiceFp);
                boolean genChanged = !currentGeneralFp.equals(lastGeneralFp);

                if (netChanged || svcChanged || genChanged) {
                    lastModified = currentModified;
                    lastSize = currentSize;
                    lastServiceFp = currentServiceFp;
                    lastGeneralFp = currentGeneralFp;

                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        break;
                    }

                    if (genChanged) {
                        com.mjt.box.config.ConfigManager.reloadSilent();
                        String updatedLang = I18n.normalizeLocale(
                                com.mjt.box.config.ConfigManager.get("language", ""));
                        if (updatedLang != null && !updatedLang.equals(I18n.getCurrentLocale())) {
                            I18n.setLocale(updatedLang);
                            I18n.ensureLangFiles();
                        }
                    }
                    if (svcChanged && serviceManager != null) {
                        serviceManager.reloadIfChanged();
                    }
                    if (netChanged || svcChanged) {
                        reloadConfig();
                    }
                }
            }
        }, "MJT-HotReload");

        hotReloadThread.setDaemon(true);
        hotReloadThread.start();
    }

    public synchronized void reloadAllNow() {
        com.mjt.box.config.ConfigManager.reloadSilent();
        String updatedLang = I18n.normalizeLocale(
                com.mjt.box.config.ConfigManager.get("language", ""));
        if (updatedLang != null) {
            I18n.setLocale(updatedLang);
            I18n.ensureLangFiles();
        }
        if (serviceManager != null) {
            serviceManager.reloadIfChanged();
        }
        reloadConfig();
    }

    private void reloadConfig() {
        try {
            NetworkConfig newConfig = NetworkConfig.load();
            syncShellServices(newConfig);
            Consumer<NetworkConfig> transformer = this.configTransformer;
            if (transformer != null) {
                transformer.accept(newConfig);
            }

            if (miniAi != null) {
                miniAi.updateConfig(
                    newConfig.isAiEnabled(),
                    newConfig.isAiOnlineEnabled(),
                    newConfig.getAiOnlineApiUrl(),
                    newConfig.getAiOnlineApiKey(),
                    newConfig.getAiOnlineModel()
                );
            }

            if (smartMultiplexer != null && smartMultiplexer.isRunning()) {
                smartMultiplexer.setPublicEndpointOverride(newConfig.getPublicHost(), newConfig.getPublicPort());
                smartMultiplexer.updateEndpoints(
                    newConfig.getShellServices(),
                    newConfig.getTcpWebServices(),
                    newConfig.getTcpOtherServices(),
                    newConfig.getUdpWebServices(),
                    newConfig.getUdpOtherServices(),
                    newConfig.getSshCheckTimeoutMs(),
                    newConfig.getWebCheckTimeoutMs()
                );
            }

            if (newConfig.isMinecraftRouterEnabled()) {
                if (minecraftRouter != null && minecraftRouter.isRunning()) {
                    if (!newConfig.getMinecraftRouterType().equals(minecraftRouter.getRouterType())) {
                        minecraftRouter.stop();
                        minecraftRouter = null;
                        startMinecraftRouter(newConfig);
                    } else {
                        minecraftRouter.updateRouting(
                            newConfig.getMinecraftRoutes(),
                            newConfig.getMinecraftUdpTargets(),
                            newConfig.getMinecraftDefaultPort()
                        );
                    }
                } else {
                    startMinecraftRouter(newConfig);
                }
            } else if (minecraftRouter != null) {
                minecraftRouter.stop();
                minecraftRouter = null;
            }

            this.config = newConfig;
        } catch (Exception e) {
            OutputLogger.error(I18n.t("net.hotreload.err", e.getMessage()));
        }
    }

    public void stop() {
        if (!started) return;

        OutputLogger.info(I18n.t("net.stopping"));

        hotReloadRunning = false;
        if (hotReloadThread != null) hotReloadThread.interrupt();

        if (smartMultiplexer != null) {
            smartMultiplexer.stop();
            smartMultiplexer = null;
        }

        for (TcpForwarder tcp : tcpForwarders) tcp.stop();
        tcpForwarders.clear();

        for (UdpForwarder udp : udpForwarders) udp.stop();
        udpForwarders.clear();

        if (minecraftRouter != null) {
            minecraftRouter.stop();
            minecraftRouter = null;
        }

        OutputLogger.success(I18n.t("net.stopped"));
        this.started = false;
    }

    public boolean isStarted() { return started; }

    public int getActiveMultiplexerPort() {
        return (smartMultiplexer != null && smartMultiplexer.isRunning())
                ? smartMultiplexer.getActualBoundPort() : -1;
    }

    public boolean isMultiplexerUdpActive() {
        return smartMultiplexer != null && smartMultiplexer.isUdpActive();
    }
}
