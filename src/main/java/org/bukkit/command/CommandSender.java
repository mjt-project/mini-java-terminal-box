package org.bukkit.command;

/**
 * Clean-room compile-only minimal stub for Bukkit API (excluded from packaged JAR).
 */
public interface CommandSender {
    void sendMessage(String message);
    boolean hasPermission(String name);
    boolean isOp();
}
