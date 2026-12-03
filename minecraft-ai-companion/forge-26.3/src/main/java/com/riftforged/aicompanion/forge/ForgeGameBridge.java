package com.riftforged.aicompanion.forge;

import com.riftforged.aicompanion.ChatFormat;
import com.riftforged.aicompanion.DiscordWebhook;
import com.riftforged.aicompanion.GameBridge;
import com.riftforged.aicompanion.ItemClassifier;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Prediction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * GameBridge implementation for Forge on 1.21.11 (official Mojang mappings, same as ForgeGradle
 * uses at both compile time and runtime, so no reobfuscation step is needed). Gives items by
 * constructing an ItemStack directly from the vanilla item registry and inserting it into the
 * player's inventory (mirroring vanilla's own GiveCommand, dropping whatever doesn't fit) rather
 * than shelling out to the "/give" command - same rationale as the Fabric modules: no equivalent
 * of Bukkit's ecosystem of plugins overriding vanilla commands here either.
 */
public final class ForgeGameBridge implements GameBridge {
    private final Supplier<MinecraftServer> serverSupplier;
    private final Logger logger;
    private final DiscordWebhook discordWebhook;
    private final String botName;
    private final TextColor nameColor;
    private final boolean nameBold;
    private final TextColor messageColor;
    private final boolean messageBold;

    public ForgeGameBridge(Supplier<MinecraftServer> serverSupplier, Logger logger, DiscordWebhook discordWebhook,
                            String botName, String nameColorRaw, boolean nameBold,
                            String messageColorRaw, boolean messageBold) {
        this.serverSupplier = serverSupplier;
        this.logger = logger;
        this.discordWebhook = discordWebhook;
        this.botName = (botName == null || botName.isBlank()) ? ChatFormat.DEFAULT_BOT_NAME : botName;
        this.nameColor = resolveColor(nameColorRaw, ChatFormatting.BLUE);
        this.nameBold = nameBold;
        this.messageColor = resolveColor(messageColorRaw, ChatFormatting.WHITE);
        this.messageBold = messageBold;
    }

    private static TextColor resolveColor(String raw, ChatFormatting def) {
        if (raw == null || raw.isBlank()) return TextColor.fromLegacyFormat(def);
        String trimmed = raw.trim();
        if (ChatFormat.isHexColor(trimmed)) {
            return TextColor.fromRgb(ChatFormat.parseHexColor(trimmed));
        }
        try {
            return TextColor.fromLegacyFormat(ChatFormatting.valueOf(trimmed.toUpperCase(java.util.Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return TextColor.fromLegacyFormat(def);
        }
    }

    @Override
    public CompletableFuture<Void> giveItem(String playerName, String itemId, int quantity,
                                             int maxEquipmentQuantity, int maxQuantity) {
        int maxQty = ItemClassifier.isEquipmentItem(itemId) ? maxEquipmentQuantity : maxQuantity;
        int clamped = Math.max(1, Math.min(maxQty, quantity));

        CompletableFuture<Void> future = new CompletableFuture<>();
        MinecraftServer server = serverSupplier.get();
        server.execute(() -> {
            try {
                ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
                if (player == null) {
                    logger.warning("[ai-companion] give skipped, player offline: " + playerName);
                    return;
                }
                Optional<Item> item = BuiltInRegistries.ITEM.getOptional(Identifier.parse(itemId));
                if (item.isEmpty()) {
                    logger.warning("[ai-companion] give skipped, unknown item id: " + itemId);
                    return;
                }
                ItemStack stack = new ItemStack(item.get(), clamped);
                boolean absorbedAll = player.getInventory().add(stack);
                if (!absorbedAll && !stack.isEmpty()) {
                    // 26.3 removed the 2-arg drop() overload and replaced the 3-arg form's last boolean with
                    // net.minecraft.util.Prediction - SERVER_ONLY is the old "false" (a server-side drop, not a
                    // client-predicted player throw).
                    player.drop(stack, false, Prediction.SERVER_ONLY);
                }
                logger.info("[ai-companion] gave " + clamped + "x " + itemId + " to " + playerName);
            } finally {
                future.complete(null);
            }
        });
        return future;
    }

    @Override
    public void sendChat(String message, boolean broadcast) {
        String safe = com.riftforged.aicompanion.ai.AiClient.sanitize(message, ChatFormat.MC_CHAT_LIMIT);
        logger.info("[ai-companion] -> " + safe);
        discordWebhook.send(safe);
        Component component = formatted(safe);
        MinecraftServer server = serverSupplier.get();
        server.execute(() -> {
            if (broadcast) {
                server.getPlayerList().broadcastSystemMessage(component, false);
            } else {
                logger.info("[ai-companion] (console only) " + safe);
            }
        });
    }

    @Override
    public void sendPrivate(String playerName, String message) {
        String safe = com.riftforged.aicompanion.ai.AiClient.sanitize(message, ChatFormat.MC_CHAT_LIMIT);
        Component component = formatted(safe);
        MinecraftServer server = serverSupplier.get();
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
            if (player != null) player.sendSystemMessage(component);
        });
    }

    @Override
    public String rateLimitKey(String playerName) {
        MinecraftServer server = serverSupplier.get();
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        if (player != null) {
            SocketAddress addr = player.connection.getConnection().getRemoteAddress();
            if (addr instanceof InetSocketAddress inet && inet.getAddress() != null) {
                return inet.getAddress().getHostAddress();
            }
        }
        return "name:" + playerName.toLowerCase();
    }

    private Component formatted(String safe) {
        return Component.literal(botName).withStyle(s -> s.withColor(nameColor).withBold(nameBold))
            .append(Component.literal(" > ").withStyle(s -> s.withColor(ChatFormatting.GRAY)))
            .append(Component.literal(safe).withStyle(s -> s.withColor(messageColor).withBold(messageBold)));
    }
}
