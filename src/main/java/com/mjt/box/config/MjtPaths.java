package com.mjt.box.config;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Quản lý thư mục gốc làm việc cho cả chế độ Standalone (.)
 * và chế độ Paper Plugin (plugins/MJTBox/).
 */
public class MjtPaths {

    public static final String MJT_DIR = ".mjt-box";
    public static final String ROOTS_DIR = MJT_DIR + "/roots";
    public static final String PROOT_BIN_REL = MJT_DIR + "/proot/bin/proot";
    public static final String PROFILE_FILE = MJT_DIR + "/profile";
    private static final String LEGACY_MJT_DIR = ".mjt";
    private static final String LEGACY_PROFILE_FILE = ".mjt-profile";

    private static volatile File baseDir = new File(".");
    private static volatile boolean pluginMode = false;

    public static void setPluginMode(boolean active) {
        pluginMode = active;
    }

    public static boolean isPluginMode() {
        return pluginMode;
    }

    public static void init(File dir) {
        if (dir != null) {
            if (!dir.exists()) {
                dir.mkdirs();
            }
            baseDir = dir;
        } else {
            baseDir = new File(".");
        }
    }

    public static File getBaseDir() {
        return baseDir;
    }

    public static File getMjtDir() {
        File canonical = resolve(MJT_DIR);
        File legacyMjtDir = resolve(LEGACY_MJT_DIR);
        if (!canonical.exists() && legacyMjtDir.isDirectory()) {
            try {
                Files.move(legacyMjtDir.toPath(), canonical.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
            }
        }
        if (!canonical.exists()) {
            canonical.mkdirs();
        }
        return canonical;
    }

    public static File getRootsDir() {
        File roots = new File(getMjtDir(), "roots");
        if (!roots.exists()) {
            roots.mkdirs();
        }
        return roots;
    }

    public static File resolveInMjtDir(String relativeName) {
        return new File(getMjtDir(), relativeName);
    }

    /**
     * Trả về tệp lưu hồ sơ OS (.mjt-box/profile) và tự động di chuyển từ .mjt/profile hoặc .mjt-profile cũ nếu tồn tại.
     */
    public static File resolveProfileFile() {
        getMjtDir();
        File canonical = resolve(PROFILE_FILE);
        File[] legacyCandidates = {
                resolve(LEGACY_MJT_DIR + "/profile"),
                resolve(LEGACY_PROFILE_FILE)
        };
        for (File legacy : legacyCandidates) {
            if (!canonical.exists() && legacy.isFile()) {
                File parent = canonical.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                try {
                    Files.move(legacy.toPath(), canonical.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    break;
                } catch (Exception ignored) {
                    return legacy;
                }
            }
        }
        return canonical;
    }

    /**
     * Chuẩn hóa đường dẫn thư mục rootfs vào .mjt-box/roots/ và tự động di chuyển rootfs cũ ở ngoài (nếu có).
     */
    public static String normalizeAndMigrateRootfsPath(String storedRootfsRef) {
        if (storedRootfsRef == null || storedRootfsRef.trim().isEmpty()) {
            return storedRootfsRef;
        }
        String norm = storedRootfsRef.trim().replace('\\', '/');
        String expectedPrefix = ROOTS_DIR + "/";
        if (norm.startsWith(expectedPrefix)) {
            return norm;
        }
        if (norm.startsWith(LEGACY_MJT_DIR + "/roots/")) {
            String leaf = norm.substring((LEGACY_MJT_DIR + "/roots/").length());
            File canonical = new File(getRootsDir(), leaf);
            File legacy = resolve(norm);
            if (!canonical.exists() && legacy.isDirectory()) {
                try {
                    Files.move(legacy.toPath(), canonical.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    return expectedPrefix + leaf;
                } catch (Exception ignored) {
                    return norm;
                }
            }
            if (canonical.isDirectory()) {
                return expectedPrefix + leaf;
            }
            return norm;
        }
        if (!norm.contains("/")) {
            File canonical = new File(getRootsDir(), norm);
            File legacy = resolve(norm);
            if (!canonical.exists() && legacy.isDirectory()) {
                try {
                    Files.move(legacy.toPath(), canonical.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    return expectedPrefix + norm;
                } catch (Exception ignored) {
                    return norm;
                }
            }
            if (canonical.isDirectory()) {
                return expectedPrefix + norm;
            }
        }
        return norm;
    }

    public static File resolve(String relativePath) {
        File f = new File(relativePath);
        if (f.isAbsolute()) {
            return f;
        }
        return new File(baseDir, relativePath);
    }
}
