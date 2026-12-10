package org.bukkit.command;

import java.util.List;

/**
 * Clean-room compile-only minimal stub for Bukkit API (excluded from packaged JAR).
 */
public interface TabCompleter {
    List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args);
}
