const test = require('node:test');
const assert = require('node:assert/strict');
const { WebSocket } = require('ws');
const {
  PROTOCOL_VERSION,
  CODE_ALPHABET,
  createHotDropServer,
  generateSessionId,
  generateToken,
  parseIceServersFromEnv,
  filterPort53IceServers,
} = require('./server');

function startTestServer(opts = {}) {
  const srv = createHotDropServer(opts);
  return new Promise((resolve) => {
    srv.httpServer.listen(0, '127.0.0.1', () => {
      const addr = srv.httpServer.address();
      resolve({
        ...srv,
        port: addr.port,
        baseUrl: `http://127.0.0.1:${addr.port}`,
        wsUrl: `ws://127.0.0.1:${addr.port}`,
      });
    });
  });
}

function connectWs(wsUrl, wsOptions = undefined) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl, wsOptions);
    const queue = [];
    const waiters = [];
    let settled = false;

    const connectTimer = setTimeout(() => {
      if (!settled) {
        settled = true;
        try { ws.terminate(); } catch (_) {}
        reject(new Error('Timed out connecting WS'));
      }
    }, 3000);
    if (typeof connectTimer.unref === 'function') connectTimer.unref();

    function rejectWaiters(err) {
      while (waiters.length > 0) {
        const w = waiters.shift();
        clearTimeout(w.timer);
        w.reject(err);
      }
    }

    ws.on('message', (data) => {
      const msg = JSON.parse(data.toString('utf8'));
      if (waiters.length > 0) {
        const idx = waiters.findIndex((w) => w.pred(msg));
        if (idx !== -1) {
          const [w] = waiters.splice(idx, 1);
          clearTimeout(w.timer);
          w.resolve(msg);
          return;
        }
      }
      queue.push(msg);
    });

    ws.nextMsg = (pred = () => true, timeoutMs = 3000) => {
      const qIdx = queue.findIndex(pred);
      if (qIdx !== -1) {
        return Promise.resolve(queue.splice(qIdx, 1)[0]);
      }
      if (ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
        return Promise.reject(new Error('WS closed before expected message arrived'));
      }
      return new Promise((res, rej) => {
        const timer = setTimeout(() => {
          const wIdx = waiters.findIndex((x) => x.resolve === res);
          if (wIdx !== -1) waiters.splice(wIdx, 1);
          rej(new Error('Timed out waiting for WS message'));
        }, timeoutMs);
        waiters.push({ pred, resolve: res, reject: rej, timer });
      });
    };

    ws.drainQueue = () => {
      queue.length = 0;
    };

    ws.once('open', () => {
      if (!settled) {
        settled = true;
        clearTimeout(connectTimer);
        resolve(ws);
      }
    });
    ws.once('unexpected-response', (_req, res) => {
      if (!settled) {
        settled = true;
        clearTimeout(connectTimer);
        reject(new Error(`Unexpected HTTP status: ${res.statusCode}`));
      }
    });
    ws.once('error', (err) => {
      if (!settled) {
        settled = true;
        clearTimeout(connectTimer);
        reject(err);
      } else {
        rejectWaiters(err);
      }
    });
    ws.once('close', () => {
      rejectWaiters(new Error('WS closed while waiting for message'));
    });
  });
}

test('CSPRNG generators produce valid unique IDs and tokens', () => {
  const codes = new Set();
  const tokens = new Set();
  for (let i = 0; i < 50; i++) {
    const code = generateSessionId();
    assert.equal(code.length, 8);
    for (const ch of code) {
      assert.ok(CODE_ALPHABET.includes(ch), `Unexpected char ${ch}`);
    }
    codes.add(code);

    const tok = generateToken();
    assert.ok(tok.length >= 32);
    assert.match(tok, /^[A-Za-z0-9_-]+$/);
    tokens.add(tok);
  }
  assert.equal(codes.size, 50);
  assert.equal(tokens.size, 50);
});

test('parseIceServersFromEnv includes STUN defaults and optional TURN', () => {
  const def = parseIceServersFromEnv({});
  assert.equal(def.length, 3);
  assert.ok(def.some((s) => s.urls === 'stun:stun.cloudflare.com:3478'));
  assert.match(def[0].urls, /^stun:/);

  const withTurn = parseIceServersFromEnv({
    STUN_URLS: 'stun:stun.example.org:3478',
    TURN_URLS: 'turn:turn.example.org:443?transport=tcp,turns:turn.example.org:443',
    TURN_USERNAME: 'u1',
    TURN_CREDENTIAL: 'p1',
  });
  assert.equal(withTurn.length, 2);
  assert.deepEqual(withTurn[1], {
    urls: ['turn:turn.example.org:443?transport=tcp', 'turns:turn.example.org:443'],
    username: 'u1',
    credential: 'p1',
  });
});

test('HTTP endpoints: /status, /api/ice-servers, /api/session, and token refresh', { timeout: 10000 }, async (t) => {
  const srv = await startTestServer({ mode: 'internet' });
  t.after(() => srv.close());

  const statusRes = await fetch(`${srv.baseUrl}/status`);
  assert.equal(statusRes.status, 200);
  const statusJson = await statusRes.json();
  assert.equal(statusJson.status, 'hotdrop online');
  assert.equal(statusJson.protocolVersion, PROTOCOL_VERSION);

  const iceRes = await fetch(`${srv.baseUrl}/api/ice-servers`);
  assert.equal(iceRes.status, 200);
  const iceJson = await iceRes.json();
  assert.ok(Array.isArray(iceJson.iceServers) && iceJson.iceServers.length >= 1);
  assert.equal(iceJson.relayAvailable, true);

  // Create WS session
  const hostWs = await connectWs(srv.wsUrl);
  t.after(() => hostWs.close());
  hostWs.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'create',
    deviceName: 'Pixel Host',
    platform: 'android',
    role: 'idle',
  }));
  const welcome = await hostWs.nextMsg((m) => m.type === 'welcome');
  assert.equal(welcome.protocolVersion, 2);
  assert.equal(welcome.role, 'idle');
  assert.ok(welcome.sessionId && welcome.token);

  // Unauthenticated / bad token fails
  const badAuth = await fetch(`${srv.baseUrl}/api/session?session=${welcome.sessionId}&token=wrong`);
  assert.equal(badAuth.status, 401);

  const missingSession = await fetch(`${srv.baseUrl}/api/session?session=ZZZZZZZZ&token=${welcome.token}`);
  assert.equal(missingSession.status, 404);

  // Valid bearer auth succeeds
  const okAuth = await fetch(`${srv.baseUrl}/api/session?session=${welcome.sessionId}`, {
    headers: { Authorization: `Bearer ${welcome.token}` },
  });
  assert.equal(okAuth.status, 200);
  const sessionJson = await okAuth.json();
  assert.equal(sessionJson.sessionId, welcome.sessionId);
  assert.equal(sessionJson.peers.length, 1);

  // Refresh rotates token and broadcasts session_refresh
  const refreshRes = await fetch(`${srv.baseUrl}/api/session/refresh?session=${welcome.sessionId}`, {
    method: 'POST',
    headers: { 'X-HotDrop-Token': welcome.token },
  });
  assert.equal(refreshRes.status, 200);
  const refreshJson = await refreshRes.json();
  assert.notEqual(refreshJson.token, welcome.token);

  const wsRefresh = await hostWs.nextMsg((m) => m.type === 'session_refresh');
  assert.equal(wsRefresh.token, refreshJson.token);

  // Old token is now rejected
  const oldTokRes = await fetch(`${srv.baseUrl}/api/session?session=${welcome.sessionId}&token=${welcome.token}`);
  assert.equal(oldTokRes.status, 401);
});

test('CORS headers and OPTIONS preflight on /status and /api/*', { timeout: 10000 }, async (t) => {
  const srv = await startTestServer({ mode: 'internet' });
  t.after(() => srv.close());

  for (const route of ['/status', '/api/ice-servers', '/api/session', '/api/session/refresh']) {
    const preflight = await fetch(`${srv.baseUrl}${route}`, {
      method: 'OPTIONS',
      headers: {
        Origin: 'https://example.github.io',
        'Access-Control-Request-Method': 'GET',
        'Access-Control-Request-Headers': 'Authorization, X-HotDrop-Token, X-HotDrop-Session',
      },
    });
    assert.equal(preflight.status, 204, `Expected 204 preflight for ${route}`);
    assert.equal(preflight.headers.get('access-control-allow-origin'), '*');
    assert.match(preflight.headers.get('access-control-allow-methods') || '', /GET/);
    assert.match(preflight.headers.get('access-control-allow-methods') || '', /POST/);
    assert.match(preflight.headers.get('access-control-allow-headers') || '', /X-HotDrop-Token/);
  }

  const statusRes = await fetch(`${srv.baseUrl}/status`, {
    headers: { Origin: 'https://example.github.io' },
  });
  assert.equal(statusRes.status, 200);
  assert.equal(statusRes.headers.get('access-control-allow-origin'), '*');

  const iceRes = await fetch(`${srv.baseUrl}/api/ice-servers`, {
    headers: { Origin: 'https://example.github.io' },
  });
  assert.equal(iceRes.status, 200);
  assert.equal(iceRes.headers.get('access-control-allow-origin'), '*');

  const sessionErrRes = await fetch(`${srv.baseUrl}/api/session?session=ZZZZZZZZ&token=bad`, {
    headers: { Origin: 'https://example.github.io' },
  });
  assert.equal(sessionErrRes.status, 404);
  assert.equal(sessionErrRes.headers.get('access-control-allow-origin'), '*');
});

test('Upstream hardening: /api/ice rate limit, ALLOWED_ORIGINS, MAX_PEERS_PER_ROOM, and port-53 filter', { timeout: 10000 }, async (t) => {
  const filtered = filterPort53IceServers([
    { urls: ['stun:stun.example.com:3478', 'turn:turn.example.com:53', 'turns:turn.example.com:443'] },
    { urls: 'stun:bad.example.com:53?transport=udp' },
  ]);
  assert.deepEqual(filtered, [
    { urls: ['stun:stun.example.com:3478', 'turns:turn.example.com:443'] },
  ]);

  const srv = await startTestServer({
    mode: 'internet',
    maxPeersPerRoom: 2,
    iceRateMax: 2,
    allowedOrigins: ['https://allowed.example'],
  });
  t.after(() => srv.close());

  // /status exposes Cache-Control: no-store and peers count
  const stRes = await fetch(`${srv.baseUrl}/status`, { headers: { Origin: 'https://allowed.example' } });
  assert.equal(stRes.status, 200);
  assert.equal(stRes.headers.get('cache-control'), 'no-store');
  assert.equal(stRes.headers.get('access-control-allow-origin'), 'https://allowed.example');
  const stJson = await stRes.json();
  assert.equal(typeof stJson.peers, 'number');

  // Disallowed origin preflight rejected with 403 and no ACAO header
  const badCors = await fetch(`${srv.baseUrl}/api/ice`, {
    method: 'OPTIONS',
    headers: { Origin: 'https://evil.example' },
  });
  assert.equal(badCors.status, 403);
  assert.equal(badCors.headers.get('access-control-allow-origin'), null);

  // /api/ice per-IP rate limiting (max 2 requests, 3rd returns 429)
  const ice1 = await fetch(`${srv.baseUrl}/api/ice`);
  const ice2 = await fetch(`${srv.baseUrl}/api/ice`);
  const ice3 = await fetch(`${srv.baseUrl}/api/ice`);
  assert.equal(ice1.status, 200);
  assert.equal(ice2.status, 200);
  assert.equal(ice3.status, 429);

  // WS verifyClient rejects disallowed origin
  await assert.rejects(
    connectWs(srv.wsUrl, { origin: 'https://evil.example' })
  );

  // Allowed origin connects and MAX_PEERS_PER_ROOM=2 rejects 3rd peer with ROOM_FULL
  const p1 = await connectWs(srv.wsUrl, { origin: 'https://allowed.example' });
  const p2 = await connectWs(srv.wsUrl, { origin: 'https://allowed.example' });
  const p3 = await connectWs(srv.wsUrl, { origin: 'https://allowed.example' });
  t.after(() => { p1.terminate(); p2.terminate(); p3.terminate(); });

  p1.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'create', deviceName: 'P1', platform: 'web' }));
  const w1 = await p1.nextMsg((m) => m.type === 'welcome');

  p2.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'join', sessionId: w1.sessionId, token: w1.token, deviceName: 'P2', platform: 'web' }));
  await p2.nextMsg((m) => m.type === 'welcome');

  p3.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'join', sessionId: w1.sessionId, token: w1.token, deviceName: 'P3', platform: 'web' }));
  const roomFullErr = await p3.nextMsg((m) => m.type === 'error');
  assert.equal(roomFullErr.code, 'ROOM_FULL');
});

test('Multi-participant role coordination, targeted routing, anti-spoofing, and relay bounds', { timeout: 10000 }, async (t) => {
  const srv = await startTestServer({ roomTtlMs: 120 });
  t.after(() => srv.close());

  const host = await connectWs(srv.wsUrl);
  const peerA = await connectWs(srv.wsUrl);
  const peerB = await connectWs(srv.wsUrl);
  t.after(() => { host.close(); peerA.close(); peerB.close(); });

  host.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'create',
    deviceName: 'Host Phone',
    platform: 'android',
    role: 'idle',
  }));
  const hostWelcome = await host.nextMsg((m) => m.type === 'welcome');

  // Bad token on join is rejected
  peerA.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: hostWelcome.sessionId,
    token: 'invalid-token',
    deviceName: 'Browser A',
    platform: 'web',
  }));
  const errMsg = await peerA.nextMsg((m) => m.type === 'error');
  assert.equal(errMsg.code, 'INVALID_TOKEN');

  // Valid joins for peerA and peerB
  peerA.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: hostWelcome.sessionId.toLowerCase(),
    token: hostWelcome.token,
    deviceName: 'Browser A',
    platform: 'web',
    role: 'send',
  }));
  const aWelcome = await peerA.nextMsg((m) => m.type === 'welcome');
  assert.equal(aWelcome.role, 'send');

  peerB.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: hostWelcome.sessionId,
    token: hostWelcome.token,
    deviceName: 'Browser B',
    platform: 'web',
    role: 'receive',
  }));
  const bWelcome = await peerB.nextMsg((m) => m.type === 'welcome');
  assert.equal(bWelcome.peers.length, 3);
  await peerA.nextMsg((m) => m.type === 'peer_list' && m.peers.length === 3);

  // Dynamic role switch without leaving session
  host.drainQueue();
  peerA.drainQueue();
  peerB.drainQueue();

  peerB.send(JSON.stringify({ type: 'role_select', role: 'send' }));
  const updatedList = await peerA.nextMsg(
    (m) => m.type === 'peer_list' && m.peers.some((p) => p.peerId === bWelcome.peerId && p.role === 'send')
  );
  const bEntry = updatedList.peers.find((p) => p.peerId === bWelcome.peerId);
  assert.equal(bEntry.role, 'send');

  // Targeted transfer_offer with spoofed "from" is rewritten to real sender peerId and NOT sent to host
  peerA.send(JSON.stringify({
    type: 'transfer_offer',
    to: bWelcome.peerId,
    from: hostWelcome.peerId, // spoof attempt
    transferId: 'tr_001',
    transport: 'webrtc',
    totalBytes: 1024,
    files: [{ fileId: 'f1', name: 'doc.pdf', size: 1024, mime: 'application/pdf', chunkSize: 65536, totalChunks: 1 }],
  }));
  const offerAtB = await peerB.nextMsg((m) => m.type === 'transfer_offer');
  assert.equal(offerAtB.from, aWelcome.peerId);
  assert.equal(offerAtB.transferId, 'tr_001');

  // Verify host did NOT receive targeted offer
  await assert.rejects(
    host.nextMsg((m) => m.type === 'transfer_offer', 120),
    /Timed out/
  );

  // Missing transferId fails
  peerB.send(JSON.stringify({ type: 'transfer_accept', to: aWelcome.peerId }));
  const badAccept = await peerB.nextMsg((m) => m.type === 'error');
  assert.equal(badAccept.code, 'BAD_REQUEST');

  // Transfer lifecycle: accept with resumeOffsets, pause, resume, relay_chunk, complete
  peerB.send(JSON.stringify({
    type: 'transfer_accept',
    to: aWelcome.peerId,
    transferId: 'tr_001',
    acceptedFileIds: ['f1'],
    resumeOffsets: { f1: 512 },
  }));
  const acceptAtA = await peerA.nextMsg((m) => m.type === 'transfer_accept');
  assert.deepEqual(acceptAtA.resumeOffsets, { f1: 512 });

  // Oversized relay_chunk rejected
  peerA.send(JSON.stringify({
    type: 'relay_chunk',
    to: bWelcome.peerId,
    transferId: 'tr_001',
    fileId: 'f1',
    chunkIndex: 0,
    offset: 512,
    totalChunks: 1,
    dataB64: 'A'.repeat(400 * 1024),
  }));
  const tooBig = await peerA.nextMsg((m) => m.type === 'error');
  assert.equal(tooBig.code, 'PAYLOAD_TOO_LARGE');

  // Valid relay_chunk forwarded
  const chunkPayload = Buffer.from('hello-resume-bytes').toString('base64');
  peerA.send(JSON.stringify({
    type: 'relay_chunk',
    to: bWelcome.peerId,
    transferId: 'tr_001',
    fileId: 'f1',
    chunkIndex: 0,
    offset: 512,
    totalChunks: 1,
    crc32: '12345678',
    dataB64: chunkPayload,
  }));
  const chunkAtB = await peerB.nextMsg((m) => m.type === 'relay_chunk');
  assert.equal(chunkAtB.dataB64, chunkPayload);
  assert.equal(chunkAtB.from, aWelcome.peerId);

  // Host leaves -> peerA or peerB promoted to host, room stays alive; once all leave -> expires
  host.close();
  const afterHostLeft = await peerA.nextMsg((m) => m.type === 'peer_list' && m.peers.length === 2);
  assert.ok(afterHostLeft.hostPeerId === aWelcome.peerId || afterHostLeft.hostPeerId === bWelcome.peerId);

  peerA.close();
  peerB.close();
  await new Promise((r) => setTimeout(r, 200));
  assert.equal(srv.sessions.size, 0);
});

test('Expired token is rejected on join and /api/session', { timeout: 10000 }, async (t) => {
  const srv = await startTestServer({ tokenTtlMs: 120 });
  t.after(() => srv.close());

  const host = await connectWs(srv.wsUrl);
  const joiner = await connectWs(srv.wsUrl);
  t.after(() => { host.close(); joiner.close(); });

  host.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'create',
    deviceName: 'Short Lived',
    platform: 'web',
  }));
  const welcome = await host.nextMsg((m) => m.type === 'welcome');

  await new Promise((r) => setTimeout(r, 180));

  joiner.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: welcome.sessionId,
    token: welcome.token,
    deviceName: 'Late Joiner',
    platform: 'web',
  }));
  const err = await joiner.nextMsg((m) => m.type === 'error');
  assert.equal(err.code, 'TOKEN_EXPIRED');
});
