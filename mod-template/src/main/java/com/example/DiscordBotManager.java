package com.example;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.managers.AudioManager;
import net.dv8tion.jda.api.requests.GatewayIntent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the lifecycle of the JDA (Java Discord API) bot and its voice connection.
 *
 * <p>Architecture mirrors the reference project's {@code DiscordBot.java} and the Rust
 * {@code DiscordBot} struct in {@code mod.rs}:
 * <ul>
 *   <li>{@link #start()} ↔ {@code _logIn(ptr)} + {@code _start(ptr)} in the reference</li>
 *   <li>{@link #shutdown()} ↔ {@code _stop(ptr)} in the reference</li>
 *   <li>Reconnect loop ↔ songbird's automatic reconnect in the reference</li>
 *   <li>{@link AudioRelayHandler} ↔ {@code VoiceHandler} (discord_receive.rs)</li>
 *   <li>{@link AudioBroadcaster} ↔ {@code senderThread} + {@code AudioSender.send()} in the reference</li>
 * </ul>
 *
 * <p>Key difference: the reference links the Discord bot to a specific Minecraft player and
 * uses per-player {@code AudioSender}. This implementation broadcasts to all SVC clients
 * via {@code StaticSoundPacket}, making it a server-wide music radio.
 */
public final class DiscordBotManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordBotManager.class);

    private final ModConfig config;
    private volatile AudioBroadcaster broadcaster;
    private volatile AudioRelayHandler audioHandler;

    private volatile JDA jda;
    private volatile boolean connected = false;
    private volatile String channelName = "unknown";

    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, DiscordMusicRelayMod.MOD_ID + ": Reconnect Scheduler");
                t.setDaemon(true);
                return t;
            });
    private volatile ScheduledFuture<?> reconnectTask;

    public DiscordBotManager(ModConfig config, AudioBroadcaster broadcaster) {
        this.config = config;
        this.broadcaster = broadcaster;
    }

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    /**
     * Initialize JDA, log in, and join the configured voice channel.
     * Blocks until JDA is ready.
     *
     * <p>Mirrors {@code _logIn(ptr)} + {@code _start(ptr)} from the reference.
     */
    public void start() {
        if (shutdownRequested.get()) {
            LOGGER.warn("[{}] start() called after shutdown — ignoring", DiscordMusicRelayMod.MOD_ID);
            return;
        }

        LOGGER.info("[{}] Logging in to Discord...", DiscordMusicRelayMod.MOD_ID);
        try {
            jda = JDABuilder
                    .createDefault(config.getBotToken())
                    .enableIntents(
                            GatewayIntent.GUILD_VOICE_STATES,
                            GatewayIntent.GUILD_MESSAGES
                    )
                    .setAutoReconnect(true)
                    .build()
                    .awaitReady();

            LOGGER.info("[{}] JDA ready — bot tag: {}", DiscordMusicRelayMod.MOD_ID,
                    jda.getSelfUser().getAsTag());
        } catch (Exception e) {
            LOGGER.error("[{}] Failed to log in to Discord", DiscordMusicRelayMod.MOD_ID, e);
            scheduleReconnect();
            return;
        }

        connectToVoiceChannel();
    }

    /**
     * Disconnect from voice, shut down JDA, and cancel reconnect tasks.
     * Mirrors {@code _stop(ptr)} + {@code stop()} from the reference.
     */
    public void shutdown() {
        LOGGER.info("[{}] Shutting down DiscordBotManager", DiscordMusicRelayMod.MOD_ID);
        shutdownRequested.set(true);

        cancelReconnect();

        disconnectVoice();

        if (broadcaster != null) {
            broadcaster.stop();
        }

        JDA j = jda;
        if (j != null) {
            j.shutdown();
            try { j.awaitShutdown(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            jda = null;
        }

        scheduler.shutdownNow();
        connected = false;
        LOGGER.info("[{}] DiscordBotManager shut down", DiscordMusicRelayMod.MOD_ID);
    }

    // -----------------------------------------------------------------------
    // Voice connection
    // -----------------------------------------------------------------------

    /**
     * Join the configured voice channel and attach the {@link AudioRelayHandler}.
     * Schedules a reconnect on failure.
     *
     * <p>Mirrors {@code start.rs} in the reference project — joins the guild voice
     * channel and registers the audio event handler.
     */
    private void connectToVoiceChannel() {
        if (jda == null || shutdownRequested.get()) return;

        long channelId = config.getVoiceChannelId();
        LOGGER.info("[{}] Joining voice channel {}", DiscordMusicRelayMod.MOD_ID, channelId);

        try {
            VoiceChannel vc = jda.getVoiceChannelById(channelId);
            if (vc == null) {
                // Try searching all guilds
                for (Guild guild : jda.getGuilds()) {
                    vc = guild.getVoiceChannelById(channelId);
                    if (vc != null) break;
                }
            }

            if (vc == null) {
                LOGGER.error("[{}] Voice channel {} not found. Make sure the bot is in the correct guild " +
                        "and the channel ID is correct.", DiscordMusicRelayMod.MOD_ID, channelId);
                scheduleReconnect();
                return;
            }

            channelName = vc.getName();
            Guild guild = vc.getGuild();
            AudioManager audioManager = guild.getAudioManager();

            // Start the broadcaster (creates Opus encoder and sender thread)
            if (broadcaster != null) {
                broadcaster.start();
            }

            // Attach the audio receive handler — mirrors VoiceHandler registration in start.rs
            audioHandler = new AudioRelayHandler(broadcaster, config.getVolume(), config.getDebugLevel());
            audioManager.setReceivingHandler(audioHandler);

            // Join the voice channel
            audioManager.openAudioConnection(vc);

            connected = true;
            LOGGER.info("[{}] Successfully joined voice channel \"{}\" (guild: {})",
                    DiscordMusicRelayMod.MOD_ID, channelName, guild.getName());
            LOGGER.info("[{}] Music relay is ACTIVE — audio will now stream into Simple Voice Chat",
                    DiscordMusicRelayMod.MOD_ID);

        } catch (ErrorResponseException e) {
            LOGGER.error("[{}] Discord API error when joining voice channel", DiscordMusicRelayMod.MOD_ID, e);
            connected = false;
            scheduleReconnect();
        } catch (Exception e) {
            LOGGER.error("[{}] Unexpected error when joining voice channel", DiscordMusicRelayMod.MOD_ID, e);
            connected = false;
            scheduleReconnect();
        }
    }

    /** Disconnect the bot from the current voice channel without shutting down JDA. */
    private void disconnectVoice() {
        JDA j = jda;
        if (j == null) return;
        try {
            for (Guild guild : j.getGuilds()) {
                AudioManager am = guild.getAudioManager();
                if (am.isConnected()) {
                    am.setReceivingHandler(null);
                    am.closeAudioConnection();
                    LOGGER.info("[{}] Disconnected from voice channel in guild {}",
                            DiscordMusicRelayMod.MOD_ID, guild.getName());
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[{}] Error while disconnecting from voice", DiscordMusicRelayMod.MOD_ID, e);
        }
        connected = false;
    }

    // -----------------------------------------------------------------------
    // Auto-reconnect — mirrors songbird's auto-reconnect in the reference
    // -----------------------------------------------------------------------

    /**
     * Schedule a full reconnect after the configured delay.
     *
     * <p>Mirrors the auto-reconnect behaviour described in the reference (implemented
     * in songbird for the reference; done explicitly here for clarity).
     */
    private void scheduleReconnect() {
        if (shutdownRequested.get()) return;
        int delay = config.getReconnectDelaySeconds();
        LOGGER.info("[{}] Will attempt reconnect in {} second(s)...", DiscordMusicRelayMod.MOD_ID, delay);
        reconnectTask = scheduler.schedule(() -> {
            if (!shutdownRequested.get()) {
                LOGGER.info("[{}] Reconnecting to Discord...", DiscordMusicRelayMod.MOD_ID);
                disconnectVoice();
                if (jda == null) {
                    start(); // full re-login
                } else {
                    connectToVoiceChannel(); // just re-join voice
                }
            }
        }, delay, TimeUnit.SECONDS);
    }

    private void cancelReconnect() {
        ScheduledFuture<?> task = reconnectTask;
        if (task != null) {
            task.cancel(false);
            reconnectTask = null;
        }
    }

    // -----------------------------------------------------------------------
    // Accessors
    // -----------------------------------------------------------------------

    /** Called by {@link DiscordMusicRelayMod#onSvcApiReady} when SVC loads after the bot. */
    public void setBroadcaster(AudioBroadcaster bc) {
        this.broadcaster = bc;
        if (audioHandler != null) {
            // Re-attach the handler with the live broadcaster
            audioHandler = new AudioRelayHandler(bc, config.getVolume(), config.getDebugLevel());
            JDA j = jda;
            if (j != null) {
                for (Guild guild : j.getGuilds()) {
                    guild.getAudioManager().setReceivingHandler(audioHandler);
                }
            }
            bc.start();
        }
    }

    public boolean isConnected() { return connected; }
    public String getChannelName() { return channelName; }
    public long getPacketsSent() {
        AudioBroadcaster bc = broadcaster;
        return bc != null ? bc.getPacketsSent() : 0;
    }
}
