package com.example;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main Fabric dedicated-server entry point for Discord Music Relay.
 *
 * <p><b>Architecture mapping to voicechat-discord reference project:</b>
 * <ul>
 *   <li>This class ↔ {@code FabricMod.java} / {@code Core.java} — lifecycle coordination</li>
 *   <li>{@link DiscordBotManager}    ↔ {@code DiscordBot.java} — Discord voice session</li>
 *   <li>{@link AudioRelayHandler}    ↔ Rust {@code VoiceHandler} (discord_receive.rs) — audio receive</li>
 *   <li>{@link AudioBroadcaster}     ↔ senderThread + {@code AudioSender.send()} — SVC injection</li>
 *   <li>{@link RelayVoicechatPlugin} ↔ {@code FabricVoicechatPlugin} — SVC API registration</li>
 * </ul>
 *
 * <p>The key architectural difference from the reference: instead of Rust/JNI + per-player
 * AudioSender, this mod uses pure-Java JDA and SVC's {@code StaticAudioChannel} to broadcast
 * music to every connected SVC player simultaneously (server-wide radio).
 */
public class DiscordMusicRelayMod implements DedicatedServerModInitializer {

    public static final String MOD_ID = "discord-music-relay";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    /**
     * Minecraft server instance — set once SERVER_STARTED fires.
     * Used by {@link AudioBroadcaster} to iterate online players for SVC target refresh.
     */
    public static volatile MinecraftServer server;

    /** Live broadcaster wired to the SVC API. Written by {@link RelayVoicechatPlugin}. */
    public static volatile AudioBroadcaster broadcaster;

    /** Active bot manager — null when the bot is not running. */
    private static volatile DiscordBotManager botManager;

    @Override
    public void onInitializeServer() {
        LOGGER.info("[{}] Initializing Discord Music Relay v{}", MOD_ID, BuildInfo.VERSION);

        ServerLifecycleEvents.SERVER_STARTED.register(srv -> server = srv);
        ServerLifecycleEvents.SERVER_STOPPED.register(srv -> {
            server = null;
            LOGGER.info("[{}] Server stopping — shutting down Discord Music Relay", MOD_ID);
            stopBot();
            LOGGER.info("[{}] Shutdown complete", MOD_ID);
        });

        // Auto-start after server finishes loading, if already configured
        ModConfig initialConfig = ModConfig.load();
        if (initialConfig.isConfigured()) {
            ServerLifecycleEvents.SERVER_STARTED.register(srv ->
                    new Thread(() -> startBot(ModConfig.load()), MOD_ID + ": Auto Start").start()
            );
        } else {
            LOGGER.warn("[{}] Bot not configured. Edit config/{}.properties then run /musicrelay start",
                    MOD_ID, MOD_ID);
        }

        // /musicrelay command tree
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(
                        LiteralArgumentBuilder.<CommandSourceStack>literal("musicrelay")
                                .executes(ctx -> {
                                    sendFeedback(ctx.getSource(), "Discord Music Relay — available commands:");
                                    sendFeedback(ctx.getSource(), "  /musicrelay start   — start/restart the bot");
                                    sendFeedback(ctx.getSource(), "  /musicrelay stop    — stop the bot");
                                    sendFeedback(ctx.getSource(), "  /musicrelay reload  — reload config and restart");
                                    sendFeedback(ctx.getSource(), "  /musicrelay status  — show current status");
                                    return 1;
                                })
                                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("start")
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            if (!src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                                                sendFeedback(src, "You need gamemaster/OP level 2 for this command.");
                                                return 0;
                                            }
                                            ModConfig cfg = ModConfig.load();
                                            if (!cfg.isConfigured()) {
                                                sendFeedback(src,
                                                        "Bot not configured. Edit config/" + MOD_ID + ".properties first.");
                                                return 0;
                                            }
                                            sendFeedback(src, "Starting Discord Music Relay bot...");
                                            new Thread(() -> {
                                                startBot(cfg);
                                                sendFeedback(src, "Bot started.");
                                            }, MOD_ID + ": Command Start").start();
                                            return 1;
                                        }))
                                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("stop")
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            if (!src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                                                sendFeedback(src, "You need gamemaster/OP level 2 for this command.");
                                                return 0;
                                            }
                                            sendFeedback(src, "Stopping Discord Music Relay bot...");
                                            new Thread(() -> {
                                                stopBot();
                                                sendFeedback(src, "Bot stopped.");
                                            }, MOD_ID + ": Command Stop").start();
                                            return 1;
                                        }))
                                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("reload")
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            if (!src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                                                sendFeedback(src, "You need gamemaster/OP level 2 for this command.");
                                                return 0;
                                            }
                                            sendFeedback(src, "Reloading config...");
                                            new Thread(() -> {
                                                stopBot();
                                                ModConfig cfg = ModConfig.load();
                                                if (cfg.isConfigured()) {
                                                    startBot(cfg);
                                                    sendFeedback(src, "Reloaded and restarted with new config.");
                                                } else {
                                                    sendFeedback(src,
                                                            "Config incomplete. Edit config/" + MOD_ID + ".properties");
                                                }
                                            }, MOD_ID + ": Command Reload").start();
                                            return 1;
                                        }))
                                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("status")
                                        .executes(ctx -> {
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

    private static void sendFeedback(CommandSourceStack source, String message) {
        try {
            source.sendSystemMessage(Component.literal("[MusicRelay] " + message));
        } catch (Exception ignored) {
        }
    }
}
