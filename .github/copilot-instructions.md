# RSProx — Copilot Instructions

This file gives GitHub Copilot persistent context about the RSProx codebase so it
can assist effectively without needing to re-derive architecture from scratch.

---

## What RSProx Is

RSProx is a **MITM (man-in-the-middle) proxy** for Old School RuneScape, written in
Kotlin with Gradle. It sits between an OSRS client (RuneLite or native C++ binary)
and the real Jagex game servers (or a private server), intercepting and logging all
game packets. It is **not** a standalone game server — it always forwards traffic to
a real server behind it.

Traffic flow:

```
[OSRS Client]
     │  HTTP: fetches jav_config, worldlist, gamepack from RSProx's local HTTP server
     ▼
[RSProx HTTP Server]  ←── rewrites bootstrap files fetched from Jagex / Blurite CDN
     │  TCP: game traffic (JS5 cache sync, login, in-game packets)
     ▼
[RSProx Netty Proxy]  ←── decrypts RSA login block, re-encrypts for real server
     │
     ▼
[Real Game Server (Jagex world or private RSPS)]
```

---

## Build & Run

```bash
./gradlew proxy          # build + launch the GUI tool
./gradlew :proxy:compileKotlin :gui:proxy-tool:compileKotlin   # compile only
```

The GUI entry point is `net.rsprox.gui.ProxyToolGuiKt` in `gui/proxy-tool`.

---

## Project Module Layout

| Module | Purpose |
|---|---|
| `proxy/` | Core proxy logic: Netty pipeline, HTTP server, login handlers, session management |
| `gui/proxy-tool/` | Swing + FlatLaf GUI: `SessionPanel`, tree-table for packet display |
| `gui/splash-screen/` | Splash screen shown on startup |
| `shared/` | Shared interfaces: `SessionMonitor<T>`, `BinaryHeader` |
| `protocol/osrs-{rev}/` | Per-revision packet decoder definitions (osrs-223 … osrs-238, ~230–271 files each) |
| `cache/` | Cache API and loading; reads JS5 cache for packet decoding context |
| `transcriber/` | Offline transcription of `.bin` session files to `.txt` |
| `patch/` | `Patcher` interface + `NativePatcher` for patching native C++ client binaries |
| `launcher/` | Auto-update launcher |
| `runelite/rsprox-connection/` | RuneLite plugin injected into the RuneLite client to bridge RSProx |
| `infra/` | Terraform (CDN, CloudFront, S3) — infrastructure only, not application code |
| `installer/` | Platform installers (Inno Setup, AppImage, packr configs) |

---

## Key Config Constants

File: `proxy/src/main/kotlin/net/rsprox/proxy/config/RSProx.kt`

```kotlin
CURRENT_REVISION = 238          // latest supported OSRS revision
LATEST_SUPPORTED_PLUGIN = 238   // latest revision with packet decoders
HTTP_SERVER_PORT = 43600        // default port for RSProx's local HTTP server
```

Supported revision range for packet decoding: **223–238**.

---

## Core Architecture: How a Session Starts

1. **ProxyService** (`proxy/src/.../ProxyService.kt`) orchestrates everything.
   - `launchRuneLiteClient()` / `launchNativeClient()` — download, patch, launch client
   - Creates a `SessionMonitor` per session, registers it by **game port** and by **HTTP port**
   - Calls `target.load(properties, bootstrapFactory, connections)` to start the HTTP server

2. **ProxyTarget** (`proxy/src/.../target/ProxyTarget.kt`)
   - Fetches `jav_config.ws` from the configured URL
   - Creates a `DynamicWorldListProvider` from `param=17` in jav_config
   - Starts the local HTTP server via `BootstrapFactory.createWorldListHttpServer()`

3. **HttpServerHandler** (`proxy/src/.../http/HttpServerHandler.kt`)
   - Serves rewritten `jav_config.ws`, `worldlist.ws`, `worlds.js` (RuneLite), and the
     patched gamepack JAR to the client
   - Fires `[HTTP]` connection events to `SessionMonitor` keyed by HTTP port

4. **ClientLoginInitializer** (`proxy/src/.../client/ClientLoginInitializer.kt`)
   - Netty `ChannelInitializer`; TCP connection from proxy to the real game server
   - Fires `[PROXY]` and `[TCP]` connection events

5. **ClientLoginHandler** (`proxy/src/.../client/ClientLoginHandler.kt`)
   - Handles INIT_GAME_CONNECTION, INIT_JS5REMOTE_CONNECTION, GAMELOGIN, GAMERECONNECT,
     POW_REPLY packets sent from client → server
   - Re-encrypts the RSA block in GAMELOGIN/GAMERECONNECT with the real server's key
   - Fires `[CLIENT] →` connection events

6. **ServerGameLoginDecoder** (`proxy/src/.../server/ServerGameLoginDecoder.kt`)
   - State machine for the server's login response sequence
   - States: INIT_GAME_CONNECTION → SESSION_SEED → LOGIN_OK_READ_DATA → done
   - Fires `[SERVER] ←` connection events
   - On LOGIN_OK: seeds ISAAC cipher, calls `monitor.onLogin()`

7. **ServerJs5LoginHandler** (`proxy/src/.../server/ServerJs5LoginHandler.kt`)
   - Handles JS5 login response from server
   - Fires `[SERVER] ← JS5 login: ACCEPTED/REJECTED`

---

## Connection Event Logging (feature/capture-more-events branch)

A verbose lifecycle event log was added so the GUI shows every step of the
connection sequence. This was implemented across 8 files.

### Interface addition

`shared/src/main/kotlin/net/rsprox/shared/SessionMonitor.kt`:
```kotlin
public fun onConnectionEvent(message: String) {}  // default no-op
```

### Session monitor lookup

`ProxyConnectionContainer` stores monitors by **two** keys:
- **Game port** (`Int`) — the proxy's TCP listening port (e.g. 40000) — used by login
  handlers which have access to the channel's local address
- **HTTP port** (`Int`) — the HTTP server's port — used by `HttpServerHandler` which
  only knows the HTTP port

```kotlin
// Lookup helper used throughout login pipeline:
connections.getSessionMonitorOrNull(clientChannel.getPort())
// getPort() extension = (localAddress() as InetSocketAddress).port
```

### Event format

All events use `[TAG] message` format. The GUI parses this with regex
`^\[([A-Z]+)]\s(.*)$` — col0 = tag.lowercase(), col1 = detail message.

Direction arrows are used in detail messages: `→` client-to-server, `←` server-to-client.

| Tag | Source | Example |
|---|---|---|
| `[HTTP]` | HttpServerHandler | `[HTTP] GET /jav_config.ws — revision 238, 4821 bytes` |
| `[HTTP]` | HttpServerHandler | `[HTTP] GET /worldlist.ws — 1 worlds, 39 bytes` |
| `[HTTP]` | HttpServerHandler | `[HTTP] GET /worlds.js — 512 bytes (RuneLite world list)` |
| `[HTTP]` | HttpServerHandler | `[HTTP] GET /gamepack_238.jar — gamepack JAR served (2474509 bytes)` |
| `[PROXY]` | ClientLoginInitializer | `[PROXY] Client connected on port 40000 — world 255 (Development) @ 127.0.0.1` |
| `[TCP]` | ClientLoginInitializer | `[TCP] Connecting to 127.0.0.1:43594 via loopback addr` |
| `[TCP]` | ClientLoginInitializer | `[TCP] Connected to 127.0.0.1:43594` |
| `[TCP]` | ClientLoginInitializer | `[TCP] Connection failed to host:port — message` |
| `[PROXY]` | ClientLoginInitializer | `[PROXY] Login pipeline ready — awaiting INIT_GAME_CONNECTION or INIT_JS5REMOTE_CONNECTION from client` |
| `[CLIENT]` | ClientLoginHandler | `[CLIENT] → INIT_GAME_CONNECTION (opcode 14) — requesting game channel, awaiting 1-byte server reply` |
| `[CLIENT]` | ClientLoginHandler | `[CLIENT] → INIT_JS5REMOTE_CONNECTION (opcode 15, 20 bytes) — requesting JS5 cache sync, awaiting 1-byte reply` |
| `[CLIENT]` | ClientLoginHandler | `[CLIENT] → GAMELOGIN (opcode 16, N bytes) — login packet received, re-encrypting RSA block` |
| `[CLIENT]` | ClientLoginHandler | `[CLIENT] Revision 238.1 verified — re-encrypting RSA block` |
| `[CLIENT]` | ClientLoginHandler | `[CLIENT] Credentials: user="username", client=X, platform=Y, resolution WxH` |
| `[SERVER]` | ServerGameLoginDecoder | `[SERVER] ← Game connection reply: 0 (accepted) — awaiting 8-byte session seed` |
| `[SERVER]` | ServerGameLoginDecoder | `[SERVER] ← Session seed received (8 bytes, seed=N) — ISAAC cipher seeded` |
| `[SERVER]` | ServerGameLoginDecoder | `[SERVER] ← LOGIN_OK (code 2) — awaiting 37 bytes of account data` |
| `[SERVER]` | ServerGameLoginDecoder | `[SERVER] ← Login accepted — world W (activity), player index I, members=B, staff mod level=X, mod=B` |
| `[SERVER]` | ServerJs5LoginHandler | `[SERVER] ← JS5 login: ACCEPTED — cache sync now active` |

### GUI implementation

`gui/proxy-tool/src/main/kotlin/net/rsprox/gui/sessions/SessionPanel.kt`:
- `connectionLogNode: ConnectionLogNode?` — lazily created on first event, reset on
  session clear
- `ConnectionLogNode` — tree node: col0=`"connection"`, col1=`"Lifecycle events"`
- `ConnectionEventNode(raw: String)` — parses `[TAG] message` → col0=tag, col1=detail
- `onConnectionEvent` override: calls `SwingUtilities.invokeLater` to append node and
  auto-expand the connection log tree

---

## World Identification via Loopback Addresses

RSProx encodes which world the client is connecting to directly into the loopback IP:

```
IP = 127 . (worldId >> 8) . (worldId & 0xFF) . (2 + configId)
```

- OSRS = configId 0 → group byte = **2** (e.g. world 301 → `127.1.45.2`)
- 1st custom target = configId 1 → group byte = **3** (e.g. world 255 → `127.0.255.3`)
- 2nd custom target = configId 2 → group byte = **4**

Source: `proxy/src/.../worlds/LocalHostAddress.kt`

When RSProx serves the world list to the client, it calls `encodeLocalized()` which
replaces every world's real `host` string with its computed loopback IP. The client
then connects to that loopback address. RSProx intercepts, reverses the encoding
to find the real world host, and forwards the TCP connection.

### macOS requirement

macOS only has `127.0.0.1` active. All other `127.x.x.x` IPs must be aliased:

```bash
sudo ifconfig lo0 alias 127.0.255.3   # world 255, first custom target
```

Or use the bulk script in `README.md` with `GROUP_ID=3` for a custom target.
These aliases are lost on reboot.

---

## Gamepack Patching Deep Dive

### What the gamepack contains

The gamepack (JAR for RuneLite, C++ binary for native) contains:
- Compiled game engine (rendering, networking, UI, audio)
- Hardcoded RSA public key
- Hardcoded `jav_config.ws` URL
- Hardcoded worldlist URL
- Hardcoded game port (`43594`)

It does **not** contain game data. All game data (maps, models, textures, sounds,
NPC/item/object definitions, interfaces) lives in the **JS5 cache**, served over
JS5 protocol during the cache-sync phase after client boot.

### Five patches applied by NativePatcher

1. **RSA modulus** — `NativePatchCriteria.rsaModulus(hex)` — replaces hardcoded key
2. **jav_config URL** — replaces `https://oldschool.config.runescape.com/jav_config.ws`
   with `http://127.0.0.1:{httpPort}/jav_config.ws`
3. **Worldlist URL** — replaces `https://oldschool.config.runescape.com/slr.ws`
   with `http://127.0.0.1:{httpPort}/worldlist.ws`
4. **Port** — replaces `43594` little-endian bytes with proxy port bytes
5. **acceptAllLoopbackAddresses** — disables the client's guard against connecting to
   loopback IPs for game traffic:
   - Windows: string `"127.0.0.1"` → `"127."` (prefix match)
   - macOS: `JNZ` opcode `0F85` → `JE` opcode `0F84` (inverts the check)

Source: `patch/patch-native/src/main/kotlin/net/rsprox/patch/native/NativePatchCriteria.kt`

---

## Bootstrap Files: `jav_config.ws` Format

Plain-text key=value format. Key fields RSProx reads:

| Field | Example | Meaning |
|---|---|---|
| `codebase` | `http://127.0.0.1/` | Base URL for downloading the gamepack JAR |
| `initial_jar` | `gamepack_2506588.jar` | Gamepack filename (appended to codebase) |
| `cachedir` | `blurite` | Cache directory name (must be unique per server to avoid conflicts) |
| `param=25` | `238` | Revision number — RSProx reads this to choose decoders |
| `param=17` | `https://client.blurite.io/world_list.ws` | World list URL |

Blurite hosts ready-made jav_configs for revisions 223–238 at:
`https://client.blurite.io/jav_local_{revision}.ws`

These have `codebase=http://127.0.0.1/` and `param=17` pointing to Blurite's world
list, which has a single world (id=255, host=127.0.0.1, activity="Development").
This makes them directly usable for any local private server without modification.

---

## Bootstrap Files: `worldlist.ws` Binary Format

Big-endian binary format:

```
4 bytes  — payload size (bytes following this field)
2 bytes  — world count
per world:
  2 bytes  — world id (u16)
  4 bytes  — properties/flags bitmask (u32)
  n bytes  — host string, null-terminated (\0)
  n bytes  — activity string, null-terminated (\0)
  1 byte   — location id (u8)
  2 bytes  — population (signed i16)
```

Blurite's `world_list.ws` decoded:
- World 255, flags=`0x02880001`, host=`127.0.0.1`, activity=`Development`, location=1, pop=0

---

## Proxy Target YAML Config

File location: `~/.rsprox/proxy-targets.yaml` (or `.yml`)

Full field reference:

```yaml
config:
  - name: My Server               # Required. Also replaces "Old School RuneScape" in client name patches
    jav_config_url: https://...   # Required. RSProx fetches and rewrites this
    modulus: <hex>                # Required. Your server's RSA public key modulus (hex, no 0x prefix)
    revision: 238.1               # Optional. Defaults to latest supported (238). Format: {rev}.{subrev}
    game_server_port: 43594       # Optional. Default 43594
    varp_count: 5000              # Optional. Default 5000. Only applies to revisions <= 231
    runelite_bootstrap_commithash: <sha> # Optional. Pin RuneLite to a specific version
    runelite_gamepack_url: https://...   # Optional. Required only for revisions <= 228
    binary_folder: my-server      # Optional. Subdirectory under ~/.rsprox/binary/
    export_binaries: true         # Optional. Default true. Set false to skip writing .bin files
```

### Minimal config for a local private server (using Blurite's hosted files)

```yaml
config:
  - name: My Private Server
    jav_config_url: https://client.blurite.io/jav_local_238.ws
    modulus: <your server's RSA modulus hex>
    revision: 238.1
    game_server_port: 43594
```

---

## Private Server Constraints

From README — private server support works only when:
1. **Windows or Linux** (not macOS — native client patching too fragile on mac)
2. No protocol-breaking changes in the client (only supported change: varp count)
3. Revision 223 or higher

On macOS: use RuneLite client type, which works on all OSes.

---

## Data Flow: What Gets Captured vs Not

| Phase | Captured to .bin? |
|---|---|
| HTTP bootstrap (jav_config, worldlist, gamepack) | No |
| JS5 cache sync (revision data download) | No |
| Login packet (GAMELOGIN, GAMERECONNECT) | No — RSProx re-encrypts & forwards |
| Server login response (LOGIN_OK etc) | No |
| In-game packets (after LOGIN_OK) | **Yes** — written to `~/.rsprox/binary/{target}/{session}.bin` |

The `.bin` session file starts recording from `ServerGameLoginDecoder.State.LOGIN_OK_READ_DATA`.

---

## GUI Framework

- **Swing + FlatLaf** for theming
- **JXTreeTable** (`org.jdesktop.swingx`) for the packet tree
- Tree table columns: col0 = "Protocol/tag", col1 = "Content"
- Session panels are in `gui/proxy-tool/src/main/kotlin/net/rsprox/gui/sessions/`
- `SessionPanel` is the main panel per proxy session — contains the tree table,
  filter panel, and the connection log (added in feature/capture-more-events)

---

## RSMod Integration

RSMod (`https://github.com/rsmod/rsmod`) is an OSRS private server emulator.
It does **not** serve `jav_config.ws` or `worldlist.ws` — RSProx handles that.

RSMod install steps relevant to RSProx:
1. `cache-download` — downloads JS5 cache from OpenRS2 (game data, not bootstrap files)
2. `generate-rsa` — creates RSA keypair, exports hex modulus to `client.key`

Then use that modulus in the RSProx YAML config with Blurite's jav_config.

---

## Security / Privacy Features

RSProx scrubs sensitive data before writing `.bin` files:
- Bank PIN (4-digit code)
- Private message content
- Login tokens in URL-open packets
- 192-bit UID (linked to account recovery)
- Site settings
- All keyboard presses

---

## Conventions Used in This Codebase

- Kotlin with explicit `public` visibility modifiers (not implicit)
- `InlineLogger` from `com.github.michaelbull.logging` for logging
- Netty `ChannelInboundHandlerAdapter` for packet handlers
- Extension function `Channel.getPort()` = `(localAddress() as InetSocketAddress).port`
- `ConcurrentHashMap` for all shared state in `ProxyConnectionContainer`
- `SwingUtilities.invokeLater` for all GUI mutations from background threads
- Branch `feature/capture-more-events` contains the connection event logging additions
