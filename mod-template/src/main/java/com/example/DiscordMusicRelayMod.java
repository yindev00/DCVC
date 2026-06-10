package com.example;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.mojang.brigadier.builder.LiteralArgumentBuilder.literal;

/**
 * Main Fabric dedicated-server entry point for Discord Music Relay.
 *
 * <p><b>Architecture mapping to voicechat-discord reference project:</b>
 * <ul>
 *   <li>This class ↔ {@code FabricMod.java} / {@code Core.java} — lifecycle coordination</li>
 *   <li>{@link DiscordBotManager}  ↔ {@code DiscordBot.java} — Discord voice session</li>
 *   <li>{@link AudioRelayHandler}  ↔ Rust {@code VoiceHandler} (discord_receive.rs) — audio receive</li>
 *   <li>{@link AudioBroadcaster}   ↔ senderThread + {@code AudioSender.send()} — SVC injection</li>
 *   <li>{@link RelayVoicechatPlugin} ↔ {@code FabricVoicechatPlugin} — SVC API registration</li>
 * </ul>
 *
 * <p>The key architectural difference: instead of Rust/JNI + per-player AudioSender
 * the reference uses, this mod uses pure-Java JDA and SVC's {@code StaticAudioChannel}
 * to broadcast music to every connected SVC player simultaneously (server-wide radio).
 */
public class DiscordMusicRelayMod implements DedicatedServerModInitializer {

    public static final String MOD_ID = "discord-music-relay";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    /**
     * Minecraft server instance — set once SERVER_STARTED fires.
     * Used by {@link AudioBroadcaster#refreshTargets()} to iterate online SVC players.
     */
    public static volatile MinecraftServer server;

    /** Live broadcaster wired to the SVC API. Written by {@link RelayVoicechatPlugin}. */
    public static volatile AudioBroadcaster broadcaster;

    /** Active bot manager — null when the bot is not running. */
    private static volatile DiscordBotManager botManager;

    @Override
    public void onInitializeServer() {
        LOGGER.info("[{}] Initializing Discord Music Relay v{}", MOD_ID, BuildInfo.VERSION);

        // Store server reference for use by AudioBroadcaster
        ServerLifecycleEvents.SERVER_STARTED.register(srv -> server = srv);
        ServerLifecycleEvents.SERVER_STOPPED.register(srv -> {
            server = null;
            LOGGER.info("[{}] Server stopping — shutting down Discord Music Relay", MOD_ID);
            stopBot();
            LOGGER.info("[{}] Shutdown complete", MOD_ID);
        });

        // Start the bot if config is already set up
        ModConfig config = ModConfig.load();
        if (config.isConfigured()) {
            // Delay start slightly to let the server finish initialising
            ServerLifecycleEvents.SERVER_STARTED.register(srv ->
                    new Thread(() -> startBot(ModConfig.load()), MOD_ID + ": Auto Start").start()
            );
        } else {
            LOGGER.warn("[{}] Bot not configured. Edit config/{}.properties and run /musicrelay start",
                    MOD_ID, MOD_ID);
        }

        // Register /musicrelay commands
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(
                        literal("musicrelay")
                                .<ServerCommandSource>executes(ctx -> {
                                    sendFeedback(ctx.getSource(), "Discord Music Relay — available commands:");
                                    sendFeedback(ctx.getSource(), "  /musicrelay start   — start/restart the bot");
                                    sendFeedback(ctx.getSource(), "  /musicrelay stop    — stop the bot");
                                    sendFeedback(ctx.getSource(), "  /musicrelay reload  — reload config and restart");
                                    sendFeedback(ctx.getSource(), "  /musicrelay status  — show current status");
                                    return 1;
                                })
                                .then(literal("start").executes(ctx -> {
                                    if (!ctx.getSource().hasPermissionLevel(2)) {
                                        sendFeedback(ctx.getSource(), "You need operator level 2 for this command.");
                                        return 0;
                                    }
                                    ModConfig cfg = ModConfig.load();
                                    if (!cfg.isConfigured()) {
                                        sendFeedback(ctx.getSource(),
                                                "Bot not configured. Edit config/" + MOD_ID + ".properties first.");
                                        return 0;
                                    }
                                    sendFeedback(ctx.getSource(), "Starting Discord Music Relay bot...");
                                    new Thread(() -> {
                                        startBot(cfg);
                                        sendFeedback(ctx.getSource(), "Bot started.");
                                    }, MOD_ID + ": Command Start").start();
                                    return 1;
                                }))
                                .then(literal("stop").executes(ctx -> {
                                    if (!ctx.getSource().hasPermissionLevel(2)) {
                                        sendFeedback(ctx.getSource(), "You need operator level 2 for this command.");
                                        return 0;
                                    }
                                    sendFeedback(ctx.getSource(), "Stopping Discord Music Relay bot...");
                                    new Thread(() -> {
                                        stopBot();
                                        sendFeedback(ctx.getSource(), "Bot stopped.");
                                    }, MOD_ID + ": Command Stop").start();
                                    return 1;
                                }))
                                .then(literal("reload").executes(ctx -> {
                                    if (!ctx.getSource().hasPermissionLevel(2)) {
                                        sendFeedback(ctx.getSource(), "You need operator level 2 for this command.");
                                        return 0;
                                    }
                                    sendFeedback(ctx.getSource(), "Reloading config...");
                                    new Thread(() -> {
                                        stopBot();
                                        ModConfig cfg = ModConfig.load();
                                        if (cfg.isConfigured()) {
                                            startBot(cfg);
                                            sendFeedback(ctx.getSource(), "Reloaded and restarted with new config.");
                                        } else {
                                            sendFeedback(ctx.getSource(),
                                                    "Config is incomplete. Edit config/" + MOD_ID + ".properties");
                                        }
                                    }, MOD_ID + ": Command Reload").start();
                                    return 1;
                                }))
                                .then(literal("status").executes(ctx -> {
                                    DiscordBotManager mgr = botManager;
                                    if (mgr == null) {
                                        sendFeedback(ctx.getSource(), "Bot status: STOPPED");
                                    } else if (mgr.isConnected()) {
                                        sendFeedback(ctx.getSource(), "Bot status: CONNECTED");
                                        sendFeedback(ctx.getSource(), "  Voice channel : " + mgr.getChannelName());
                                        sendFeedback(ctx.getSource(), "  Packets to SVC: " + mgr.getPacketsSent());
                                        sendFeedback(ctx.getSource(), "  SVC ready     : " + (broadcaster != null));
                                    } else {
                                        sendFeedback(ctx.getSource(), "Bot status: CONNECTING...");
                                    }
                                    return 1;
                                }))
                )
        );

        LOGGER.info("[{}] Initialization complete", MOD_ID);
    }

    // -----------------------------------------------------------------------
    // Bot lifecycle helpers
    // -----------------------------------------------------------------------

    public static synchronized void startBot(ModConfig config) {
        stopBot();
        LOGGER.info("[{}] Starting bot (voice channel ID={})", MOD_ID, config.getVoiceChannelId());
        try {
            botManager = new DiscordBotManager(config, broadcaster);
            botManager.start();
        } catch (Exception e) {
            LOGGER.error("[{}] Failed to start bot", MOD_ID, e);
            botManager = null;
        }
    }

    public static synchronized void stopBot() {
        DiscordBotManager mgr = botManager;
        if (mgr != null) {
            mgr.shutdown();
            botManager = null;
        }
    }

    /**
     * Called by {@link RelayVoicechatPlugin} once the SVC API is ready.
     * Wires the broadcaster into the already-running bot (if any).
     */
    public static void onSvcApiReady(AudioBroadcaster bc) {
        LOGGER.info("[{}] Simple Voice Chat API is ready — wiring broadcaster", MOD_ID);
        broadcaster = bc;
        DiscordBotManager mgr = botManager;
        if (mgr != null) {
            mgr.setBroadcaster(bc);
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static void sendFeedback(ServerCommandSource source, String message) {
        try {
            source.sendMessage(Text.literal("[MusicRelay] " + message));
        } catch (Exception ignored) {
        }
    }
}
