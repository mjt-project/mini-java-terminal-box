package com.mjt.box.registry;

import com.mjt.box.boot.HardwareProber;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DistroManager {

    private static final Pattern ENTRY_BLOCK_PATTERN = Pattern.compile(
            "\"id\"\\s*:\\s*\"([^\"]+)\".*?"
                    + "\"display_name\"\\s*:\\s*\"([^\"]+)\".*?"
                    + "\"shell_path\"\\s*:\\s*\"([^\"]+)\".*?"
                    + "\"urls\"\\s*:\\s*\\{([^}]*)\\}",
            Pattern.DOTALL);
    private static final Pattern URL_KV_PATTERN = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"([^\"]+)\"");

    /**
     * Đọc tệp cấu hình JSON và trả về danh sách HĐH đã được đối chiếu với kiến trúc CPU hiện tại.
     */
    public static List<DistroManifest> getAvailableDistros() throws Exception {
        InputStream is = DistroManager.class.getResourceAsStream("/distro-registry.json");
        if (is == null) {
            throw new RuntimeException("Lỗi: Không tìm thấy tệp distro-registry.json trong resources.");
        }

        String jsonContent = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        String currentCpuArch = HardwareProber.getSystemArchitecture();
        return parseDistrosForArch(jsonContent, currentCpuArch);
    }

    /**
     * Phân tích JSON registry và lọc URL đúng kiến trúc (hỗ trợ x86_64, aarch64, armv7, armhf, x86).
     */
    public static List<DistroManifest> parseDistrosForArch(String jsonContent, String cpuArch) {
        List<DistroManifest> distros = new ArrayList<>();
        Matcher matcher = ENTRY_BLOCK_PATTERN.matcher(jsonContent);

        while (matcher.find()) {
            String id = matcher.group(1);
            String displayName = matcher.group(2);
            String shellPath = matcher.group(3);
            String urlsBody = matcher.group(4);

            Map<String, String> urls = new HashMap<>();
            Matcher kvMatcher = URL_KV_PATTERN.matcher(urlsBody);
            while (kvMatcher.find()) {
                urls.put(kvMatcher.group(1).trim().toLowerCase(), kvMatcher.group(2).trim());
            }

            String targetUrl = resolveUrlForArch(urls, cpuArch);
            if (targetUrl != null && !targetUrl.isEmpty()) {
                distros.add(new DistroManifest(id, displayName, shellPath, targetUrl));
            }
        }

        if (distros.isEmpty()) {
            throw new RuntimeException("Không tìm thấy hệ điều hành nào hỗ trợ kiến trúc CPU '" + cpuArch + "'.");
        }
        return distros;
    }

    private static String resolveUrlForArch(Map<String, String> urls, String cpuArch) {
        if (urls.containsKey(cpuArch)) {
            return urls.get(cpuArch);
        }
        // Fallback an toàn cùng họ kiến trúc 32-bit ARM (armv7 <-> armhf), không bao giờ nhảy chéo x86 <-> ARM
        if ("armv7".equals(cpuArch) && urls.containsKey("armhf")) {
            return urls.get("armhf");
        }
        if ("armhf".equals(cpuArch) && urls.containsKey("armv7")) {
            return urls.get("armv7");
        }
        return null;
    }

    /**
     * Trả về ID bản phân phối mặc định từ distro-registry.json (ưu tiên Alpine gọn nhẹ).
     */
    public static String getDefaultDistroId() {
        try {
            List<DistroManifest> distros = getAvailableDistros();
            for (DistroManifest d : distros) {
                if (d.getId().toLowerCase().startsWith("alpine")) {
                    return d.getId();
                }
            }
            if (!distros.isEmpty()) {
                return distros.get(0).getId();
            }
        } catch (Exception ignored) {
        }
        return "alpine-3.24";
    }

    /**
     * Truy xuất phiên bản động từ cấu hình Maven (pom.xml)
     */
    public static String getMjtBoxVersion() {
        try (java.io.InputStream is = DistroManager.class.getResourceAsStream("/app.properties")) {
            if (is != null) {
                java.util.Properties props = new java.util.Properties();
                props.load(is);
                return props.getProperty("version", "Unknown");
            }
        } catch (Exception e) {
            // Nuốt lỗi nếu không đọc được file
        }
        return "0.2.2"; // mjt-box fallback version
    }

    /**
     * Truy xuất nhãn phát hành đầy đủ (vd: "release v0.2.2") từ app.properties.
     */
    public static String getMjtBoxReleaseLabel() {
        try (java.io.InputStream is = DistroManager.class.getResourceAsStream("/app.properties")) {
            if (is != null) {
                java.util.Properties props = new java.util.Properties();
                props.load(is);
                String label = props.getProperty("release.label");
                if (label != null && !label.trim().isEmpty()) {
                    return label.trim();
                }
                String ver = props.getProperty("version");
                if (ver != null && !ver.trim().isEmpty()) {
                    return "release v" + ver.trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "release v" + getMjtBoxVersion();
    }
}
