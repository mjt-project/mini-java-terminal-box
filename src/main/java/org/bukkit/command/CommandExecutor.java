package org.bukkit.command;

/**
 * Clean-room compile-only minimal stub for Bukkit API (excluded from packaged JAR).
 */
public interface CommandExecutor {
    boolean onCommand(CommandSender sender, Command command, String label, String[] args);
}
