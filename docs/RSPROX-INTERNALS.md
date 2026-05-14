# RSProx Internals & Private Server Setup

A summary of how RSProx works internally, how bootstrap files are created,
how RSMod integrates, and how to set everything up on macOS.

---

## 1. How RSProx Works (Architecture)

RSProx is a **MITM (man-in-the-middle) proxy** that sits between the OSRS client
and the game server. It intercepts and logs all game packets after login.

```
[OSRS Client (RuneLite)]
        │
        │  connects to local HTTP server (jav_config, worldlist, gamepack)
        ▼
[RSProx Local HTTP Server]  ←── fetches & rewrites bootstrap files from Jagex/blurite
        │
        │  proxies game traffic (JS5 + login + game packets)
        ▼
[Game Server (Jagex or private RSPS)]
```

**Capture timing:** RSProx does NOT capture login-screen traffic.
A `BinaryBlob` session only starts when the server sends a successful login response
(`ServerGameLoginDecoder` → `State.LOGIN_OK_READ_DATA`). Everything before that
(login packets, JS5 cache requests) is relayed but not written to disk.

---

## 2. Bootstrap Files

When the OSRS client launches it fetches three bootstrap files in order:

| File | What it contains |
|---|---|
| `jav_config.ws` | Plain-text; contains `codebase=` URL, `param=17=` (worldlist URL), `param=25=` (revision number) |
| `worldlist.ws` | Binary; list of world IDs, hostnames, locations, population |
| `gamepack_XXXXXX.jar` | The actual game client JAR; only needed for revisions ≤ 228 |

### What RSProx does with them

1. Fetches `jav_config.ws` from the configured `jav_config_url`
2. Reads the worldlist URL from `param=17=`
3. Fetches `worldlist.ws` from that URL
4. **Rewrites** both files before serving them locally:
   - `param=17=` → `http://127.0.0.1:{httpPort}/worldlist.ws`
   - `codebase=` → local loopback address
   - All world hostnames in the worldlist → `127.{worldId>>8}.{worldId&0xFF}.{2+configId}`
5. Serves the rewritten files from its local HTTP server so the patched client boots
   against the proxy instead of the real servers

---

## 3. The Gamepack

The **gamepack** (`gamepack_XXXXXX.jar` for RuneLite, or the native C++ binary) is the
compiled game client. It contains:

- The game engine (rendering, networking, UI, audio)
- A hardcoded RSA public key (used to encrypt login packets)
- Hardcoded URLs for `jav_config.ws` and the world list
- A hardcoded game server port (default `43594`)

It does **not** contain any game data. Item/NPC/object definitions, maps, models,
textures, animations, sounds, and interface layouts all live in the **JS5 cache**,
which is streamed from the server over the JS5 protocol after the client boots.

### What RSProx patches into the gamepack

Four things are replaced by `NativePatcher` / `Patcher` before the client is launched:

| Patch | Original | Replacement |
|---|---|---|
| RSA modulus | Jagex/server's public key | RSProx's own key (so it can decrypt/re-encrypt login) |
| `jav_config` URL | `https://oldschool.config.runescape.com/jav_config.ws` | `http://127.0.0.1:{httpPort}/jav_config.ws` |
| World list URL | `https://oldschool.config.runescape.com/slr.ws` | `http://127.0.0.1:{httpPort}/worldlist.ws` |
| Game port | `43594` (little-endian bytes) | Proxy listening port (e.g. `40000`) |

There is also a fifth patch — **`acceptAllLoopbackAddresses`** — which disables a
guard in the client binary that normally prevents it from connecting to any loopback
address for game traffic (the client only expects real internet IPs):

- **Windows**: replaces the string `"127.0.0.1"` with `"127."` (prefix match accepts any `127.x.x.x`)
- **macOS**: flips a conditional jump opcode (`JNZ` `0F85` → `JZ` `0F84`) to invert the check

---

## 4. How blurite Creates the `jav_local_*.ws` Files

The files at `https://client.blurite.io/jav_local_{revision}.ws` are simply
snapshots of the real Jagex `jav_config.ws` taken when that revision was live,
with exactly four fields changed:

| Field | Real Jagex value | blurite's value |
|---|---|---|
| `title` | `Old School RuneScape` | `Blurite Alpha` |
| `codebase` | `http://oldschool1.runescape.com/` | `http://127.0.0.1/` |
| `cachedir` | `oldschool` | `blurite` |
| `param=17` (worldlist) | `http://www.runescape.com/g=oldscape/slr.ws?order=LPWM` | `https://client.blurite.io/world_list.ws` |

blurite also re-hosts the real Jagex worldlist at `client.blurite.io/world_list.ws`.
RSProx then does its own rewrite pass on top of this at runtime.

### Using Blurite's files for a local private server

Because Blurite's `jav_local_*.ws` already sets `codebase=http://127.0.0.1/` and
their `world_list.ws` has exactly one world (`id=255, host=127.0.0.1, activity=Development`),
you can use them as-is to proxy a private server running locally — no need to host
your own jav_config or world list:

```yaml
config:
  - name: My Private Server
    jav_config_url: https://client.blurite.io/jav_local_238.ws
    modulus: <your server's RSA modulus hex>
    revision: 238.1
    game_server_port: 43594
```

RSProx will:
1. Fetch Blurite's jav_config → revision 238, codebase=`127.0.0.1`
2. Fetch Blurite's world list → world 255 with `host=127.0.0.1`
3. Rewrite world 255's host to `127.0.255.3` (world 255, group 3 = first custom target)
4. Client connects to `127.0.255.3:43594` → RSProx forwards to `127.0.0.1:43594`

On macOS, alias only that one IP:
```bash
sudo ifconfig lo0 alias 127.0.255.3
```

### Why world 255 and why `127.0.255.3`

World 255 is **baked into Blurite's `world_list.ws`** — it is the only world in that
file. You don't choose it; RSProx reads it from the world list.

The loopback IP `127.0.255.3` is computed mechanically by RSProx for every world it
finds in the world list, using the formula:

```
127.(worldId >> 8).(worldId & 0xFF).(2 + configId)
  = 127.(255 >> 8).(255 & 0xFF).(2 + 1)
  = 127.0.255.3
```

The "boot world" (world 255) is selected by `findCodebaseReplacementWorld()` in
`ProxyTarget.kt`: it strips the `codebase=http://127.0.0.1/` URL down to `127.0.0.1`
and searches the world list for a world whose `host` matches. World 255 has
`host=127.0.0.1`, so it matches and becomes the default world.

If you hosted your own world list with world ID 1, the loopback would be `127.0.1.3`
and you'd alias that instead. The world ID is entirely determined by the world list.

### World list binary format

The `worldlist.ws` binary format (big-endian):

```
4 bytes  — payload size (total bytes after this field)
2 bytes  — world count
per world:
  2 bytes  — world id
  4 bytes  — flags/properties
  n bytes  — host string, null-terminated
  n bytes  — activity string, null-terminated
  1 byte   — location
  2 bytes  — population (signed)
```

---

## 5. RSMod Integration

[RSMod](https://github.com/rsmod/rsmod) is an OSRS private server emulator targeting
revision 233. It has **zero references** to `jav_config.ws` or `worldlist.ws` because
it doesn't need to serve them — that's entirely RSProx's responsibility.

### What RSMod's install step actually does

- Downloads the **JS5 game cache** from OpenRS2:
  ```
  CACHE_URL = "https://archive.openrs2.org/caches/runescape/2293/disk.zip"
  ```
  This is the raw game data (maps, models, sprites), separate from bootstrap files.
- Runs `generate-rsa` → generates an RSA keypair, writes the public modulus to `client.key`

### Full RSMod + RSProx setup

1. Run RSMod's install (`cache-download` + `generate-rsa`)
2. Take the hex modulus from RSMod's generated `client.key`
3. Create `~/.rsprox/proxy-targets.yaml`:

```yaml
- name: RSMod
  jav_config_url: https://client.blurite.io/jav_local_233.ws
  modulus: <hex modulus from RSMod's client.key>
  revision: 233.1
  game_server_port: 43594
```

RSProx fetches the hosted jav_config, rewrites worldlist/codebase to loopback,
re-encrypts the login RSA block with RSMod's keypair, and routes game traffic
to RSMod on port 43594.

---

## 6. Client Types

RSProx supports two client types, selectable from the GUI dropdown:

| Client | Windows | Linux | macOS |
|---|---|---|---|
| Native (OSRS binary) | ✅ | ✅ (via wine/proton) | ❌ (too fragile to auto-patch) |
| RuneLite | ✅ | ✅ | ✅ |

**On macOS you must always use RuneLite.**

---

## 7. macOS Loopback Setup

macOS only routes `127.0.0.1` by default. RSProx identifies worlds by assigning
each a unique loopback address using this formula:

```
IP = 127.{worldId >> 8}.{worldId & 0xFF}.{2 + configId}
```

Where `configId` is:
- `0` → OSRS (group 2 in the script)
- `1` → first custom target (group 3)
- `2` → second custom target (group 4)
- etc.

Since these extra `127.x.x.x` addresses don't exist on macOS by default,
they must be aliased to the loopback interface with `ifconfig`.

### Script

```bash
#!/bin/bash
set -euo pipefail

# === Config ====================================================
MIN_WORLD_ID=300      # Minimum world id to whitelist, inclusive.
MAX_WORLD_ID=650      # Maximum world id to whitelist, inclusive.
GROUP_ID=2            # Proxy target (2 is Oldschool, 3 is first custom, etc).
MODE=+                # "+" to whitelist, "-" to un-whitelist
# ===============================================================

for ((w=MIN_WORLD_ID; w<=MAX_WORLD_ID; w++)); do
  a=$(( w / 256 ))
  b=$(( w % 256 ))
  c=$GROUP_ID
  ip="127.$a.$b.$c"

  if [[ "$MODE" == "+" ]]; then
    sudo ifconfig lo0 alias "$ip"
  else
    sudo ifconfig lo0 -alias "$ip"
  fi
done

echo "Alias IPs added for worlds $MIN_WORLD_ID..$MAX_WORLD_ID (group $GROUP_ID)."
```

### For private server targets

Change `GROUP_ID` to match your target's position:

```bash
GROUP_ID=3   # first custom target  (e.g. RSMod)
GROUP_ID=4   # second custom target
```

> **Note:** These aliases are lost on reboot and must be re-run after each restart.
> Also, whitelisting many worlds slows down DNS lookups — narrow `MIN_WORLD_ID`/`MAX_WORLD_ID`
> to only the worlds your server actually uses if possible.

---

## 8. Summary: Private Server on macOS Checklist

- [ ] Select **RuneLite** in the RSProx GUI client type dropdown (not Native)
- [ ] Run the loopback script with `GROUP_ID=3` (or higher) for your custom target
- [ ] Set `jav_config_url` to the correct revision (e.g. `jav_local_233.ws`)
- [ ] Set `modulus` to the hex modulus your private server generated
- [ ] Set `revision` to match (e.g. `233.1`)
- [ ] Set `game_server_port` if your server doesn't use the default `43594`


