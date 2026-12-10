package com.mjt.box.ui;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.cli.MjtCliEngine;
import com.mjt.box.config.StartupScriptManager;
import com.mjt.box.i18n.I18n;
import com.mjt.box.registry.DistroManager;
import com.mjt.box.registry.DistroManifest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class ConsoleMenu {

    /**
     * Prompts the user on startup to select English or Vietnamese without closing System.in
     * or over-buffering bytes from stdin.
     */
    public static String selectLanguage() {
        return selectLanguage(System.in, System.out);
    }

    public static String selectLanguage(InputStream in, PrintStream out) {
        out.println("==================================================================");
        out.println("  Please select a language / Vui lòng chọn ngôn ngữ");
        out.println("==================================================================");
        out.println("  1. English");
        out.println("  2. Tiếng Việt");
        out.println("------------------------------------------------------------------");

        while (true) {
            out.print("Select / Chọn (1-2): ");
            out.flush();
            String input = readLineUnbuffered(in);
            if (input == null) {
                return I18n.LANG_EN;
            }
            if (MjtCliEngine.isCliCommandLine(input)) {
                MjtCliEngine.CliResult res = MjtCliEngine.executeLine(input, "startup-prompt", "standalone");
                if (!res.getOutput().isEmpty()) {
                    out.println(res.getOutput());
                }
                if ("stop-prompt".equals(res.getAction())) {
                    return I18n.LANG_EN;
                }
                String chosen = I18n.normalizeLocale(com.mjt.box.config.ConfigManager.get("language", ""));
                if (chosen != null) {
                    return chosen;
                }
                continue;
            }
            String normalized = I18n.normalizeLocale(input);
            if (normalized != null) {
                return normalized;
            }
            out.println("[-] Invalid choice / Lựa chọn không hợp lệ. Please enter 1 or 2 / Nhập 1 hoặc 2.");
        }
    }

    /**
     * Hiển thị danh sách hệ điều hành và ép buộc người dùng chọn đúng.
     * @return ID của hệ điều hành được chọn (VD: "ubuntu-22.04")
     */
    public static String showAndSelect() {
        List<DistroManifest> distros;

        try {
            distros = DistroManager.getAvailableDistros();
        } catch (Exception e) {
            System.err.println("[-] " + I18n.t("menu.distro.read_err", e.getMessage()));
            System.err.println("[-] " + I18n.t("menu.halt"));
            System.exit(1);
            return null;
        }

        if (distros == null || distros.isEmpty()) {
            System.err.println("[-] " + I18n.t("menu.distro.empty"));
            System.exit(1);
        }

        OutputLogger.section(I18n.t("menu.distro.section"), HardwareProber.getSystemArchitecture());

        for (int i = 0; i < distros.size(); i++) {
            OutputLogger.plain(String.format("  [%d] %s", i + 1, distros.get(i).getDisplayName()));
        }
        OutputLogger.lightRule();

        int choice;
        while (true) {
            System.out.print(I18n.t("menu.distro.prompt", distros.size()));
            System.out.flush();
            String raw = readLineUnbuffered(System.in);
            if (raw == null) {
                choice = 1;
                break;
            }
            if (MjtCliEngine.isCliCommandLine(raw)) {
                MjtCliEngine.CliResult res = MjtCliEngine.executeLine(raw, "startup-prompt", "standalone");
                if (!res.getOutput().isEmpty()) {
                    System.out.println(res.getOutput());
                }
                if ("stop-prompt".equals(res.getAction())) {
                    System.exit(0);
                }
                String autoNow = com.mjt.box.config.ConfigManager.get("auto-boot-os", "");
                if (!autoNow.isEmpty()) {
                    return autoNow;
                }
                continue;
            }
            String input = raw.trim();
            try {
                choice = Integer.parseInt(input);
                if (choice >= 1 && choice <= distros.size()) {
                    break;
                } else {
                    System.out.println(I18n.t("menu.distro.out_of_range", distros.size()));
                }
            } catch (NumberFormatException e) {
                System.out.println(I18n.t("menu.distro.nan"));
            }
        }

        DistroManifest selectedDistro = distros.get(choice - 1);
        System.out.println(I18n.t("menu.distro.selected", selectedDistro.getDisplayName()));

        return selectedDistro.getId();
    }

    /**
     * Prompts a Yes/No confirmation on an interactive console without closing {@code in}.
     */
    public static boolean askYesNo(String prompt) {
        return askYesNo(prompt, System.in, System.out);
    }

    public static boolean askYesNo(String prompt, InputStream in, PrintStream out) {
        out.print(prompt);
        out.flush();
        String raw = readLineUnbuffered(in);
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        return !trimmed.isEmpty() && StartupScriptManager.isAffirmative(trimmed);
    }

    private static String readLineUnbuffered(InputStream in) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(32);
        try {
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    break;
                }
                if (b != '\r') {
                    baos.write(b);
                }
            }
            if (b == -1 && baos.size() == 0) {
                return null;
            }
            return baos.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}