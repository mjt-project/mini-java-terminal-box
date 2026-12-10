package com.mjt.box.ui;

import com.mjt.box.i18n.I18n;

import java.util.function.BiConsumer;

public class OutputLogger {

    // ==========================================
    // BẢNG MÃ MÀU ANSI (ANSI Escape Codes)
    // ==========================================
    private static final String ANSI_RESET = "\u001B[0m";
    private static final String ANSI_BOLD = "\u001B[1m";
    private static final String ANSI_DIM = "\u001B[2m";
    private static final String ANSI_RED = "\u001B[31m";
    private static final String ANSI_GREEN = "\u001B[32m";
    private static final String ANSI_YELLOW = "\u001B[33m";
    private static final String ANSI_CYAN = "\u001B[36m";

    public static final int UI_WIDTH = 66;
    private static final String HEAVY_RULE = "=".repeat(UI_WIDTH);
    private static final String LIGHT_RULE = "-".repeat(UI_WIDTH);

    private static volatile BiConsumer<String, String> logSink = null;
    private static volatile boolean ansiEnabled = true;
    private static volatile int lastProgressBucket = -1;

    public static void setAnsiEnabled(boolean enabled) {
        ansiEnabled = enabled;
    }

    public static boolean isAnsiEnabled() {
        return ansiEnabled;
    }

    private static String ansi(String code) {
        return ansiEnabled ? code : "";
    }

    /**
     * Gắn kênh nhận log tùy chỉnh (dùng cho chế độ Plugin như Minecraft Paper).
     * Truyền null để khôi phục chế độ xuất Terminal trực tiếp (Standalone).
     */
    public static void setLogSink(BiConsumer<String, String> sink) {
        logSink = sink;
        lastProgressBucket = -1;
    }

    public static void resetProgress() {
        lastProgressBucket = -1;
    }

    public static void finishProgress() {
        if (logSink == null && System.console() != null) {
            System.out.println();
        }
    }

    /**
     * Ghi log thông tin hệ thống thông thường
     */
    public static void info(String message) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", message);
            return;
        }
        System.out.println(ansi(ANSI_CYAN) + "[*] " + ansi(ANSI_RESET) + message);
    }

    /**
     * Ghi log thành công
     */
    public static void success(String message) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", "[+] " + message);
            return;
        }
        System.out.println(ansi(ANSI_GREEN) + "[+] " + ansi(ANSI_RESET) + message);
    }

    /**
     * Ghi log cảnh báo
     */
    public static void warning(String message) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("WARN", message);
            return;
        }
        System.out.println(ansi(ANSI_YELLOW) + "[!] " + ansi(ANSI_RESET) + message);
    }

    /**
     * Ghi log lỗi nghiêm trọng
     */
    public static void error(String message) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("ERROR", message);
            return;
        }
        System.err.println(ansi(ANSI_RED) + "[-] " + ansi(ANSI_RESET) + message);
    }

    /**
     * Vẽ thanh tiến trình động trên cùng một dòng lệnh (Không bị trôi dòng)
     * * @param taskName Tên tác vụ (VD: "Đang tải Ubuntu")
     * @param currentBytes Số byte đã xử lý
     * @param totalBytes Tổng số byte (-1 nếu máy chủ không trả về Content-Length)
     */
    public static void printProgress(String taskName, long currentBytes, long totalBytes) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            if (totalBytes > 0) {
                int percent = (int) ((currentBytes * 100) / totalBytes);
                int bucket = percent / 25;
                if (currentBytes == 0 || bucket > lastProgressBucket || currentBytes >= totalBytes) {
                    lastProgressBucket = bucket;
                    double currentMb = currentBytes / (1024.0 * 1024.0);
                    double totalMb = totalBytes / (1024.0 * 1024.0);
                    sink.accept("INFO", I18n.t("ui.progress.done_mb", taskName, percent,
                            String.format("%.2f", currentMb), String.format("%.2f", totalMb)));
                }
            }
            return;
        }

        // Trong môi trường web console / pipe không có TTY (System.console() == null),
        // ký tự \r không ghi đè dòng mà gây spam log → xuất log sạch mỗi mốc 10%.
        if (System.console() == null) {
            if (totalBytes > 0) {
                int percent = (int) ((currentBytes * 100) / totalBytes);
                int bucket = percent / 10;
                if (currentBytes == 0 || bucket > lastProgressBucket || currentBytes >= totalBytes) {
                    lastProgressBucket = bucket;
                    double currentMb = currentBytes / (1024.0 * 1024.0);
                    double totalMb = totalBytes / (1024.0 * 1024.0);
                    info(I18n.t("ui.progress.done_mb", taskName, percent,
                            String.format("%.2f", currentMb), String.format("%.2f", totalMb)));
                }
            }
            return;
        }
        if (totalBytes <= 0) {
            // Trường hợp máy chủ ẩn dung lượng file (Chunked Transfer Encoding)
            double megabytes = currentBytes / (1024.0 * 1024.0);
            System.out.print("\r" + ansi(ANSI_YELLOW) + "[~] "
                    + I18n.t("ui.progress.chunked", taskName, String.format("%.2f", megabytes)) + ansi(ANSI_RESET));
            return;
        }

        // Tính toán phần trăm và dung lượng
        int percent = (int) ((currentBytes * 100) / totalBytes);
        double currentMb = currentBytes / (1024.0 * 1024.0);
        double totalMb = totalBytes / (1024.0 * 1024.0);

        // Vẽ thanh Block (Độ dài 40 ký tự)
        int barLength = 40;
        int filledLength = (int) (barLength * currentBytes / totalBytes);
        
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < barLength; i++) {
            if (i < filledLength) {
                bar.append("=");
            } else if (i == filledLength) {
                bar.append(">");
            } else {
                bar.append(" ");
            }
        }
        bar.append("]");

        // Dấu \r (Carriage Return) lùi con trỏ về đầu dòng để ghi đè lên dòng cũ
        System.out.print("\r" + ansi(ANSI_CYAN) + "[*] " + taskName + " " + bar.toString()
                + " " + percent + "% (" + String.format("%.2f/%.2f MB", currentMb, totalMb) + ")" + ansi(ANSI_RESET));
                
        // Khi đạt 100%, tự động ngắt dòng để các log sau không bị in đè lên
        if (currentBytes >= totalBytes) {
            System.out.println();
        }
    }

    public static void heavyRule() {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", HEAVY_RULE);
            return;
        }
        System.out.println(ansi(ANSI_CYAN) + HEAVY_RULE + ansi(ANSI_RESET));
    }

    public static void lightRule() {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", LIGHT_RULE);
            return;
        }
        System.out.println(ansi(ANSI_CYAN) + LIGHT_RULE + ansi(ANSI_RESET));
    }

    public static void plain(String message) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", message);
            return;
        }
        System.out.println(message);
    }

    public static void muted(String message) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", "[-] " + message);
            return;
        }
        System.out.println(ansi(ANSI_DIM) + "[-] " + ansi(ANSI_RESET) + message);
    }

    public static void banner(String title, String subtitle) {
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", HEAVY_RULE);
            sink.accept("INFO", "  " + title);
            if (subtitle != null && !subtitle.isEmpty()) {
                sink.accept("INFO", "  " + subtitle);
            }
            sink.accept("INFO", HEAVY_RULE);
            return;
        }
        System.out.println(ansi(ANSI_CYAN) + HEAVY_RULE + ansi(ANSI_RESET));
        System.out.println(ansi(ANSI_BOLD) + ansi(ANSI_CYAN) + "  " + title + ansi(ANSI_RESET));
        if (subtitle != null && !subtitle.isEmpty()) {
            System.out.println(ansi(ANSI_DIM) + "  " + subtitle + ansi(ANSI_RESET));
        }
        System.out.println(ansi(ANSI_CYAN) + HEAVY_RULE + ansi(ANSI_RESET));
    }

    public static void section(String title, String rightTag) {
        String headerLine = formatSectionLine(title, rightTag);
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", LIGHT_RULE);
            sink.accept("INFO", headerLine);
            sink.accept("INFO", LIGHT_RULE);
            return;
        }
        System.out.println();
        System.out.println(ansi(ANSI_CYAN) + LIGHT_RULE + ansi(ANSI_RESET));
        System.out.println(ansi(ANSI_BOLD) + ansi(ANSI_CYAN) + headerLine + ansi(ANSI_RESET));
        System.out.println(ansi(ANSI_CYAN) + LIGHT_RULE + ansi(ANSI_RESET));
    }

    public static void kv(String key, String value) {
        String formatted = String.format("  %-18s : %s", key != null ? key : "", value != null ? value : "");
        BiConsumer<String, String> sink = logSink;
        if (sink != null) {
            sink.accept("INFO", formatted);
            return;
        }
        System.out.println(ansi(ANSI_CYAN) + "  " + String.format("%-18s", key != null ? key : "")
                + ansi(ANSI_RESET) + " : " + (value != null ? value : ""));
    }

    private static String formatSectionLine(String title, String rightTag) {
        String left = "  " + (title != null ? title : "");
        if (rightTag == null || rightTag.isEmpty()) {
            return left;
        }
        int pad = UI_WIDTH - left.length() - rightTag.length() - 2;
        if (pad < 2) {
            return left + "  " + rightTag;
        }
        return left + " ".repeat(pad) + rightTag;
    }
}