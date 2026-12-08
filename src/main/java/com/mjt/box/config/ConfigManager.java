package com.mjt.box.config;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.i18n.I18n;
import com.mjt.box.ui.OutputLogger;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Properties;

public class ConfigManager {

    private static final String CONFIG_FILE = "mjt.conf";
    private static final Properties properties = new Properties();

    /**
     * Reads existing mjt.conf quietly before language selection (without creating or logging).
     */
    public static void preloadSilent() {
        File configFile = MjtPaths.resolve(CONFIG_FILE);
        properties.clear();
        if (!configFile.isFile()) {
            return;
        }
        try (FileInputStream fis = new FileInputStream(configFile);
             InputStreamReader reader = new InputStreamReader(fis, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException ignored) {
        }
    }

    /**
     * Nạp cấu hình từ bên ngoài. Nếu file chưa tồn tại, tự động tạo mới.
     */
    public static void loadConfig() {
        File configFile = MjtPaths.resolve(CONFIG_FILE);

        if (!configFile.exists()) {
            OutputLogger.warning(I18n.t("config.not_found", CONFIG_FILE));
            createDefaultConfig(configFile);
        }

        properties.clear();
        try (FileInputStream fis = new FileInputStream(configFile);
             InputStreamReader reader = new InputStreamReader(fis, StandardCharsets.UTF_8)) {
            properties.load(reader);
            HardwareProber.invalidateCache();
            OutputLogger.success(I18n.t("config.loaded", CONFIG_FILE));
        } catch (IOException e) {
            OutputLogger.error(I18n.t("config.read_error", e.getMessage()));
        }
    }

    /**
     * Auto-generation: Creates mjt.conf with comments in the active language.
     */
    private static void createDefaultConfig(File file) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            String defaultConfig = I18n.t("config.template", "ask");
            fos.write(defaultConfig.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            OutputLogger.error(I18n.t("config.write_error", e.getMessage()));
        }
    }

    /**
     * Truy xuất giá trị cấu hình an toàn (Có Fallback)
     */
    public static String get(String key, String defaultValue) {
        return properties.getProperty(key, defaultValue).trim();
    }
    
    public static boolean getBoolean(String key, boolean defaultValue) {
        String val = get(key, "");
        if (val.isEmpty()) return defaultValue;
        return Boolean.parseBoolean(val);
    }

    /**
     * Updates or adds language=&lt;locale&gt; in mjt.conf cleanly without stripping comments.
     */
    public static void updateLanguageSetting(String locale) {
        String normalized = I18n.normalizeLocale(locale);
        if (normalized == null) {
            return;
        }
        properties.setProperty("language", normalized);
        File configFile = MjtPaths.resolve(CONFIG_FILE);
        try {
            if (!configFile.exists()) {
                try (FileOutputStream fos = new FileOutputStream(configFile)) {
                    fos.write(I18n.t("config.template", normalized).getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            String content = Files.readString(configFile.toPath(), StandardCharsets.UTF_8);
            String[] lines = content.split("\r?\n", -1);
            StringBuilder out = new StringBuilder(content.length() + 32);
            boolean replaced = false;
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (!replaced && line.trim().startsWith("language=")) {
                    out.append("language=").append(normalized);
                    replaced = true;
                } else {
                    out.append(line);
                }
                if (i < lines.length - 1) {
                    out.append("\n");
                }
            }
            if (!replaced) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                    out.append("\n");
                }
                out.append("language=").append(normalized).append("\n");
            }
            Files.writeString(configFile.toPath(), out.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            OutputLogger.error(I18n.t("config.write_error", e.getMessage()));
        }
    }
}