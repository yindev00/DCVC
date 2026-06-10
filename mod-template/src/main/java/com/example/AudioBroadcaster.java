package com.example;

import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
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
 *   <li>Reference: raw Opus from Discord via JNI, then {@code AudioSender.send(opus)} per player.</li>
 *   <li>This class: PCM from JDA via {@link #queuePcm(short[])}, encoded using SVC's own
 *       {@link OpusEncoder}, then broadcast via {@link StaticAudioChannel} to all SVC clients.</li>
 * </ul>
 *
 * <p><b>Threading model:</b>
 * <ul>
 *   <li>Producer: JDA audio thread → {@link #queuePcm(short[])} every 20 ms.</li>
 *   <li>Consumer: SVC's {@link AudioPlayer} internal thread calls our {@link java.util.function.Supplier}
 *       every 20 ms to pull the next mono PCM frame.</li>
 *   <li>Refresh: a scheduled executor refreshes SVC player targets every 500 ms.</li>
 * </ul>
 */
public final class AudioBroadcaster {

    private static final Logger LOGGER = LoggerFactory.getLogger(AudioBroadcaster.class);

    /** SVC audio frame: 960 mono samples = 20 ms at 48 kHz. */
    private static final int FRAME_SIZE = 960;

    /** Silence frame — returned when no audio is queued (keeps AudioPlayer alive). */
    private static final short[] SILENCE = new short[FRAME_SIZE];

    /**
     * Max queued frames before dropping (≈1 s of headroom).
     * Mirrors {@code MAX_AUDIO_BUFFER} in the reference's audio_util.rs.
     */
    private static final int QUEUE_CAPACITY = 50;

    /**
     * After this silence gap, reset the Opus encoder state to avoid artefacts on resume.
     * Mirrors {@code MILLISECONDS_UNTIL_RESET} in the reference's DiscordBot.java.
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
     * Create the SVC audio channel, encoder, and AudioPlayer — then start streaming.
     * Mirrors the reference's start() which creates AudioSender and kicks off senderThread.
     */
    public synchronized void start() {
        if (active.get()) return;

        UUID channelId = UUID.randomUUID();
        channel = svcApi.createStaticAudioChannel(channelId);
        if (channel == null) {
            LOGGER.error("[{}] Failed to create StaticAudioChannel — is Simple Voice Chat installed?",
                    DiscordMusicRelayMod.MOD_ID);
            return;
        }
        // Players in isolated SVC groups still hear the music relay
        channel.setBypassGroupIsolation(true);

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
            if (!active.get()) return null;

            short[] frame;
            try {
                frame = monoQueue.poll(50, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }

            if (!active.get()) return null;

            if (frame != null) {
                packetsSent.incrementAndGet();
                long now = System.currentTimeMillis();
                if (lastAudioMs != 0 && now - lastAudioMs > RESET_AFTER_SILENCE_MS) {
                    OpusEncoder enc = encoder;
                    if (enc != null) {
                        enc.resetState();
                        LOGGER.debug("[{}] Encoder state reset after silence", DiscordMusicRelayMod.MOD_ID);
                    }
                }
                lastAudioMs = now;
                return frame;
            }
            // No music — return silence to keep the AudioPlayer alive
            return SILENCE;
        });

        audioPlayer.setOnStopped(() ->
                LOGGER.debug("[{}] AudioPlayer stopped", DiscordMusicRelayMod.MOD_ID));
        audioPlayer.startPlaying();

        // Refresh target list so newly-connected SVC players hear the music
        refreshScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, DiscordMusicRelayMod.MOD_ID + ": Target Refresh");
            t.setDaemon(true);
            return t;
        });
        refreshScheduler.scheduleAtFixedRate(this::refreshTargets, 0, 500, TimeUnit.MILLISECONDS);

        LOGGER.info("[{}] AudioBroadcaster started", DiscordMusicRelayMod.MOD_ID);
    }

    /** Stop playback and release all SVC resources. */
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
     * Queue a 20 ms stereo PCM frame for broadcasting.
     *
     * <p>JDA supplies stereo (interleaved L/R) frames; we downmix to mono before queuing
     * since SVC expects single-channel audio (960 samples per 20 ms frame).
     *
     * <p>If the queue is full the frame is dropped — mirrors the full-buffer check in
     * the reference's discord_receive.rs.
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
     * Refresh the StaticAudioChannel target list to include all currently SVC-connected players.
     * Runs every 500 ms.  New players start hearing the relay within 500 ms of their SVC connection.
     */
    private void refreshTargets() {
        StaticAudioChannel ch = channel;
        if (ch == null || ch.isClosed()) return;

        MinecraftServer srv = DiscordMusicRelayMod.server;
        if (srv == null) return;

        try {
            ch.clearTargets();
            int count = 0;
            for (ServerPlayer mcPlayer : srv.getPlayerList().getPlayers()) {
                VoicechatConnection conn = svcApi.getConnectionOf(mcPlayer.getUUID());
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
     * Downmix 1920 interleaved stereo shorts to 960 mono shorts.
     * Arithmetic-shift-right preserves sign; no overflow possible since both inputs are shorts.
     */
    private static short[] downmixToMono(short[] stereo) {
        short[] mono = new short[FRAME_SIZE];
        for (int i = 0; i < FRAME_SIZE; i++) {
            int l = stereo[i * 2];
            int r = stereo[i * 2 + 1];
            mono[i] = (short) ((l + r) >> 1);
        }
        return mono;
    }

    // -----------------------------------------------------------------------
    // Accessors
    // -----------------------------------------------------------------------

    public long getPacketsSent() { return packetsSent.get(); }
    public boolean isActive()    { return active.get(); }
}
