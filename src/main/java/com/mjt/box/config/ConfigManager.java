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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Manages {@code config/general.conf} (interface language persisted after first prompt,
 * CPU architecture override, CLI prefix, restart confirmation, ANSI colors, Hot-Reload interval)
 * and transparently migrates legacy {@code mjt.conf} settings.
 */
public class ConfigManager {

    public static final String GENERAL_CONFIG_FILE = "config/general.conf";
    public static final String LEGACY_CONFIG_FILE = "mjt.conf";

    private static final Properties properties = new Properties();

    /**
     * Reads existing {@code config/general.conf} (or legacy {@code mjt.conf}) quietly
     * before language selection without generating files or logging.
     */
    public static void preloadSilent() {
        properties.clear();
        File generalFile = MjtPaths.resolve(GENERAL_CONFIG_FILE);
        if (generalFile.isFile()) {
            loadFileInto(generalFile, properties);
        } else {
            File legacyFile = MjtPaths.resolve(LEGACY_CONFIG_FILE);
            if (legacyFile.isFile()) {
                loadFileInto(legacyFile, properties);
            }
        }
        ProotConfigManager.preloadSilent();
    }

    /**
     * Loads {@code config/general.conf} and {@code config/proot-config.conf},
     * auto-generating/migrating defaults when absent.
     */
    public static void loadConfig() {
        ensureConfigDirectory();
        File configFile = MjtPaths.resolve(GENERAL_CONFIG_FILE);
        boolean created = false;
        if (!configFile.exists()) {
            created = true;
            createOrMigrateGeneralConfig(configFile);
        }

        properties.clear();
        loadFileInto(configFile, properties);
        HardwareProber.invalidateCache();
        OutputLogger.setAnsiEnabled(getBoolean("ansi-colors", true));

        if (!created) {
            OutputLogger.success(I18n.t("config.loaded", GENERAL_CONFIG_FILE));
        }

        ProotConfigManager.loadConfig();
    }

    /**
     * Reloads general + PRoot configuration quietly without noisy startup banners.
     */
    public static void reloadSilent() {
        ensureConfigDirectory();
        File configFile = MjtPaths.resolve(GENERAL_CONFIG_FILE);
        if (!configFile.exists()) {
            createOrMigrateGeneralConfig(configFile);
        }
        properties.clear();
        loadFileInto(configFile, properties);
        HardwareProber.invalidateCache();
        OutputLogger.setAnsiEnabled(getBoolean("ansi-colors", true));
        ProotConfigManager.reloadSilent();
    }

    private static void ensureConfigDirectory() {
        File cfgDir = MjtPaths.resolve("config");
        if (!cfgDir.exists()) {
            cfgDir.mkdirs();
        }
    }

    private static void createOrMigrateGeneralConfig(File targetFile) {
        ensureConfigDirectory();
        Properties legacy = new Properties();
        File legacyFile = MjtPaths.resolve(LEGACY_CONFIG_FILE);
        boolean migrated = false;
        if (legacyFile.isFile()) {
            loadFileInto(legacyFile, legacy);
            migrated = !legacy.isEmpty();
        }

        String lang = I18n.normalizeLocale(legacy.getProperty("language", ""));
        if (lang == null) {
            lang = I18n.normalizeLocale(properties.getProperty("language", ""));
        }
        if (lang == null) {
            // Preserve current active locale if already picked by user prompt, else "ask"
            String cur = I18n.getCurrentLocale();
            lang = I18n.normalizeLocale(cur);
            if (lang == null) {
                lang = "ask";
            }
        }

        String forceArch = legacy.getProperty("force-architecture",
                properties.getProperty("force-architecture", "auto")).trim();
        if (forceArch.isEmpty()) {
            forceArch = "auto";
        }
        String cliPrefix = sanitizePrefix(legacy.getProperty("cli-prefix",
                properties.getProperty("cli-prefix", "mjtbox")));
        boolean restartConfirm = parseBool(legacy.getProperty("restart-confirmation", "true"), true);
        boolean ansiColors = parseBool(legacy.getProperty("ansi-colors", "true"), true);
        int hotReloadSec = parsePositiveInt(legacy.getProperty("hot-reload-interval-sec", "3"), 3);

        String content = I18n.t("config.general_template",
                lang, forceArch, cliPrefix, restartConfirm, ansiColors, hotReloadSec);
        try (FileOutputStream fos = new FileOutputStream(targetFile)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            if (migrated) {
                OutputLogger.success(I18n.t("config.migrated_general", LEGACY_CONFIG_FILE, GENERAL_CONFIG_FILE));
            } else {
                OutputLogger.success(I18n.t("config.created_general", GENERAL_CONFIG_FILE));
            }
        } catch (IOException e) {
            OutputLogger.error(I18n.t("config.write_error", e.getMessage()));
        }
    }

    /**
     * Retrieves a general setting, delegating PRoot-scoped legacy keys seamlessly
     * to {@link ProotConfigManager} when configured in {@code config/proot-config.conf}.
     */
    public static String get(String key, String defaultValue) {
        if ("auto-boot-os".equals(key)
                || "debian-frontend-noninteractive".equals(key)
                || "proot-seccomp".equals(key)) {
            String fromProot = ProotConfigManager.getRaw(key);
            if (fromProot != null) {
                return fromProot;
            }
        }
        return properties.getProperty(key, defaultValue).trim();
    }

    public static String getGeneralRaw(String key) {
        String val = properties.getProperty(key);
        return val != null ? val.trim() : null;
    }

    public static boolean getBoolean(String key, boolean defaultValue) {
        String val = get(key, "");
        if (val.isEmpty()) {
            return defaultValue;
        }
        return parseBool(val, defaultValue);
    }

    public static int getInt(String key, int defaultValue) {
        String val = get(key, "");
        if (val.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public static String getCliPrefix() {
        return sanitizePrefix(get("cli-prefix", "mjtbox"));
    }

    public static boolean isRestartConfirmationEnabled() {
        return getBoolean("restart-confirmation", true);
    }

    public static int getHotReloadIntervalSeconds() {
        return Math.max(1, getInt("hot-reload-interval-sec", 3));
    }

    public static Map<String, String> getGeneralSettingsSnapshot() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("language", get("language", I18n.getCurrentLocale()));
        map.put("force-architecture", get("force-architecture", "auto"));
        map.put("cli-prefix", getCliPrefix());
        map.put("restart-confirmation", String.valueOf(isRestartConfirmationEnabled()));
        map.put("ansi-colors", String.valueOf(getBoolean("ansi-colors", true)));
        map.put("hot-reload-interval-sec", String.valueOf(getHotReloadIntervalSeconds()));
        return Collections.unmodifiableMap(map);
    }

    /**
     * Persists the selected UI language into {@code config/general.conf} so startup prompts only once.
     */
    public static void updateLanguageSetting(String locale) {
        String normalized = I18n.normalizeLocale(locale);
        if (normalized == null) {
            return;
        }
        ensureConfigDirectory();
        properties.setProperty("language", normalized);
        File configFile = MjtPaths.resolve(GENERAL_CONFIG_FILE);
        try {
            if (!configFile.exists()) {
                String content = I18n.t("config.general_template",
                        normalized,
                        properties.getProperty("force-architecture", "auto").trim(),
                        sanitizePrefix(properties.getProperty("cli-prefix", "mjtbox")),
                        parseBool(properties.getProperty("restart-confirmation", "true"), true),
                        parseBool(properties.getProperty("ansi-colors", "true"), true),
                        parsePositiveInt(properties.getProperty("hot-reload-interval-sec", "3"), 3));
                Files.writeString(configFile.toPath(), content, StandardCharsets.UTF_8);
            } else {
                updateOrAddProperty(configFile, "language", normalized);
            }
        } catch (IOException e) {
            OutputLogger.error(I18n.t("config.write_error", e.getMessage()));
        }
    }

    /**
     * Updates a property key inside {@code config/general.conf} cleanly without stripping comments.
     */
    public static boolean setGeneralSetting(String key, String value) {
        ensureConfigDirectory();
        File configFile = MjtPaths.resolve(GENERAL_CONFIG_FILE);
        if (!configFile.exists()) {
            createOrMigrateGeneralConfig(configFile);
        }
        String cleanVal = value != null ? value.trim() : "";
        try {
            updateOrAddProperty(configFile, key, cleanVal);
            properties.setProperty(key, cleanVal);
            if ("ansi-colors".equals(key)) {
                OutputLogger.setAnsiEnabled(parseBool(cleanVal, true));
            }
            HardwareProber.invalidateCache();
            return true;
        } catch (IOException e) {
            OutputLogger.error(I18n.t("config.write_error", e.getMessage()));
            return false;
        }
    }

    /**
     * Updates or appends {@code key=value} in any UTF-8 properties-style config file
     * while preserving comments and blank lines.
     */
    public static void updateOrAddProperty(File file, String key, String value) throws IOException {
        if (file.getParentFile() != null && !file.getParentFile().exists()) {
            file.getParentFile().mkdirs();
        }
        String content = file.isFile()
                ? Files.readString(file.toPath(), StandardCharsets.UTF_8)
                : "";
        String[] lines = content.split("\r?\n", -1);
        StringBuilder out = new StringBuilder(content.length() + 48);
        boolean replaced = false;
        String safeVal = value != null ? value : "";
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (!replaced && !trimmed.startsWith("#") && matchesPropertyLine(trimmed, key)) {
                String existingKey = extractPropertyKey(trimmed);
                out.append(existingKey != null ? existingKey : key).append("=").append(safeVal);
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
            out.append(key).append("=").append(safeVal).append("\n");
        }
        Files.writeString(file.toPath(), out.toString(), StandardCharsets.UTF_8);
    }

    public static String computeFingerprint() {
        File general = MjtPaths.resolve(GENERAL_CONFIG_FILE);
        File proot = MjtPaths.resolve(ProotConfigManager.PROOT_CONFIG_FILE);
        return (general.exists() ? general.lastModified() + ":" + general.length() : "none")
                + "|" + (proot.exists() ? proot.lastModified() + ":" + proot.length() : "none");
    }

    private static String extractPropertyKey(String trimmedLine) {
        int eq = trimmedLine.indexOf('=');
        int colon = trimmedLine.indexOf(':');
        int sep;
        if (eq >= 0 && colon >= 0) {
            sep = Math.min(eq, colon);
        } else {
            sep = Math.max(eq, colon);
        }
        if (sep <= 0) {
            return null;
        }
        return trimmedLine.substring(0, sep).trim();
    }

    private static boolean matchesPropertyLine(String trimmedLine, String key) {
        String existingKey = extractPropertyKey(trimmedLine);
        return existingKey != null && existingKey.equalsIgnoreCase(key);
    }

    public static void loadFileInto(File file, Properties target) {
        if (file == null || !file.isFile() || target == null) {
            return;
        }
        try (FileInputStream fis = new FileInputStream(file);
             InputStreamReader reader = new InputStreamReader(fis, StandardCharsets.UTF_8)) {
            target.load(reader);
        } catch (IOException ignored) {
        }
    }

    private static String sanitizePrefix(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "mjtbox";
        }
        String clean = raw.trim().replaceAll("[^A-Za-z0-9_-]", "");
        return clean.isEmpty() ? "mjtbox" : clean;
    }

    private static boolean parseBool(String raw, boolean fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(norm) || "1".equals(norm) || "yes".equals(norm) || "on".equals(norm)) {
            return true;
        }
        if ("false".equals(norm) || "0".equals(norm) || "no".equals(norm) || "off".equals(norm)) {
            return false;
        }
        return fallback;
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            return val > 0 ? val : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
