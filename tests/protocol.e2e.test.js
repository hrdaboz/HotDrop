const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { WebSocket } = require('ws');
const { createHotDropServer } = require('../signaling/server');

// Pure-JS IEEE 802.3 CRC32 (matches browser & Android protocol)
const CRC_TABLE = (() => {
  const tbl = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    tbl[i] = c >>> 0;
  }
  return tbl;
})();

function crc32Hex(buf) {
  let crc = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    crc = CRC_TABLE[(crc ^ buf[i]) & 0xff] ^ (crc >>> 8);
  }
  return ((crc ^ 0xffffffff) >>> 0).toString(16).padStart(8, '0');
}

function sha256Hex(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

function startServer(opts = {}) {
  const srv = createHotDropServer(opts);
  return new Promise((resolve) => {
    srv.httpServer.listen(0, '127.0.0.1', () => {
      const { port } = srv.httpServer.address();
      resolve({
        ...srv,
        baseUrl: `http://127.0.0.1:${port}`,
        wsUrl: `ws://127.0.0.1:${port}`,
      });
    });
  });
}

function connectClient(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    const queue = [];
    const waiters = [];
    let settled = false;

    const connectTimer = setTimeout(() => {
      if (!settled) {
        settled = true;
        try { ws.terminate(); } catch (_) {}
        reject(new Error('Timed out connecting WS client'));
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

    ws.on('message', (raw, isBinary) => {
      let msg;
      if (isBinary) {
        const buf = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
        if (buf.length >= 6 && buf.subarray(0, 4).toString('ascii') === 'HD2\0') {
          const headerLen = buf.readUInt16BE(4);
          const header = JSON.parse(buf.toString('utf8', 6, 6 + headerLen));
          msg = { ...header, _binary: true, payload: buf.subarray(6 + headerLen) };
        } else {
          msg = { type: '__raw_binary', payload: buf };
        }
      } else {
        msg = JSON.parse(raw.toString('utf8'));
      }
      const idx = waiters.findIndex((w) => w.pred(msg));
      if (idx !== -1) {
        const [w] = waiters.splice(idx, 1);
        clearTimeout(w.timer);
        w.resolve(msg);
        return;
      }
      queue.push(msg);
    });

    ws.nextMsg = (pred = () => true, timeoutMs = 3000) => {
      const qIdx = queue.findIndex(pred);
      if (qIdx !== -1) return Promise.resolve(queue.splice(qIdx, 1)[0]);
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

    ws.once('open', () => {
      if (!settled) {
        settled = true;
        clearTimeout(connectTimer);
        resolve(ws);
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

async function createAndJoinThreePeers(wsUrl) {
  const peerA = await connectClient(wsUrl);
  const peerB = await connectClient(wsUrl);
  const peerC = await connectClient(wsUrl);

  peerA.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'create',
    deviceName: 'Sender A',
    platform: 'web',
    role: 'idle',
    connectionMethod: 'internet-p2p',
  }));
  const wA = await peerA.nextMsg((m) => m.type === 'welcome');

  peerB.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: wA.sessionId,
    token: wA.token,
    deviceName: 'Sender B',
    platform: 'android',
    role: 'idle',
    connectionMethod: 'wifi-lan',
  }));
  const wB = await peerB.nextMsg((m) => m.type === 'welcome');

  peerC.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: wA.sessionId,
    token: wA.token,
    deviceName: 'Receiver C',
    platform: 'web',
    role: 'receive',
    connectionMethod: 'internet-relay',
  }));
  const wC = await peerC.nextMsg((m) => m.type === 'welcome');

  return {
    sessionId: wA.sessionId,
    token: wA.token,
    peerA, wA,
    peerB, wB,
    peerC, wC,
  };
}

test('3-peer concurrent (peerId, transferId) isolation & dynamic role/name switching', { timeout: 15000 }, async (t) => {
  const srv = await startServer({ mode: 'internet' });
  t.after(() => srv.close());

  const { peerA, wA, peerB, wB, peerC, wC } = await createAndJoinThreePeers(srv.wsUrl);
  t.after(() => { peerA.close(); peerB.close(); peerC.close(); });

  // Dynamic role_select + in-session deviceName & connectionMethod update
  peerA.send(JSON.stringify({
    type: 'role_select',
    role: 'send',
    deviceName: 'Sender A Renamed',
    connectionMethod: 'internet-relay',
  }));
  const listAfterRename = await peerC.nextMsg(
    (m) => m.type === 'peer_list' && m.peers.some((p) => p.peerId === wA.peerId && p.deviceName === 'Sender A Renamed')
  );
  const aMeta = listAfterRename.peers.find((p) => p.peerId === wA.peerId);
  assert.equal(aMeta.role, 'send');
  assert.equal(aMeta.connectionMethod, 'internet-relay');
  assert.equal(aMeta.peerId, wA.peerId); // peerId unchanged

  // Concurrent transfers from A -> C and B -> C with identical fileId 'f1' but distinct (peerId, transferId)
  const payloadA = crypto.randomBytes(150 * 1024);
  const payloadB = crypto.randomBytes(140 * 1024);
  const trA = 'tr_from_a';
  const trB = 'tr_from_b';
  const chunkSize = 64 * 1024;

  peerA.send(JSON.stringify({
    type: 'transfer_offer',
    to: wC.peerId,
    transferId: trA,
    transport: 'relay',
    totalBytes: payloadA.length,
    files: [{ fileId: 'f1', name: 'alpha.bin', size: payloadA.length, sha256: sha256Hex(payloadA), chunkSize, totalChunks: 3 }],
  }));
  peerB.send(JSON.stringify({
    type: 'transfer_offer',
    to: wC.peerId,
    transferId: trB,
    transport: 'relay',
    totalBytes: payloadB.length,
    files: [{ fileId: 'f1', name: 'beta.bin', size: payloadB.length, sha256: sha256Hex(payloadB), chunkSize, totalChunks: 3 }],
  }));

  const incomingOffers = new Map();
  for (let i = 0; i < 2; i++) {
    const offer = await peerC.nextMsg((m) => m.type === 'transfer_offer');
    incomingOffers.set(`${offer.from}:${offer.transferId}`, {
      offer,
      chunks: new Map(),
    });
    peerC.send(JSON.stringify({
      type: 'transfer_accept',
      to: offer.from,
      transferId: offer.transferId,
      acceptedFileIds: ['f1'],
      resumeOffsets: { f1: 0 },
    }));
  }

  await peerA.nextMsg((m) => m.type === 'transfer_accept' && m.transferId === trA);
  await peerB.nextMsg((m) => m.type === 'transfer_accept' && m.transferId === trB);

  // Interleave chunks from A and B
  for (let idx = 0; idx < 3; idx++) {
    const start = idx * chunkSize;
    if (start < payloadA.length) {
      const sliceA = payloadA.subarray(start, Math.min(start + chunkSize, payloadA.length));
      peerA.send(JSON.stringify({
        type: 'relay_chunk',
        to: wC.peerId,
        transferId: trA,
        fileId: 'f1',
        chunkIndex: idx,
        offset: start,
        totalChunks: 3,
        crc32: crc32Hex(sliceA),
        dataB64: sliceA.toString('base64'),
      }));
    }
    if (start < payloadB.length) {
      const sliceB = payloadB.subarray(start, Math.min(start + chunkSize, payloadB.length));
      peerB.send(JSON.stringify({
        type: 'relay_chunk',
        to: wC.peerId,
        transferId: trB,
        fileId: 'f1',
        chunkIndex: idx,
        offset: start,
        totalChunks: 3,
        crc32: crc32Hex(sliceB),
        dataB64: sliceB.toString('base64'),
      }));
    }
  }

  // Receive all 6 interleaved chunks and verify each (peerId, transferId) independently
  for (let i = 0; i < 6; i++) {
    const chunk = await peerC.nextMsg((m) => m.type === 'relay_chunk');
    const key = `${chunk.from}:${chunk.transferId}`;
    const state = incomingOffers.get(key);
    assert.ok(state, `Unknown transfer key ${key}`);
    const raw = Buffer.from(chunk.dataB64, 'base64');
    assert.equal(crc32Hex(raw), chunk.crc32);
    state.chunks.set(chunk.offset, raw);
  }

  const reassembledA = Buffer.concat(
    [...incomingOffers.get(`${wA.peerId}:${trA}`).chunks.entries()].sort((a, b) => a[0] - b[0]).map((e) => e[1])
  );
  const reassembledB = Buffer.concat(
    [...incomingOffers.get(`${wB.peerId}:${trB}`).chunks.entries()].sort((a, b) => a[0] - b[0]).map((e) => e[1])
  );
  assert.equal(sha256Hex(reassembledA), sha256Hex(payloadA));
  assert.equal(sha256Hex(reassembledB), sha256Hex(payloadB));
});

test('Transfer lifecycle: accept, reject, cancel, pause/resume offset recovery, and corrupted CRC/SHA detection', { timeout: 15000 }, async (t) => {
  const srv = await startServer();
  t.after(() => srv.close());

  const { peerA, wA, peerB, wB, peerC } = await createAndJoinThreePeers(srv.wsUrl);
  t.after(() => { peerA.close(); peerB.close(); peerC.close(); });

  // 1) Reject flow
  peerA.send(JSON.stringify({
    type: 'transfer_offer',
    to: wB.peerId,
    transferId: 'tr_reject',
    transport: 'relay',
    totalBytes: 1024,
    files: [{ fileId: 'f1', name: 'nope.txt', size: 1024, chunkSize: 1024, totalChunks: 1 }],
  }));
  await peerB.nextMsg((m) => m.type === 'transfer_offer' && m.transferId === 'tr_reject');
  peerB.send(JSON.stringify({
    type: 'transfer_reject',
    to: wA.peerId,
    transferId: 'tr_reject',
    reason: 'user_declined',
  }));
  const rejAtA = await peerA.nextMsg((m) => m.type === 'transfer_reject');
  assert.equal(rejAtA.reason, 'user_declined');

  // 2) Cancel mid-transfer flow
  peerA.send(JSON.stringify({
    type: 'transfer_offer',
    to: wB.peerId,
    transferId: 'tr_cancel',
    transport: 'relay',
    totalBytes: 4096,
    files: [{ fileId: 'f1', name: 'abort.bin', size: 4096, chunkSize: 2048, totalChunks: 2 }],
  }));
  await peerB.nextMsg((m) => m.type === 'transfer_offer' && m.transferId === 'tr_cancel');
  peerB.send(JSON.stringify({
    type: 'transfer_accept',
    to: wA.peerId,
    transferId: 'tr_cancel',
    acceptedFileIds: ['f1'],
    resumeOffsets: { f1: 0 },
  }));
  await peerA.nextMsg((m) => m.type === 'transfer_accept' && m.transferId === 'tr_cancel');
  peerB.send(JSON.stringify({
    type: 'transfer_cancel',
    to: wA.peerId,
    transferId: 'tr_cancel',
    reason: 'cancelled_by_user',
  }));
  const cancelAtA = await peerA.nextMsg((m) => m.type === 'transfer_cancel');
  assert.equal(cancelAtA.transferId, 'tr_cancel');

  // 3) Pause / Resume offset recovery + Corrupted CRC detection
  const chunkSize = 64 * 1024;
  const totalBytes = chunkSize * 6; // 384 KiB
  const fullData = crypto.randomBytes(totalBytes);
  const expectedSha = sha256Hex(fullData);

  peerA.send(JSON.stringify({
    type: 'transfer_offer',
    to: wB.peerId,
    transferId: 'tr_resume',
    transport: 'relay',
    totalBytes,
    files: [{ fileId: 'f1', name: 'video.mp4', size: totalBytes, sha256: expectedSha, chunkSize, totalChunks: 6 }],
  }));
  await peerB.nextMsg((m) => m.type === 'transfer_offer' && m.transferId === 'tr_resume');
  peerB.send(JSON.stringify({
    type: 'transfer_accept',
    to: wA.peerId,
    transferId: 'tr_resume',
    acceptedFileIds: ['f1'],
    resumeOffsets: { f1: 0 },
  }));
  await peerA.nextMsg((m) => m.type === 'transfer_accept' && m.transferId === 'tr_resume');

  // Send first 3 chunks (0..2)
  const receivedMap = new Map();
  for (let idx = 0; idx < 3; idx++) {
    const start = idx * chunkSize;
    const slice = fullData.subarray(start, start + chunkSize);
    peerA.send(JSON.stringify({
      type: 'relay_chunk',
      to: wB.peerId,
      transferId: 'tr_resume',
      fileId: 'f1',
      chunkIndex: idx,
      offset: start,
      totalChunks: 6,
      crc32: crc32Hex(slice),
      dataB64: slice.toString('base64'),
    }));
    const c = await peerB.nextMsg((m) => m.type === 'relay_chunk' && m.chunkIndex === idx);
    const decoded = Buffer.from(c.dataB64, 'base64');
    assert.equal(crc32Hex(decoded), c.crc32);
    receivedMap.set(c.offset, decoded);
  }

  const pausedOffset = 3 * chunkSize;
  peerB.send(JSON.stringify({
    type: 'transfer_pause',
    to: wA.peerId,
    transferId: 'tr_resume',
    fileId: 'f1',
    byteOffset: pausedOffset,
  }));
  const pauseAtA = await peerA.nextMsg((m) => m.type === 'transfer_pause');
  assert.equal(pauseAtA.byteOffset, pausedOffset);

  // Resume from pausedOffset
  peerB.send(JSON.stringify({
    type: 'transfer_resume',
    to: wA.peerId,
    transferId: 'tr_resume',
    fileId: 'f1',
    byteOffset: pausedOffset,
    resumeOffsets: { f1: pausedOffset },
  }));
  const resumeAtA = await peerA.nextMsg((m) => m.type === 'transfer_resume');
  assert.equal(resumeAtA.resumeOffsets.f1, pausedOffset);

  // Send corrupted chunk 3 first (flip byte 0 but keep valid CRC32 of original slice) -> receiver detects CRC mismatch!
  const slice3 = fullData.subarray(3 * chunkSize, 4 * chunkSize);
  const badSlice3 = Buffer.from(slice3);
  badSlice3[0] ^= 0xff;
  peerA.send(JSON.stringify({
    type: 'relay_chunk',
    to: wB.peerId,
    transferId: 'tr_resume',
    fileId: 'f1',
    chunkIndex: 3,
    offset: 3 * chunkSize,
    totalChunks: 6,
    crc32: crc32Hex(slice3), // CRC of uncorrupted bytes
    dataB64: badSlice3.toString('base64'),
  }));
  const badChunk = await peerB.nextMsg((m) => m.type === 'relay_chunk' && m.chunkIndex === 3);
  const badDecoded = Buffer.from(badChunk.dataB64, 'base64');
  assert.notEqual(crc32Hex(badDecoded), badChunk.crc32, 'Corrupted chunk CRC32 must fail verification');

  // Re-send valid chunks 3..5 from resumed offset
  for (let idx = 3; idx < 6; idx++) {
    const start = idx * chunkSize;
    const slice = fullData.subarray(start, start + chunkSize);
    peerA.send(JSON.stringify({
      type: 'relay_chunk',
      to: wB.peerId,
      transferId: 'tr_resume',
      fileId: 'f1',
      chunkIndex: idx,
      offset: start,
      totalChunks: 6,
      crc32: crc32Hex(slice),
      dataB64: slice.toString('base64'),
    }));
    const c = await peerB.nextMsg((m) => m.type === 'relay_chunk' && m.chunkIndex === idx);
    const decoded = Buffer.from(c.dataB64, 'base64');
    assert.equal(crc32Hex(decoded), c.crc32);
    receivedMap.set(c.offset, decoded);
  }

  const finalBuf = Buffer.concat([...receivedMap.entries()].sort((a, b) => a[0] - b[0]).map((e) => e[1]));
  assert.equal(finalBuf.length, totalBytes);
  const verified = sha256Hex(finalBuf) === expectedSha;
  assert.equal(verified, true);

  peerB.send(JSON.stringify({
    type: 'transfer_complete',
    to: wA.peerId,
    transferId: 'tr_resume',
    fileId: 'f1',
    receivedBytes: finalBuf.length,
    sha256: sha256Hex(finalBuf),
    verified,
  }));
  const completeAtA = await peerA.nextMsg((m) => m.type === 'transfer_complete');
  assert.equal(completeAtA.verified, true);
  assert.equal(completeAtA.sha256, expectedSha);
});

test('/api/ice-servers hides TURN secrets unauthenticated, validates tokens, and leaves no disk files', { timeout: 15000 }, async (t) => {
  const prevTurn = {
    TURN_URLS: process.env.TURN_URLS,
    TURN_USERNAME: process.env.TURN_USERNAME,
    TURN_CREDENTIAL: process.env.TURN_CREDENTIAL,
  };
  process.env.TURN_URLS = 'turns:turn.example.net:443';
  process.env.TURN_USERNAME = 'secret-turn-user';
  process.env.TURN_CREDENTIAL = 'secret-turn-pass';
  t.after(() => {
    for (const [k, v] of Object.entries(prevTurn)) {
      if (v === undefined) delete process.env[k];
      else process.env[k] = v;
    }
  });

  const hotdropTmpBefore = fs.readdirSync(os.tmpdir()).filter((n) => n.startsWith('hotdrop')).length;
  const srv = await startServer({ mode: 'internet' });
  t.after(() => srv.close());

  // Unauthenticated request: STUN only, TURN credentials MUST NOT leak
  const unauthRes = await fetch(`${srv.baseUrl}/api/ice-servers`);
  assert.equal(unauthRes.status, 200);
  const unauthJson = await unauthRes.json();
  assert.equal(unauthJson.authenticated, false);
  assert.equal(unauthJson.iceServers.some((s) => String(s.urls).startsWith('turn')), false);

  // Create session
  const host = await connectClient(srv.wsUrl);
  t.after(() => host.close());
  host.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'create', deviceName: 'AuthHost', platform: 'web' }));
  const welcome = await host.nextMsg((m) => m.type === 'welcome');

  // Invalid token rejected
  const badRes = await fetch(`${srv.baseUrl}/api/ice-servers?session=${welcome.sessionId}&token=bad`);
  assert.equal(badRes.status, 401);

  // Valid token receives TURN servers
  const okRes = await fetch(`${srv.baseUrl}/api/ice-servers?session=${welcome.sessionId}&token=${welcome.token}`);
  assert.equal(okRes.status, 200);
  const okJson = await okRes.json();
  assert.equal(okJson.authenticated, true);
  const turnEntry = okJson.iceServers.find((s) => String(s.urls).startsWith('turn'));
  assert.ok(turnEntry);
  assert.equal(turnEntry.username, 'secret-turn-user');

  // Malformed relay_chunk bounds rejected
  host.send(JSON.stringify({
    type: 'relay_chunk',
    to: welcome.peerId, // self-target
    transferId: 'tr1',
    fileId: 'f1',
    chunkIndex: 0,
    offset: 0,
    dataB64: 'AAAA',
  }));
  const selfErr = await host.nextMsg((m) => m.type === 'error');
  assert.equal(selfErr.code, 'BAD_REQUEST');

  // Confirm no temp/relayed files written by signaling server
  const hotdropTmpAfter = fs.readdirSync(os.tmpdir()).filter((n) => n.startsWith('hotdrop')).length;
  assert.equal(hotdropTmpAfter, hotdropTmpBefore);
  assert.equal(fs.existsSync(path.join(__dirname, '..', 'signaling', 'uploads')), false);
});

test('Binary HD2\\0 WS relay: zero-copy fast path, anti-spoof header rewrite, and bounds checks', { timeout: 15000 }, async (t) => {
  const srv = await startServer({ mode: 'internet' });
  t.after(() => srv.close());

  const { peerA, wA, peerB, wB, peerC } = await createAndJoinThreePeers(srv.wsUrl);
  t.after(() => { peerA.terminate(); peerB.terminate(); peerC.terminate(); });

  const encodeHd2 = (header, payload) => {
    const hBuf = Buffer.from(JSON.stringify(header), 'utf8');
    const out = Buffer.allocUnsafe(6 + hBuf.length + payload.length);
    out.write('HD2\0', 0, 'ascii');
    out.writeUInt16BE(hBuf.length, 4);
    hBuf.copy(out, 6);
    payload.copy(out, 6 + hBuf.length);
    return out;
  };

  // 1) Spoofed `from` is rewritten to authentic sender peerId while payload remains intact
  const payload1 = crypto.randomBytes(64 * 1024);
  peerA.send(encodeHd2({
    type: 'relay_chunk',
    to: wB.peerId,
    from: wA.peerId + '_spoof',
    transferId: 'tr_bin_1',
    fileId: 'f_bin',
    chunkIndex: 0,
    offset: 0,
    crc32: crc32Hex(payload1),
  }, payload1), { binary: true });

  const recv1 = await peerB.nextMsg((m) => m._binary && m.transferId === 'tr_bin_1');
  assert.equal(recv1.from, wA.peerId);
  assert.equal(crc32Hex(recv1.payload), crc32Hex(payload1));
  assert.equal(sha256Hex(recv1.payload), sha256Hex(payload1));

  // 2) Authentic `from` uses zero-copy path and delivers exact bytes; peerC is never leaked the frame
  const payload2 = crypto.randomBytes(128 * 1024);
  peerA.send(encodeHd2({
    type: 'relay_chunk',
    to: wB.peerId,
    from: wA.peerId,
    transferId: 'tr_bin_2',
    fileId: 'f_bin',
    chunkIndex: 1,
    offset: 64 * 1024,
    crc32: crc32Hex(payload2),
  }, payload2), { binary: true });

  const recv2 = await peerB.nextMsg((m) => m._binary && m.transferId === 'tr_bin_2');
  assert.equal(recv2.from, wA.peerId);
  assert.equal(sha256Hex(recv2.payload), sha256Hex(payload2));
  await assert.rejects(peerC.nextMsg((m) => m._binary, 100), /Timed out/);

  // 3) Invalid magic and oversized binary payload (>512 KiB) are rejected cleanly
  peerA.send(Buffer.from('BAD\0\x00\x02{}', 'binary'), { binary: true });
  const badMagicErr = await peerA.nextMsg((m) => m.type === 'error');
  assert.equal(badMagicErr.code, 'BAD_REQUEST');

  const hugePayload = Buffer.alloc(600 * 1024);
  peerA.send(encodeHd2({
    type: 'relay_chunk',
    to: wB.peerId,
    from: wA.peerId,
    transferId: 'tr_bin_big',
    fileId: 'f_bin',
    chunkIndex: 0,
    offset: 0,
  }, hugePayload), { binary: true });
  const tooBigErr = await peerA.nextMsg((m) => m.type === 'error');
  assert.equal(tooBigErr.code, 'PAYLOAD_TOO_LARGE');
});
