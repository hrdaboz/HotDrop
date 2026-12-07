# HotDrop Protocol v2 Specification (`hotdrop/2`)

This document is the authoritative contract shared by:
- **Android Host App** (`/android/`) — embedded HTTP/1.1 + WebSocket server on LAN/Hotspot/Wi-Fi Direct
- **Web Participant / Browser Client** (`/public/`) — responsive browser UI (`SEND FILES` / `RECEIVE FILES`)
- **Internet Signaling & Relay Server** (`/signaling/server.js`) — public WebSocket room broker, ICE config provider, and optional encrypted chunk relay

---

## 1. Transport Modes

1. **`lan-http` (Android / Local Node Host on Wi-Fi, Hotspot, or Wi-Fi Direct)**
   - Host runs HTTP + WebSocket on `0.0.0.0:<port>` (default `5821`).
   - WebSocket handles session membership, role changes, transfer negotiation, and control events.
   - **File bytes travel over direct HTTP streaming** (`/api/upload` and `/api/download/:fileId` with HTTP `Range`), bypassing WebRTC overhead and browser RAM buffering limits on non-HTTPS LAN origins (`window.isSecureContext === false`).
2. **`internet-webrtc` (Public HTTPS / WSS Signaling)**
   - Peers connect over `wss://` to `signaling/server.js`.
   - File bytes travel peer-to-peer over `RTCDataChannel` using `file.slice()` streaming and the binary frame envelope (§6).
   - If direct P2P ICE fails (symmetric NAT / strict firewall), clients query `/api/ice-servers` for TURN credentials or fall back to `relay_chunk` over WebSocket.

---

## 2. Session Identity, CSPRNG Codes & Short-Lived Tokens

### 2.1 Session ID (`sessionId`)
- Generated using a CSPRNG (`crypto.randomBytes` in Node.js, `java.security.SecureRandom` on Android).
- Default format: **8 characters** from an unambiguous uppercase Crockford-style alphabet:
  `23456789ABCDEFGHJKLMNPQRSTUVWXYZ` (32 symbols = 40 bits entropy; avoids `0/O`, `1/I/L`).
- Server/host normalizes incoming `sessionId` by trimming and uppercasing, accepting `[A-Z0-9]{6,12}` for backward compatibility.

### 2.2 Short-Lived Session Token (`token`)
- Generated via CSPRNG on session creation: **24 random bytes encoded as URL-safe Base64 (`base64url`, 32 chars, 192 bits)**, or HMAC-SHA256 signed capability token.
- Default TTL: **15 minutes** (`900_000` ms, configurable via `HOTDROP_TOKEN_TTL_MS`), sliding-extended while peers remain active in the session.
- Host/server stores `{ token, expiresAt }` per session.
- **Validation**:
  - Every `join` handshake, WebSocket session message, and LAN HTTP transfer request MUST present a valid `token` matching the active session (`Date.now() < expiresAt`).
  - HTTP requests accept `Authorization: Bearer <token>`, `X-HotDrop-Token: <token>`, or `?token=<token>` (required for browser `<a download>` links where custom headers cannot be attached).
  - Rotating/refreshing the QR code issues a new `token` (and optionally a new `sessionId`), immediately invalidating the previous token for new joins.

### 2.3 Peer ID (`peerId`)
- Assigned exclusively by the server/host on `hello`: `"p_" + 12 hex chars` (CSPRNG, 48+ bits).
- The server MUST overwrite `msg.from = ws.peerId` on all relayed messages; clients MUST never trust client-supplied `from` values.

---

## 3. QR Code & URL Join Format

### 3.1 Session Join URL
- **LAN HTTP**: `http://<host-ip>:<port>/?session=<sessionId>&token=<token>`
- **Internet HTTPS**: `https://<domain>/?session=<sessionId>&token=<token>`
- Legacy `?join=<sessionId>` MAY still be parsed by the web client to prefill the manual join form, whereas QR codes and copyable links MUST always include `session` and `token`.

### 3.2 Optional Wi-Fi / Hotspot Pre-Connection QR (Android Host)
When the Android host starts `LocalOnlyHotspot` or Wi-Fi Direct Group Owner (`192.168.49.1`):
1. **Wi-Fi QR**: `WIFI:T:WPA;S:<ssid>;P:<passphrase>;;`
2. **Session QR**: `http://<gateway-ip>:<port>/?session=<sessionId>&token=<token>`

---

## 4. WebSocket Control Protocol (`hotdrop/2`)

All control messages are UTF-8 JSON objects with a `"type"` field.

### 4.1 `hello` (Client → Server) & `welcome` (Server → Client)
Client sends immediately on WebSocket `open`:
```json
{
  "type": "hello",
  "protocolVersion": 2,
  "action": "create",
  "sessionId": "optional-when-join",
  "token": "optional-when-join",
  "deviceName": "Pixel 8",
  "platform": "web",
  "role": "idle",
  "connectionMethod": "internet-p2p",
  "capabilities": {
    "webrtc": true,
    "httpTransfer": true,
    "relay": true,
    "maxChunkSize": 65536
  }
}
```
- `action`: `"create"` (creates a new session and returns new `sessionId` + `token`) or `"join"` (requires `sessionId` and valid `token`).
- `platform`: `"android" | "web" | "cli"`.
- `role`: `"idle" | "send" | "receive"` (defaults to `"idle"`).
- `connectionMethod` (optional): `"wifi-lan" | "hotspot" | "wifi-direct" | "internet-p2p" | "internet-relay"`.

Server responds with `welcome`:
```json
{
  "type": "welcome",
  "protocolVersion": 2,
  "sessionId": "K7M4P9Q2",
  "token": "abc123...base64url",
  "expiresAt": 1796583600000,
  "peerId": "p_9f2c1a8b4d0e",
  "role": "idle",
  "hostPeerId": "p_001122334455",
  "mode": "internet",
  "peers": [ ... ]
}
```
On failure, server responds with `error`:
```json
{
  "type": "error",
  "code": "SESSION_NOT_FOUND | INVALID_TOKEN | TOKEN_EXPIRED | BAD_REQUEST | PEER_NOT_FOUND | RATE_LIMITED | PAYLOAD_TOO_LARGE",
  "message": "Human-readable explanation"
}
```

### 4.2 `peer_list` (Server → All Peers in Session)
Broadcast whenever a peer joins, leaves, or changes `role` / `deviceName`:
```json
{
  "type": "peer_list",
  "sessionId": "K7M4P9Q2",
  "hostPeerId": "p_001122334455",
  "peers": [
    {
      "peerId": "p_001122334455",
      "deviceName": "Galaxy S20+",
      "platform": "android",
      "role": "idle",
      "connectionMethod": "wifi-lan",
      "isHost": true,
      "connectedAt": 1796582700000,
      "capabilities": { "webrtc": true, "httpTransfer": true, "relay": true, "maxChunkSize": 262144 }
    }
  ]
}
```

### 4.3 `role_select` (Client → Server)
A participant switches active intent or updates device/connection metadata at any time without leaving the session:
```json
{
  "type": "role_select",
  "role": "idle | send | receive",
  "deviceName": "optional updated display name",
  "connectionMethod": "optional wifi-lan | hotspot | wifi-direct | internet-p2p | internet-relay"
}
```
Server validates `role` (required), optionally updates `deviceName` and `connectionMethod`, and broadcasts an updated `peer_list` to the session without changing `peerId` or dropping the WebSocket.

### 4.4 Transfer Negotiation & Lifecycle Messages
All transfer messages MUST include `to` (target `peerId`) and `transferId` (client-generated CSPRNG ID, e.g. `tr_<12hex>`). Server stamps `from: ws.peerId` and routes strictly to `to`.

1. **`transfer_offer`** (Sender → Receiver):
```json
{
  "type": "transfer_offer",
  "to": "p_target",
  "transferId": "tr_a1b2c3d4e5f6",
  "transport": "http | webrtc | relay",
  "totalBytes": 10485760,
  "files": [
    {
      "fileId": "f_01",
      "name": "vacation.mp4",
      "size": 10485760,
      "mime": "video/mp4",
      "sha256": "optional-64-hex",
      "chunkSize": 65536,
      "totalChunks": 160,
      "downloadUrl": "/api/download/f_01?session=K7M4P9Q2&token=...&transferId=tr_a1b2c3d4e5f6"
    }
  ]
}
```
*(In `lan-http` mode when the Android host sends to a browser, each file entry includes `downloadUrl` so the browser can stream directly via HTTP `GET`.)*

2. **`transfer_accept`** (Receiver → Sender):
```json
{
  "type": "transfer_accept",
  "to": "p_sender",
  "transferId": "tr_a1b2c3d4e5f6",
  "transport": "http | webrtc | relay",
  "acceptedFileIds": ["f_01"],
  "resumeOffsets": { "f_01": 0 }
}
```

3. **`transfer_reject`** (Receiver → Sender):
```json
{
  "type": "transfer_reject",
  "to": "p_sender",
  "transferId": "tr_a1b2c3d4e5f6",
  "reason": "user_declined"
}
```

4. **`transfer_pause`** (Either → Peer):
```json
{
  "type": "transfer_pause",
  "to": "p_peer",
  "transferId": "tr_a1b2c3d4e5f6",
  "fileId": "f_01",
  "byteOffset": 2097152
}
```

5. **`transfer_resume`** (Either → Peer):
```json
{
  "type": "transfer_resume",
  "to": "p_peer",
  "transferId": "tr_a1b2c3d4e5f6",
  "fileId": "f_01",
  "byteOffset": 2097152,
  "resumeOffsets": { "f_01": 2097152 }
}
```

6. **`transfer_cancel`** (Either → Peer):
```json
{
  "type": "transfer_cancel",
  "to": "p_peer",
  "transferId": "tr_a1b2c3d4e5f6",
  "reason": "cancelled_by_user"
}
```

7. **`transfer_complete`** (Receiver → Sender, checksum/size verification):
```json
{
  "type": "transfer_complete",
  "to": "p_sender",
  "transferId": "tr_a1b2c3d4e5f6",
  "fileId": "f_01",
  "receivedBytes": 10485760,
  "sha256": "64-hex",
  "verified": true
}
```

### 4.5 `webrtc_signal` (Peer → Server → Target Peer)
```json
{
  "type": "webrtc_signal",
  "to": "p_target",
  "signalType": "offer | answer | ice",
  "sdp": "...",
  "candidate": { "candidate": "...", "sdpMid": "0", "sdpMLineIndex": 0 }
}
```
Server stamps `from: ws.peerId` and delivers only to `to`.

### 4.6 `relay_chunk` (Fallback Encrypted / Tunneled Relay — JSON or Binary `HD2\0`)
Used when WebRTC ICE fails on restrictive internet networks.

**Preferred Binary WebSocket Framing (`HD2\0`)** (zero Base64 overhead, `perMessageDeflate: false`):
- Bytes `0..3`: Magic `"HD2\0"` (`0x48 0x44 0x32 0x00`)
- Bytes `4..5`: `uint16` big-endian `headerLen` (`1..4096`)
- Bytes `6 .. 6+headerLen-1`: UTF-8 JSON header:
```json
{
  "type": "relay_chunk",
  "to": "p_target",
  "from": "p_sender",
  "transferId": "tr_a1b2c3d4e5f6",
  "fileId": "f_01",
  "chunkIndex": 0,
  "offset": 0,
  "totalChunks": 64,
  "crc32": "8f3a19c0",
  "encrypted": false,
  "iv": "optional-base64url-12bytes"
}
```
- Bytes `6+headerLen .. end`: Raw binary chunk payload (max `512 KiB` per frame).
- **Zero-copy server fast path**: When `header.from` already equals the authenticated `ws.peerId`, the signaling server forwards the binary buffer directly without re-serializing; if `from` is missing or spoofed, the server rewrites only the JSON header with `from = ws.peerId` while slicing the raw payload.

**Legacy / Compatibility JSON Text Framing**:
```json
{
  "type": "relay_chunk",
  "to": "p_target",
  "transferId": "tr_a1b2c3d4e5f6",
  "fileId": "f_01",
  "chunkIndex": 0,
  "offset": 0,
  "totalChunks": 160,
  "crc32": "8f3a19c0",
  "encrypted": false,
  "iv": "optional-base64url-12bytes",
  "dataB64": "..."
}
```
- Server limits `relay_chunk` payload size (max `512 KiB` binary payload / `360 KiB` `dataB64` JSON), validates `transferId`, `fileId`, non-negative integer `chunkIndex` and `offset`, and enforces `ws.bufferedAmount` backpressure (`RATE_LIMITED` error when target buffer exceeds threshold).
- **Zero permanent disk storage**: `signaling/server.js` relays chunks purely in memory over WebSocket and never writes user file contents to disk.
- Receiver may acknowledge progress via `relay_ack`:
```json
{
  "type": "relay_ack",
  "to": "p_sender",
  "transferId": "tr_a1b2c3d4e5f6",
  "fileId": "f_01",
  "ackedOffset": 65536
}
```

### 4.7 Keepalive (`ping` / `pong`) & Token Refresh
- `{ "type": "ping", "ts": 1796582700000 }` → `{ "type": "pong", "ts": 1796582700000 }`
- `session_refresh` (Host → Server → Broadcast): `{ "type": "session_refresh", "sessionId", "token", "expiresAt" }`

---

## 5. LAN & Signaling HTTP Endpoints

All `/api/session`, `/api/upload`, and `/api/download/:fileId` endpoints validate `session` and `token` (via `Authorization: Bearer <token>`, `X-HotDrop-Token` + `X-HotDrop-Session`, or query params `?session=...&token=...`).

### 5.1 `GET /status`
Public health endpoint (no secrets/tokens exposed):
```json
{
  "status": "hotdrop online",
  "protocolVersion": 2,
  "mode": "lan",
  "sessions": 1,
  "uptimeSec": 42
}
```

### 5.2 `GET /api/ice-servers`
Returns WebRTC ICE configuration (`STUN` + configured `TURN`).
- When `?session=<sessionId>&token=<token>` (or `Authorization: Bearer <token>` / `X-HotDrop-Token`) is supplied, the server validates the session token (`401`/`404` on invalid/expired) and returns STUN + TURN credentials (`authenticated: true`).
- When called without session credentials, only public STUN servers are returned (`authenticated: false`); TURN credentials are NEVER exposed to unauthenticated callers.
```json
{
  "iceServers": [
    { "urls": "stun:stun.l.google.com:19302" }
  ],
  "authenticated": true,
  "relayAvailable": true,
  "ttlSec": 3600
}
```

### 5.3 `GET /api/session`
Authenticated with `session` + `token` (Android host may also expose local summary to loopback `127.0.0.1` for its native UI).
Response:
```json
{
  "protocolVersion": 2,
  "sessionId": "K7M4P9Q2",
  "token": "abc123...",
  "expiresAt": 1796583600000,
  "mode": "lan",
  "hostPeerId": "p_001122334455",
  "joinUrl": "http://192.168.43.1:5821/?session=K7M4P9Q2&token=abc123...",
  "connectivity": {
    "wifi": true,
    "hotspot": false,
    "wifiDirect": false,
    "internet": true
  },
  "peers": [ ... ]
}
```

### 5.4 `POST /api/upload` & `HEAD /api/upload/:transferId/:fileId` (Browser → Android Host)
Streams uploaded chunks directly to disk/MediaStore without buffering the full file in memory.
- **Headers**:
  - `X-HotDrop-Session`: `<sessionId>`
  - `X-HotDrop-Token`: `<token>`
  - `X-Transfer-Id`: `<transferId>`
  - `X-File-Id`: `<fileId>`
  - `X-File-Name`: `encodeURIComponent(filename)`
  - `X-File-Size`: `<totalBytes>`
  - `Content-Range`: `bytes <start>-<end>/<totalBytes>` (or `X-Chunk-Offset: <start>`)
  - `X-Chunk-CRC32`: optional 8-hex IEEE CRC32
  - `X-File-SHA256`: optional 64-hex (on final chunk)
- **Response (`200 OK` / `201 Created`)**:
  `{ "ok": true, "transferId": "...", "fileId": "...", "receivedBytes": 1048576, "nextOffset": 1048576, "verified": true }`
- **`HEAD /api/upload/:transferId/:fileId`**: Returns `200 OK` with `X-Received-Bytes: <offset>` so interrupted browser uploads can resume from the persisted byte offset.

### 5.5 `GET /api/download/:fileId` (Android Host → Browser)
Streams host-shared files directly from Android `ContentResolver` / `FileInputStream` using a small fixed buffer (64 KiB).
- Query/auth: `?session=<sessionId>&token=<token>&transferId=<transferId>` (or Bearer header).
- **Headers**:
  - `Accept-Ranges: bytes`
  - `Content-Disposition: attachment; filename*=UTF-8''<encodedName>`
  - `Content-Type: <mime>`
  - `Content-Length: <length>`
- **HTTP Range Support**:
  - If `Range: bytes=<start>-<end?>` is present and valid: `206 Partial Content` with `Content-Range: bytes <start>-<end>/<total>`.
  - If invalid/out-of-bounds: `416 Range Not Satisfiable` with `Content-Range: bytes */<total>`.

---

## 6. `(peerId, transferId)` Isolation, Framing, Backpressure & Checksums

### 6.1 Multi-Participant Transfer Isolation
- **NEVER use global singleton incoming transfer variables.**
- Every sender and receiver MUST key active transfer state by `(peerId, transferId)` (and within each transfer, by `fileId`).
- Concurrent incoming files from multiple peers (or multiple files from one peer) are assembled independently without crosstalk.

### 6.2 Binary Frame Envelope (WebRTC `RTCDataChannel` & Binary WebSocket Relay)
To multiplex multiple concurrent transfers over a single `RTCDataChannel` or WebSocket relay without Base64 overhead or interleaving bugs (`perMessageDeflate: false` on WS):
- Bytes `0..3`: Magic `"HD2\0"` (`0x48 0x44 0x32 0x00`)
- Bytes `4..5`: `uint16` big-endian `headerLen`
- Bytes `6 .. 6+headerLen-1`: UTF-8 JSON header:
  - WebRTC DataChannel: `{"transferId":"tr_...","fileId":"f_01","chunkIndex":0,"offset":0,"crc32":"8f3a19c0"}`
  - WebSocket Relay: includes `"type":"relay_chunk","to":"p_target","from":"p_sender"` alongside the transfer fields above
- Bytes `6+headerLen .. end`: Raw binary chunk payload

### 6.3 Streaming & Backpressure
- **Zero full-file RAM buffering**: Senders read chunks on demand with `file.slice(offset, offset + chunkSize).arrayBuffer()`.
- **WebRTC Backpressure**: Set `dc.bufferedAmountLowThreshold = 262144` (256 KiB). Pause pumping a channel whenever `dc.bufferedAmount > 1048576` (1 MiB) and resume on the `bufferedamountlow` event (with a 100 ms fallback timer). Backpressure is tracked **per peer** so one slow peer does not stall faster peers.

### 6.4 Checksums & Resume Handshake
- **Per-chunk CRC32 (IEEE 802.3)**: Required on binary/relay chunks; works identically in non-HTTPS HTTP LAN browsers (where `window.crypto.subtle` is `undefined`) and Android (`java.util.zip.CRC32`).
- **Whole-file SHA-256**: Computed via `crypto.subtle` on HTTPS/localhost, streaming pure-JS SHA-256 fallback on HTTP LAN (or `MessageDigest("SHA-256")` on Android).
- **Resume Handshake**:
  1. Receiver checks locally persisted byte offset for `(transferId, fileId)` (Android `.part` file or browser OPFS/chunk cache, or `HEAD /api/upload/...`).
  2. Receiver sends `transfer_accept` or `transfer_resume` with `resumeOffsets: { [fileId]: byteOffset }`.
  3. Sender validates `0 <= byteOffset <= file.size` and continues streaming from `byteOffset`.
  4. Receiver verifies total bytes + SHA-256 (if supplied) and sends `transfer_complete`.
