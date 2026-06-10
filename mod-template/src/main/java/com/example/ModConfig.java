package com.example;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

/**
 * Configuration for Discord Music Relay.
 *
 * <p>Mirrors the reference project's config system (Core.loadConfig) but uses a
 * simple .properties file instead of YAML to avoid an extra shaded dependency.
 *
 * <p>File location: {@code config/discord-music-relay.properties}
 */
public final class ModConfig {

    private static final String CONFIG_FILE = "config/" + DiscordMusicRelayMod.MOD_ID + ".properties";

    private final String botToken;
    private final long voiceChannelId;
    private final int reconnectDelaySeconds;
    private final int debugLevel;
    private final double volume;

    private ModConfig(String botToken, long voiceChannelId, int reconnectDelaySeconds,
                      int debugLevel, double volume) {
        this.botToken = botToken;
        this.voiceChannelId = voiceChannelId;
        this.reconnectDelaySeconds = reconnectDelaySeconds;
        this.debugLevel = debugLevel;
        this.volume = volume;
    }

    // -----------------------------------------------------------------------
    // Factory
    // -----------------------------------------------------------------------

    /**
     * Loads the config from disk, creating a default file if it does not exist.
     * Always returns a valid (possibly unconfigured) object — never throws.
     */
    public static ModConfig load() {
        Path path = Paths.get(CONFIG_FILE);
        try {
            Files.createDirectories(path.getParent());
        } catch (IOException e) {
            DiscordMusicRelayMod.LOGGER.warn("[{}] Could not create config directory", DiscordMusicRelayMod.MOD_ID, e);
        }

        Properties props = new Properties();

        if (Files.exists(path)) {
            try (InputStream in = Files.newInputStream(path)) {
                props.load(in);
                DiscordMusicRelayMod.LOGGER.info("[{}] Loaded config from {}", DiscordMusicRelayMod.MOD_ID, CONFIG_FILE);
            } catch (IOException e) {
                DiscordMusicRelayMod.LOGGER.error("[{}] Failed to read config file", DiscordMusicRelayMod.MOD_ID, e);
            }
        } else {
            DiscordMusicRelayMod.LOGGER.info("[{}] Config file not found — creating default at {}", DiscordMusicRelayMod.MOD_ID, CONFIG_FILE);
        }

        // Write/update the config file with all defaults filled in
        saveDefaults(path, props);

        String token = props.getProperty("bot_token", "YOUR_BOT_TOKEN_HERE").trim();
        long channelId = parseLong(props.getProperty("voice_channel_id", "0"), 0L);
        int reconnect = parseInt(props.getProperty("reconnect_delay_seconds", "5"), 5);
        int debug = parseInt(props.getProperty("debug_level", "0"), 0);
        double vol = parseDouble(props.getProperty("volume", "1.0"), 1.0);

        ModConfig cfg = new ModConfig(token, channelId, reconnect, debug, vol);
        cfg.logConfig();
        return cfg;
    }

    private static void saveDefaults(Path path, Properties existing) {
        Properties withDefaults = new Properties();
        withDefaults.putAll(existing);
        withDefaults.putIfAbsent("bot_token", "YOUR_BOT_TOKEN_HERE");
        withDefaults.putIfAbsent("voice_channel_id", "0");
        withDefaults.putIfAbsent("reconnect_delay_seconds", "5");
        withDefaults.putIfAbsent("debug_level", "0");
        withDefaults.putIfAbsent("volume", "1.0");

        String header = String.join(System.lineSeparator(),
                "# Discord Music Relay — Configuration",
                "# ",
                "# bot_token: Your Discord bot token.",
                "#   Create a bot at https://discord.com/developers/applications",
                "#   Enable Voice Activity Intent and Message Content Intent.",
                "# ",
                "# voice_channel_id: The ID of the Discord voice channel to listen in.",
                "#   Right-click the channel in Discord (Developer Mode must be on) → Copy ID.",
                "# ",
                "# reconnect_delay_seconds: Seconds to wait before reconnecting after a drop (default 5).",
                "# ",
                "# debug_level: 0=off, 1=basic debug, 2=verbose, 3=extremely verbose.",
                "# ",
                "# volume: Playback volume multiplier sent to Simple Voice Chat (default 1.0).",
                "#   Values above 1.0 can distort; values below 1.0 reduce volume.",
                "# "
        );

        try (Writer w = Files.newBufferedWriter(path)) {
            w.write(header);
            w.write(System.lineSeparator());
            for (String key : new String[]{"bot_token", "voice_channel_id",
                    "reconnect_delay_seconds", "debug_level", "volume"}) {
                w.write(key + "=" + withDefaults.getProperty(key) + System.lineSeparator());
            }
        } catch (IOException e) {
            DiscordMusicRelayMod.LOGGER.warn("[{}] Could not save config defaults", DiscordMusicRelayMod.MOD_ID, e);
        }
    }

    private void logConfig() {
        if (debugLevel > 0) {
            DiscordMusicRelayMod.LOGGER.info("[{}] Config: channelId={} reconnect={}s debug={} volume={}",
                    DiscordMusicRelayMod.MOD_ID, voiceChannelId, reconnectDelaySeconds, debugLevel, volume);
        }
    }

    // -----------------------------------------------------------------------
    // Accessors
    // -----------------------------------------------------------------------

    public boolean isConfigured() {
        return !botToken.isBlank()
                && !botToken.equals("YOUR_BOT_TOKEN_HERE")
                && voiceChannelId != 0;
    }

    public String getBotToken() { return botToken; }
    public long getVoiceChannelId() { return voiceChannelId; }
    public int getReconnectDelaySeconds() { return reconnectDelaySeconds; }
    public int getDebugLevel() { return debugLevel; }
    public double getVolume() { return volume; }

    // -----------------------------------------------------------------------
    // Parse helpers — never throw
    // -----------------------------------------------------------------------

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static double parseDouble(String s, double def) {
        try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return def; }
    }
}
