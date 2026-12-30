# SqdASR

**English** | [Русский](README_ru.md)

**SqdASR** is a thin-client voice-to-chat dictation system for **Minecraft 1.21.11** (Fabric client mod + Paper/Purpur server plugin + native Rust `TinyASR` worker) with server-side speech recognition and zero extra open network ports.

Players with the client mod simply join a server running the `SqdASR` plugin — voice dictation switches to server ASR automatically with zero client-side model setup. Vanilla clients without the mod see no extra packets, errors, or chat clutter.

---

## Features

### Client Mod (`:mod` — Fabric 1.21.11, Kotlin)
- **ChatScreen integration**: compact left-docked microphone and expanded-editor buttons beside the vanilla single-line chat bar, 1px animated Sculk shimmer bar during processing, inline `#9A9A9A` `INTERIM` draft right at the caret (respecting `displayPos` horizontal scrolling), and 140 ms ease-out pop-in animation for confirmed `#FFFFFF` `FINAL` words.
- **Expanded Multiline Editor (`Ctrl+E`)**: floating slate window over the live world and chat (no background dim/blur) with full 256-character word wrap, mouse click/drag/double-click word (Cyrillic, Latin, digits, hyphenated words)/triple-click selection, `↑`/`↓`/`Home`/`End`/`Ctrl+Arrow`/`Ctrl+Backspace`/`Ctrl+Delete`, chat-safe clipboard paste, grouped typing + atomic ASR Undo/Redo (`Ctrl+Z` / `Ctrl+Y`), and **targeted selection redictation** with automatic edge spacing.
- **Quick Dictate HUD (`V`, rebindable)**: dictate on the move without opening chat or blocking WASD/camera; supports Hold or Toggle mode and configurable completion (`OPEN_CHAT`, `OPEN_EDITOR`, or `AUTO_SEND` with an `Esc`-cancelable countdown).
- **Thin audio pipeline**: background `javax.sound.sampled` capture (`16 kHz`, 16-bit mono PCM), instant local RMS equalizer + VAD gating, pure-JVM Opus compression via Concentus (zero native `.dll`/`.so` dependencies).
- **Automatic transport routing**:
  1. **Server Plugin** over vanilla Plugin Messaging (`sqdasr:main`) when joining a server running `SqdASR`.
  2. **Local TinyASR Worker** (`127.0.0.1:25599`) for local/singleplayer testing when running `sqdasr-worker`.
  3. **Built-in Mock Mode** for instant offline UI/animation testing with real microphone RMS feedback.

### Server Plugin (`:plugin` — Paper/Purpur 1.21+, Kotlin)
- **Zero extra exposed ports**: runs entirely over Bukkit/Paper Plugin Messaging (`sqdasr:main`), completely invisible to players without the mod.
- **Zero main-thread TPS impact**: all Opus decoding (Concentus), provider I/O, and post-processing run asynchronously on a dedicated worker pool with per-session serialized ordering.
- **Pluggable `AsrProvider` architecture** (switchable in `config.yml`):
  - `tinyasr` (default): native Rust `TelegramMessenger/TinyASR` worker (`~34 MiB` quantized INT4 `en-ru-uk` + Silero VAD), auto-managed subprocess or external loopback worker, live streaming `INTERIM` + full-context second-pass `FINAL`, and `set_context_phrases` hotword biasing.
  - `openai-http`: universal async REST adapter for any OpenAI-compatible `/v1/audio/transcriptions` endpoint (`whisper.cpp` server, `faster-whisper-server`, GigaAM HTTP wrappers, OpenAI API) with WAV encoding and hotwords `prompt`.
  - `websocket`: universal async streaming WebSocket adapter supporting `generic-json`, `vosk`, and `sherpa` JSON protocols.
- **Server dictionary & post-processing**: case-insensitive phrase/word-boundary and regex replacements (`dictionary.replacements`), hotwords + optional online player names (`include-online-players: true`), chat-character sanitization, and 256-character limit enforcement.
- **Safety, permissions & MiniMessage**: LuckPerms-ready permissions (`sqdasr.use`, `sqdasr.bypass.cooldown`, `sqdasr.admin`), concurrency/duration/cooldown/buffer/rate limits, clean tooltip `Error` packets without chat spam, and fully configurable Adventure MiniMessage templates with a single accent hex color and toggleable prefix.

---

## Repository Structure

| Module | Path | Description |
| :--- | :--- | :--- |
| `:common` | `common/` | Pure Kotlin protocol contract (`sqdasr:main`, packet DTOs, binary `AsrPacketCodec`, enums). |
| `:mod` | `mod/` | Client-only Fabric 1.21.11 mod (`sqdasr-fabric-<version>+mc1.21.11.jar`). |
| `:plugin` | `plugin/` | Self-contained shaded Paper/Purpur 1.21+ plugin (`sqdasr-plugin-<version>.jar`). |
| `worker` | `worker/` | Native Rust `sqdasr-worker` streaming server powered by Apache-2.0 `dkaraush/tinyasr`. |

---

## Installation & Quick Start

### 1. Client Mod (Fabric 1.21.11)
Requirements: **Fabric Loader `>= 0.20.1`**, **Fabric API**, **Fabric Language Kotlin `>= 1.14.2+kotlin.2.4.21`**, **Java 21**.

1. Place `sqdasr-fabric-1.0.0+mc1.21.11.jar` into your Minecraft `mods/` folder.
2. Join a server running the `SqdASR` plugin (hovering the mic button shows **Server ASR**), or enter singleplayer to test immediately in **Mock** mode.

### 2. Paper / Purpur Server (`tinyasr` provider)
1. Place `sqdasr-plugin-1.0.0.jar` into your server's `plugins/` folder and start the server once to generate `plugins/SqdASR/config.yml`, `plugins/SqdASR/models/`, and `plugins/SqdASR/bin/`.
2. Download the quantized `en-ru-uk` model and Silero VAD (`~33.7 MiB` total, keep `.gz` compressed) into `plugins/SqdASR/models/`:
   ```bash
   curl -fSL -o plugins/SqdASR/models/en-ru-uk.tzf.gz \
     https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz
   curl -fSL -o plugins/SqdASR/models/silero_vad.onnx.gz \
     https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz
   ```
3. Build `sqdasr-worker` on your server host (Rust `>= 1.85`):
   ```bash
   cd worker && cargo build --release
   cp target/release/sqdasr-worker /path/to/server/plugins/SqdASR/bin/sqdasr-worker
   chmod +x /path/to/server/plugins/SqdASR/bin/sqdasr-worker
   ```
4. Run `/sqdasr reload` (or restart the server) and verify with `/sqdasr status`.

---

## Controls, Hotkeys & Commands

### Client Controls
| Shortcut / Action | Context | Behavior |
| :--- | :--- | :--- |
| **`V`** (rebindable) | In-game | Quick Dictate HUD (Hold or Toggle) |
| **`Esc`** | Quick Dictate / Auto-send | Cancels active dictation or armed auto-send countdown |
| **Mic button** | Chat / Expanded Editor | Start / finish / cancel dictation (replaces selection in Editor) |
| **`Ctrl+E`** / **Edit button** | Chat / Expanded Editor | Open Expanded Multiline Editor or return edited text to Chat |
| **`Enter`** | Expanded Editor | Send message to chat and close editor |
| **`Ctrl+Z`** / **`Ctrl+Y`** | Expanded Editor | Undo / Redo (each ASR insertion/replacement is an atomic step) |

### Server Commands (`/sqdasr`)
| Command | Permission | Description |
| :--- | :--- | :--- |
| `/sqdasr help` | everyone | Show available commands |
| `/sqdasr lang <code\|auto>` | `sqdasr.use` | Select personal recognition language |
| `/sqdasr status` | `sqdasr.admin` | Show active provider, readiness, sessions, and average latency |
| `/sqdasr reload` | `sqdasr.admin` | Hot-reload `config.yml`, dictionary, provider, and notify modded clients |

### Client-Local Commands (`/sqdasrc` or `/sqdasr-client`)
- `/sqdasrc status` — inspect active transport, language, hotkey mode, and microphone
- `/sqdasrc mock <auto|local|always|never>` — switch transport routing mode
- `/sqdasrc mode <hold|toggle>` — Quick Dictate key behavior
- `/sqdasrc quick <open_chat|open_editor|auto_send>` — action after Quick Dictate completes
- `/sqdasrc lang <code>` — local language hint (`ru`, `en`, `uk`, etc.)
- `/sqdasrc mics` / `/sqdasrc mic <default|name>` — list or select input microphone
- `/sqdasrc reload` — reload `config/sqdasr.json`

---

## Building from Source

Requirements: **JDK 21**, **Gradle 9.3+**, and **Rust 1.85+** (only for `worker/`).

```bash
# Build and test :common, :mod, and :plugin
./gradlew :common:build :mod:build :plugin:build

# Artifacts:
#   mod/build/libs/sqdasr-fabric-1.0.0+mc1.21.11.jar
#   plugin/build/libs/sqdasr-plugin-1.0.0.jar

# Build native TinyASR streaming worker
cd worker
cargo build --release
# Artifact: worker/target/release/sqdasr-worker(.exe)
```
