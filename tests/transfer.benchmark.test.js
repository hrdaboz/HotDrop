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
    ws.once('open', () => resolve(ws));
    ws.once('error', reject);
  });
}

test('8 MiB chunked relay throughput and bounded memory test', async (t) => {
  const srv = await startServer();
  t.after(() => srv.close());

  const sender = await connectClient(srv.wsUrl);
  const receiver = await connectClient(srv.wsUrl);
  t.after(() => { sender.close(); receiver.close(); });

  const waitMsg = (ws, pred) => new Promise((resolve) => {
    const onMsg = (raw) => {
      const m = JSON.parse(raw.toString('utf8'));
      if (pred(m)) {
        ws.off('message', onMsg);
        resolve(m);
      }
    };
    ws.on('message', onMsg);
  });

  sender.send(JSON.stringify({ type: 'hello', protocolVersion: 2, action: 'create', deviceName: 'BenchA', platform: 'web', role: 'send' }));
  const wA = await waitMsg(sender, (m) => m.type === 'welcome');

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
  const wB = await waitMsg(receiver, (m) => m.type === 'welcome');

  const CHUNK_SIZE = 64 * 1024;
  const TOTAL_CHUNKS = 128; // 8 MiB
  const TOTAL_BYTES = CHUNK_SIZE * TOTAL_CHUNKS;
  const expectedHash = crypto.createHash('sha256');
  const recvHash = crypto.createHash('sha256');

  let receivedBytes = 0;
  let receivedChunks = 0;
  const startHeap = process.memoryUsage().heapUsed;
  const t0 = performance.now();

  const donePromise = new Promise((resolve, reject) => {
    receiver.on('message', (raw) => {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'relay_chunk' && msg.transferId === 'tr_bench') {
        const buf = Buffer.from(msg.dataB64, 'base64');
        recvHash.update(buf);
        receivedBytes += buf.length;
        receivedChunks += 1;
        if (receivedChunks === TOTAL_CHUNKS) resolve();
      } else if (msg.type === 'error') {
        reject(new Error(msg.message));
      }
    });
  });

  for (let i = 0; i < TOTAL_CHUNKS; i++) {
    // Deterministic 64 KiB chunk without keeping all 8 MiB chunks simultaneously in an array
    const chunk = crypto.randomBytes(CHUNK_SIZE);
    expectedHash.update(chunk);

    while (sender.bufferedAmount > 1024 * 1024) {
      await new Promise((r) => setTimeout(r, 5));
    }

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
  // Heap delta should stay bounded (well under 64 MiB for an 8 MiB streamed transfer)
  assert.ok(heapDeltaMb < 64, `Heap grew too much: ${heapDeltaMb.toFixed(2)} MiB`);

  t.diagnostic(`8 MiB WS relay: ${throughputMbps.toFixed(2)} MB/s in ${elapsedMs.toFixed(1)} ms (heap delta ${heapDeltaMb.toFixed(2)} MiB)`);
});
