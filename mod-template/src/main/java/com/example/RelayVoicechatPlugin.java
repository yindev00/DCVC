package com.example;

import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;

/**
 * Simple Voice Chat plugin registration.
 *
 * <p>Mirrors FabricVoicechatPlugin / VoicechatPlugin from the reference project.
 * Registered via fabric.mod.json: {@code "voicechat:api": "com.example.RelayVoicechatPlugin"}.
 *
 * <p>When SVC loads this plugin it calls {@link #initialize(VoicechatApi)}, giving us access
 * to the server API that lets us broadcast audio packets to all connected SVC clients.
 */
public class RelayVoicechatPlugin implements VoicechatPlugin {

    public static final String PLUGIN_ID = DiscordMusicRelayMod.MOD_ID;

    /** SVC server API — set once initialize() is called. */
    public static volatile VoicechatServerApi api;

    @Override
    public String getPluginId() {
        return PLUGIN_ID;
    }

    /**
     * Called by Simple Voice Chat when it is ready.
     * We use this opportunity to create the broadcaster and wire it to the running bot.
     */
    @Override
    public void initialize(VoicechatApi serverApi) {
        DiscordMusicRelayMod.LOGGER.info("[{}] Simple Voice Chat plugin initialized", PLUGIN_ID);

        api = (VoicechatServerApi) serverApi;

        AudioBroadcaster broadcaster = new AudioBroadcaster(api);

        // Notify the main mod so the running bot (if any) can start sending audio
        DiscordMusicRelayMod.onSvcApiReady(broadcaster);
    }
}
