const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const { WebSocket } = require('ws');
const { createHotDropServer } = require('../signaling/server');

function startServer() {
  const srv = createHotDropServer({ mode: 'internet' });
  return new Promise((resolve) => {
    srv.httpServer.listen(0, '127.0.0.1', () => {
      const { port } = srv.httpServer.address();
      resolve({ ...srv, wsUrl: `ws://127.0.0.1:${port}` });
    });
  });
}

function connectClient(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    let settled = false;
    const timer = setTimeout(() => {
      if (!settled) {
        settled = true;
        try { ws.terminate(); } catch (_) {}
        reject(new Error('Timed out connecting WS client'));
      }
    }, 3000);
    if (typeof timer.unref === 'function') timer.unref();

    ws.once('open', () => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        resolve(ws);
      }
    });
    ws.once('error', (err) => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        reject(err);
      }
    });
  });
}

function waitMsg(ws, pred, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new Error('Timed out waiting for benchmark WS message'));
    }, timeoutMs);
    if (typeof timer.unref === 'function') timer.unref();

    const cleanup = () => {
      clearTimeout(timer);
      ws.off('message', onMsg);
      ws.off('close', onClose);
      ws.off('error', onErr);
    };
    const onMsg = (raw, isBinary) => {
      if (isBinary) return;
      const m = JSON.parse(raw.toString('utf8'));
      if (pred(m)) {
        cleanup();
        resolve(m);
      }
    };
    const onClose = () => {
      cleanup();
      reject(new Error('WS closed before expected message'));
    };
    const onErr = (err) => {
      cleanup();
      reject(err);
    };
    ws.on('message', onMsg);
    ws.on('close', onClose);
    ws.on('error', onErr);
  });
}

function encodeHd2BinaryRelay(header, payloadBuf) {
  const hBuf = Buffer.from(JSON.stringify(header), 'utf8');
  const out = Buffer.allocUnsafe(6 + hBuf.length + payloadBuf.length);
  out.write('HD2\0', 0, 'ascii');
  out.writeUInt16BE(hBuf.length, 4);
  hBuf.copy(out, 6);
  payloadBuf.copy(out, 6 + hBuf.length);
  return out;
}

test('32 MiB binary HD2\\0 WS relay throughput and bounded memory test', { timeout: 25000 }, async (t) => {
  const srv = await startServer();
  t.after(() => srv.close());

  const sender = await connectClient(srv.wsUrl);
  const receiver = await connectClient(srv.wsUrl);
  t.after(() => { sender.terminate(); receiver.terminate(); });

  const wAPromise = waitMsg(sender, (m) => m.type === 'welcome');
  sender.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'create', deviceName: 'BinA', platform: 'web', role: 'send' }));
  const wA = await wAPromise;

  const wBPromise = waitMsg(receiver, (m) => m.type === 'welcome');
  receiver.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: wA.sessionId,
    token: wA.token,
    deviceName: 'BinB',
    platform: 'web',
    role: 'receive',
  }));
  const wB = await wBPromise;

  const CHUNK_SIZE = 256 * 1024;
  const TOTAL_CHUNKS = 128; // 32 MiB
  const TOTAL_BYTES = CHUNK_SIZE * TOTAL_CHUNKS;
  const MAX_INFLIGHT_CHUNKS = 8; // <= 2 MiB in flight (< 4 MiB server limit)
  const ACK_EVERY_CHUNKS = 4;
  const expectedHash = crypto.createHash('sha256');
  const recvHash = crypto.createHash('sha256');

  let receivedBytes = 0;
  let receivedChunks = 0;
  let ackedChunks = 0;
  let ackWaiter = null;
  const startHeap = process.memoryUsage().heapUsed;
  const t0 = performance.now();

  const donePromise = new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new Error(`Timed out after receiving ${receivedChunks}/${TOTAL_CHUNKS} binary chunks`));
    }, 20000);
    if (typeof timer.unref === 'function') timer.unref();

    const fail = (err) => {
      cleanup();
      if (ackWaiter) {
        const rej = ackWaiter.reject;
        ackWaiter = null;
        rej(err);
      }
      reject(err);
    };

    const cleanup = () => {
      clearTimeout(timer);
      receiver.off('message', onReceiverMsg);
      receiver.off('close', onReceiverClose);
      receiver.off('error', fail);
      sender.off('message', onSenderMsg);
      sender.off('close', onSenderClose);
      sender.off('error', fail);
    };

    const onReceiverMsg = (raw, isBinary) => {
      if (isBinary) {
        const buf = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
        const hLen = buf.readUInt16BE(4);
        const header = JSON.parse(buf.toString('utf8', 6, 6 + hLen));
        if (header.transferId !== 'tr_bin_bench') return;
        const payload = buf.subarray(6 + hLen);
        recvHash.update(payload);
        receivedBytes += payload.length;
        receivedChunks += 1;
        if (receivedChunks % ACK_EVERY_CHUNKS === 0 || receivedChunks === TOTAL_CHUNKS) {
          receiver.send(JSON.stringify({
            type: 'relay_ack',
            to: wA.peerId,
            transferId: 'tr_bin_bench',
            fileId: 'f_bin_bench',
            ackedChunks: receivedChunks,
            ackedOffset: receivedBytes,
          }));
        }
        if (receivedChunks === TOTAL_CHUNKS) {
          cleanup();
          resolve();
        }
        return;
      }
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'error') {
        fail(new Error(`Receiver error (${msg.code}): ${msg.message}`));
      }
    };

    const onSenderMsg = (raw, isBinary) => {
      if (isBinary) return;
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'relay_ack' && msg.transferId === 'tr_bin_bench') {
        ackedChunks = Math.max(ackedChunks, Number(msg.ackedChunks) || 0);
        if (ackWaiter && ackWaiter.target <= ackedChunks) {
          const res = ackWaiter.resolve;
          ackWaiter = null;
          res();
        }
      } else if (msg.type === 'error') {
        fail(new Error(`Sender error (${msg.code}): ${msg.message}`));
      }
    };

    const onReceiverClose = () => {
      if (receivedChunks < TOTAL_CHUNKS) fail(new Error('Receiver WS closed during binary benchmark'));
    };
    const onSenderClose = () => {
      if (receivedChunks < TOTAL_CHUNKS) fail(new Error('Sender WS closed during binary benchmark'));
    };

    receiver.on('message', onReceiverMsg);
    receiver.on('close', onReceiverClose);
    receiver.on('error', fail);
    sender.on('message', onSenderMsg);
    sender.on('close', onSenderClose);
    sender.on('error', fail);
  });
  donePromise.catch(() => {});

  // Reuse single random seed pattern per chunk with varying header offset so crypto RNG doesn't cap benchmark
  const baseChunk = crypto.randomBytes(CHUNK_SIZE);
  for (let i = 0; i < TOTAL_CHUNKS; i++) {
    while (i - ackedChunks >= MAX_INFLIGHT_CHUNKS) {
      await new Promise((resolve, reject) => {
        ackWaiter = { target: i - MAX_INFLIGHT_CHUNKS + 1, resolve, reject };
      });
    }

    while (sender.bufferedAmount > 1024 * 1024) {
      if (sender.readyState !== WebSocket.OPEN) {
        throw new Error('Sender WS closed during binary benchmark backpressure');
      }
      await new Promise((r) => setTimeout(r, 5));
    }

    baseChunk[0] = i & 0xff;
    expectedHash.update(baseChunk);

    const frame = encodeHd2BinaryRelay({
      type: 'relay_chunk',
      to: wB.peerId,
      from: wA.peerId,
      transferId: 'tr_bin_bench',
      fileId: 'f_bin_bench',
      chunkIndex: i,
      offset: i * CHUNK_SIZE,
      totalChunks: TOTAL_CHUNKS,
    }, baseChunk);
    sender.send(frame, { binary: true });
  }

  await donePromise;
  const elapsedMs = performance.now() - t0;
  const endHeap = process.memoryUsage().heapUsed;
  const heapDeltaMb = (endHeap - startHeap) / (1024 * 1024);
  const throughputMbps = (TOTAL_BYTES / (1024 * 1024)) / (elapsedMs / 1000);

  assert.equal(receivedBytes, TOTAL_BYTES);
  assert.equal(recvHash.digest('hex'), expectedHash.digest('hex'));
  assert.ok(throughputMbps > 10, `Expected >10 MB/s binary WS relay throughput, got ${throughputMbps.toFixed(2)} MB/s`);
  assert.ok(heapDeltaMb < 64, `Heap grew too much: ${heapDeltaMb.toFixed(2)} MiB`);

  t.diagnostic(`32 MiB binary HD2\\0 WS relay: ${throughputMbps.toFixed(2)} MB/s in ${elapsedMs.toFixed(1)} ms (heap delta ${heapDeltaMb.toFixed(2)} MiB)`);
});

test('8 MiB JSON relay_chunk compatibility throughput and bounded memory test', { timeout: 20000 }, async (t) => {
  const srv = await startServer();
  t.after(() => srv.close());

  const sender = await connectClient(srv.wsUrl);
  const receiver = await connectClient(srv.wsUrl);
  t.after(() => { sender.terminate(); receiver.terminate(); });

  const wAPromise = waitMsg(sender, (m) => m.type === 'welcome');
  sender.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'create', deviceName: 'BenchA', platform: 'web', role: 'send' }));
  const wA = await wAPromise;

  const wBPromise = waitMsg(receiver, (m) => m.type === 'welcome');
  receiver.send(JSON.stringify({
    type: 'hello',
    protocolVersion: 2,
    action: 'join',
    sessionId: wA.sessionId,
    token: wA.token,
    deviceName: 'BenchB',
    platform: 'web',
    role: 'receive',
  }));
  const wB = await wBPromise;

  const CHUNK_SIZE = 64 * 1024;
  const TOTAL_CHUNKS = 128; // 8 MiB
  const TOTAL_BYTES = CHUNK_SIZE * TOTAL_CHUNKS;
  const MAX_INFLIGHT_CHUNKS = 24;
  const ACK_EVERY_CHUNKS = 8;
  const expectedHash = crypto.createHash('sha256');
  const recvHash = crypto.createHash('sha256');

  let receivedBytes = 0;
  let receivedChunks = 0;
  let ackedChunks = 0;
  let ackWaiter = null;
  const startHeap = process.memoryUsage().heapUsed;
  const t0 = performance.now();

  const donePromise = new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new Error(`Timed out after receiving ${receivedChunks}/${TOTAL_CHUNKS} chunks`));
    }, 15000);
    if (typeof timer.unref === 'function') timer.unref();

    const fail = (err) => {
      cleanup();
      if (ackWaiter) {
        const rej = ackWaiter.reject;
        ackWaiter = null;
        rej(err);
      }
      reject(err);
    };

    const cleanup = () => {
      clearTimeout(timer);
      receiver.off('message', onReceiverMsg);
      receiver.off('close', onReceiverClose);
      receiver.off('error', fail);
      sender.off('message', onSenderMsg);
      sender.off('close', onSenderClose);
      sender.off('error', fail);
    };

    const onReceiverMsg = (raw) => {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'relay_chunk' && msg.transferId === 'tr_bench') {
        const buf = Buffer.from(msg.dataB64, 'base64');
        recvHash.update(buf);
        receivedBytes += buf.length;
        receivedChunks += 1;
        if (receivedChunks % ACK_EVERY_CHUNKS === 0 || receivedChunks === TOTAL_CHUNKS) {
          receiver.send(JSON.stringify({
            type: 'relay_ack',
            to: wA.peerId,
            transferId: 'tr_bench',
            fileId: 'f_bench',
            ackedChunks: receivedChunks,
            ackedOffset: receivedBytes,
          }));
        }
        if (receivedChunks === TOTAL_CHUNKS) {
          cleanup();
          resolve();
        }
      } else if (msg.type === 'error') {
        fail(new Error(`Receiver error (${msg.code}): ${msg.message}`));
      }
    };

    const onSenderMsg = (raw) => {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'relay_ack' && msg.transferId === 'tr_bench') {
        ackedChunks = Math.max(ackedChunks, Number(msg.ackedChunks) || 0);
        if (ackWaiter && ackWaiter.target <= ackedChunks) {
          const res = ackWaiter.resolve;
          ackWaiter = null;
          res();
        }
      } else if (msg.type === 'error') {
        fail(new Error(`Sender error (${msg.code}): ${msg.message}`));
      }
    };

    const onReceiverClose = () => {
      if (receivedChunks < TOTAL_CHUNKS) fail(new Error('Receiver WS closed during benchmark'));
    };
    const onSenderClose = () => {
      if (receivedChunks < TOTAL_CHUNKS) fail(new Error('Sender WS closed during benchmark'));
    };

    receiver.on('message', onReceiverMsg);
    receiver.on('close', onReceiverClose);
    receiver.on('error', fail);
    sender.on('message', onSenderMsg);
    sender.on('close', onSenderClose);
    sender.on('error', fail);
  });
  donePromise.catch(() => {});

  const baseChunk = crypto.randomBytes(CHUNK_SIZE);
  for (let i = 0; i < TOTAL_CHUNKS; i++) {
    while (i - ackedChunks >= MAX_INFLIGHT_CHUNKS) {
      await new Promise((resolve, reject) => {
        ackWaiter = { target: i - MAX_INFLIGHT_CHUNKS + 1, resolve, reject };
      });
    }

    while (sender.bufferedAmount > 1024 * 1024) {
      if (sender.readyState !== WebSocket.OPEN) {
        throw new Error('Sender WS closed during benchmark backpressure');
      }
      await new Promise((r) => setTimeout(r, 5));
    }

    baseChunk[0] = i & 0xff;
    expectedHash.update(baseChunk);

    sender.send(JSON.stringify({
      type: 'relay_chunk',
      to: wB.peerId,
      transferId: 'tr_bench',
      fileId: 'f_bench',
      chunkIndex: i,
      offset: i * CHUNK_SIZE,
      totalChunks: TOTAL_CHUNKS,
      dataB64: baseChunk.toString('base64'),
    }));
  }

  await donePromise;
  const elapsedMs = performance.now() - t0;
  const endHeap = process.memoryUsage().heapUsed;
  const heapDeltaMb = (endHeap - startHeap) / (1024 * 1024);
  const throughputMbps = (TOTAL_BYTES / (1024 * 1024)) / (elapsedMs / 1000);

  assert.equal(receivedBytes, TOTAL_BYTES);
  assert.equal(recvHash.digest('hex'), expectedHash.digest('hex'));
  assert.ok(throughputMbps > 1, `Expected >1 MB/s throughput, got ${throughputMbps.toFixed(2)} MB/s`);
  assert.ok(heapDeltaMb < 64, `Heap grew too much: ${heapDeltaMb.toFixed(2)} MiB`);

  t.diagnostic(`8 MiB JSON WS relay: ${throughputMbps.toFixed(2)} MB/s in ${elapsedMs.toFixed(1)} ms (heap delta ${heapDeltaMb.toFixed(2)} MiB)`);
});
