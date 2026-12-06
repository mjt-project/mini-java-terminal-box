package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.network.ServiceEndpoint;
import com.mjt.box.ui.ConsoleColors;
import com.mjt.box.ui.OutputLogger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bộ điều phối vòng đời cho các dịch vụ tích hợp (SSH, SFTP, FTP).
 * - Đọc cấu hình từ config/service.conf
 * - Tự động khởi chạy các dịch vụ có *-enable=true khi MJT Box khởi động
 * - Xuất danh sách ServiceEndpoint cho SmartMultiplexer khi smart-multiplexer-route=true
 * - Hỗ trợ Hot-Reload khi config/service.conf thay đổi
 */
public class ServiceManager {

    private static final String HOST_KEY_RELATIVE_PATH = "config/.keys/ssh_host_key.ser";

    private Map<ServiceType, ServiceConfig> currentConfigs = new EnumMap<>(ServiceType.class);
    private String lastConfigFingerprint = "";

    private EmbeddedSshSftpServer primarySshServer;
    private EmbeddedSshSftpServer dedicatedSftpServer;
    private EmbeddedFtpServer ftpServer;

    private volatile boolean started = false;

    public synchronized void start() {
        stopInternal(false);

        ServiceConfigManager.ensureConfigLayout();
        Map<ServiceType, ServiceConfig> loaded = ServiceConfigManager.loadAll();
        this.currentConfigs = loaded;
        this.lastConfigFingerprint = ServiceConfigManager.computeFingerprint();

        ServiceConfig ssh = loaded.get(ServiceType.SSH);
        ServiceConfig sftp = loaded.get(ServiceType.SFTP);
        ServiceConfig ftp = loaded.get(ServiceType.FTP);

        boolean anyEnabled = (ssh != null && ssh.isEnabled())
                || (sftp != null && sftp.isEnabled())
                || (ftp != null && ftp.isEnabled());
        if (!anyEnabled) {
            OutputLogger.info("Dịch vụ tích hợp (SSH/SFTP/FTP): tất cả đang tắt trong config/service.conf.");
            this.started = true;
            return;
        }

        System.out.println(ConsoleColors.CYAN + "--------------------------------------------------" + ConsoleColors.RESET);
        System.out.println(ConsoleColors.CYAN + "       MJT Built-in Services (SSH / SFTP / FTP)   " + ConsoleColors.RESET);
        System.out.println(ConsoleColors.CYAN + "--------------------------------------------------" + ConsoleColors.RESET);

        Set<Integer> usedPorts = new HashSet<>();
        Path hostKeyPath = MjtPaths.resolve(HOST_KEY_RELATIVE_PATH).toPath();

        boolean shareSshAndSftp = canShareSshAndSftpPort(ssh, sftp);
        if (ssh != null && ssh.isEnabled()) {
            Set<Integer> sshExcluded = new HashSet<>(usedPorts);
            if (!shareSshAndSftp && sftp != null && sftp.isEnabled() && !sftp.isPortAuto()) {
                sshExcluded.add(sftp.getExplicitPort());
            }
            if (ftp != null && ftp.isEnabled() && !ftp.isPortAuto()) {
                sshExcluded.add(ftp.getExplicitPort());
            }
            try {
                EmbeddedSshSftpServer server = new EmbeddedSshSftpServer(
                        ssh, shareSshAndSftp ? sftp : null, hostKeyPath, sshExcluded);
                server.start();
                this.primarySshServer = server;
                usedPorts.add(server.getActualBoundPort());
                logServiceStarted(ssh, server.getActualBoundIp(), server.getActualBoundPort(),
                        shareSshAndSftp ? "SSH + SFTP" : "SSH");
                if (shareSshAndSftp) {
                    logServiceStarted(sftp, server.getActualBoundIp(), server.getActualBoundPort(),
                            "SFTP (gắn chung cổng SSH)");
                }
            } catch (IOException e) {
                OutputLogger.error("Không thể khởi động SSH" + (shareSshAndSftp ? "+SFTP" : "")
                        + ": " + e.getMessage());
            }
        }

        if (sftp != null && sftp.isEnabled() && !shareSshAndSftp) {
            Set<Integer> sftpExcluded = new HashSet<>(usedPorts);
            if (ftp != null && ftp.isEnabled() && !ftp.isPortAuto()) {
                sftpExcluded.add(ftp.getExplicitPort());
            }
            try {
                EmbeddedSshSftpServer sftpOnly = new EmbeddedSshSftpServer(
                        null, sftp, hostKeyPath, sftpExcluded);
                sftpOnly.start();
                this.dedicatedSftpServer = sftpOnly;
                usedPorts.add(sftpOnly.getActualBoundPort());
                logServiceStarted(sftp, sftpOnly.getActualBoundIp(), sftpOnly.getActualBoundPort(), "SFTP");
            } catch (IOException e) {
                OutputLogger.error("Không thể khởi động SFTP: " + e.getMessage());
            }
        }

        if (ftp != null && ftp.isEnabled()) {
            try {
                EmbeddedFtpServer ftpSrv = new EmbeddedFtpServer(ftp, usedPorts);
                ftpSrv.start();
                this.ftpServer = ftpSrv;
                usedPorts.add(ftpSrv.getActualBoundPort());
                logServiceStarted(ftp, ftpSrv.getActualBoundIp(), ftpSrv.getActualBoundPort(), "FTP");
                if (ftp.isSmartPlexRoute()) {
                    OutputLogger.info("[FTP] Lưu ý FileZilla: FTP Passive cần mở thêm dải cổng "
                            + ("auto".equalsIgnoreCase(ftp.getPassivePorts()) ? "21200-21250" : ftp.getPassivePorts())
                            + " trên tường lửa/VPS; nếu server chỉ có 1 cổng duy nhất, hãy dùng SFTP (sftp://) trên FileZilla với cùng cổng SmartPlex.");
                }
            } catch (IOException e) {
                OutputLogger.error("Không thể khởi động FTP: " + e.getMessage());
            }
        }

        if (ssh != null && ssh.isEnabled() && sftp != null && sftp.isEnabled()
                && !shareSshAndSftp && ssh.isSmartPlexRoute() && sftp.isSmartPlexRoute()) {
            OutputLogger.warning("Lưu ý: SSH và SFTP đang chạy ở 2 cổng khác nhau nhưng đều bật smart-multiplexer-route=true. "
                    + "Vì SSH và SFTP dùng chung giao thức khởi tạo 'SSH-2.0-', Smart Multiplexer sẽ chuyển mọi kết nối SSH/SFTP vào cổng SSH ("
                    + (primarySshServer != null ? primarySshServer.getActualBoundPort() : "?") + "). "
                    + "Đặt port=auto cho cả hai nếu muốn dùng chung trên Smart Multiplexer.");
        }

        this.started = true;
    }

    /**
     * Kiểm tra và tải lại nếu có thay đổi trong config/service/*.conf.
     * Trả về true nếu cấu hình dịch vụ đã được nạp lại.
     */
    public synchronized boolean reloadIfChanged() {
        String currentFp = ServiceConfigManager.computeFingerprint();
        if (currentFp.equals(this.lastConfigFingerprint)) {
            return false;
        }
        Map<ServiceType, ServiceConfig> reloaded = ServiceConfigManager.loadAll();
        if (reloaded.equals(this.currentConfigs)) {
            this.lastConfigFingerprint = currentFp;
            return false;
        }
        OutputLogger.info("Hot-Reload: Phát hiện thay đổi trong config/service.conf, đang khởi động lại các dịch vụ...");
        start();
        return true;
    }

    public synchronized void reload() {
        start();
    }

    public synchronized void stop() {
        stopInternal(true);
    }

    private void stopInternal(boolean log) {
        if (primarySshServer != null) {
            primarySshServer.stop();
            primarySshServer = null;
        }
        if (dedicatedSftpServer != null) {
            dedicatedSftpServer.stop();
            dedicatedSftpServer = null;
        }
        if (ftpServer != null) {
            ftpServer.stop();
            ftpServer = null;
        }
        if (log && started) {
            OutputLogger.info("Các dịch vụ tích hợp (SSH/SFTP/FTP) đã dừng.");
        }
        this.started = false;
    }

    /**
     * Trả về danh sách endpoint nội bộ cần được SmartMultiplexer điều phối (smart-multiplexer-route=true).
     */
    public synchronized List<ServiceEndpoint> getSmartMuxShellEndpoints() {
        List<ServiceEndpoint> endpoints = new ArrayList<>();

        ServiceConfig ssh = currentConfigs.get(ServiceType.SSH);
        ServiceConfig sftp = currentConfigs.get(ServiceType.SFTP);
        ServiceConfig ftp = currentConfigs.get(ServiceType.FTP);

        if (primarySshServer != null && primarySshServer.isRunning()) {
            boolean routePrimary = (ssh != null && ssh.isSmartPlexRoute())
                    || (primarySshServer.hasSftp() && sftp != null && sftp.isSmartPlexRoute());
            if (routePrimary) {
                String epName = primarySshServer.hasSftp() ? "ssh+sftp" : "ssh";
                endpoints.add(new ServiceEndpoint(
                        epName,
                        ServiceEndpoint.Category.SHELL,
                        true,
                        primarySshServer.getActualBoundIp(),
                        primarySshServer.getActualBoundPort(),
                        false,
                        "tcp",
                        false, "", "", "/"));
            }
        }

        if (dedicatedSftpServer != null && dedicatedSftpServer.isRunning()
                && sftp != null && sftp.isSmartPlexRoute()) {
            endpoints.add(new ServiceEndpoint(
                    "sftp",
                    ServiceEndpoint.Category.SHELL,
                    true,
                    dedicatedSftpServer.getActualBoundIp(),
                    dedicatedSftpServer.getActualBoundPort(),
                    false,
                    "tcp",
                    false, "", "", "/"));
        }

        if (ftpServer != null && ftpServer.isRunning()
                && ftp != null && ftp.isSmartPlexRoute()) {
            endpoints.add(new ServiceEndpoint(
                    "ftp",
                    ServiceEndpoint.Category.SHELL,
                    true,
                    ftpServer.getActualBoundIp(),
                    ftpServer.getActualBoundPort(),
                    false,
                    "tcp",
                    false, "", "", "/"));
        }

        return endpoints;
    }

    public synchronized List<String> getStatusSummaries() {
        List<String> lines = new ArrayList<>();
        ServiceConfig ssh = currentConfigs.get(ServiceType.SSH);
        ServiceConfig sftp = currentConfigs.get(ServiceType.SFTP);
        ServiceConfig ftp = currentConfigs.get(ServiceType.FTP);

        lines.add(formatServiceStatus("SSH", ssh,
                primarySshServer != null && primarySshServer.isRunning() ? primarySshServer.getActualBoundIp() : null,
                primarySshServer != null && primarySshServer.isRunning() ? primarySshServer.getActualBoundPort() : -1));

        EmbeddedSshSftpServer activeSftpServer = (primarySshServer != null && primarySshServer.hasSftp())
                ? primarySshServer
                : dedicatedSftpServer;
        lines.add(formatServiceStatus("SFTP", sftp,
                activeSftpServer != null && activeSftpServer.isRunning() ? activeSftpServer.getActualBoundIp() : null,
                activeSftpServer != null && activeSftpServer.isRunning() ? activeSftpServer.getActualBoundPort() : -1));

        lines.add(formatServiceStatus("FTP", ftp,
                ftpServer != null && ftpServer.isRunning() ? ftpServer.getActualBoundIp() : null,
                ftpServer != null && ftpServer.isRunning() ? ftpServer.getActualBoundPort() : -1));
        return Collections.unmodifiableList(lines);
    }

    public boolean isStarted() {
        return started;
    }

    private static boolean canShareSshAndSftpPort(ServiceConfig ssh, ServiceConfig sftp) {
        if (ssh == null || !ssh.isEnabled() || sftp == null || !sftp.isEnabled()) {
            return false;
        }
        if (!ssh.getIp().equalsIgnoreCase(sftp.getIp())) {
            return false;
        }
        if (ssh.isSmartPlexRoute() != sftp.isSmartPlexRoute()) {
            return false;
        }
        if (sftp.isPortAuto()) {
            return true;
        }
        if (ssh.isPortAuto()) {
            return sftp.getExplicitPort() == ServiceType.SSH.getStandardPort();
        }
        return ssh.getExplicitPort() == sftp.getExplicitPort();
    }

    private static void logServiceStarted(ServiceConfig cfg, String boundIp, int boundPort, String label) {
        String routeDesc = cfg.isSmartPlexRoute() ? "SmartPlex=ON" : "Trực tiếp (SmartPlex=OFF)";
        OutputLogger.success(String.format("%-26s | %s:%d | user=%s | %s",
                label, boundIp, boundPort, cfg.getUsername(), routeDesc));
    }

    private static String formatServiceStatus(String name, ServiceConfig cfg, String ip, int port) {
        if (cfg == null || !cfg.isEnabled()) {
            return name + ": Tắt";
        }
        if (port <= 0 || ip == null) {
            return name + ": Lỗi khởi động";
        }
        return name + ": " + ip + ":" + port
                + " (" + (cfg.isSmartPlexRoute() ? "SmartPlex=ON" : "Trực tiếp") + ")";
    }
}
