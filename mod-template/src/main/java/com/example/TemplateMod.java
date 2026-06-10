package com.example;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Retained from the Fabric template — not used by this mod.
 * The actual server entry point is {@link DiscordMusicRelayMod}.
 */
public class TemplateMod implements ModInitializer {
    public static final String MOD_ID = DiscordMusicRelayMod.MOD_ID;
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        // Entry point is DiscordMusicRelayMod (DedicatedServerModInitializer)
    }
}
