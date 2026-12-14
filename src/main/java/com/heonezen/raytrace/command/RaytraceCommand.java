package com.heonezen.raytrace.command;

import com.heonezen.raytrace.config.RaytraceConfig;
import com.heonezen.raytrace.engine.RaytraceEngine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.List;

public final class RaytraceCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = List.of("reload", "why");

    private final RaytraceConfig config;
    private final RaytraceEngine engine;

    public RaytraceCommand(RaytraceConfig config, RaytraceEngine engine) {
        this.config = config;
        this.engine = engine;
    }
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("raytrace.admin")) {
            sender.sendMessage(Component.text("You do not have permission to do that.", NamedTextColor.RED));
            return true;
        }
        if (args.length == 5 && args[0].equalsIgnoreCase("why")) {
            // Why a block's cell is real or fake for a player: /raytrace why <player> <x> <y> <z>
            org.bukkit.entity.Player target = org.bukkit.Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(Component.text("No such player online.", NamedTextColor.RED));
                return true;
            }
            try {
                int x = Integer.parseInt(args[2]);
                int y = Integer.parseInt(args[3]);
                int z = Integer.parseInt(args[4]);
                engine.explainCell(target, x, y, z, text -> sender.sendMessage(Component.text(text, NamedTextColor.GRAY)));
            } catch (NumberFormatException exception) {
                sender.sendMessage(Component.text("x, y and z must be whole numbers.", NamedTextColor.RED));
            }
            return true;
        }
        if (args.length == 0 || !args[0].equalsIgnoreCase("reload")) {
            sendUsage(sender);
            return true;
        }
        java.util.Map<String, com.heonezen.raytrace.config.WorldSettings> before = config.worldsSnapshot();
        if (!config.reload()) {
            sender.sendMessage(Component.text("Raytrace could not read config.yml; the previous settings stay active. See the console.", NamedTextColor.RED));
            return true;
        }
        engine.clearConfigCaches();
        engine.reloadAllPlayers(before);
        sender.sendMessage(Component.text("Raytrace configuration reloaded.", NamedTextColor.GREEN));
        return true;
    }
    private void sendUsage(CommandSender sender) {
        sender.sendMessage(Component.text("/raytrace reload", NamedTextColor.GRAY));
        sender.sendMessage(Component.text("/raytrace why <player> <x> <y> <z> - why that block is real or fake for the player", NamedTextColor.GRAY));
    }
    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("raytrace.admin")) {
            return List.of();
        }
        if (args.length == 1) {
            String partial = args[0].toLowerCase(java.util.Locale.ROOT);
            return SUBCOMMANDS.stream().filter(sub -> sub.startsWith(partial)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("why")) {
            // Null asks Bukkit for its own completion: the names of the online players, as the mods suggest them.
            return null;
        }
        return List.of();
    }
}
