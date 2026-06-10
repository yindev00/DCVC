package com.example;

import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Receives raw 48 kHz stereo PCM audio from JDA, downmixes it to mono, and
 * plays it through Simple Voice Chat as a server-wide static (non-positional)
 * audio channel so that all SVC-connected players hear it simultaneously.
 *
 * <p><b>Architecture mapping (reference vs. this class):</b>
 * <ul>
 *   <li>Reference: raw Opus from Discord via JNI {@code _blockForSpeakingBufferOpusData()},
 *       then {@code AudioSender.send(opus)} to one player's per-player channel.</li>
 *   <li>This class: PCM from JDA via {@link #queuePcm(short[])}, then encoded using
 *       SVC's own {@link OpusEncoder} and played on a {@link StaticAudioChannel} that
 *       targets every connected SVC client — a server-wide radio.</li>
 * </ul>
 *
 * <p><b>Threading model:</b>
 * <ul>
 *   <li>Producer: JDA audio thread → {@link #queuePcm(short[])} every 20 ms.</li>
 *   <li>Consumer: SVC's {@link AudioPlayer} internal thread calls our {@link Supplier}
 *       every 20 ms to pull the next mono PCM frame.</li>
 *   <li>Refresh: a scheduled executor adds newly-connected SVC players as targets every 500 ms.</li>
 * </ul>
 */
public final class AudioBroadcaster {

    private static final Logger LOGGER = LoggerFactory.getLogger(AudioBroadcaster.class);

    /** SVC audio frame size: 960 mono samples = 20 ms at 48 kHz. */
    private static final int FRAME_SIZE = 960;

    /** Stereo frame size from JDA: 960 samples × 2 channels. */
    private static final int STEREO_FRAME_SIZE = 1920;

    /** Silence frames: pre-allocated to avoid GC pressure. */
    private static final short[] SILENCE = new short[FRAME_SIZE];

    /**
     * Max queued frames before dropping (≈1 s of audio headroom).
     * Mirrors the {@code MAX_AUDIO_BUFFER} constant in the reference's {@code audio_util.rs}.
     */
    private static final int QUEUE_CAPACITY = 50;

    /**
     * If no audio has been queued for this long, reset the Opus encoder state.
     * Mirrors {@code MILLISECONDS_UNTIL_RESET} in the reference's {@code DiscordBot.java}.
     */
    private static final long RESET_AFTER_SILENCE_MS = 1_000;

    private final VoicechatServerApi svcApi;

    /** Queue between JDA audio thread (producer) and AudioPlayer supplier (consumer). */
    private final BlockingQueue<short[]> monoQueue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);

    private volatile StaticAudioChannel channel;
    private volatile OpusEncoder encoder;
    private volatile AudioPlayer audioPlayer;
    private volatile ScheduledExecutorService refreshScheduler;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicLong packetsSent = new AtomicLong(0);
    private volatile long lastAudioMs = 0;

    public AudioBroadcaster(VoicechatServerApi svcApi) {
        this.svcApi = svcApi;
    }

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    /**
     * Create the SVC audio channel, encoder, and AudioPlayer.
     * Must be called once the SVC API is available.
     *
     * <p>Mirrors the reference's {@code start()} in DiscordBot.java which creates the
     * AudioSender and kicks off the senderThread.
     */
    public synchronized void start() {
        if (active.get()) return;

        // Create a static audio channel — non-positional, heard by all targets
        UUID channelId = UUID.randomUUID();
        channel = svcApi.createStaticAudioChannel(channelId);
        if (channel == null) {
            LOGGER.error("[{}] Failed to create StaticAudioChannel — is Simple Voice Chat installed?",
                    DiscordMusicRelayMod.MOD_ID);
            return;
        }

        // Players in isolated SVC groups should still hear the music relay
        channel.setBypassGroupIsolation(true);

        // Use SVC's built-in Opus encoder (no external codec library needed)
        encoder = svcApi.createEncoder();
        if (encoder == null) {
            LOGGER.error("[{}] Failed to create SVC OpusEncoder", DiscordMusicRelayMod.MOD_ID);
            channel.flush();
            return;
        }

        active.set(true);
        monoQueue.clear();

        // AudioPlayer supplier: called every 20 ms by SVC's internal player thread.
        // Returns the next mono PCM frame, silence during gaps, or null to stop.
        // Mirrors the reference's senderThread that calls _blockForSpeakingBufferOpusData().
        audioPlayer = svcApi.createAudioPlayer(channel, encoder, () -> {
            if (!active.get()) return null; // signal AudioPlayer to stop

            short[] frame;
            try {
                // Wait up to 50 ms for a frame; return silence if nothing arrives
                frame = monoQueue.poll(50, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }

            if (!active.get()) return null;

            if (frame != null) {
                packetsSent.incrementAndGet();
                long now = System.currentTimeMillis();
                // Reset encoder state after a silence gap (mirrors reference reset logic)
                if (lastAudioMs != 0 && now - lastAudioMs > RESET_AFTER_SILENCE_MS) {
                    if (encoder != null) {
                        encoder.resetState();
                        LOGGER.debug("[{}] Encoder state reset after {}ms silence",
                                DiscordMusicRelayMod.MOD_ID, now - lastAudioMs);
                    }
                }
                lastAudioMs = now;
                return frame;
            } else {
                // No music — return silence to keep the AudioPlayer alive
                return SILENCE;
            }
        });

        audioPlayer.setOnStopped(() ->
                LOGGER.debug("[{}] AudioPlayer stopped", DiscordMusicRelayMod.MOD_ID));
        audioPlayer.startPlaying();

        // Periodically refresh the target list so newly-joined players hear the music
        refreshScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, DiscordMusicRelayMod.MOD_ID + ": Target Refresh");
            t.setDaemon(true);
            return t;
        });
        refreshScheduler.scheduleAtFixedRate(this::refreshTargets, 0, 500, TimeUnit.MILLISECONDS);

        LOGGER.info("[{}] AudioBroadcaster started — streaming to all SVC clients", DiscordMusicRelayMod.MOD_ID);
    }

    /**
     * Stop playback and release all SVC resources.
     * Mirrors the reference's stop() / free() methods.
     */
    public synchronized void stop() {
        active.set(false);

        if (refreshScheduler != null) {
            refreshScheduler.shutdownNow();
            refreshScheduler = null;
        }

        AudioPlayer ap = audioPlayer;
        if (ap != null) {
            ap.stopPlaying();
            audioPlayer = null;
        }

        OpusEncoder enc = encoder;
        if (enc != null) {
            enc.close();
            encoder = null;
        }

        StaticAudioChannel ch = channel;
        if (ch != null) {
            ch.flush();
            channel = null;
        }

        monoQueue.clear();
        lastAudioMs = 0;
        LOGGER.info("[{}] AudioBroadcaster stopped", DiscordMusicRelayMod.MOD_ID);
    }

    // -----------------------------------------------------------------------
    // Producer — called by JDA audio thread
    // -----------------------------------------------------------------------

    /**
     * Queue a 20 ms stereo PCM frame (1920 shorts at 48 kHz) for broadcasting.
     *
     * <p>JDA supplies stereo (interleaved L/R) frames; we downmix to mono before
     * queuing since SVC expects single-channel audio.
     *
     * <p>If the queue is full, the frame is silently dropped — mirrors the reference's
     * full-buffer check in {@code discord_receive.rs}.
     *
     * @param stereoFrame 1920 interleaved L/R shorts at 48 kHz
     */
    public void queuePcm(short[] stereoFrame) {
        if (!active.get()) return;

        short[] mono = downmixToMono(stereoFrame);
        if (!monoQueue.offer(mono)) {
            LOGGER.debug("[{}] PCM queue full — dropping frame", DiscordMusicRelayMod.MOD_ID);
        }
    }

    // -----------------------------------------------------------------------
    // Target management
    // -----------------------------------------------------------------------

    /**
     * Refresh the StaticAudioChannel's target list to include all currently
     * SVC-connected players. Run every 500 ms on the refresh scheduler.
     *
     * <p>There is no SVC API event for "player connected to voice chat",
     * so we poll the player list periodically. New players will start hearing
     * the relay within 500 ms of connecting their SVC client.
     */
    private void refreshTargets() {
        StaticAudioChannel ch = channel;
        if (ch == null || ch.isClosed()) return;

        MinecraftServer srv = DiscordMusicRelayMod.server;
        if (srv == null) return;

        try {
            ch.clearTargets();
            int count = 0;
            for (ServerPlayerEntity mcPlayer : srv.getPlayerManager().getPlayerList()) {
                VoicechatConnection conn = svcApi.getConnectionOf(mcPlayer.getUuid());
                if (conn != null) {
                    ch.addTarget(conn);
                    count++;
                }
            }
            LOGGER.debug("[{}] Refreshed {} SVC targets", DiscordMusicRelayMod.MOD_ID, count);
        } catch (Exception e) {
            LOGGER.warn("[{}] Error refreshing SVC targets", DiscordMusicRelayMod.MOD_ID, e);
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Downmix 1920 interleaved stereo shorts (L/R at 48 kHz) to 960 mono shorts.
     * Arithmetic-shift-right preserves sign and clips naturally.
     *
     * <p>Mirrors the Rust-side stereo-to-mono logic that would happen after
     * decoding in the reference project.
     */
    private static short[] downmixToMono(short[] stereo) {
        short[] mono = new short[FRAME_SIZE];
        for (int i = 0; i < FRAME_SIZE; i++) {
            int l = stereo[i * 2];
            int r = stereo[i * 2 + 1];
            int mixed = (l + r) >> 1;
            // Clamp to short range (shouldn't normally overflow, but be safe)
            if (mixed > Short.MAX_VALUE) mixed = Short.MAX_VALUE;
            else if (mixed < Short.MIN_VALUE) mixed = Short.MIN_VALUE;
            mono[i] = (short) mixed;
        }
        return mono;
    }

    // -----------------------------------------------------------------------
    // Accessors
    // -----------------------------------------------------------------------

    public long getPacketsSent() { return packetsSent.get(); }
    public boolean isActive()    { return active.get(); }
}
