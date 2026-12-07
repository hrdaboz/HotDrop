# HotDrop

[![npm version](https://img.shields.io/npm/v/hotdrop)](https://www.npmjs.com/package/hotdrop)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Node.js](https://img.shields.io/badge/node-%3E%3D18-brightgreen)](https://nodejs.org)

> Serverless P2P file sharing — no cloud, no installs, just a URL.

Files transfer **directly between browsers** via WebRTC. The server only brokers the initial handshake — it never sees your files. Supports multiple peers per room, works across any network, and runs offline on a local LAN with zero internet usage.

**[Try it live](https://hotdrop.ajwadjuman.com)** · [npm](https://www.npmjs.com/package/hotdrop) · [Buy me a coffee](https://buymeacoffee.com/armedjuror)

---

## Table of Contents

- [How it works](#how-it-works)
- [Installation](#installation)
  - [Global CLI (local network)](#global-cli-local-network)
  - [Self-hosted server](#self-hosted-server)
  - [TURN relay (Cloudflare)](#turn-relay-cloudflare)
  - [Configuration](#configuration)
- [CLI reference](#cli-reference)
- [Architecture](#architecture)
- [Features](#features)
- [Limitations](#limitations)
- [Contributing](#contributing)
- [License](#license)

---

## How it works

1. Open the app → tap **Create Room** → share the 6-character code or QR
2. Other devices scan the QR or enter the code
3. A direct WebRTC connection is established between all peers
4. Any peer can send files — recipients get an instant in-browser download prompt

Files exist only in browser memory. Nothing is written to disk or stored on the server.

---

## Installation

### Global CLI (local network)

Install globally via npm to run HotDrop as a background service on your machine. All traffic stays on your LAN — zero internet data consumed.

```bash
npm install -g hotdrop
hotdrop start
```

Or install from source:

```bash
git clone https://github.com/armedjuror/hotdrop
cd hotdrop
bash local_install.sh
```

Once running, open `http://<YOUR_LOCAL_IP>:5821` on any device on the same network. The QR code on the create screen automatically encodes the server's LAN IP so other devices can scan and join immediately.

The UI shows a **HotDrop.local** label when connected to a local server.

### Self-hosted server

To run HotDrop on a VPS (accessible over the internet), run it with systemd behind nginx with TLS. The client uses `wss://` on HTTPS origins, and the signaling WebSocket is served on the same domain as the app.

```bash
git clone https://github.com/armedjuror/hotdrop
cd hotdrop
npm ci --omit=dev
```

`/etc/systemd/system/hotdrop.service`:

```ini
[Unit]
Description=HotDrop
After=network.target

[Service]
WorkingDirectory=/path/to/hotdrop
ExecStart=/usr/bin/node signaling/server.js
Environment=PORT=5821 HOST=127.0.0.1
# Optional: Cloudflare TURN relay (see below)
# Environment=CF_TURN_KEY_ID=...
# Environment=CF_TURN_API_TOKEN=...
User=www-data
Restart=always
MemoryMax=150M
NoNewPrivileges=true
ProtectSystem=strict
PrivateTmp=true

[Install]
WantedBy=multi-user.target
```

nginx site (WebSocket upgrade headers are required):

```nginx
server {
    listen 80;
    server_name hotdrop.example.com;

    location / {
        proxy_pass http://127.0.0.1:5821;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_read_timeout 3600s;
    }
}
```

Then `sudo certbot --nginx -d hotdrop.example.com`. Behind Cloudflare's proxy, set SSL mode to **Full (strict)**; the server pings every WebSocket every 30s, so Cloudflare's 100s idle timeout does not drop rooms that are waiting for a peer.

### TURN relay (Cloudflare)

Direct P2P fails on many real networks: mobile carriers (CGNAT), symmetric-NAT ISPs, VPNs, and routers without hairpin NAT. A TURN relay fixes this — the browser still uses a direct connection whenever one works, and only falls back to the relay when it cannot. The badge shows `direct` or `relayed` per connection.

HotDrop uses [Cloudflare Realtime TURN](https://developers.cloudflare.com/realtime/turn/):

1. Cloudflare dashboard → **Realtime → TURN** → create a TURN key. Copy the key ID and API token.
2. Set `CF_TURN_KEY_ID` and `CF_TURN_API_TOKEN` in the server's environment and restart.

The server exchanges the API token for short-lived credentials (`GET /api/ice`, cached, rate-limited per IP) — the token never reaches the browser. Without these variables, HotDrop runs STUN-only. Check Cloudflare's current pricing for the free monthly allowance.

### Configuration

| Variable | Default | Purpose |
|---|---|---|
| `PORT` | `5821` | HTTP/WebSocket port |
| `HOST` | `0.0.0.0` | Bind address (`127.0.0.1` behind a reverse proxy) |
| `CF_TURN_KEY_ID` / `CF_TURN_API_TOKEN` | — | Enable the Cloudflare TURN relay |
| `TURN_TTL_SECONDS` | `7200` | Lifetime of issued TURN credentials |
| `ICE_RATE_MAX` | `30` | `/api/ice` requests per IP per 10 minutes |
| `ALLOWED_ORIGINS` | — | Comma-separated page origins allowed to open a WebSocket (empty = any) |
| `MAX_PEERS_PER_ROOM` | `16` | Room size cap |

---

## CLI reference

```
hotdrop start      Start the server in the background (survives terminal close)
hotdrop stop       Stop the server
hotdrop status     Check whether the server is running
hotdrop logs       View server logs
hotdrop uninstall  Stop the server and remove temp files
```

---

## Architecture

```
Browser A ──── WebRTC DataChannel (direct P2P) ──── Browser B
    │                                                     │
    │                                               Browser C
    │                                                     │
    └────────── WebSocket (signaling only) ───────────────┘
                       Signaling server
                  (never sees your files)
```

The signaling server exchanges only WebRTC handshake messages (offer/answer/ICE candidates). Once peers are connected, the server plays no further role.

Each pair of peers maintains its own direct P2P connection (mesh topology). Sending a file broadcasts it to all connected peers simultaneously — each peer receives a full independent copy.

---

## Features

- No client installs — works in any modern browser
- Pure P2P — files never touch the server (with optional TURN relay, files pass through the relay encrypted end to end by WebRTC DTLS)
- Multi-peer rooms — send to multiple devices at once
- Room grace period — rooms stay alive for 5 minutes after the last peer disconnects, allowing rejoin without recreating
- LAN mode — run locally for zero-internet intra-network transfers
- QR code auto-encodes the server's LAN IP when running locally
- Installable as a PWA on iOS, Android, and desktop
- Single-file frontend — no build step, no bundler

---

## Limitations

- All peers must have the page open simultaneously (no store-and-forward)
- Multi-peer upload cost: a 1 GB file sent to 3 peers uses 2 GB of upload
- Large files (>1 GB) may be constrained by device RAM
- Without TURN configured, peers behind strict NATs, CGNAT or VPNs cannot connect; relayed transfers use TURN bandwidth
- WebRTC on iOS requires Safari 16+ or any browser on iOS 16+

---

## Contributing

Contributions are welcome. Please open an issue first for significant changes so the approach can be discussed before a PR is submitted.

**Guidelines:**

- Keep the server minimal — `express` and `ws` are the only dependencies by design
- The frontend is a single `index.html` with no build step — keep it that way
- Test on at least two real devices (not just two browser tabs) before submitting
- Follow existing code style — no linters are enforced, but consistency matters

**Development setup:**

```bash
git clone https://github.com/armedjuror/hotdrop
cd hotdrop
npm install
npm start
# Open http://localhost:5821 in two tabs or on two devices on the same network
```

1. Fork the repository
2. Create a feature branch: `git checkout -b feature/your-feature`
3. Commit your changes
4. Open a pull request against `main`

---

## License

[MIT](LICENSE)
