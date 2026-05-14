# RSProx Server Requirements (Revision 238)

This document summarizes what a server implementation needs to support in order to work with RSProx and the current RuneLite/OSRS client flow for revision 238.

## 1. Pin the revision to 238

The client expects the current revision in its bootstrap configuration and in the login handshake.

- `jav_config.ws` must report `param=17=238` or equivalent revision information.
- `worldlist.ws` and `worlds.js` should be generated for revision 238.
- The gamepack path must be `gamepack_238.jar` and the client must download the jar matching revision 238.

## 2. HTTP bootstrap phase

The client starts by requesting bootstrap resources from the proxy/server.

### Required HTTP endpoints

- `GET /jav_config.ws`
  - Return the RuneScape bootstrap config.
  - Must include:
    - `codebase` / `gamepack_url`
    - `param=17=238` (revision)
    - `worldlist` and `gamepack` URLs
    - any proxy-specific override values needed by RuneLite.

- `GET /worldlist.ws`
  - Return the binary world list.
  - The world list is encoded in the format the client expects for RSProx/RuneLite.
  - Must include world IDs, hostnames, activities, and port mapping information.

- `GET /worlds.js`
  - Return a RuneLite-compatible JSON world list.
  - This is the JavaScript-based world list used by RuneLite.

- `GET /gamepack_238.jar`
  - Serve the game client jar for revision 238.
  - This can be a cached copy, a locally built jar, or a forwarded request to the real Jagex CDN.

## 3. TCP login protocol

After bootstrap, the client connects to the game server port (usually `43594`) and performs the login handshake.

### High-level packet sequence

1. `CLIENT → INIT_GAME_CONNECTION` (opcode 14)
   - Client opens the game login channel.
   - Server responds with one byte:
     - `0` = accepted
     - non-zero = rejected

2. `SERVER → 8-byte session seed`
   - Server sends 8 bytes after acceptance.
   - The client uses this seed to initialize ISAAC ciphers for packet encryption.

3. `CLIENT → INIT_JS5REMOTE_CONNECTION` (opcode 15, 20 bytes)
   - Client requests JS5 cache sync.
   - This packet contains the client revision and a few CRC values.
   - Server responds with one byte:
     - `0` = JS5 login accepted
     - otherwise = rejected

4. `JS5 archive synchronization`
   - The client enters JS5 mode and requests cached archives from the server.
   - The client will typically request:
     - master index
     - individual cache archives
     - CRCs / sizes
   - The server must respond with the requested archive data in the JS5 protocol format.
   - This is the part that can generate many small packets.

5. `CLIENT → GAMELOGIN` (opcode 16, variable size)
   - The client sends the login packet with RSA-encrypted credentials plus an XTEA block.
   - RSProx re-encrypts the RSA block and forwards this to the real game server.

6. `SERVER → 1-byte login response`
   - Common response codes:
     - `2` = `LOGIN_OK`
     - `3` = invalid credentials
     - `15` = reconnect ok
     - `23` = disconnected
     - `29` = account disabled
     - `56/57` = 2FA required
     - `64` = token auth
     - `69` = Proof of Work required

7. `SERVER → login payload`
   - For `LOGIN_OK`, the server sends `37` bytes of account/session data:
     - authenticator flag
     - authenticator code
     - staff mod level
     - local player index
     - members flag
     - account hash
     - user ID
     - user hash

8. After successful login, the client transitions to normal game traffic.

## 4. JS5 archive sync details

The JS5 archive phase is the most complex part of the bootstrap.

### What JS5 does

- The client contacts the server to verify and download cached game assets.
- It asks for a master index and then for each archive it needs.
- The client expects archive responses in the JS5 protocol format.

### What the server must support

- Serve the JS5 master index.
- Serve individual archive files on demand.
- Return correct CRC and length values.
- Keep the JS5 connection alive while the client is syncing content.
- Respond correctly to any `REQUEST` or `HANDSHAKE` style messages inside the JS5 protocol.

### Why this matters

- If JS5 fails, the client will not continue to login.
- The client uses JS5 to verify it has the correct game assets for revision 238.
- RSProx’s proxy flow typically intercepts and rewrites JS5 so the client thinks it is talking to a normal RuneScape cache server.

## 5. Practical server design notes

A minimal compatible server for RSProx should:

- serve revision 238 bootstrap files,
- return a valid world list,
- host `gamepack_238.jar`,
- accept `INIT_GAME_CONNECTION`,
- accept `INIT_JS5REMOTE_CONNECTION`,
- serve JS5 archive data,
- handle `GAMELOGIN` and return a valid login response.

## 6. Legal note

- This is likely a Terms of Service violation for Jagex.
- Reverse engineering for interoperability is often legally defensible in many regions, but not guaranteed.
- Running this against a live Jagex server may expose an account ban risk.
- Using RSProx as a research/testing tool is much safer than building a public private server.

---

> Note: This file is intentionally high-level. For exact packet layouts and formats, consult the JS5 protocol and the RuneScape login protocol implementation directly.
