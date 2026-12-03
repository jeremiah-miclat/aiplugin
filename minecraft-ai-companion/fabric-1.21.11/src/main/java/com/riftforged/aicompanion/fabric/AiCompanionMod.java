package com.riftforged.aicompanion.fabric;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.riftforged.aicompanion.AskProcessor;
import com.riftforged.aicompanion.DiscordWebhook;
import com.riftforged.aicompanion.Messages;
import com.riftforged.aicompanion.Persona;
import com.riftforged.aicompanion.YamlBotConfig;
import com.riftforged.aicompanion.ai.AiClient;
import com.riftforged.aicompanion.config.AdminConfigCommands;
import com.riftforged.aicompanion.config.ConfigEditException;
import com.riftforged.aicompanion.config.ConfigFileEditor;
import com.riftforged.aicompanion.kb.KnowledgeBase;
import com.riftforged.aicompanion.state.AskQueue;
import com.riftforged.aicompanion.state.ConversationMemory;
import com.riftforged.aicompanion.state.RateLimiter;
import com.riftforged.aicompanion.state.StateStore;
import com.riftforged.aicompanion.update.UpdateChecker;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.text.Text;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Entry point — Fabric equivalent of AiCompanionPlugin. Ports the same top-level wiring (state
 * load/save, the clock-aligned batch-window scheduler, resuming pending asks) but the batch
 * window here runs on its own dedicated ScheduledExecutorService rather than Fabric's server-tick
 * events: none of AskProcessor's own logic touches world/player state directly (only via
 * FabricGameBridge, which self-dispatches back onto the main thread via server.execute(...)), so
 * there's no need to tie the scheduling itself to the tick loop the way Paper ties it to Bukkit's
 * scheduler.
 */
public final class AiCompanionMod implements ModInitializer {
    private static final Logger LOGGER = Logger.getLogger("AiCompanion");
    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("aicompanion");

    private YamlBotConfig config;
    private AskQueue askQueue;
    private RateLimiter rateLimiter;
    private ConversationMemory memory;
    private StateStore stateStore;
    private AiClient aiClient;
    private AskProcessor askProcessor;
    private FabricGameBridge bridge;
    private Messages messages;
    private UpdateChecker updateChecker;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ai-companion-window");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> windowTask;
    private MinecraftServer server;

    @Override
    public void onInitialize() {
        this.askQueue = new AskQueue();
        this.rateLimiter = new RateLimiter();
        this.memory = new ConversationMemory();

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            this.server = server;
            this.stateStore = new StateStore(CONFIG_DIR.resolve("state.json"), LOGGER);

            StateStore.Data saved = stateStore.load();
            rateLimiter.restore(saved.requestLog());
            askQueue.restore(saved.pendingAsks());

            reload();

            if (!askQueue.isEmpty()) {
                LOGGER.info("[ai-companion] resuming pending question(s) from before restart");
                runAskWindow();
            }
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (windowTask != null) windowTask.cancel(false);
            scheduler.shutdownNow();
            if (aiClient != null) aiClient.shutdown();
            if (updateChecker != null) updateChecker.stop();
            persistState();
        });

        ServerPlayerEvents.JOIN.register(player -> {
            String name = player.getName().getString();
            askProcessor.handleJoin(name);
            if (CommandManager.requirePermissionLevel(CommandManager.ADMINS_CHECK).test(player.getCommandSource())) notifyAdminOfUpdate(name);
        });

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) -> {
            String text = message.getContent().getString().trim();
            String prefix = config.askPrefix();
            if (!text.regionMatches(true, 0, prefix, 0, prefix.length())) return true;
            String question = text.substring(prefix.length()).trim();
            if (question.isEmpty()) return true;

            String player = sender.getName().getString();
            AskQueue.EnqueueResult result = askQueue.enqueue(player, question, config.maxAsksPerWindow(), config.askCooldownMs());
            return switch (result) {
                case ACCEPTED -> true;
                case DUPLICATE, COOLDOWN -> {
                    if (askQueue.shouldNotifyRejection(player)) {
                        bridge.sendPrivate(player, messages.cooldownNotice(config.askCooldownMs() / 1000));
                    }
                    yield false;
                }
                case FULL -> {
                    if (askQueue.shouldNotifyRejection(player)) {
                        bridge.sendPrivate(player, messages.queueFullNotice());
                    }
                    yield false;
                }
            };
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(CommandManager.literal("aicompanion")
                // 1.21.11 replaced integer op-levels with a PermissionLevel enum; ADMINS_CHECK is
                // the modern equivalent of the old "requires op level 4" (see PermissionChecks).
                .requires(CommandManager.requirePermissionLevel(CommandManager.ADMINS_CHECK))
                .then(CommandManager.literal("reload").executes(ctx -> {
                    try {
                        reload();
                        ctx.getSource().sendFeedback(() -> Text.literal("[AiCompanion] Reloaded config.yml, server-info.md, and kb/."), false);
                    } catch (RuntimeException e) {
                        LOGGER.log(Level.SEVERE, "[ai-companion] reload failed", e);
                        ctx.getSource().sendError(Text.literal("[AiCompanion] Reload failed — check the server console for details."));
                    }
                    return 1;
                }))
                .then(CommandManager.literal("config").executes(ctx -> {
                    for (String line : AdminConfigCommands.listLines(configFile())) {
                        ctx.getSource().sendFeedback(() -> Text.literal("[AiCompanion] " + line), false);
                    }
                    return 1;
                }))
                .then(CommandManager.literal("get")
                    .then(CommandManager.argument("key", StringArgumentType.word())
                        .suggests((ctx, builder) -> suggestKeys(builder))
                        .executes(ctx -> {
                            try {
                                String line = AdminConfigCommands.get(configFile(), StringArgumentType.getString(ctx, "key"));
                                ctx.getSource().sendFeedback(() -> Text.literal("[AiCompanion] " + line), false);
                            } catch (ConfigEditException e) {
                                ctx.getSource().sendError(Text.literal("[AiCompanion] " + e.getMessage()));
                            }
                            return 1;
                        })))
                .then(CommandManager.literal("set")
                    .then(CommandManager.argument("key", StringArgumentType.word())
                        .suggests((ctx, builder) -> suggestKeys(builder))
                        .then(CommandManager.argument("value", StringArgumentType.greedyString())
                            .executes(ctx -> {
                                String key = StringArgumentType.getString(ctx, "key");
                                String value = StringArgumentType.getString(ctx, "value");
                                try {
                                    String result = AdminConfigCommands.set(configFile(), key, value);
                                    reload();
                                    ctx.getSource().sendFeedback(() -> Text.literal("[AiCompanion] " + result), false);
                                } catch (ConfigEditException e) {
                                    ctx.getSource().sendError(Text.literal("[AiCompanion] " + e.getMessage()));
                                }
                                return 1;
                            }))))
                .then(CommandManager.literal("models")
                    .then(CommandManager.literal("list").executes(ctx -> {
                        ctx.getSource().sendFeedback(() -> Text.literal(
                            "[AiCompanion] ai.models: " + String.join(", ", ConfigFileEditor.getModels(configFile()))), false);
                        return 1;
                    }))
                    .then(CommandManager.literal("add")
                        .then(CommandManager.argument("id", StringArgumentType.string())
                            .executes(ctx -> {
                                String id = StringArgumentType.getString(ctx, "id");
                                try {
                                    ConfigFileEditor.addModel(configFile(), id);
                                    reload();
                                    ctx.getSource().sendFeedback(() -> Text.literal("[AiCompanion] Added model: " + id), false);
                                } catch (ConfigEditException e) {
                                    ctx.getSource().sendError(Text.literal("[AiCompanion] " + e.getMessage()));
                                }
                                return 1;
                            })))
                    .then(CommandManager.literal("remove")
                        .then(CommandManager.argument("id", StringArgumentType.string())
                            .executes(ctx -> {
                                String id = StringArgumentType.getString(ctx, "id");
                                try {
                                    ConfigFileEditor.removeModel(configFile(), id);
                                    reload();
                                    ctx.getSource().sendFeedback(() -> Text.literal("[AiCompanion] Removed model: " + id), false);
                                } catch (ConfigEditException e) {
                                    ctx.getSource().sendError(Text.literal("[AiCompanion] " + e.getMessage()));
                                }
                                return 1;
                            }))))));
    }

    private static Path configFile() {
        return CONFIG_DIR.resolve("config.yml");
    }

    private static CompletableFuture<Suggestions> suggestKeys(SuggestionsBuilder builder) {
        for (String key : AdminConfigCommands.suggestKeys(builder.getRemaining())) {
            builder.suggest(key);
        }
        return builder.buildFuture();
    }

    /** (Re)builds everything derived from config.yml/server-info.md/kb/ — used by both server
     *  start and /aicompanion reload. Deliberately doesn't touch askQueue/rateLimiter/memory. */
    private void reload() {
        try {
            Files.createDirectories(CONFIG_DIR);
            saveResourceIfMissing("config.yml", CONFIG_DIR.resolve("config.yml"));
            saveResourceIfMissing("server-info.md", CONFIG_DIR.resolve("server-info.md"));
            ensureKbDirSeeded();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to seed config directory " + CONFIG_DIR, e);
        }

        this.config = new YamlBotConfig(CONFIG_DIR.resolve("config.yml"));
        configureUpdateChecker();
        if (config.aiApiKey() == null || config.aiApiKey().isBlank()) {
            LOGGER.warning("[ai-companion] ai.apiKey is not set in config.yml — every AI call will "
                + "fail until an admin fills in a real API key for ai.provider (" + config.aiProvider() + ").");
        }

        DiscordWebhook discordWebhook = new DiscordWebhook(config.discordWebhookUrl(), config.discordUsername(), LOGGER);
        this.bridge = new FabricGameBridge(() -> server, LOGGER, discordWebhook, config.botName(),
            config.chatStyleNameColor(), config.chatStyleNameBold(),
            config.chatStyleMessageColor(), config.chatStyleMessageBold());

        this.messages = new Messages(config.personality(), config);
        KnowledgeBase kb = new KnowledgeBase(CONFIG_DIR.resolve("kb"), CONFIG_DIR.resolve("server-info.md"));

        AiClient oldClient = this.aiClient;
        this.aiClient = new AiClient(LOGGER, config.aiProvider(), config.aiApiKey(), config.aiBaseUrl(), config.aiModels());
        if (oldClient != null) oldClient.shutdown();

        this.askProcessor = new AskProcessor(LOGGER, config, messages, kb, aiClient, memory, rateLimiter, bridge);

        if (windowTask != null) windowTask.cancel(false);
        long periodMs = Math.max(1000, config.batchWindowMs());
        long initialDelayMs = Math.max(0, periodMs - (System.currentTimeMillis() % periodMs));
        this.windowTask = scheduler.scheduleAtFixedRate(this::runAskWindow, initialDelayMs, periodMs, TimeUnit.MILLISECONDS);

        LOGGER.info("[ai-companion] (re)loaded — answering \"" + config.askPrefix()
            + "\" questions every " + (config.batchWindowMs() / 1000) + "s");
    }

    /** Starts/stops the GitHub release check to match config.yml's checkForUpdates — runs on every
     *  reload, so toggling it with "/aicompanion set checkForUpdates ..." needs no restart. */
    private void configureUpdateChecker() {
        if (config.checkForUpdates() && updateChecker == null) {
            updateChecker = new UpdateChecker(LOGGER, modVersion());
            updateChecker.start();
        } else if (!config.checkForUpdates() && updateChecker != null) {
            updateChecker.stop();
            updateChecker = null;
        }
    }

    /** Privately tells an admin who just joined that a newer release is out (no-op otherwise). */
    private void notifyAdminOfUpdate(String playerName) {
        UpdateChecker checker = updateChecker;
        String notice = checker == null ? null : checker.adminNotice();
        if (notice != null && bridge != null) bridge.sendPrivate(playerName, notice);
    }

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("aicompanion")
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("0");
    }

    private void runAskWindow() {
        List<AskQueue.AskJob> batch = askQueue.tryBeginWindow();
        if (batch == null) return;
        persistState();
        askProcessor.handleAskBatch(batch)
            .exceptionally(e -> {
                LOGGER.log(Level.WARNING, "[ai-companion] error handling ask batch", e);
                return null;
            })
            .whenComplete((v, e) -> {
                askQueue.endWindow();
                persistState();
            });
    }

    private void persistState() {
        if (stateStore == null) return;
        stateStore.save(new StateStore.Data(rateLimiter.snapshot(), askQueue.snapshotPending()));
    }

    private void saveResourceIfMissing(String resourceName, Path target) throws IOException {
        if (Files.exists(target)) return;
        try (InputStream in = AiCompanionMod.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (in == null) throw new IOException("Missing bundled resource: " + resourceName);
            try (OutputStream out = Files.newOutputStream(target)) {
                in.transferTo(out);
            }
        }
    }

    /** Seeds kb/ with a format-documenting starter file ONLY if the folder doesn't exist yet or
     *  is still empty — never overwrites an admin's real knowledge-base files. */
    private void ensureKbDirSeeded() throws IOException {
        Path kbDir = CONFIG_DIR.resolve("kb");
        Files.createDirectories(kbDir);
        try (var stream = Files.list(kbDir)) {
            if (stream.findAny().isEmpty()) {
                saveResourceIfMissing("kb/01-overview.md", kbDir.resolve("01-overview.md"));
            }
        }
    }
}
