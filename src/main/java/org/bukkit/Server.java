package org.bukkit;

/**
 * Clean-room compile-only minimal stub for Bukkit API (excluded from packaged JAR).
 */
public interface Server {
    int getPort();
    String getIp();
    String getName();
    String getVersion();
}
