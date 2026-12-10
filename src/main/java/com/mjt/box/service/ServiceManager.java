package com.mjt.box.service;

import com.mjt.box.config.MjtPaths;
import com.mjt.box.i18n.I18n;
import com.mjt.box.network.ServiceEndpoint;
import com.mjt.box.service.DaemonConfigs.AccountDirectoryConfig;
import com.mjt.box.service.DaemonConfigs.FtpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SftpDaemonConfig;
import com.mjt.box.service.DaemonConfigs.SshdDaemonConfig;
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
 * - Đọc cấu hình từ thư mục config/service/ (account.conf, sshd.conf, sftp.conf, ftp.conf)
 * - Tự động khởi chạy các dịch vụ có ssh/sftp/ftp=true khi MJT Box khởi động
 * - Xuất danh sách ServiceEndpoint cho SmartMultiplexer khi SmartMultiplexerRoute=true
 * - Hỗ trợ Hot-Reload khi các tệp trong config/service/ thay đổi
 */
public class ServiceManager {

    private static final String HOST_KEY_RELATIVE_PATH = "config/.keys/ssh_host_key.ser";

    private Map<ServiceType, ServiceConfig> currentConfigs = new EnumMap<>(ServiceType.class);
    private AccountDirectoryConfig currentAccountConfig = new AccountDirectoryConfig(true, true, false, Collections.emptyList());
    private SshdDaemonConfig currentSshdConfig = SshdDaemonConfig.defaults();
    private SftpDaemonConfig currentSftpConfig = SftpDaemonConfig.defaults();
    private FtpDaemonConfig currentFtpConfig = FtpDaemonConfig.defaults();
    private String lastConfigFingerprint = "";

    private EmbeddedSshSftpServer primarySshServer;
    private EmbeddedSshSftpServer dedicatedSftpServer;
    private EmbeddedFtpServer ftpServer;

    private volatile boolean started = false;

    public synchronized void start() {
        stopInternal(false);

        ServiceConfigManager.ensureConfigLayout();
        Map<ServiceType, ServiceConfig> loaded = ServiceConfigManager.loadAll();
        AccountDirectoryConfig accountCfg = ServiceConfigManager.loadAccountConfig();
        SshdDaemonConfig sshdCfg = ServiceConfigManager.loadSshdDaemonConfig();
        SftpDaemonConfig sftpCfg = ServiceConfigManager.loadSftpDaemonConfig();
        FtpDaemonConfig ftpCfg = ServiceConfigManager.loadFtpDaemonConfig();
        this.currentConfigs = loaded;
        this.currentAccountConfig = accountCfg;
        this.currentSshdConfig = sshdCfg;
        this.currentSftpConfig = sftpCfg;
        this.currentFtpConfig = ftpCfg;
        this.lastConfigFingerprint = ServiceConfigManager.computeFingerprint();

        ServiceConfig ssh = loaded.get(ServiceType.SSH);
        ServiceConfig sftp = loaded.get(ServiceType.SFTP);
        ServiceConfig ftp = loaded.get(ServiceType.FTP);

        boolean anyEnabled = (ssh != null && ssh.isEnabled())
                || (sftp != null && sftp.isEnabled())
                || (ftp != null && ftp.isEnabled());
        if (!anyEnabled) {
            OutputLogger.info(I18n.t("service.all_disabled"));
            this.started = true;
            return;
        }

        OutputLogger.section(I18n.t("service.section.title"), ServiceConfigManager.SERVICE_DIR + "/");

        Set<Integer> usedPorts = new HashSet<>();
        String hostKeyRel = !sshdCfg.getHostKeyFile().isEmpty() ? sshdCfg.getHostKeyFile() : HOST_KEY_RELATIVE_PATH;
        Path hostKeyPath = MjtPaths.resolve(hostKeyRel).toPath();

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
                        ssh, shareSshAndSftp ? sftp : null, sshdCfg, sftpCfg, accountCfg, hostKeyPath, sshExcluded);
                server.start();
                this.primarySshServer = server;
                usedPorts.add(server.getActualBoundPort());
                logServiceStarted(ssh, server.getActualBoundIp(), server.getActualBoundPort(),
                        shareSshAndSftp ? "SSH + SFTP" : "SSH");
                if (shareSshAndSftp) {
                    logServiceStarted(sftp, server.getActualBoundIp(), server.getActualBoundPort(),
                            I18n.t("service.sftp_shared_label"));
                }
            } catch (IOException e) {
                OutputLogger.error(I18n.t("service.ssh_start_err",
                        shareSshAndSftp ? "+SFTP" : "", e.getMessage()));
            }
        } else {
            OutputLogger.muted(I18n.t("service.disabled_row", String.format("%-26s", "SSH"), "ssh"));
        }

        if (sftp != null && sftp.isEnabled() && !shareSshAndSftp) {
            Set<Integer> sftpExcluded = new HashSet<>(usedPorts);
            if (ftp != null && ftp.isEnabled() && !ftp.isPortAuto()) {
                sftpExcluded.add(ftp.getExplicitPort());
            }
            try {
                EmbeddedSshSftpServer sftpOnly = new EmbeddedSshSftpServer(
                        null, sftp, sshdCfg, sftpCfg, accountCfg, hostKeyPath, sftpExcluded);
                sftpOnly.start();
                this.dedicatedSftpServer = sftpOnly;
                usedPorts.add(sftpOnly.getActualBoundPort());
                logServiceStarted(sftp, sftpOnly.getActualBoundIp(), sftpOnly.getActualBoundPort(), "SFTP");
            } catch (IOException e) {
                OutputLogger.error(I18n.t("service.sftp_start_err", e.getMessage()));
            }
        } else if (sftp == null || !sftp.isEnabled()) {
            OutputLogger.muted(I18n.t("service.disabled_row", String.format("%-26s", "SFTP"), "sftp"));
        }

        if (ftp != null && ftp.isEnabled()) {
            try {
                EmbeddedFtpServer ftpSrv = new EmbeddedFtpServer(ftp, ftpCfg, accountCfg, usedPorts);
                ftpSrv.start();
                this.ftpServer = ftpSrv;
                usedPorts.add(ftpSrv.getActualBoundPort());
                logServiceStarted(ftp, ftpSrv.getActualBoundIp(), ftpSrv.getActualBoundPort(), "FTP");
                if (ftp.isSmartPlexRoute()) {
                    OutputLogger.info(I18n.t("service.ftp_passive_hint",
                            ("auto".equalsIgnoreCase(ftp.getPassivePorts()) ? "21200-21250" : ftp.getPassivePorts())));
                }
            } catch (IOException e) {
                OutputLogger.error(I18n.t("service.ftp_start_err", e.getMessage()));
            }
        } else {
            OutputLogger.muted(I18n.t("service.disabled_row", String.format("%-26s", "FTP"), "ftp"));
        }

        if (ssh != null && ssh.isEnabled() && sftp != null && sftp.isEnabled()
                && !shareSshAndSftp && ssh.isSmartPlexRoute() && sftp.isSmartPlexRoute()) {
            OutputLogger.warning(I18n.t("service.ssh_sftp_split_warn",
                    (primarySshServer != null ? primarySshServer.getActualBoundPort() : "?")));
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
        AccountDirectoryConfig reloadedAccount = ServiceConfigManager.loadAccountConfig();
        SshdDaemonConfig reloadedSshd = ServiceConfigManager.loadSshdDaemonConfig();
        SftpDaemonConfig reloadedSftp = ServiceConfigManager.loadSftpDaemonConfig();
        FtpDaemonConfig reloadedFtp = ServiceConfigManager.loadFtpDaemonConfig();
        if (reloaded.equals(this.currentConfigs)
                && reloadedAccount.equals(this.currentAccountConfig)
                && reloadedSshd.equals(this.currentSshdConfig)
                && reloadedSftp.equals(this.currentSftpConfig)
                && reloadedFtp.equals(this.currentFtpConfig)) {
            this.lastConfigFingerprint = currentFp;
            return false;
        }
        OutputLogger.info(I18n.t("service.hotreload"));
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
            OutputLogger.info(I18n.t("service.stopped"));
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
                        false, "/"));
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
                    false, "/"));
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
                    false, "/"));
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
        String routeDesc = cfg.isSmartPlexRoute() ? I18n.t("service.route.mux") : I18n.t("service.route.direct");
        OutputLogger.success(I18n.t("service.started_row",
                String.format("%-26s", label), boundIp, boundPort, cfg.getUsername(), routeDesc));
    }

    private static String formatServiceStatus(String name, ServiceConfig cfg, String ip, int port) {
        if (cfg == null || !cfg.isEnabled()) {
            return I18n.t("service.status.off", name);
        }
        if (port <= 0 || ip == null) {
            return I18n.t("service.status.err", name);
        }
        return I18n.t("service.status.up", name, ip, port,
                cfg.isSmartPlexRoute() ? I18n.t("service.route.mux") : I18n.t("service.route.direct_short"));
    }
}
