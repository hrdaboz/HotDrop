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

test('8 MiB chunked relay throughput and bounded memory test', { timeout: 20000 }, async (t) => {
  const srv = await startServer();
  t.after(() => srv.close());

  const sender = await connectClient(srv.wsUrl);
  const receiver = await connectClient(srv.wsUrl);
  t.after(() => { sender.terminate(); receiver.terminate(); });

  const waitMsg = (ws, pred, timeoutMs = 5000) => new Promise((resolve, reject) => {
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
    const onMsg = (raw) => {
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
  const MAX_INFLIGHT_CHUNKS = 24; // ~1.5 MiB raw (< 4 MiB server MAX_PEER_BUFFERED_BYTES)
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

    const chunk = crypto.randomBytes(CHUNK_SIZE);
    expectedHash.update(chunk);

    sender.send(JSON.stringify({
      type: 'relay_chunk',
      to: wB.peerId,
      transferId: 'tr_bench',
      fileId: 'f_bench',
      chunkIndex: i,
      offset: i * CHUNK_SIZE,
      totalChunks: TOTAL_CHUNKS,
      dataB64: chunk.toString('base64'),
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

  t.diagnostic(`8 MiB WS relay: ${throughputMbps.toFixed(2)} MB/s in ${elapsedMs.toFixed(1)} ms (heap delta ${heapDeltaMb.toFixed(2)} MiB)`);
});
