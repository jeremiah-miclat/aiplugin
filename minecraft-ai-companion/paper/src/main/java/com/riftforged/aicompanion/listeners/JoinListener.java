package com.riftforged.aicompanion.listeners;

import com.riftforged.aicompanion.AskProcessor;
import com.riftforged.aicompanion.ChatBroadcaster;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

import java.util.function.Supplier;

/** Greets every join, not just a player's first ever — plain AI calls aren't metered by this
 *  plugin, so there's no cost to justify tracking who's already been greeted. Ports handleJoin's
 *  call site from watcher.js. Also privately tells admins (aicompanion.notify, ops by default)
 *  when a newer AI Companion release is out. */
public final class JoinListener implements Listener {
    private final Plugin plugin;
    private final AskProcessor askProcessor;
    private final Supplier<String> updateNotice;

    public JoinListener(Plugin plugin, AskProcessor askProcessor, Supplier<String> updateNotice) {
        this.plugin = plugin;
        this.askProcessor = askProcessor;
        this.updateNotice = updateNotice;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> askProcessor.handleJoin(name));

        if (player.hasPermission("aicompanion.notify")) {
            String notice = updateNotice.get();
            if (notice != null) ChatBroadcaster.sendPrivate(plugin, name, notice);
        }
    }
}
