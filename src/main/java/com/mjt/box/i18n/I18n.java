package com.mjt.box.i18n;

import com.mjt.box.config.MjtPaths;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Multi-language resource manager (English / Vietnamese) backed by bundled
 * UTF-8 property files in /lang/ and editable overrides in config/lang/.
 */
public final class I18n {

    public static final String LANG_EN = "en";
    public static final String LANG_VI = "vi";
    public static final String EXTERNAL_LANG_DIR = "config/lang";

    private static final Map<String, String> EN_DEFAULTS = loadBundledMap(LANG_EN);
    private static final Map<String, String> VI_DEFAULTS = loadBundledMap(LANG_VI);

    private static volatile String currentLocale = LANG_VI;
    private static volatile Map<String, String> activeBundle = VI_DEFAULTS;

    private I18n() {
    }

    public static String getCurrentLocale() {
        return currentLocale;
    }

    public static boolean isEnglish() {
        return LANG_EN.equals(currentLocale);
    }

    public static boolean isVietnamese() {
        return LANG_VI.equals(currentLocale);
    }

    /**
     * Normalizes user or config input into "en", "vi", or null if unspecified/ask.
     */
    public static String normalizeLocale(String raw) {
        if (raw == null) {
            return null;
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || "ask".equals(clean) || "prompt".equals(clean) || "auto".equals(clean)) {
            return null;
        }
        if ("1".equals(clean) || "en".equals(clean) || clean.startsWith("en_") || clean.startsWith("en-")
                || "english".equals(clean) || "eng".equals(clean)) {
            return LANG_EN;
        }
        if ("2".equals(clean) || "vi".equals(clean) || "vn".equals(clean)
                || clean.startsWith("vi_") || clean.startsWith("vi-")
                || clean.contains("viet")) {
            return LANG_VI;
        }
        return null;
    }

    /**
     * Exports default en.properties and vi.properties into config/lang/ if missing,
     * and appends any newly added keys from newer builds without overwriting custom edits.
     */
    public static synchronized void ensureLangFiles() {
        File langDir = MjtPaths.resolve(EXTERNAL_LANG_DIR);
        if (!langDir.exists()) {
            langDir.mkdirs();
        }
        syncLangFile(new File(langDir, "en.properties"), LANG_EN);
        syncLangFile(new File(langDir, "vi.properties"), LANG_VI);
        reloadActiveBundle();
    }

    public static synchronized String setLocale(String localeOrInput) {
        String normalized = normalizeLocale(localeOrInput);
        if (normalized == null) {
            normalized = LANG_VI;
        }
        currentLocale = normalized;
        reloadActiveBundle();
        return normalized;
    }

    public static synchronized void reloadActiveBundle() {
        String loc = currentLocale;
        Map<String, String> merged = new LinkedHashMap<>(EN_DEFAULTS);
        if (LANG_VI.equals(loc)) {
            merged.putAll(VI_DEFAULTS);
        }
        File external = MjtPaths.resolve(EXTERNAL_LANG_DIR + "/" + loc + ".properties");
        if (external.isFile()) {
            merged.putAll(loadFileMap(external));
        }
        activeBundle = Collections.unmodifiableMap(merged);
    }

    public static String t(String key) {
        if (key == null) {
            return "";
        }
        String val = activeBundle.get(key);
        if (val != null) {
            return val;
        }
        val = EN_DEFAULTS.get(key);
        return val != null ? val : key;
    }

    public static String t(String key, Object... args) {
        String template = t(key);
        if (args == null || args.length == 0) {
            return template;
        }
        return formatPlaceholders(template, args);
    }

    private static String formatPlaceholders(String template, Object... args) {
        StringBuilder out = new StringBuilder(template.length() + 32);
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c == '{') {
                int close = template.indexOf('}', i + 1);
                if (close > i + 1 && close - i <= 4) {
                    String numStr = template.substring(i + 1, close);
                    int idx = parseNonNegativeInt(numStr);
                    if (idx >= 0 && idx < args.length) {
                        out.append(args[idx] != null ? args[idx] : "null");
                        i = close + 1;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int parseNonNegativeInt(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void syncLangFile(File target, String locale) {
        String resourcePath = "/lang/" + locale + ".properties";
        try (InputStream is = I18n.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                return;
            }
            String bundledContent = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (!target.exists()) {
                Files.writeString(target.toPath(), bundledContent, StandardCharsets.UTF_8);
                return;
            }
            Map<String, String> existing = loadFileMap(target);
            Map<String, String> defaults = LANG_EN.equals(locale) ? EN_DEFAULTS : VI_DEFAULTS;
            Map<String, String> missing = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : defaults.entrySet()) {
                if (!existing.containsKey(entry.getKey())) {
                    missing.put(entry.getKey(), entry.getValue());
                }
            }
            if (!missing.isEmpty()) {
                try (Writer w = new OutputStreamWriter(new FileOutputStream(target, true), StandardCharsets.UTF_8)) {
                    w.write("\n# Added keys\n");
                    for (Map.Entry<String, String> entry : missing.entrySet()) {
                        w.write(entry.getKey() + "=" + escapePropertyValue(entry.getValue()) + "\n");
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static String escapePropertyValue(String v) {
        if (v == null) {
            return "";
        }
        return v.replace("\\", "\\\\")
                .replace("\r", "")
                .replace("\n", "\\n");
    }

    private static Map<String, String> loadBundledMap(String locale) {
        String resourcePath = "/lang/" + locale + ".properties";
        try (InputStream is = I18n.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                return Collections.emptyMap();
            }
            return readPropertiesStream(is);
        } catch (IOException e) {
            return Collections.emptyMap();
        }
    }

    private static Map<String, String> loadFileMap(File file) {
        try (InputStream is = new FileInputStream(file)) {
            return readPropertiesStream(is);
        } catch (IOException e) {
            return Collections.emptyMap();
        }
    }

    private static Map<String, String> readPropertiesStream(InputStream is) throws IOException {
        Properties props = new Properties();
        props.load(new InputStreamReader(is, StandardCharsets.UTF_8));
        Map<String, String> map = new LinkedHashMap<>();
        for (String name : props.stringPropertyNames()) {
            map.put(name, props.getProperty(name));
        }
        return map;
    }
}
