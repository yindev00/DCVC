# Discord Music Relay — Architecture

## Overview

This mod relays audio from a Discord voice channel into Minecraft's Simple Voice Chat
mod so that all SVC-connected players hear it as a server-wide radio station.

It is built by studying and adapting the architecture of
[voicechat-discord](https://gitlab.com/amsam0/voicechat-discord) (the reference project).

---

## Component Mapping: Reference vs. This Mod

| Reference Component | This Mod | Notes |
|---|---|---|
| `Core.java` | `DiscordMusicRelayMod.java` | Lifecycle coordinator (enable/disable) |
| `DiscordBot.java` | `DiscordBotManager.java` | Discord bot session management |
| `Platform.java` / `FabricPlatform.java` | Inlined in `DiscordMusicRelayMod` | No cross-platform abstraction needed |
| `FabricMod.java` | `DiscordMusicRelayMod.java` | `DedicatedServerModInitializer` entry point |
| `FabricVoicechatPlugin.java` | `RelayVoicechatPlugin.java` | SVC plugin registration |
| Rust `VoiceHandler` (discord_receive.rs) | `AudioRelayHandler.java` | JDA `AudioReceiveHandler` |
| Rust `DiscordBot::block_for_speaking_opus_data()` | `AudioBroadcaster` queue | `BlockingQueue<short[]>` instead of JNI |
| Rust `senderThread` + `AudioSender.send(opus)` | `AudioBroadcaster.senderLoop()` | Encodes PCM→Opus, calls `sendSoundPacketToAll` |
| Rust `Decoder` (opus2 per user) | `AudioBroadcaster` (Concentus encoder) | We receive PCM from JDA, encode back to Opus |
| Rust songbird reconnect | `DiscordBotManager.scheduleReconnect()` | Explicit retry loop with configurable delay |

---

## Audio Data Flow

```
Discord Voice Channel
      │  (Opus-encoded voice packets — Discord encrypts them)
      ▼
JDA AudioManager + AudioRelayHandler
   handleCombinedAudio()
      │  Receives 48 kHz stereo 16-bit PCM, 20 ms frames (1920 shorts)
      │  JDA decrypts + decodes Opus → PCM for us automatically
      ▼
BlockingQueue<short[]>  (capacity=50 frames, ~1 s buffer)
      │
      ▼
AudioBroadcaster.senderLoop()  [dedicated thread]
      │  1. Downmix stereo → mono  (1920 shorts → 960 shorts)
      │  2. Encode PCM → Opus      (Concentus, 48 kHz, 128 kbps)
      │  3. Build StaticSoundPacket with MUSIC_SOURCE_UUID
      ▼
VoicechatServerApi.sendSoundPacketToAll(packet)
      │
      ▼
All players with Simple Voice Chat connected
   hear the music as a non-positional (radio-style) audio source
```

---

## Key Differences From the Reference

| Aspect | Reference (voicechat-discord) | This Mod |
|---|---|---|
| Discord library | Rust + Serenity + Songbird (via JNI) | Pure Java, JDA 5.x |
| Audio receive | Raw Opus packets via Discord RTP | JDA decoded PCM (combined audio) |
| Audio codec | Rust opus2 crate for decode | Concentus (pure-Java) for encode |
| SVC injection | Per-player `AudioSender` (tied to online player) | `sendSoundPacketToAll(StaticSoundPacket)` |
| Direction | Bidirectional (Discord ↔ Minecraft voice) | Unidirectional (Discord → Minecraft only) |
| Audio scope | Per-player (nearby players hear the "bot player") | Server-wide (every SVC client hears music) |
| Player linking | Required (player must `/dvc start`) | Not required — music plays automatically |

---

## Dependencies

| Library | Purpose | Bundled in JAR? |
|---|---|---|
| `net.dv8tion:JDA:5.2.1` | Discord bot API | ✅ (shadowed) |
| `org.concentus:Concentus:1.0.2` | Pure-Java Opus encoder | ✅ (shadowed) |
| `de.maxhenkel.voicechat:voicechat-api:2.5.26` | SVC plugin API | ❌ (provided by SVC mod) |
| `net.fabricmc.fabric-api` | Fabric API | ❌ (provided by Fabric) |

The shadow JAR bundles JDA + Concentus with package relocation to avoid conflicts with other mods.

---

## Thread Model

```
JDA audio thread     → AudioRelayHandler.handleCombinedAudio()  (every 20 ms)
                              │  offer(pcm) — non-blocking
                              ▼
                      BlockingQueue<short[]>
                              │  poll(500ms)
                              ▼
Sender thread        → AudioBroadcaster.senderLoop()
                         encode + sendSoundPacketToAll

Reconnect scheduler  → DiscordBotManager.scheduleReconnect()   (on disconnect)
Server main thread   → commands (/musicrelay start/stop/reload/status)
```

---

## Build

```bash
# From the mod directory:
./gradlew build

# Output: build/libs/discord-music-relay-1.0.0.jar  (remapped + shadowed)
```

## Runtime Setup

1. Copy `discord-music-relay-1.0.0.jar` to your server's `mods/` folder.
2. Also install Simple Voice Chat for your server (`mods/voicechat-*.jar`).
3. Start the server once to generate `config/discord-music-relay.properties`.
4. Edit the config file with your bot token and voice channel ID.
5. Use `/musicrelay start` in-game or console to start the relay.
6. Have your music bot join the same Discord voice channel and play music.
7. Players with Simple Voice Chat will hear the music automatically.
