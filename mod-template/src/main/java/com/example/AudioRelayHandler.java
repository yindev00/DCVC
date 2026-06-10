package com.example;

import net.dv8tion.jda.api.audio.AudioReceiveHandler;
import net.dv8tion.jda.api.audio.CombinedAudio;
import net.dv8tion.jda.api.audio.UserAudio;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JDA audio receive handler that captures combined (mixed) audio from a Discord voice
 * channel and forwards it to {@link AudioBroadcaster} for injection into SVC.
 *
 * <p>Architecture mirrors {@code VoiceHandler} in the reference project's
 * {@code discord_receive.rs}: receives raw audio from Discord and pushes it
 * into a buffer for the sender thread to consume.
 *
 * <p>JDA calls {@link #handleCombinedAudio} every 20 ms with mixed PCM from all active
 * speakers. This is ideal for a music relay — we receive the music bot's audio combined
 * with any other speakers.
 *
 * <p>Audio format from JDA: 48 kHz, stereo, 16-bit signed little-endian PCM, 20 ms per
 * frame. {@link CombinedAudio#getAudioData(double)} returns this as {@code byte[]}.
 * We convert to {@code short[]} (1920 shorts = 960 L + 960 R, interleaved) before queuing.
 */
public final class AudioRelayHandler implements AudioReceiveHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(AudioRelayHandler.class);

    /** Expected byte count for one stereo 20 ms frame: 960 samples × 2 ch × 2 bytes. */
    private static final int STEREO_BYTE_COUNT = 960 * 2 * 2;

    private final AudioBroadcaster broadcaster;
    private final double volume;
    private final int debugLevel;

    private final AtomicLong silentFramesSkipped  = new AtomicLong(0);
    private final AtomicLong audioFramesForwarded = new AtomicLong(0);

    public AudioRelayHandler(AudioBroadcaster broadcaster, double volume, int debugLevel) {
        this.broadcaster = broadcaster;
        this.volume      = volume;
        this.debugLevel  = debugLevel;
    }

    // -----------------------------------------------------------------------
    // AudioReceiveHandler
    // -----------------------------------------------------------------------

    /**
     * Opt in to combined (mixed) audio — perfect for a music relay.
     * Mirrors the reference's VoiceHandler which processes all speakers together.
     */
    @Override
    public boolean canReceiveCombined() {
        return broadcaster != null;
    }

    /** Per-user audio is not needed for the relay. */
    @Override
    public boolean canReceiveUser() {
        return false;
    }

    /**
     * Called by JDA every 20 ms with the combined PCM from all active speakers.
     *
     * <p>Mirrors the reference's equivalent of {@code received_audio_tx.send(payload)}:
     * we push the audio into the broadcaster's queue for the AudioPlayer supplier to consume.
     *
     * @param combinedAudio mixed 48 kHz stereo 16-bit PCM as a {@code byte[]} (little-endian)
     */
    @Override
    public void handleCombinedAudio(@NotNull CombinedAudio combinedAudio) {
        if (broadcaster == null) return;

        // getAudioData(volume) returns stereo 16-bit little-endian PCM as byte[]
        byte[] pcmBytes = combinedAudio.getAudioData(volume);

        if (pcmBytes == null || pcmBytes.length < STEREO_BYTE_COUNT) {
            if (debugLevel >= 2) {
                LOGGER.info("[{}] Undersized PCM frame ({} bytes), skipping",
                        DiscordMusicRelayMod.MOD_ID, pcmBytes == null ? 0 : pcmBytes.length);
            }
            return;
        }

        // Convert little-endian bytes → short[] (interleaved L/R)
        short[] pcm = new short[pcmBytes.length / 2];
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);

        // Skip pure silence to avoid wasting bandwidth when nobody is speaking
        if (isSilence(pcm)) {
            long skipped = silentFramesSkipped.incrementAndGet();
            if (debugLevel >= 3 && skipped % 50 == 0) {
                LOGGER.info("[{}] Skipped {} silent frames", DiscordMusicRelayMod.MOD_ID, skipped);
            }
            return;
        }

        long forwarded = audioFramesForwarded.incrementAndGet();
        if (debugLevel >= 3 && forwarded % 100 == 0) {
            LOGGER.info("[{}] Forwarded {} audio frames", DiscordMusicRelayMod.MOD_ID, forwarded);
        }

        broadcaster.queuePcm(pcm);
    }

    @Override
    public void handleUserAudio(@NotNull UserAudio userAudio) {
        // Not used — combined audio is sufficient for the relay
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** True if every sampled short is zero (pure silence). Checks every 16th sample for speed. */
    private static boolean isSilence(short[] pcm) {
        for (int i = 0; i < pcm.length; i += 16) {
            if (pcm[i] != 0) return false;
        }
        return true;
    }

    public long getAudioFramesForwarded() { return audioFramesForwarded.get(); }
    public long getSilentFramesSkipped()  { return silentFramesSkipped.get(); }
}
