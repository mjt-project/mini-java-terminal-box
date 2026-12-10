package com.mjt.box.provision;

import com.mjt.box.boot.HardwareProber;
import com.mjt.box.boot.HardwareProber.HostProfile;
import com.mjt.box.config.ProotConfigManager;
import com.mjt.box.config.ProotConfigManager.ProotConfig;
import com.mjt.box.network.SimpleJsonParser;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Resolves and checks upstream PRoot releases across channels ({@code stable}, {@code beta},
 * {@code dev}, {@code nightly}), preferring official/static GitHub releases when available
 * while supporting custom download links, GitLab CI, and Alpine {@code proot-static} mirrors.
 */
public final class ProotReleaseResolver {

    public static final String GITHUB_RELEASES_API = "https://api.github.com/repos/proot-me/proot/releases?per_page=20";
    public static final String GITHUB_TAGS_API = "https://api.github.com/repos/proot-me/proot/tags?per_page=20";
    public static final String GITHUB_MASTER_COMMIT_API = "https://api.github.com/repos/proot-me/proot/commits/master";
    public static final String GITHUB_STATIC_MULTIARCH_RELEASES_API = "https://api.github.com/repos/ahmed-alnassif/proot/releases?per_page=5";
    public static final String GITLAB_STATIC_X64_URL = "https://proot.gitlab.io/proot/bin/proot";
    public static final String ALPINE_STABLE_BASE = "https://dl-cdn.alpinelinux.org/alpine/v3.24/";
    public static final String ALPINE_EDGE_BASE = "https://dl-cdn.alpinelinux.org/alpine/edge/";

    private static final Pattern VERSION_TOKEN_PATTERN = Pattern.compile(
            "(?:v)?(\\d+\\.\\d+(?:\\.\\d+)?(?:[-._+~][A-Za-z0-9.]+)?)");

    public static final class ProotReleaseInfo {
        private final String tagName;
        private final String version;
        private final String channel;
        private final String source;
        private final String downloadUrl;
        private final String assetName;
        private final String checksumUrl;
        private final String publishedAt;
        private final boolean prerelease;

        public ProotReleaseInfo(String tagName, String version, String channel, String source,
                                String downloadUrl, String assetName, String checksumUrl,
                                String publishedAt, boolean prerelease) {
            this.tagName = tagName != null ? tagName : "";
            this.version = normalizeVersionCore(version);
            this.channel = channel != null ? channel : "stable";
            this.source = source != null ? source : "github";
            this.downloadUrl = downloadUrl != null ? downloadUrl : "";
            this.assetName = assetName != null ? assetName : "";
            this.checksumUrl = checksumUrl != null ? checksumUrl : "";
            this.publishedAt = publishedAt != null ? publishedAt : "";
            this.prerelease = prerelease;
        }

        public String getTagName() { return tagName; }
        public String getVersion() { return version; }
        public String getChannel() { return channel; }
        public String getSource() { return source; }
        public String getDownloadUrl() { return downloadUrl; }
        public String getAssetName() { return assetName; }
        public String getChecksumUrl() { return checksumUrl; }
        public String getPublishedAt() { return publishedAt; }
        public boolean isPrerelease() { return prerelease; }
    }

    public static final class ProotCheckResult {
        private final String installedVersion;
        private final String installedSource;
        private final String installedChannel;
        private final String arch;
        private final ProotConfig config;
        private final ProotReleaseInfo latestRelease;
        private final boolean updateAvailable;
        private final String error;

        public ProotCheckResult(String installedVersion, String installedSource, String installedChannel,
                                String arch, ProotConfig config, ProotReleaseInfo latestRelease,
                                boolean updateAvailable, String error) {
            this.installedVersion = installedVersion;
            this.installedSource = installedSource;
            this.installedChannel = installedChannel;
            this.arch = arch;
            this.config = config;
            this.latestRelease = latestRelease;
            this.updateAvailable = updateAvailable;
            this.error = error;
        }

        public String getInstalledVersion() { return installedVersion; }
        public String getInstalledSource() { return installedSource; }
        public String getInstalledChannel() { return installedChannel; }
        public String getArch() { return arch; }
        public ProotConfig getConfig() { return config; }
        public ProotReleaseInfo getLatestRelease() { return latestRelease; }
        public boolean isUpdateAvailable() { return updateAvailable; }
        public String getError() { return error; }
    }

    private ProotReleaseResolver() {
    }

    public static ProotCheckResult checkLatest(ProotConfig cfg, HostProfile profile,
                                               String installedVer, String installedSrc, String installedChan) {
        String arch = profile != null ? profile.getCpuArch() : HardwareProber.getSystemArchitecture();
        try {
            ProotReleaseInfo latest = resolvePreferredRelease(cfg, profile, arch);
            boolean updateAvail = false;
            if (latest != null && !latest.getVersion().isEmpty()) {
                if (installedVer == null || installedVer.isEmpty() || "none".equalsIgnoreCase(installedVer)) {
                    updateAvail = true;
                } else if (!cfg.isVersionAuto()) {
                    updateAvail = compareVersions(cfg.getVersion(), installedVer) != 0;
                } else {
                    updateAvail = compareVersions(latest.getVersion(), installedVer) > 0;
                }
            }
            return new ProotCheckResult(
                    installedVer != null && !installedVer.isEmpty() ? installedVer : "none",
                    installedSrc != null && !installedSrc.isEmpty() ? installedSrc : "unknown",
                    installedChan != null && !installedChan.isEmpty() ? installedChan : cfg.getChannel(),
                    arch, cfg, latest, updateAvail, null);
        } catch (Exception e) {
            return new ProotCheckResult(
                    installedVer != null && !installedVer.isEmpty() ? installedVer : "none",
                    installedSrc != null && !installedSrc.isEmpty() ? installedSrc : "unknown",
                    installedChan != null && !installedChan.isEmpty() ? installedChan : cfg.getChannel(),
                    arch, cfg, null, false, e.getMessage());
        }
    }

    public static ProotReleaseInfo resolvePreferredRelease(ProotConfig cfg, HostProfile profile, String arch)
            throws Exception {
        String source = ProotConfigManager.normalizeSource(cfg.getSource());
        String channel = ProotConfigManager.normalizeChannel(cfg.getChannel());

        // Custom URL explicit override
        if ("custom".equals(source)) {
            if (!cfg.hasCustomDownloadUrl()) {
                throw new IOException("proot-source=custom configured, but custom-download-url is empty.");
            }
            return buildCustomReleaseInfo(cfg, arch, channel, null);
        }

        // 1. Custom URL with GitHub resolution if needed
        if (cfg.hasCustomDownloadUrl() && !containsVersionPlaceholder(cfg.getCustomDownloadUrl())) {
            return buildCustomReleaseInfo(cfg, arch, channel, null);
        }

        // 2. Alpine explicit source
        if ("alpine".equals(source)) {
            return resolveAlpineApkRelease(arch, channel);
        }

        // 3. GitLab explicit source
        if ("gitlab".equals(source)) {
            return new ProotReleaseInfo(channel, channel, channel, "gitlab", GITLAB_STATIC_X64_URL,
                    "proot", "", "", false);
        }

        // 4. Default/Recommended: GitHub priority ("github" or "auto")
        Exception githubErr = null;
        try {
            String releasesJson = fetchText(GITHUB_RELEASES_API, 5000);
            String tagsJson = ("beta".equals(channel) || "dev".equals(channel) || "nightly".equals(channel))
                    ? safeFetchText(GITHUB_TAGS_API, 4000) : "[]";
            String commitJson = ("dev".equals(channel) || "nightly".equals(channel))
                    ? safeFetchText(GITHUB_MASTER_COMMIT_API, 4000) : "{}";

            ProotReleaseInfo gh = selectReleaseFromGitHubJson(releasesJson, tagsJson, commitJson, cfg, arch);
            if (gh != null) {
                if (cfg.hasCustomDownloadUrl()) {
                    return buildCustomReleaseInfo(cfg, arch, channel, gh);
                }
                if (!gh.getDownloadUrl().isEmpty()) {
                    return gh;
                }
                // Non-x86_64 host where upstream tag has no matching arch asset:
                // prefer GitHub multi-arch static release on Android, or Alpine proot-static with version tag noted
                if (profile != null && profile.isAndroid()) {
                    ProotReleaseInfo multiArch = safeResolveMultiArchGitHub(arch, channel);
                    if (multiArch != null) {
                        return multiArch;
                    }
                }
                return gh;
            }
        } catch (Exception e) {
            githubErr = e;
        }

        // Fallback to Alpine APK repo
        try {
            return resolveAlpineApkRelease(arch, channel);
        } catch (Exception alpineErr) {
            if ("x86_64".equals(arch)) {
                return new ProotReleaseInfo(channel, "latest", channel, "gitlab", GITLAB_STATIC_X64_URL,
                        "proot", "", "", false);
            }
            if (githubErr != null) {
                alpineErr.addSuppressed(githubErr);
            }
            throw alpineErr;
        }
    }

    public static ProotReleaseInfo buildCustomReleaseInfo(ProotConfig cfg, String arch, String channel,
                                                          ProotReleaseInfo resolvedRef) {
        String version = resolvedRef != null && !resolvedRef.getVersion().isEmpty()
                ? resolvedRef.getVersion()
                : (!cfg.isVersionAuto() ? normalizeVersionCore(cfg.getVersion()) : "custom");
        String tag = resolvedRef != null && !resolvedRef.getTagName().isEmpty()
                ? resolvedRef.getTagName()
                : (version.startsWith("v") || "custom".equals(version) ? version : "v" + version);
        String expanded = expandCustomUrl(cfg.getCustomDownloadUrl(), version, tag, arch, channel);
        String lower = expanded.toLowerCase(Locale.ROOT);
        String sourceLabel = (lower.contains("github.com") || lower.contains("githubusercontent.com"))
                ? "custom (github)" : "custom";
        return new ProotReleaseInfo(tag, version, channel, sourceLabel, expanded, extractFileName(expanded),
                "", resolvedRef != null ? resolvedRef.getPublishedAt() : "", !"stable".equals(channel));
    }

    /**
     * Pure parser method (offline testable) picking the best matching GitHub release entry
     * according to {@code proot-version}, {@code proot-channel}, and target {@code arch}.
     */
    @SuppressWarnings("unchecked")
    public static ProotReleaseInfo selectReleaseFromGitHubJson(String releasesJson, String tagsJson,
                                                               String masterCommitJson, ProotConfig cfg, String arch) {
        String channel = cfg != null ? ProotConfigManager.normalizeChannel(cfg.getChannel()) : "stable";
        String requestedVer = cfg != null && !cfg.isVersionAuto() ? normalizeVersionCore(cfg.getVersion()) : "";

        List<Object> releases = releasesJson != null && !releasesJson.isEmpty()
                ? SimpleJsonParser.parseArray(releasesJson) : new ArrayList<>();

        ProotReleaseInfo pinnedMatch = null;
        ProotReleaseInfo bestStable = null;
        ProotReleaseInfo bestBeta = null;
        ProotReleaseInfo bestNightly = null;

        for (Object item : releases) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> rel = (Map<String, Object>) item;
            if (Boolean.TRUE.equals(rel.get("draft"))) continue;

            String tagName = asString(rel.get("tag_name"));
            if (tagName.isEmpty()) continue;
            boolean prerelease = Boolean.TRUE.equals(rel.get("prerelease"));
            String publishedAt = asString(rel.get("published_at"));
            String lowerTag = tagName.toLowerCase(Locale.ROOT);
            String ver = normalizeVersionCore(tagName);

            List<Object> assets = rel.get("assets") instanceof List ? (List<Object>) rel.get("assets") : new ArrayList<>();
            AssetMatch asset = pickBestAsset(assets, arch);
            String checksumUrl = findChecksumAssetUrl(assets);

            ProotReleaseInfo info = new ProotReleaseInfo(
                    tagName, ver, channel, "github",
                    asset.url, asset.name, checksumUrl, publishedAt, prerelease);

            if (!requestedVer.isEmpty()) {
                if (ver.equalsIgnoreCase(requestedVer) || tagName.equalsIgnoreCase("v" + requestedVer)
                        || tagName.equalsIgnoreCase(requestedVer)) {
                    pinnedMatch = info;
                    break;
                }
                continue;
            }

            boolean isNightlyOrDev = lowerTag.contains("nightly") || lowerTag.contains("dev")
                    || lowerTag.contains("snapshot") || lowerTag.contains("canary");
            boolean isBetaOrPre = prerelease || lowerTag.contains("beta") || lowerTag.contains("alpha")
                    || lowerTag.contains("rc") || lowerTag.contains("-pre");

            if (!prerelease && !isNightlyOrDev) {
                if (bestStable == null || compareVersions(info.getVersion(), bestStable.getVersion()) > 0) {
                    bestStable = info;
                }
            }
            if (isBetaOrPre && !isNightlyOrDev) {
                if (bestBeta == null || compareVersions(info.getVersion(), bestBeta.getVersion()) > 0) {
                    bestBeta = info;
                }
            }
            if (isNightlyOrDev) {
                if (bestNightly == null || compareVersions(info.getVersion(), bestNightly.getVersion()) > 0) {
                    bestNightly = info;
                }
            }
        }

        if (!requestedVer.isEmpty()) {
            if (pinnedMatch != null) {
                return pinnedMatch;
            }
            // Fallback check in tags list if older tag has no release object
            List<Object> tags = tagsJson != null && !tagsJson.isEmpty()
                    ? SimpleJsonParser.parseArray(tagsJson) : new ArrayList<>();
            for (Object t : tags) {
                if (!(t instanceof Map)) continue;
                String tag = asString(((Map<String, Object>) t).get("name"));
                if (normalizeVersionCore(tag).equalsIgnoreCase(requestedVer) || tag.equalsIgnoreCase(requestedVer)) {
                    return new ProotReleaseInfo(tag, normalizeVersionCore(tag), channel, "github",
                            "", "", "", "", false);
                }
            }
            return null;
        }

        if ("beta".equals(channel)) {
            if (bestBeta != null && (bestStable == null
                    || compareVersions(bestBeta.getVersion(), bestStable.getVersion()) >= 0)) {
                return bestBeta;
            }
            return bestStable;
        }

        if ("dev".equals(channel) || "nightly".equals(channel)) {
            // If an explicit nightly prerelease newer than stable exists, return it
            if (bestNightly != null && (bestStable == null
                    || compareVersions(bestNightly.getVersion(), bestStable.getVersion()) >= 0)) {
                return bestNightly;
            }
            // Check master HEAD commit metadata on GitHub for nightly/dev tracking
            if (masterCommitJson != null && masterCommitJson.trim().startsWith("{")) {
                Map<String, Object> commitObj = SimpleJsonParser.parseObject(masterCommitJson);
                String sha = asString(commitObj.get("sha"));
                if (sha.length() >= 7) {
                    String shortSha = sha.substring(0, 7);
                    String baseVer = bestStable != null ? bestStable.getVersion() : "5.5.0";
                    String nightlyVer = baseVer + "-" + channel + "+" + shortSha;
                    String url = "x86_64".equals(arch) ? GITLAB_STATIC_X64_URL : "";
                    String published = "";
                    Object commitInner = commitObj.get("commit");
                    if (commitInner instanceof Map) {
                        Object committer = ((Map<String, Object>) commitInner).get("committer");
                        if (committer instanceof Map) {
                            published = asString(((Map<String, Object>) committer).get("date"));
                        }
                    }
                    return new ProotReleaseInfo("master@" + shortSha, nightlyVer, channel,
                            "github+gitlab-ci", url, "proot", "", published, true);
                }
            }
            return bestStable;
        }

        return bestStable;
    }

    private static ProotReleaseInfo resolveAlpineApkRelease(String arch, String channel) throws Exception {
        String base = ("dev".equals(channel) || "nightly".equals(channel)) ? ALPINE_EDGE_BASE : ALPINE_STABLE_BASE;
        String alpineArch = toAlpineArch(arch);
        String repoUrl = base + "community/" + alpineArch + "/";
        byte[] apkIndexGz = fetchBytes(repoUrl + "APKINDEX.tar.gz", 6000);
        byte[] apkIndex;
        try (InputStream in = new java.io.ByteArrayInputStream(apkIndexGz)) {
            apkIndex = DistroProvisioner.extractTarGzEntry(in, "APKINDEX");
        }
        if (apkIndex == null) {
            throw new IOException("APKINDEX not found at " + repoUrl);
        }
        String pkgVer = DistroProvisioner.parseApkPackageVersion(
                new String(apkIndex, StandardCharsets.UTF_8), "proot-static");
        if (pkgVer == null || pkgVer.isEmpty()) {
            throw new IOException("proot-static missing from Alpine " + alpineArch);
        }
        String apkUrl = repoUrl + "proot-static-" + pkgVer + ".apk";
        return new ProotReleaseInfo(pkgVer, pkgVer, channel, "alpine", apkUrl,
                "proot-static-" + pkgVer + ".apk", "", "", !"stable".equals(channel));
    }

    @SuppressWarnings("unchecked")
    private static ProotReleaseInfo safeResolveMultiArchGitHub(String arch, String channel) {
        try {
            String json = fetchText(GITHUB_STATIC_MULTIARCH_RELEASES_API, 4000);
            List<Object> list = SimpleJsonParser.parseArray(json);
            for (Object item : list) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> rel = (Map<String, Object>) item;
                String tag = asString(rel.get("tag_name"));
                List<Object> assets = rel.get("assets") instanceof List ? (List<Object>) rel.get("assets") : new ArrayList<>();
                AssetMatch match = pickBestAsset(assets, arch);
                if (!match.url.isEmpty()) {
                    return new ProotReleaseInfo(tag, normalizeVersionCore(tag), channel, "github",
                            match.url, match.name, findChecksumAssetUrl(assets), asString(rel.get("published_at")), false);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String expandCustomUrl(String template, String version, String tag, String arch, String channel) {
        if (template == null) {
            return "";
        }
        return template.trim()
                .replace("{version}", version != null ? version : "")
                .replace("{tag}", tag != null ? tag : "")
                .replace("{arch}", arch != null ? arch : "")
                .replace("{channel}", channel != null ? channel : "");
    }

    private static boolean containsVersionPlaceholder(String url) {
        return url != null && (url.contains("{version}") || url.contains("{tag}"));
    }

    private static final class AssetMatch {
        final String name;
        final String url;

        AssetMatch(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    @SuppressWarnings("unchecked")
    private static AssetMatch pickBestAsset(List<Object> assets, String arch) {
        String genericProotUrl = "";
        String genericProotName = "";
        String staticArchUrl = "";
        String staticArchName = "";
        String archUrl = "";
        String archName = "";

        for (Object a : assets) {
            if (!(a instanceof Map)) continue;
            Map<String, Object> map = (Map<String, Object>) a;
            String name = asString(map.get("name"));
            String url = asString(map.get("browser_download_url"));
            if (name.isEmpty() || url.isEmpty()) continue;

            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("sha256") || lower.contains("md5") || lower.endsWith(".sig")
                    || lower.endsWith(".asc") || lower.startsWith("care")) {
                continue;
            }
            if ("proot".equals(lower)) {
                genericProotName = name;
                genericProotUrl = url;
                continue;
            }
            if (!lower.contains("proot")) {
                continue;
            }
            if (matchesArchToken(lower, arch)) {
                if (lower.contains("static")) {
                    staticArchName = name;
                    staticArchUrl = url;
                } else if (archUrl.isEmpty()) {
                    archName = name;
                    archUrl = url;
                }
            }
        }

        if (!staticArchUrl.isEmpty()) {
            return new AssetMatch(staticArchName, staticArchUrl);
        }
        if (!archUrl.isEmpty()) {
            return new AssetMatch(archName, archUrl);
        }
        // Only treat an unlabelled "proot" release asset as candidate for x86_64 (proot-me/proot default asset)
        if ("x86_64".equals(arch) && !genericProotUrl.isEmpty()) {
            return new AssetMatch(genericProotName, genericProotUrl);
        }
        return new AssetMatch("", "");
    }

    private static boolean matchesArchToken(String lowerName, String arch) {
        if ("x86_64".equals(arch)) {
            return lowerName.contains("x86_64") || lowerName.contains("amd64") || lowerName.contains("x64");
        }
        if ("aarch64".equals(arch)) {
            return lowerName.contains("aarch64") || lowerName.contains("arm64");
        }
        if ("armv7".equals(arch) || "armhf".equals(arch)) {
            return (lowerName.contains("armv7") || lowerName.contains("armhf")
                    || (lowerName.contains("-arm") && !lowerName.contains("arm64")));
        }
        if ("x86".equals(arch)) {
            return (lowerName.contains("x86") || lowerName.contains("i386") || lowerName.contains("i686"))
                    && !lowerName.contains("x86_64");
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static String findChecksumAssetUrl(List<Object> assets) {
        for (Object a : assets) {
            if (!(a instanceof Map)) continue;
            Map<String, Object> map = (Map<String, Object>) a;
            String name = asString(map.get("name")).toLowerCase(Locale.ROOT);
            if ("sha256sums".equals(name) || "checksums.txt".equals(name)) {
                return asString(map.get("browser_download_url"));
            }
        }
        return "";
    }

    /**
     * Extracts PRoot ELF binary bytes from either raw binary, .zip, or .apk/.tar.gz downloaded file.
     */
    public static byte[] extractExecutablePayload(File downloadedFile, String urlHint) throws IOException {
        byte[] header = new byte[4];
        try (InputStream is = Files.newInputStream(downloadedFile.toPath())) {
            int n = is.read(header);
            if (n == 4 && header[0] == 0x7F && header[1] == 'E' && header[2] == 'L' && header[3] == 'F') {
                return Files.readAllBytes(downloadedFile.toPath());
            }
            if (n >= 2 && header[0] == 'P' && header[1] == 'K') {
                try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(downloadedFile.toPath())))) {
                    ZipEntry entry;
                    while ((entry = zis.getNextEntry()) != null) {
                        if (entry.isDirectory()) continue;
                        String en = entry.getName().toLowerCase(Locale.ROOT);
                        if ("proot".equals(en) || en.endsWith("/proot") || en.endsWith("/proot.static")) {
                            return readAll(zis);
                        }
                    }
                }
                throw new IOException("ZIP archive did not contain a proot binary: " + urlHint);
            }
            if (n >= 2 && (header[0] & 0xFF) == 0x1F && (header[1] & 0xFF) == 0x8B) {
                for (String target : new String[]{"usr/bin/proot.static", "usr/bin/proot", "bin/proot", "proot"}) {
                    try (InputStream gzIn = new BufferedInputStream(Files.newInputStream(downloadedFile.toPath()))) {
                        byte[] extracted = DistroProvisioner.extractTarGzEntry(gzIn, target);
                        if (extracted != null && extracted.length > 0) {
                            return extracted;
                        }
                    }
                }
                throw new IOException("TAR.GZ/APK archive did not contain proot binary: " + urlHint);
            }
        }
        throw new IOException("Downloaded file is not a valid ELF, ZIP, or TAR.GZ/APK PRoot package: " + urlHint);
    }

    public static void verifySha256IfAvailable(Path targetFile, String checksumUrl, String assetName)
            throws IOException {
        if (checksumUrl == null || checksumUrl.isEmpty() || assetName == null || assetName.isEmpty()) {
            return;
        }
        String expected = null;
        try {
            String sumsText = fetchText(checksumUrl, 4000);
            for (String line : sumsText.split("\r?\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                String[] parts = trimmed.split("\\s+", 2);
                if (parts.length == 2) {
                    String candidateName = parts[1].trim();
                    if (candidateName.startsWith("*")) candidateName = candidateName.substring(1);
                    if (candidateName.equals(assetName) || candidateName.endsWith("/" + assetName)) {
                        expected = parts[0].trim().toLowerCase(Locale.ROOT);
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            return;
        }
        if (expected == null || expected.length() != 64) {
            return;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] data = Files.readAllBytes(targetFile);
            byte[] digest = md.digest(data);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            if (!expected.equals(hex.toString())) {
                throw new IOException("SHA-256 checksum mismatch for " + assetName
                        + " (expected=" + expected + ", actual=" + hex + ")");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception ignored) {
        }
    }

    public static String extractVersionNumber(String raw) {
        if (raw == null) {
            return "";
        }
        Matcher m = VERSION_TOKEN_PATTERN.matcher(raw);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    public static String normalizeVersionCore(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.trim();
        if (t.startsWith("v") || t.startsWith("V")) {
            t = t.substring(1);
        }
        return t;
    }

    /**
     * Compares two version strings semantically (handling numeric segments, Alpine -rN suffixes,
     * and pre-release tags so e.g. {@code 5.5.0 > 5.5.0-beta > 5.4.1 > 5.4.0-r0}).
     */
    public static int compareVersions(String a, String b) {
        String va = normalizeVersionCore(a);
        String vb = normalizeVersionCore(b);
        if (va.equalsIgnoreCase(vb)) {
            return 0;
        }
        String[] partsA = splitVersionAndPre(va);
        String[] partsB = splitVersionAndPre(vb);

        int[] numsA = parseNumericSegments(partsA[0]);
        int[] numsB = parseNumericSegments(partsB[0]);
        int max = Math.max(numsA.length, numsB.length);
        for (int i = 0; i < max; i++) {
            int na = i < numsA.length ? numsA[i] : 0;
            int nb = i < numsB.length ? numsB[i] : 0;
            if (na != nb) {
                return Integer.compare(na, nb);
            }
        }

        String preA = partsA[1];
        String preB = partsB[1];
        if (preA.isEmpty() && preB.isEmpty()) {
            return 0;
        }
        // Alpine -rN packages and upstream git commit suffixes (e.g. 5.5.0-25dc6a31) belong to the same base release
        int revA = parseAlpineRev(preA);
        int revB = parseAlpineRev(preB);
        if (revA >= 0 && revB >= 0) {
            return Integer.compare(revA, revB);
        }
        if ((revA >= 0 || isCommitRevisionSuffix(preA)) && preB.isEmpty()) {
            return 0;
        }
        if (preA.isEmpty() && (revB >= 0 || isCommitRevisionSuffix(preB))) {
            return 0;
        }
        if (isCommitRevisionSuffix(preA) && isCommitRevisionSuffix(preB)) {
            return 0;
        }
        if (preA.isEmpty()) {
            return 1;
        }
        if (preB.isEmpty()) {
            return -1;
        }
        return preA.compareToIgnoreCase(preB);
    }

    private static boolean isCommitRevisionSuffix(String suffix) {
        if (suffix == null || suffix.isEmpty()) {
            return false;
        }
        return suffix.matches("(?i)^(?:g)?[0-9a-f]{6,12}$");
    }

    private static String[] splitVersionAndPre(String ver) {
        int dash = ver.indexOf('-');
        int plus = ver.indexOf('+');
        int cut = -1;
        if (dash >= 0 && plus >= 0) cut = Math.min(dash, plus);
        else if (dash >= 0) cut = dash;
        else if (plus >= 0) cut = plus;
        if (cut < 0) {
            return new String[]{ver, ""};
        }
        return new String[]{ver.substring(0, cut), ver.substring(cut + 1)};
    }

    private static int parseAlpineRev(String suffix) {
        if (suffix.startsWith("r") && suffix.length() > 1) {
            try {
                return Integer.parseInt(suffix.substring(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static int[] parseNumericSegments(String core) {
        String[] tokens = core.split("\\.");
        int[] out = new int[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            String digits = tokens[i].replaceAll("[^0-9]", "");
            out[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
        }
        return out;
    }

    private static String toAlpineArch(String normalizedArch) {
        if ("aarch64".equals(normalizedArch)) return "aarch64";
        if ("x86".equals(normalizedArch)) return "x86";
        if ("armv7".equals(normalizedArch) || "arm".equals(normalizedArch)) return "armv7";
        if ("armhf".equals(normalizedArch)) return "armhf";
        return "x86_64";
    }

    private static String safeFetchText(String url, int timeoutMs) {
        try {
            return fetchText(url, timeoutMs);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String fetchText(String url, int timeoutMs) throws Exception {
        byte[] bytes = fetchBytes(url, timeoutMs);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] fetchBytes(String url, int timeoutMs) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs + 2000L))
                .header("User-Agent", "MJT-Box/0.3.0")
                .header("Accept", "application/vnd.github+json, */*")
                .GET()
                .build();
        HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " from " + url);
        }
        return resp.body();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    private static String extractFileName(String url) {
        int q = url.indexOf('?');
        String clean = q >= 0 ? url.substring(0, q) : url;
        int slash = clean.lastIndexOf('/');
        return slash >= 0 && slash < clean.length() - 1 ? clean.substring(slash + 1) : "proot";
    }

    private static String asString(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
