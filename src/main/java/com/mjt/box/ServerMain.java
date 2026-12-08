package com.mjt.box;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.config.ConfigManager;
import com.mjt.box.config.MjtPaths;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.engine.ProotOrchestrator;
import com.mjt.box.network.NetworkConfig;
import com.mjt.box.network.VirtualNetworkManager;
import com.mjt.box.provision.DistroProvisioner;
import com.mjt.box.registry.DistroManager;
import com.mjt.box.service.ServiceConfigManager;
import com.mjt.box.service.ServiceManager;
import com.mjt.box.ui.ConsoleMenu;
import com.mjt.box.ui.OutputLogger;

public class ServerMain {

    public static void main(String[] args) {
        MjtPaths.init(new File("."));

        String releaseLabel = DistroManager.getMjtBoxReleaseLabel();
        OutputLogger.banner(
                "MJT Box (" + releaseLabel + ") — Rootless Linux Sandbox & Smart Multiplexer",
                "Multi-Protocol Tunnel • SSH / SFTP / FTP • PRoot Runtime");

        boolean isNoGui = Arrays.asList(args).contains("nogui");
        OutputLogger.kv("Chế độ vận hành", isNoGui ? "Standalone (Console / nogui)" : "Standalone (Console)");
        OutputLogger.kv("Thư mục làm việc", MjtPaths.getBaseDir().getAbsolutePath());
        OutputLogger.kv("Khởi tạo dữ liệu", MjtPaths.MJT_DIR + "/ | config/");
        OutputLogger.lightRule();

        ConfigManager.loadConfig();
        ServiceConfigManager.ensureConfigLayout();
        NetworkConfig.ensureConfigFile();
        HardwareProber.verifyHostEnvironment();
        File startupFile = StartupScriptManager.ensureStartupFile();
        OutputLogger.info("Tệp lệnh khởi động: " + startupFile.getPath()
                + " (" + StartupScriptManager.countExecutableLines() + " dòng lệnh)");

        try {
            String[] env = ensureEnvironmentProvisioned(true, null);
            String targetRootfs = env[0];
            String targetShell = env[1];

            // ==========================================
            // KHỞI ĐỘNG DỊCH VỤ TÍCH HỢP (SSH / SFTP / FTP) & MẠNG ẢO MJT
            // ==========================================
            ServiceManager serviceManager = new ServiceManager();
            serviceManager.start();

            NetworkConfig netConfig = NetworkConfig.load();
            VirtualNetworkManager networkManager = new VirtualNetworkManager(netConfig, serviceManager);
            networkManager.start();

            printStartupSummary(serviceManager, networkManager, targetRootfs, targetShell);

            // ==========================================
            // CHUYỂN GIAO CHO TẦNG ENGINE (+ XÁC NHẬN RESTART)
            // ==========================================
            ProotOrchestrator engine = new ProotOrchestrator();
            try {
                boolean keepRunning = true;
                while (keepRunning) {
                    engine.bootEnvironment(targetRootfs, targetShell);

                    boolean requestedByCmd = StartupScriptManager.consumeRestartMarker();
                    if (requestedByCmd) {
                        OutputLogger.info("Nhận được yêu cầu chạy lại '" + StartupScriptManager.STARTUP_FILE
                                + "' từ lệnh 'mjt-restart'.");
                    } else {
                        OutputLogger.info("Phiên làm việc PRoot vừa kết thúc.");
                    }

                    if (askRestartConfirmation(System.in, System.out)) {
                        OutputLogger.info("Đã xác nhận! Đang nạp lại cấu hình và khởi động lại PRoot...");
                        ConfigManager.loadConfig();
                        StartupScriptManager.normalizeAndRead();
                    } else {
                        keepRunning = false;
                    }
                }
            } finally {
                // ==========================================
                // DỌN DẸP: Dừng mạng ảo và dịch vụ tích hợp khi thoát
                // ==========================================
                networkManager.stop();
                serviceManager.stop();
            }

        } catch (Exception e) {
            System.err.println("\n[MJT-Fatal] Lỗi hệ thống nghiêm trọng: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private static void printStartupSummary(ServiceManager serviceManager,
                                            VirtualNetworkManager networkManager,
                                            String targetRootfs, String targetShell) {
        int muxPort = networkManager.getActiveMultiplexerPort();
        boolean udpActive = networkManager.isMultiplexerUdpActive();
        String netDesc;
        if (!networkManager.isStarted()) {
            netDesc = "Đang tắt (enabled=false trong " + NetworkConfig.CONFIG_FILE + ")";
        } else if (muxPort > 0) {
            netDesc = "Smart Multiplexer cổng " + muxPort + (udpActive ? " (TCP + UDP)" : " (TCP)");
        } else {
            netDesc = "Hoạt động (Forwarding / Router)";
        }

        OutputLogger.section("TỔNG QUAN HỆ THỐNG SẴN SÀNG", "READY");
        OutputLogger.kv("Cổng dồn kênh", netDesc);
        OutputLogger.kv("Dịch vụ kết nối", String.join(" | ", serviceManager.getStatusSummaries()));
        OutputLogger.kv("Linux Sandbox", targetRootfs + " (" + targetShell + ")");
        OutputLogger.kv("Tệp khởi động", StartupScriptManager.STARTUP_FILE
                + " (" + StartupScriptManager.countExecutableLines() + " dòng lệnh)");
        OutputLogger.kv("Lệnh nhanh", "'exit' (thoát) | 'mjt-restart' (chạy lại startup)");
        OutputLogger.heavyRule();
        OutputLogger.plain("");
    }

    /**
     * Hỏi xác nhận Có/Không trước khi khởi động lại PRoot và chạy lại
     * startup-commands.sh.
     * Không đóng luồng đầu vào để bảo vệ System.in.
     */
    public static boolean askRestartConfirmation(InputStream in, PrintStream out) {
        out.println("\n" + "=".repeat(OutputLogger.UI_WIDTH));
        out.println("[?] Bạn có muốn khởi động lại PRoot để chạy lại '"
                + StartupScriptManager.STARTUP_FILE + "' không?");
        out.print("    Nhập 'y' / 'co' (Có) hoặc 'n' / 'khong' (Không) [y/N]: ");
        out.flush();

        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            while (true) {
                String line = reader.readLine();
                if (line == null) {
                    return false;
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty() || StartupScriptManager.isNegative(trimmed)) {
                    return false;
                }
                if (StartupScriptManager.isAffirmative(trimmed)) {
                    return true;
                }
                out.print("[-] Lựa chọn không hợp lệ. Vui lòng nhập 'y' (Có) hoặc 'n' (Không) [y/N]: ");
                out.flush();
            }
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Đảm bảo PRoot + Rootfs đã được cài đặt và đồng bộ hóa với .mjt/profile trong MjtPaths.
     * Dùng chung cho cả chế độ Standalone và chế độ Plugin (Paper).
     */
    public static String[] ensureEnvironmentProvisioned(boolean allowInteractiveMenu, String fallbackDistroId)
            throws Exception {
        File profile = MjtPaths.resolveProfileFile();
        String targetRootfs = null;
        String targetShell = null;

        boolean needsProvisioning = true;

        if (profile.exists()) {
            String profileData = Files.readString(profile.toPath()).trim();
            String[] parts = profileData.split("\\|");
            String rawRootfs = parts[0].trim();
            targetRootfs = MjtPaths.normalizeAndMigrateRootfsPath(rawRootfs);
            targetShell = parts.length > 1 ? parts[1] : "/bin/sh";
            if (!targetRootfs.equals(rawRootfs)) {
                try {
                    Files.writeString(profile.toPath(), targetRootfs + "|" + targetShell);
                } catch (IOException ignored) {
                }
            }

            File rootfsDir = MjtPaths.resolve(targetRootfs);
            DistroProvisioner.ensureCompatibleProotIfPresent();
            File prootBinary = DistroProvisioner.resolveProotExecutable(false);

            if (DistroProvisioner.isRootfsHealthy(rootfsDir, targetShell)
                    && prootBinary != null && prootBinary.exists() && prootBinary.length() > 0) {
                needsProvisioning = false;
                OutputLogger.success("Tìm thấy Profile hợp lệ: " + targetRootfs);
            } else {
                OutputLogger.warning("Phát hiện dữ liệu vật lý bị mất hoặc chưa giải nén hoàn chỉnh (Rootfs/PRoot)!");
                OutputLogger.info("Đang dọn dẹp cấu hình rác và tiến hành Tự chữa lành (Self-Healing)...");
                profile.delete();
            }
        }

        if (needsProvisioning) {
            OutputLogger.info("Kích hoạt Setup Wizard...");

            String autoBootConfig = ConfigManager.get("auto-boot-os", "");
            String distroId;

            if (!autoBootConfig.isEmpty()) {
                OutputLogger.info("Chế độ Auto-boot được kích hoạt: " + autoBootConfig);
                distroId = autoBootConfig;
            } else if (allowInteractiveMenu) {
                distroId = ConsoleMenu.showAndSelect();
            } else {
                distroId = (fallbackDistroId != null && !fallbackDistroId.isEmpty())
                        ? fallbackDistroId
                        : DistroManager.getDefaultDistroId();
                OutputLogger.warning("Chế độ không tương tác (Plugin): sử dụng distro mặc định '" + distroId
                        + "' (có thể đổi bằng auto-boot-os trong mjt.conf).");
            }

            String[] provisionResult = DistroProvisioner.install(distroId);
            targetRootfs = provisionResult[0];
            targetShell = provisionResult[1];

            File parent = profile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Files.writeString(profile.toPath(), targetRootfs + "|" + targetShell);
            OutputLogger.success("Đã lưu cấu hình vòng đời mới vào " + profile.getPath());
        }

        return new String[] { targetRootfs, targetShell };
    }
}