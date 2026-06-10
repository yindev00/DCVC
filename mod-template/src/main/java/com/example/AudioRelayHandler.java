package com.example;

import net.dv8tion.jda.api.audio.AudioReceiveHandler;
import net.dv8tion.jda.api.audio.CombinedAudio;
import net.dv8tion.jda.api.audio.UserAudio;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

/**
 * JDA audio receive handler that captures combined (mixed) audio from a Discord
 * voice channel and forwards it to {@link AudioBroadcaster} for injection into SVC.
 *
 * <p>Architecture mirrors {@code VoiceHandler} in the reference project's
 * {@code discord_receive.rs}: it receives raw audio data from Discord and puts it
 * into a buffer for the sender thread to consume.
 *
 * <p>JDA calls {@link #handleCombinedAudio} every 20 ms with mixed PCM from all
 * active speakers. This is perfect for a music relay — we receive the music bot's
 * audio combined with any other speakers in the channel.
 *
 * <p>Audio format from JDA: 48 kHz, stereo, 16-bit signed PCM, 20 ms per frame
 * (1920 shorts = 960 L/channel + 960 R/channel, interleaved).
 */
public final class AudioRelayHandler implements AudioReceiveHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(AudioRelayHandler.class);

    /** Expected stereo frame size: 960 samples × 2 channels. */
    private static final int STEREO_FRAME_SAMPLES = 1920;

    private final AudioBroadcaster broadcaster;
    private final double volume;
    private final int debugLevel;

    /** Count of silent frames skipped (for debug logging). */
    private final AtomicLong silentFramesSkipped = new AtomicLong(0);
    /** Count of audio frames forwarded. */
    private final AtomicLong audioFramesForwarded = new AtomicLong(0);

    public AudioRelayHandler(AudioBroadcaster broadcaster, double volume, int debugLevel) {
        this.broadcaster = broadcaster;
        this.volume = volume;
        this.debugLevel = debugLevel;
    }

    // -----------------------------------------------------------------------
    // AudioReceiveHandler interface
    // -----------------------------------------------------------------------

    /**
     * Opt in to combined audio — JDA will give us mixed PCM from all speakers,
     * which is exactly what we want for a music relay.
     *
     * <p>Mirrors the reference's {@code VoiceHandler} which processes one speaker
     * per voice tick; combined audio is simpler and better suited to a relay.
     */
    @Override
    public boolean canReceiveCombined() {
        return broadcaster != null;
    }

    /** We don't need per-user audio for the music relay. */
    @Override
    public boolean canReceiveUser() {
        return false;
    }

    /**
     * Called by JDA's audio system every 20 ms with the combined (mixed) audio
     * from all active speakers in the voice channel.
     *
     * <p>Mirrors the reference's equivalent of {@code received_audio_tx.send(payload)}:
     * we push the audio into the broadcaster's queue for the sender thread.
     *
     * @param combinedAudio 20 ms of mixed 48 kHz stereo PCM, volume-adjusted
     */
    @Override
    public void handleCombinedAudio(@NotNull CombinedAudio combinedAudio) {
        if (broadcaster == null) return;

        // getAudioData(volume) returns short[] with interleaved L/R samples
        short[] pcm = combinedAudio.getAudioData(volume);

        if (pcm == null || pcm.length < STEREO_FRAME_SAMPLES) {
            if (debugLevel >= 2) {
                LOGGER.info("[{}] Received undersized PCM frame ({} samples), skipping",
                        DiscordMusicRelayMod.MOD_ID, pcm == null ? 0 : pcm.length);
            }
            return;
        }

        // Skip pure silence frames to avoid wasting bandwidth when nobody is speaking
        // (mirrors the reference's full-buffer / no-speaker check in discord_receive.rs)
        if (isSilence(pcm)) {
            long skipped = silentFramesSkipped.incrementAndGet();
            if (debugLevel >= 3 && skipped % 50 == 0) {
                LOGGER.info("[{}] Skipped {} silent frames", DiscordMusicRelayMod.MOD_ID, skipped);
            }
            return;
        }

        long forwarded = audioFramesForwarded.incrementAndGet();
        if (debugLevel >= 3 && forwarded % 100 == 0) {
            LOGGER.info("[{}] Forwarded {} audio frames to SVC broadcaster",
                    DiscordMusicRelayMod.MOD_ID, forwarded);
        }

        broadcaster.queuePcm(pcm);
    }

    @Override
    public void handleUserAudio(@NotNull UserAudio userAudio) {
        // Not used — we rely on combined audio for the music relay
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Returns true if the frame contains only zero-value samples (pure silence).
     * We only check a sample of the data for performance.
     */
    private static boolean isSilence(short[] pcm) {
        // Check every 16th sample for efficiency
        for (int i = 0; i < pcm.length; i += 16) {
            if (pcm[i] != 0) return false;
        }
        return true;
    }

    public long getAudioFramesForwarded() { return audioFramesForwarded.get(); }
    public long getSilentFramesSkipped()  { return silentFramesSkipped.get(); }
}
