const { WebSocketServer, WebSocket } = require('ws');
const http = require('http');
const crypto = require('crypto');
const express = require('express');
const path = require('path');
const os = require('os');

const PROTOCOL_VERSION = 2;
const CODE_ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
const DEFAULT_CODE_LEN = 8;
const VALID_ROLES = new Set(['idle', 'send', 'receive']);
const VALID_PLATFORMS = new Set(['android', 'web', 'cli']);
const VALID_CONNECTION_METHODS = new Set([
  'wifi-lan',
  'hotspot',
  'wifi-direct',
  'internet-p2p',
  'internet-relay',
]);
const VALID_SIGNAL_TYPES = new Set(['offer', 'answer', 'ice']);
const TARGETED_RELAY_TYPES = new Set([
  'transfer_offer',
  'transfer_accept',
  'transfer_reject',
  'transfer_pause',
  'transfer_resume',
  'transfer_cancel',
  'transfer_complete',
  'webrtc_signal',
  'relay_chunk',
  'relay_ack',
]);

const MAX_WS_PAYLOAD_BYTES = 512 * 1024; // 512 KiB max WS frame
const MAX_RELAY_CHUNK_B64_LEN = 360 * 1024; // ~270 KiB decoded chunk max
const MAX_PEER_BUFFERED_BYTES = 4 * 1024 * 1024; // 4 MiB backpressure guard

function getLocalIP() {
  for (const ifaces of Object.values(os.networkInterfaces())) {
    if (!ifaces) continue;
    for (const iface of ifaces) {
      if (iface.family === 'IPv4' && !iface.internal) return iface.address;
    }
  }
  return null;
}

function generateSessionId(length = DEFAULT_CODE_LEN) {
  let out = '';
  for (let i = 0; i < length; i++) {
    out += CODE_ALPHABET[crypto.randomInt(0, CODE_ALPHABET.length)];
  }
  return out;
}

function generateToken() {
  return crypto.randomBytes(24).toString('base64url');
}

function generatePeerId() {
  return 'p_' + crypto.randomBytes(6).toString('hex');
}

function safeTokenEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || !a || !b) return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

function normalizeSessionId(code) {
  if (typeof code !== 'string') return '';
  return code.trim().toUpperCase();
}

function sanitizeString(val, fallback, maxLen = 64) {
  if (typeof val !== 'string') return fallback;
  const cleaned = val.replace(/[\u0000-\u001f\u007f]/g, '').trim();
  if (!cleaned) return fallback;
  return cleaned.slice(0, maxLen);
}

function parseStunServersFromEnv(env = process.env) {
  const iceServers = [];
  const stunEnv = env.STUN_URLS || '';
  if (stunEnv.trim()) {
    for (const u of stunEnv.split(',').map(s => s.trim()).filter(Boolean)) {
      iceServers.push({ urls: u });
    }
  } else {
    iceServers.push(
      { urls: 'stun:stun.l.google.com:19302' },
      { urls: 'stun:stun1.l.google.com:19302' }
    );
  }
  return iceServers;
}

function parseIceServersFromEnv(env = process.env) {
  const iceServers = parseStunServersFromEnv(env);

  const turnUrls = (env.TURN_URLS || '').split(',').map(s => s.trim()).filter(Boolean);
  if (turnUrls.length > 0) {
    const turnEntry = { urls: turnUrls.length === 1 ? turnUrls[0] : turnUrls };
    if (env.TURN_USERNAME) turnEntry.username = env.TURN_USERNAME;
    if (env.TURN_CREDENTIAL) turnEntry.credential = env.TURN_CREDENTIAL;
    iceServers.push(turnEntry);
  }
  return iceServers;
}

async function fetchCloudflareTurnServers(env = process.env) {
  const tokenId = env.CF_TURN_TOKEN_ID;
  const apiToken = env.CF_TURN_API_TOKEN;
  if (!tokenId || !apiToken) return null;

  const ttl = Number(env.CF_TURN_TTL_SEC) || 3600;
  const res = await fetch(
    `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(tokenId)}/credentials/generate-ice-servers`,
    {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${apiToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ ttl }),
      signal: AbortSignal.timeout(4000),
    }
  );
  if (!res.ok) return null;
  const data = await res.json();
  return Array.isArray(data.iceServers) ? data.iceServers : null;
}

function createHotDropServer(options = {}) {
  const startedAt = Date.now();
  const mode = options.mode || process.env.HOTDROP_MODE || 'internet';
  const tokenTtlMs = Number(options.tokenTtlMs || process.env.HOTDROP_TOKEN_TTL_MS) || 15 * 60 * 1000;
  const roomTtlMs = Number(options.roomTtlMs || process.env.HOTDROP_ROOM_TTL_MS) || 5 * 60 * 1000;
  const publicDir = options.publicDir || path.join(__dirname, '..', 'public');
  const maxCreatesPerMinute = Number(options.maxCreatesPerMinute || process.env.HOTDROP_MAX_CREATES_PER_MIN) || 60;

  // sessions: Map<sessionId, SessionRecord>
  // SessionRecord: { sessionId, token, expiresAt, createdAt, hostPeerId, peers: Map<peerId, PeerRecord>, expiryTimer }
  const sessions = new Map();
  const createRateByIp = new Map();

  function checkCreateRate(ip) {
    const now = Date.now();
    const key = ip || 'unknown';
    let entry = createRateByIp.get(key);
    if (!entry || now - entry.windowStart > 60_000) {
      entry = { windowStart: now, count: 0 };
      createRateByIp.set(key, entry);
    }
    entry.count += 1;
    return entry.count <= maxCreatesPerMinute;
  }

  function serializePeers(session) {
    const list = [];
    for (const peer of session.peers.values()) {
      list.push({
        peerId: peer.peerId,
        deviceName: peer.deviceName,
        platform: peer.platform,
        role: peer.role,
        connectionMethod: peer.connectionMethod || (mode === 'lan' ? 'wifi-lan' : 'internet-p2p'),
        isHost: peer.peerId === session.hostPeerId,
        connectedAt: peer.connectedAt,
        capabilities: peer.capabilities,
      });
    }
    return list;
  }

  function send(ws, data) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(data));
      return true;
    }
    return false;
  }

  function sendError(ws, code, message) {
    send(ws, { type: 'error', code, message });
  }

  function broadcast(session, data, excludePeerId = null) {
    for (const peer of session.peers.values()) {
      if (peer.peerId !== excludePeerId) {
        send(peer.ws, data);
      }
    }
  }

  function broadcastPeerList(session) {
    broadcast(session, {
      type: 'peer_list',
      protocolVersion: PROTOCOL_VERSION,
      sessionId: session.sessionId,
      hostPeerId: session.hostPeerId,
      peers: serializePeers(session),
    });
  }

  function slideSessionExpiry(session) {
    const now = Date.now();
    const nextExp = now + tokenTtlMs;
    if (nextExp > session.expiresAt) {
      session.expiresAt = nextExp;
    }
  }

  function extractAuthFromReq(req) {
    const sessionId = normalizeSessionId(
      req.query.session || req.headers['x-hotdrop-session'] || ''
    );
    let token = '';
    const auth = req.headers.authorization;
    if (typeof auth === 'string' && auth.toLowerCase().startsWith('bearer ')) {
      token = auth.slice(7).trim();
    } else if (typeof req.headers['x-hotdrop-token'] === 'string') {
      token = req.headers['x-hotdrop-token'].trim();
    } else if (typeof req.query.token === 'string') {
      token = req.query.token.trim();
    }
    return { sessionId, token };
  }

  function validateSessionAuth(sessionId, token) {
    if (!sessionId || !/^[A-Z0-9]{6,12}$/.test(sessionId)) {
      return { ok: false, status: 400, code: 'BAD_REQUEST', message: 'Invalid session ID' };
    }
    const session = sessions.get(sessionId);
    if (!session) {
      return { ok: false, status: 404, code: 'SESSION_NOT_FOUND', message: 'Session not found' };
    }
    if (Date.now() >= session.expiresAt) {
      return { ok: false, status: 401, code: 'TOKEN_EXPIRED', message: 'Session token expired' };
    }
    if (!safeTokenEqual(token, session.token)) {
      return { ok: false, status: 401, code: 'INVALID_TOKEN', message: 'Invalid session token' };
    }
    return { ok: true, session };
  }

  function removePeerFromSession(ws) {
    const sessionId = ws.sessionId;
    const peerId = ws.peerId;
    if (!sessionId || !sessions.has(sessionId)) return;

    const session = sessions.get(sessionId);
    const existed = session.peers.delete(peerId);
    ws.sessionId = null;
    if (!existed) return;

    if (session.hostPeerId === peerId) {
      const nextHost = session.peers.values().next().value;
      session.hostPeerId = nextHost ? nextHost.peerId : null;
    }

    broadcast(session, { type: 'peer_left', sessionId, peerId });
    broadcastPeerList(session);

    if (session.peers.size === 0) {
      if (session.expiryTimer) clearTimeout(session.expiryTimer);
      session.expiryTimer = setTimeout(() => {
        sessions.delete(sessionId);
      }, roomTtlMs);
      if (typeof session.expiryTimer.unref === 'function') {
        session.expiryTimer.unref();
      }
    }
  }

  const app = express();
  app.use(express.json({ limit: '64kb' }));
  app.use(express.static(publicDir));

  function applyApiCors(req, res, next) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, HEAD, OPTIONS');
    res.setHeader(
      'Access-Control-Allow-Headers',
      'Authorization, Content-Type, X-HotDrop-Session, X-HotDrop-Token'
    );
    if (req.method === 'OPTIONS') {
      return res.status(204).end();
    }
    return next();
  }

  app.use('/status', applyApiCors);
  app.use('/api', applyApiCors);

  app.get('/status', (req, res) => {
    res.json({
      status: 'hotdrop online',
      protocolVersion: PROTOCOL_VERSION,
      mode,
      sessions: sessions.size,
      rooms: sessions.size,
      uptimeSec: Math.floor((Date.now() - startedAt) / 1000),
    });
  });

  app.get('/api/local-ip', (req, res) => {
    res.json({ ip: getLocalIP() });
  });

  app.get('/api/ice-servers', async (req, res) => {
    const { sessionId, token } = extractAuthFromReq(req);
    const hasAuthInput = Boolean(sessionId || token);
    let authenticated = false;

    if (hasAuthInput) {
      const check = validateSessionAuth(sessionId, token);
      if (!check.ok) {
        return res.status(check.status).json({ error: check.code, message: check.message });
      }
      authenticated = true;
    }

    if (!authenticated) {
      return res.json({
        iceServers: parseStunServersFromEnv(),
        authenticated: false,
        relayAvailable: true,
        ttlSec: Number(process.env.CF_TURN_TTL_SEC) || 3600,
      });
    }

    let iceServers = parseIceServersFromEnv();
    try {
      const cfServers = await fetchCloudflareTurnServers();
      if (cfServers && cfServers.length > 0) {
        iceServers = [...iceServers, ...cfServers];
      }
    } catch (_) {
      // Fallback gracefully to env STUN/TURN configuration
    }
    res.json({
      iceServers,
      authenticated: true,
      relayAvailable: true,
      ttlSec: Number(process.env.CF_TURN_TTL_SEC) || 3600,
    });
  });

  app.get('/api/session', (req, res) => {
    const { sessionId, token } = extractAuthFromReq(req);
    const check = validateSessionAuth(sessionId, token);
    if (!check.ok) {
      return res.status(check.status).json({ error: check.code, message: check.message });
    }
    const { session } = check;
    res.json({
      protocolVersion: PROTOCOL_VERSION,
      sessionId: session.sessionId,
      expiresAt: session.expiresAt,
      mode,
      hostPeerId: session.hostPeerId,
      peers: serializePeers(session),
    });
  });

  app.post('/api/session/refresh', (req, res) => {
    const { sessionId, token } = extractAuthFromReq(req);
    const check = validateSessionAuth(sessionId, token);
    if (!check.ok) {
      return res.status(check.status).json({ error: check.code, message: check.message });
    }
    const { session } = check;
    session.token = generateToken();
    session.expiresAt = Date.now() + tokenTtlMs;
    broadcast(session, {
      type: 'session_refresh',
      sessionId: session.sessionId,
      token: session.token,
      expiresAt: session.expiresAt,
    });
    res.json({
      protocolVersion: PROTOCOL_VERSION,
      sessionId: session.sessionId,
      token: session.token,
      expiresAt: session.expiresAt,
    });
  });

  app.get('*splat', (req, res) => {
    res.sendFile(path.join(publicDir, 'index.html'));
  });

  const httpServer = http.createServer(app);
  const wss = new WebSocketServer({
    server: httpServer,
    maxPayload: MAX_WS_PAYLOAD_BYTES,
  });

  wss.on('connection', (ws, req) => {
    ws.sessionId = null;
    ws.peerId = generatePeerId();
    ws.remoteIp = req.socket ? req.socket.remoteAddress : 'unknown';

    ws.on('message', (raw, isBinary) => {
      if (isBinary) {
        sendError(ws, 'BAD_REQUEST', 'Binary frames are not supported on signaling socket; use relay_chunk');
        return;
      }

      let msg;
      try {
        msg = JSON.parse(raw.toString('utf8'));
      } catch {
        sendError(ws, 'BAD_REQUEST', 'Invalid JSON');
        return;
      }

      if (!msg || typeof msg !== 'object' || typeof msg.type !== 'string') {
        sendError(ws, 'BAD_REQUEST', 'Missing message type');
        return;
      }

      if (msg.type === 'ping') {
        send(ws, { type: 'pong', ts: msg.ts ?? Date.now() });
        return;
      }

      if (msg.type === 'hello') {
        const action = msg.action === 'join' ? 'join' : msg.action === 'create' ? 'create' : null;
        if (!action) {
          sendError(ws, 'BAD_REQUEST', 'hello.action must be create or join');
          return;
        }

        const role = VALID_ROLES.has(msg.role) ? msg.role : 'idle';
        const platform = VALID_PLATFORMS.has(msg.platform) ? msg.platform : 'web';
        const deviceName = sanitizeString(msg.deviceName, platform === 'android' ? 'Android Device' : 'Browser Peer', 48);
        const defaultMethod = mode === 'lan' ? 'wifi-lan' : 'internet-p2p';
        const connectionMethod = VALID_CONNECTION_METHODS.has(msg.connectionMethod) ? msg.connectionMethod : defaultMethod;
        const capabilities = (msg.capabilities && typeof msg.capabilities === 'object') ? {
          webrtc: Boolean(msg.capabilities.webrtc ?? true),
          httpTransfer: Boolean(msg.capabilities.httpTransfer ?? false),
          relay: Boolean(msg.capabilities.relay ?? true),
          maxChunkSize: Number(msg.capabilities.maxChunkSize) || 65536,
        } : { webrtc: true, httpTransfer: false, relay: true, maxChunkSize: 65536 };

        // Leave any previous session on this socket before joining/creating a new one
        if (ws.sessionId) removePeerFromSession(ws);

        if (action === 'create') {
          if (!checkCreateRate(ws.remoteIp)) {
            sendError(ws, 'RATE_LIMITED', 'Too many sessions created; try again shortly');
            return;
          }

          let sessionId = generateSessionId();
          while (sessions.has(sessionId)) sessionId = generateSessionId();

          const token = generateToken();
          const now = Date.now();
          const session = {
            sessionId,
            token,
            createdAt: now,
            expiresAt: now + tokenTtlMs,
            hostPeerId: ws.peerId,
            peers: new Map(),
            expiryTimer: null,
          };

          const peerRecord = {
            peerId: ws.peerId,
            deviceName,
            platform,
            role,
            connectionMethod,
            connectedAt: now,
            capabilities,
            ws,
          };
          session.peers.set(ws.peerId, peerRecord);
          sessions.set(sessionId, session);
          ws.sessionId = sessionId;

          const peersList = serializePeers(session);
          send(ws, {
            type: 'welcome',
            protocolVersion: PROTOCOL_VERSION,
            sessionId,
            token,
            expiresAt: session.expiresAt,
            peerId: ws.peerId,
            role,
            hostPeerId: session.hostPeerId,
            mode,
            peers: peersList,
          });
          broadcastPeerList(session);
          return;
        }

        // action === 'join'
        const sessionId = normalizeSessionId(msg.sessionId || msg.code);
        const check = validateSessionAuth(sessionId, msg.token);
        if (!check.ok) {
          sendError(ws, check.code, check.message);
          return;
        }

        const { session } = check;
        if (session.expiryTimer) {
          clearTimeout(session.expiryTimer);
          session.expiryTimer = null;
        }
        slideSessionExpiry(session);

        const peerRecord = {
          peerId: ws.peerId,
          deviceName,
          platform,
          role,
          connectionMethod,
          connectedAt: Date.now(),
          capabilities,
          ws,
        };
        session.peers.set(ws.peerId, peerRecord);
        if (!session.hostPeerId) session.hostPeerId = ws.peerId;
        ws.sessionId = sessionId;

        const peersList = serializePeers(session);
        send(ws, {
          type: 'welcome',
          protocolVersion: PROTOCOL_VERSION,
          sessionId,
          token: session.token,
          expiresAt: session.expiresAt,
          peerId: ws.peerId,
          role,
          hostPeerId: session.hostPeerId,
          mode,
          peers: peersList,
        });
        broadcast(session, {
          type: 'peer_joined',
          sessionId,
          peerId: ws.peerId,
          deviceName,
          platform,
          role,
        }, ws.peerId);
        broadcastPeerList(session);
        return;
      }

      // All subsequent messages require an active joined session
      if (!ws.sessionId || !sessions.has(ws.sessionId)) {
        sendError(ws, 'BAD_REQUEST', 'Must complete hello handshake before sending session messages');
        return;
      }

      const session = sessions.get(ws.sessionId);
      const selfPeer = session.peers.get(ws.peerId);
      if (!selfPeer) {
        sendError(ws, 'BAD_REQUEST', 'Peer not registered in session');
        return;
      }

      slideSessionExpiry(session);

      if (msg.type === 'role_select') {
        if (!VALID_ROLES.has(msg.role)) {
          sendError(ws, 'BAD_REQUEST', 'role_select.role must be idle, send, or receive');
          return;
        }
        selfPeer.role = msg.role;
        if (typeof msg.deviceName === 'string') {
          selfPeer.deviceName = sanitizeString(msg.deviceName, selfPeer.deviceName, 48);
        }
        if (VALID_CONNECTION_METHODS.has(msg.connectionMethod)) {
          selfPeer.connectionMethod = msg.connectionMethod;
        }
        broadcastPeerList(session);
        return;
      }

      if (msg.type === 'session_refresh') {
        if (ws.peerId !== session.hostPeerId) {
          sendError(ws, 'BAD_REQUEST', 'Only session host may refresh token');
          return;
        }
        session.token = generateToken();
        session.expiresAt = Date.now() + tokenTtlMs;
        broadcast(session, {
          type: 'session_refresh',
          sessionId: session.sessionId,
          token: session.token,
          expiresAt: session.expiresAt,
        });
        return;
      }

      if (TARGETED_RELAY_TYPES.has(msg.type)) {
        const targetId = typeof msg.to === 'string' ? msg.to : '';
        if (!targetId) {
          sendError(ws, 'BAD_REQUEST', `${msg.type} requires target peerId in "to"`);
          return;
        }
        if (targetId === ws.peerId) {
          sendError(ws, 'BAD_REQUEST', 'Cannot target self');
          return;
        }
        const targetPeer = session.peers.get(targetId);
        if (!targetPeer) {
          sendError(ws, 'PEER_NOT_FOUND', `Target peer ${targetId} is not in session`);
          return;
        }

        if (msg.type === 'webrtc_signal') {
          if (!VALID_SIGNAL_TYPES.has(msg.signalType)) {
            sendError(ws, 'BAD_REQUEST', 'webrtc_signal.signalType must be offer, answer, or ice');
            return;
          }
        } else if (typeof msg.transferId !== 'string' || !msg.transferId.trim() || msg.transferId.length > 64) {
          sendError(ws, 'BAD_REQUEST', `${msg.type} requires a valid transferId`);
          return;
        }

        if (msg.type === 'relay_chunk') {
          if (typeof msg.fileId !== 'string' || !msg.fileId.trim() || msg.fileId.length > 64) {
            sendError(ws, 'BAD_REQUEST', 'relay_chunk requires a valid fileId');
            return;
          }
          if (!Number.isInteger(msg.chunkIndex) || msg.chunkIndex < 0 || !Number.isInteger(msg.offset) || msg.offset < 0) {
            sendError(ws, 'BAD_REQUEST', 'relay_chunk requires non-negative integer chunkIndex and offset');
            return;
          }
          if (typeof msg.dataB64 !== 'string' || msg.dataB64.length > MAX_RELAY_CHUNK_B64_LEN) {
            sendError(ws, 'PAYLOAD_TOO_LARGE', 'relay_chunk exceeds max chunk size');
            return;
          }
          if (targetPeer.ws.bufferedAmount > MAX_PEER_BUFFERED_BYTES) {
            sendError(ws, 'RATE_LIMITED', 'Target peer relay buffer full; slow down');
            return;
          }
        }

        const payload = { ...msg, from: ws.peerId };
        send(targetPeer.ws, payload);
        return;
      }

      sendError(ws, 'BAD_REQUEST', `Unsupported message type: ${msg.type}`);
    });

    ws.on('close', () => removePeerFromSession(ws));
    ws.on('error', () => removePeerFromSession(ws));
  });

  function close() {
    for (const session of sessions.values()) {
      if (session.expiryTimer) clearTimeout(session.expiryTimer);
    }
    sessions.clear();
    for (const client of wss.clients) {
      try { client.terminate(); } catch (_) {}
    }
    return new Promise((resolve) => {
      wss.close(() => {
        if (typeof httpServer.closeAllConnections === 'function') {
          httpServer.closeAllConnections();
        }
        httpServer.close(() => resolve());
      });
    });
  }

  return { app, httpServer, wss, sessions, close, getLocalIP };
}

if (require.main === module) {
  const PORT = process.env.PORT || 5821;
  const { httpServer } = createHotDropServer();
  httpServer.listen(PORT, () => {
    const ip = getLocalIP();
    const url = ip ? `http://${ip}:${PORT}` : `http://localhost:${PORT}`;
    const link = `\x1b]8;;${url}\x07${url}\x1b]8;;\x07`;
    console.log(`\n  HotDrop is running\n`);
    console.log(`  \x1b[36m${link}\x1b[0m\n`);
  });
}

module.exports = {
  PROTOCOL_VERSION,
  CODE_ALPHABET,
  createHotDropServer,
  generateSessionId,
  generateToken,
  generatePeerId,
  parseIceServersFromEnv,
};
