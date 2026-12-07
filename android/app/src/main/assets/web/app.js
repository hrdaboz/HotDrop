/* ═══════════════════════════════════════════════════════════════════════
   HotDrop Web Participant App (hotdrop/2 Protocol)
   - Zero external network dependencies (offline LAN/Hotspot safe)
   - Dynamic role switching: idle (landing) | send | receive
   - (peerId, transferId) isolated multi-participant state
   - LAN HTTP streaming + WebRTC DataChannel + WebSocket relay fallback
   ═══════════════════════════════════════════════════════════════════════ */
(function (global) {
  'use strict';

  const { t, setLanguage, toggleLanguage, getLanguage, applyTranslations } = global.HotDropI18n;
  const { renderSvg } = global.HotDropQR;

  const CHUNK_SIZE = 64 * 1024; // 64 KiB baseline WebRTC
  const WEBRTC_CHUNK_DEFAULT = 256 * 1024; // 256 KiB baseline (clamped to sctp.maxMessageSize)
  const HTTP_MIN_CHUNK = 2 * 1024 * 1024; // 2 MiB start for parallel HTTP LAN
  const HTTP_MAX_CHUNK = 4 * 1024 * 1024; // 4 MiB adaptive ceiling for parallel HTTP LAN
  const HTTP_PARALLEL_WORKERS = 4; // 4 concurrent HTTP chunk uploads
  const SPEED_WINDOW_MS = 1500; // 1.5s sliding-window throughput meter
  const RELAY_BINARY_CHUNK = 256 * 1024; // 256 KiB binary HD2\0 WS relay chunk
  const RELAY_JSON_MAX_CHUNK = 192 * 1024; // 192 KiB legacy JSON relay cap
  const HD2_MAGIC = [0x48, 0x44, 0x32, 0x00]; // "HD2\0"
  const ORBITAL_CIRCUMFERENCE = 301.59; // 2 * PI * 48
  const DOM_THROTTLE_MS = 120;
  const OPFS_SUPPORTED = Boolean(
    global.isSecureContext &&
    global.navigator &&
    global.navigator.storage &&
    typeof global.navigator.storage.getDirectory === 'function'
  );

  // ── Slice-by-8 Pure-JS IEEE 802.3 CRC32 (works on non-HTTPS HTTP LAN) ──
  const CRC_TABLES = (() => {
    const t0 = new Uint32Array(256);
    for (let i = 0; i < 256; i++) {
      let c = i;
      for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
      t0[i] = c >>> 0;
    }
    const tables = [t0];
    for (let t = 1; t < 8; t++) {
      const prev = tables[t - 1];
      const cur = new Uint32Array(256);
      for (let i = 0; i < 256; i++) {
        cur[i] = (prev[i] >>> 8) ^ t0[prev[i] & 0xff];
      }
      tables.push(cur);
    }
    return tables;
  })();

  function crc32Hex(u8) {
    let crc = 0xffffffff;
    let i = 0;
    const len = u8.length;
    const [t0, t1, t2, t3, t4, t5, t6, t7] = CRC_TABLES;
    while (i + 8 <= len) {
      const lo = (u8[i] | (u8[i + 1] << 8) | (u8[i + 2] << 16) | (u8[i + 3] << 24)) ^ crc;
      const hi = u8[i + 4] | (u8[i + 5] << 8) | (u8[i + 6] << 16) | (u8[i + 7] << 24);
      crc = (
        t7[lo & 0xff] ^
        t6[(lo >>> 8) & 0xff] ^
        t5[(lo >>> 16) & 0xff] ^
        t4[(lo >>> 24) & 0xff] ^
        t3[hi & 0xff] ^
        t2[(hi >>> 8) & 0xff] ^
        t1[(hi >>> 16) & 0xff] ^
        t0[(hi >>> 24) & 0xff]
      ) >>> 0;
      i += 8;
    }
    while (i < len) {
      crc = t0[(crc ^ u8[i++]) & 0xff] ^ (crc >>> 8);
    }
    return ((crc ^ 0xffffffff) >>> 0).toString(16).padStart(8, '0');
  }

  function randomHex(byteLen) {
    if (global.crypto && global.crypto.getRandomValues) {
      const buf = new Uint8Array(byteLen);
      global.crypto.getRandomValues(buf);
      return Array.from(buf, b => b.toString(16).padStart(2, '0')).join('');
    }
    let s = '';
    for (let i = 0; i < byteLen; i++) s += Math.floor(Math.random() * 256).toString(16).padStart(2, '0');
    return s;
  }

  function defaultDeviceName() {
    try {
      const saved = global.localStorage && global.localStorage.getItem('hotdrop_device_name');
      if (saved && saved.trim()) return saved.trim().slice(0, 32);
    } catch (_) {}
    const ua = navigator.userAgent || '';
    if (/Android/i.test(ua)) return 'Android Browser';
    if (/iPhone|iPad/i.test(ua)) return 'Safari Device';
    if (/Mac/i.test(ua)) return 'Mac Browser';
    if (/Windows/i.test(ua)) return 'Windows Browser';
    if (/Linux/i.test(ua)) return 'Linux Browser';
    return 'Web Browser';
  }

  function isPrivateHost(h) {
    return h === 'localhost' || h === '127.0.0.1' ||
      /^192\.168\./.test(h) || /^10\./.test(h) || /^172\.(1[6-9]|2\d|3[01])\./.test(h);
  }

  function detectLocalOrigin() {
    const rawServer = new URLSearchParams(location.search).get('server');
    if (rawServer && rawServer.trim()) {
      try {
        const trimmed = rawServer.trim();
        const withScheme = /^(https?|wss?):\/\//i.test(trimmed)
          ? trimmed
          : `${location.protocol === 'https:' ? 'https:' : 'http:'}//${trimmed}`;
        const parsed = new URL(withScheme);
        if (/^(https?|wss?):$/i.test(parsed.protocol) && parsed.host) {
          const secure = parsed.protocol === 'https:' || parsed.protocol === 'wss:';
          const httpProto = secure ? 'https:' : 'http:';
          const wsProto = secure ? 'wss:' : 'ws:';
          const basePath = parsed.pathname.replace(/\/+$/, '');
          const httpBase = `${httpProto}//${parsed.host}${basePath}`;
          return {
            wsUrl: `${wsProto}//${parsed.host}${basePath}`,
            httpBase,
            isLocal: isPrivateHost(parsed.hostname),
            serverParam: httpBase
          };
        }
      } catch (_) {}
    }

    const h = location.hostname;
    const isLocal = isPrivateHost(h);
    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    const port = location.port ? `:${location.port}` : '';
    return { wsUrl: `${proto}://${h}${port}`, httpBase: '', isLocal, serverParam: null };
  }

  const { wsUrl: WS_URL, httpBase: HTTP_BASE, isLocal: IS_LOCAL, serverParam: SERVER_PARAM } = detectLocalOrigin();

  // ── Application State ──
  const state = {
    ws: null,
    wsReconnectTimer: null,
    pingTimer: null,
    intentionalLeave: false,
    sessionId: null,
    token: null,
    expiresAt: null,
    myPeerId: null,
    hostPeerId: null,
    mode: IS_LOCAL ? 'lan' : 'internet',
    connectionMethod: IS_LOCAL ? 'wifi-lan' : 'internet-p2p',
    role: 'idle', // 'idle' | 'send' | 'receive'
    deviceName: defaultDeviceName(),
    peers: new Map(), // peerId -> peer meta
    rtc: new Map(),   // peerId -> { pc, dc, iceQueue }
    iceServers: [{ urls: 'stun:stun.l.google.com:19302' }],
    selectedTarget: 'all', // 'all' or peerId
    // Keyed by `${peerId}:${transferId}` for strict multi-participant isolation
    transfers: new Map(),
    fileObjects: new Map() // `${transferId}:${fileId}` -> File
  };

  // ── DOM References ──
  const $ = id => document.getElementById(id);

  // ── SVG Icon Helpers (zero emojis) ──
  function fileIconSvg(name) {
    const ext = (name.split('.').pop() || '').toLowerCase();
    if (/^(png|jpg|jpeg|gif|webp|svg|bmp|heic)$/.test(ext)) {
      return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><polyline points="21 15 16 10 5 21"/></svg>';
    }
    if (/^(mp4|mov|avi|mkv|webm|m4v)$/.test(ext)) {
      return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="2" y="4" width="20" height="16" rx="2"/><polygon points="10 9 16 12 10 15 10 9"/></svg>';
    }
    if (/^(mp3|wav|flac|m4a|ogg|aac)$/.test(ext)) {
      return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>';
    }
    if (/^(zip|tar|gz|rar|7z)$/.test(ext)) {
      return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 8v13H3V8"/><path d="M1 3h22v5H1z"/><path d="M10 12h4"/></svg>';
    }
    return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>';
  }

  function escHtml(s) {
    return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  }

  function formatSize(bytes) {
    if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1048576) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1073741824) return `${(bytes / 1048576).toFixed(1)} MB`;
    return `${(bytes / 1073741824).toFixed(2)} GB`;
  }

  function formatSpeed(bytesPerSec) {
    if (!Number.isFinite(bytesPerSec) || bytesPerSec <= 0) return '0 KB/s';
    if (bytesPerSec < 1048576) return `${(bytesPerSec / 1024).toFixed(0)} KB/s`;
    return `${(bytesPerSec / 1048576).toFixed(2)} MB/s`;
  }

  function formatEta(seconds) {
    if (!Number.isFinite(seconds) || seconds < 0) return t('etaCalc');
    if (seconds < 60) return `${Math.max(1, Math.ceil(seconds))}s`;
    const m = Math.floor(seconds / 60);
    const s = Math.ceil(seconds % 60);
    return `${m}m ${s}s`;
  }

  function connectionMethodLabel(method, transport) {
    if (transport === 'relay' || method === 'internet-relay') return t('modeRelay');
    if (method === 'hotspot') return t('modeHotspot');
    if (method === 'wifi-lan' || method === 'wifi-direct' || transport === 'http' || state.mode === 'lan') return t('modeLan');
    return t('modeInternet');
  }

  function transportBadgeLabel(tr) {
    if (!tr) return '';
    if (tr.transport === 'http') return t('transportHttp4x');
    if (tr.transport === 'relay') {
      if (tr.relayMode === 'json') return t('transportWsJson');
      if (tr.relayMode === 'binary') return t('transportWsBinary');
      const peer = state.peers.get(tr.peerId);
      const peerCaps = (peer && peer.capabilities) || {};
      return peerCaps.binaryRelay === false ? t('transportWsJson') : t('transportWsBinary');
    }
    return t('transportWebrtcDirect');
  }

  function resetTransferSpeedMeter(tr) {
    if (!tr) return;
    tr.startedAt = 0;
    tr.lastSampleAt = 0;
    tr.lastSampleBytes = tr.transferredBytes || 0;
    tr._flowAnchorAt = 0;
    tr._flowAnchorBytes = tr.transferredBytes || 0;
    tr.speedSamples = [];
    tr.speedBps = 0;
    tr.etaSec = -1;
  }

  function isPreviewableMime(mime, name) {
    const m = (mime || '').toLowerCase();
    if (m.startsWith('image/') || m.startsWith('video/') || m.startsWith('audio/') || m === 'application/pdf' || m.startsWith('text/')) return true;
    const ext = (name || '').split('.').pop().toLowerCase();
    return /^(png|jpg|jpeg|gif|webp|svg|pdf|txt|md|mp4|webm|mp3|wav)$/.test(ext);
  }

  function showToast(msg, type) {
    const el = $('toast');
    el.textContent = msg;
    el.className = 'show' + (type ? ` ${type}` : '');
    clearTimeout(el._to);
    el._to = setTimeout(() => { el.className = ''; }, 3000);
  }

  function setConnBadge(textKey, cls, vars) {
    const badge = $('conn-badge');
    const txt = $('conn-badge-text');
    badge.className = 'conn-badge' + (cls ? ` ${cls}` : '');
    txt.textContent = t(textKey, vars);
    badge._state = { textKey, cls, vars };
  }

  function showScreen(name) {
    document.querySelectorAll('.screen').forEach(s => s.classList.remove('active'));
    const target = $(`screen-${name}`);
    if (target) target.classList.add('active');
  }

  function getShareUrl() {
    const base = `${location.origin}${location.pathname}`;
    if (!state.sessionId) {
      if (SERVER_PARAM) return `${base}?${new URLSearchParams({ server: SERVER_PARAM }).toString()}`;
      return location.origin;
    }
    const params = new URLSearchParams();
    params.set('session', state.sessionId);
    if (state.token) params.set('token', state.token);
    if (SERVER_PARAM) params.set('server', SERVER_PARAM);
    return `${base}?${params.toString()}`;
  }

  function updateSessionChrome() {
    const inSession = Boolean(state.sessionId && state.myPeerId);
    $('btn-show-qr').style.display = inSession ? 'inline-flex' : 'none';
    $('brand-mode-tag').style.display = (state.mode === 'lan') ? 'inline-block' : 'none';
    $('landing-session-id').textContent = state.sessionId || '--------';
    const modeLbl = connectionMethodLabel(state.connectionMethod);
    $('landing-mode-label').textContent = modeLbl;
    if ($('send-conn-pill')) $('send-conn-pill').textContent = modeLbl;
    if ($('receive-conn-pill')) $('receive-conn-pill').textContent = modeLbl;
    if ($('receive-storage-pill')) {
      $('receive-storage-pill').textContent = state.mode === 'lan'
        ? t('storageHttp')
        : (OPFS_SUPPORTED ? t('storageOpfs') : t('storageMem'));
    }
    $('my-device-name').textContent = state.deviceName;
  }

  // ── Peer & Role Rendering ──
  function renderPeers() {
    if (state.selectedTarget !== 'all' && (!state.peers.has(state.selectedTarget) || state.selectedTarget === state.myPeerId)) {
      state.selectedTarget = 'all';
    }
    const listEl = $('landing-peer-list');
    const countEl = $('peer-count-pill');
    const allPeers = Array.from(state.peers.values());
    countEl.textContent = String(allPeers.length);

    const others = allPeers.filter(p => p.peerId !== state.myPeerId);
    if (others.length === 0) {
      listEl.innerHTML = `<div class="empty-state">${escHtml(t('participantsEmpty'))}</div>`;
    } else {
      listEl.innerHTML = '';
      for (const peer of allPeers) {
        const isMe = peer.peerId === state.myPeerId;
        const role = peer.role || 'idle';
        const roleKey = role === 'send' ? 'roleSend' : (role === 'receive' ? 'roleReceive' : 'roleIdle');
        const row = document.createElement('div');
        row.className = 'peer-row';
        row.innerHTML = `
          <div class="peer-row-left">
            <span class="peer-status-dot"></span>
            <span class="peer-name">${escHtml(peer.deviceName || peer.peerId)}${isMe ? ' ' + escHtml(t('youSuffix')) : ''}</span>
          </div>
          <span class="role-tag ${escHtml(role)}">${escHtml(t(roleKey))}</span>
        `;
        listEl.appendChild(row);
      }
    }

    // Update top connection badge
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      if (others.length === 0) setConnBadge('badgeSignaling', 'connected');
      else if (others.length === 1) setConnBadge('badgePeersOne', 'connected');
      else setConnBadge('badgePeersMany', 'connected', { count: others.length });
    }

    renderRecipientChips();
  }

  function renderRecipientChips() {
    const wrap = $('recipient-chips');
    if (!wrap) return;
    const others = Array.from(state.peers.values()).filter(p => p.peerId !== state.myPeerId);
    wrap.innerHTML = '';
    if (others.length === 0) {
      const empty = document.createElement('span');
      empty.style.fontSize = '0.8rem';
      empty.style.color = 'var(--muted)';
      empty.textContent = t('targetNoPeers');
      wrap.appendChild(empty);
      return;
    }

    const allBtn = document.createElement('button');
    allBtn.type = 'button';
    allBtn.className = 'recipient-chip' + (state.selectedTarget === 'all' ? ' selected' : '');
    allBtn.textContent = t('targetAllReceivers', { count: others.length });
    allBtn.onclick = () => { state.selectedTarget = 'all'; renderRecipientChips(); };
    wrap.appendChild(allBtn);

    for (const p of others) {
      const chip = document.createElement('button');
      chip.type = 'button';
      chip.className = 'recipient-chip' + (state.selectedTarget === p.peerId ? ' selected' : '');
      chip.textContent = p.deviceName || p.peerId;
      chip.onclick = () => { state.selectedTarget = p.peerId; renderRecipientChips(); };
      wrap.appendChild(chip);
    }
  }

  function selectRole(role) {
    if (!['idle', 'send', 'receive'].includes(role)) return;
    state.role = role;
    wsSend({ type: 'role_select', role, connectionMethod: state.connectionMethod });

    // Optimistic self update
    const selfPeer = state.peers.get(state.myPeerId);
    if (selfPeer) selfPeer.role = role;
    renderPeers();

    if (role === 'send') showScreen('send');
    else if (role === 'receive') {
      showScreen('receive');
      updateReceiveHero();
    }
    else showScreen('landing');
  }

  // ── WebSocket Control & Session Lifecycle ──
  function parseJoinInput(raw) {
    const val = (raw || '').trim();
    if (!val) return null;
    if (/^https?:\/\//i.test(val) || val.includes('session=') || val.includes('join=')) {
      try {
        const u = new URL(val.startsWith('http') ? val : `https://hotdrop.local/${val.replace(/^\/*/, '')}`);
        const s = u.searchParams.get('session') || u.searchParams.get('join');
        const tok = u.searchParams.get('token') || '';
        if (s) return { sessionId: s.trim().toUpperCase(), token: tok.trim() };
      } catch (_) {}
    }
    return { sessionId: val.toUpperCase(), token: '' };
  }

  function fetchIceServers() {
    const qs = (state.sessionId && state.token)
      ? `?session=${encodeURIComponent(state.sessionId)}&token=${encodeURIComponent(state.token)}`
      : '';
    fetch(`${HTTP_BASE}/api/ice-servers${qs}`)
      .then(r => (r.ok ? r.json() : null))
      .then(data => {
        if (data && Array.isArray(data.iceServers) && data.iceServers.length > 0) {
          state.iceServers = data.iceServers;
        }
      })
      .catch(() => {});
  }

  function fetchSessionMeta() {
    if (!state.sessionId || !state.token) return;
    const qs = `?session=${encodeURIComponent(state.sessionId)}&token=${encodeURIComponent(state.token)}`;
    fetch(`${HTTP_BASE}/api/session${qs}`)
      .then(r => (r.ok ? r.json() : null))
      .then(data => {
        if (!data || !data.connectivity) return;
        const c = data.connectivity;
        if (c.hotspot) state.connectionMethod = 'hotspot';
        else if (c.wifiDirect) state.connectionMethod = 'wifi-direct';
        else if (c.wifi || data.mode === 'lan') state.connectionMethod = 'wifi-lan';
        else state.connectionMethod = 'internet-p2p';
        updateSessionChrome();
      })
      .catch(() => {});
  }

  function connectAndHello(helloAction, sessionId, token) {
    state.intentionalLeave = false;
    clearTimeout(state.wsReconnectTimer);
    if (state.ws) { try { state.ws.close(); } catch (_) {} state.ws = null; }
    setConnBadge('badgeConnecting', 'connecting');

    const ws = new WebSocket(WS_URL);
    ws.binaryType = 'arraybuffer';
    state.ws = ws;

    ws.onopen = () => {
      $('reconnect-banner').classList.remove('visible');
      wsSend({
        type: 'hello',
        protocolVersion: 2,
        action: helloAction,
        sessionId: sessionId || undefined,
        token: token || undefined,
        deviceName: state.deviceName,
        platform: 'web',
        role: state.role || 'idle',
        connectionMethod: state.connectionMethod,
        capabilities: {
          webrtc: typeof RTCPeerConnection !== 'undefined',
          httpTransfer: true,
          relay: true,
          binaryRelay: true,
          maxChunkSize: WEBRTC_CHUNK_DEFAULT
        }
      });
      startPingLoop();
    };

    ws.onmessage = ev => {
      if (ev.data instanceof ArrayBuffer) {
        handleBinaryWsRelayFrame(ev.data);
        return;
      }
      if (typeof Blob !== 'undefined' && ev.data instanceof Blob) {
        ev.data.arrayBuffer().then(buf => handleBinaryWsRelayFrame(buf)).catch(() => {});
        return;
      }
      let msg;
      try { msg = JSON.parse(ev.data); } catch { return; }
      handleServerMessage(msg);
    };

    ws.onerror = () => {
      setConnBadge('badgeError', 'error');
      showToast(t('toastSignalingErr'), 'error');
    };

    ws.onclose = () => {
      stopPingLoop();
      if (state.intentionalLeave) {
        setConnBadge('badgeIdle', '');
        return;
      }
      setConnBadge('badgeError', 'error');
      if (state.sessionId && state.token) {
        $('reconnect-banner').classList.add('visible');
        scheduleReconnect();
      }
    };
  }

  function scheduleReconnect() {
    clearTimeout(state.wsReconnectTimer);
    state.wsReconnectTimer = setTimeout(() => {
      if (!state.intentionalLeave && state.sessionId) {
        connectAndHello('join', state.sessionId, state.token);
      }
    }, 2500);
  }

  function startPingLoop() {
    stopPingLoop();
    state.pingTimer = setInterval(() => {
      wsSend({ type: 'ping', ts: Date.now() });
    }, 25000);
  }

  function stopPingLoop() {
    clearInterval(state.pingTimer);
    state.pingTimer = null;
  }

  function wsSend(payload) {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      state.ws.send(JSON.stringify(payload));
    }
  }

  async function handleServerMessage(msg) {
    switch (msg.type) {
      case 'welcome': {
        state.sessionId = msg.sessionId;
        state.token = msg.token || state.token || '';
        state.expiresAt = msg.expiresAt || null;
        state.myPeerId = msg.peerId;
        state.hostPeerId = msg.hostPeerId || null;
        if (msg.mode === 'lan' || msg.mode === 'internet') {
          state.mode = msg.mode;
          state.connectionMethod = msg.mode === 'lan' ? 'wifi-lan' : 'internet-p2p';
        }
        state.role = msg.role || state.role || 'idle';

        state.peers.clear();
        if (Array.isArray(msg.peers)) {
          for (const p of msg.peers) state.peers.set(p.peerId, p);
        }
        if ($('join-error')) $('join-error').textContent = '';

        // Sync URL cleanly for refresh/share without leaking stale params
        try {
          const share = new URLSearchParams();
          share.set('session', state.sessionId);
          if (state.token) share.set('token', state.token);
          if (SERVER_PARAM) share.set('server', SERVER_PARAM);
          history.replaceState({}, '', `${location.pathname}?${share.toString()}`);
        } catch (_) {}

        fetchIceServers();
        fetchSessionMeta();
        updateSessionChrome();
        renderPeers();
        if (state.role === 'send') showScreen('send');
        else if (state.role === 'receive') {
          showScreen('receive');
          updateReceiveHero();
        }
        else showScreen('landing');
        break;
      }

      case 'peer_list': {
        const prevIds = new Set(state.peers.keys());
        const nextMap = new Map();
        if (Array.isArray(msg.peers)) {
          for (const p of msg.peers) {
            if (p.peerId === state.myPeerId && state.deviceName) {
              p.deviceName = state.deviceName;
            }
            nextMap.set(p.peerId, p);
          }
        }
        // Notify joins / leaves cleanly
        for (const [id, p] of nextMap) {
          if (id !== state.myPeerId && !prevIds.has(id) && prevIds.size > 0) {
            showToast(t('toastPeerJoined', { name: p.deviceName || id }));
          }
        }
        for (const [id, p] of state.peers) {
          if (id !== state.myPeerId && !nextMap.has(id)) {
            showToast(t('toastPeerLeft', { name: p.deviceName || id }));
            cleanupRtcPeer(id);
          }
        }
        state.peers = nextMap;
        if (msg.hostPeerId) state.hostPeerId = msg.hostPeerId;
        renderPeers();
        break;
      }

      case 'session_refresh': {
        if (msg.sessionId) state.sessionId = msg.sessionId;
        if (msg.token) state.token = msg.token;
        if (msg.expiresAt) state.expiresAt = msg.expiresAt;
        updateSessionChrome();
        if ($('qr-modal').classList.contains('visible')) openQrModal();
        break;
      }

      case 'error': {
        const errEl = $('join-error');
        if (errEl) errEl.textContent = msg.message || msg.code || 'Session error';
        setConnBadge('badgeError', 'error');
        showToast(msg.message || msg.code || 'Error', 'error');
        break;
      }

      case 'webrtc_signal': {
        await handleWebRtcSignal(msg);
        break;
      }

      case 'transfer_offer': {
        handleTransferOffer(msg);
        break;
      }

      case 'transfer_accept': {
        handleTransferAccept(msg);
        break;
      }

      case 'transfer_reject': {
        const tr = getTransfer(msg.from, msg.transferId);
        if (tr) {
          tr.status = 'rejected';
          renderTransferCard(tr);
        }
        break;
      }

      case 'transfer_pause': {
        const tr = getTransfer(msg.from, msg.transferId);
        if (tr) {
          tr.paused = true;
          tr.status = 'paused';
          if (tr._httpAbort) { try { tr._httpAbort.abort(); } catch (_) {} tr._httpAbort = null; }
          renderTransferCard(tr);
          if (tr.direction === 'incoming') updateReceiveHero();
        }
        break;
      }

      case 'transfer_resume': {
        const tr = getTransfer(msg.from, msg.transferId);
        if (tr) {
          tr.paused = false;
          tr.status = 'transferring';
          resetTransferSpeedMeter(tr);
          renderTransferCard(tr);
          if (tr.direction === 'incoming') updateReceiveHero();
          if (tr.direction === 'outgoing') {
            const merged = Object.assign(
              Object.fromEntries(tr.sentOffsets ? tr.sentOffsets.entries() : []),
              msg.resumeOffsets || {}
            );
            pumpOutgoingTransfer(tr, merged);
          }
        }
        break;
      }

      case 'transfer_cancel': {
        const tr = getTransfer(msg.from, msg.transferId);
        if (tr) {
          tr.cancelled = true;
          tr.status = 'cancelled';
          if (tr._httpAbort) { try { tr._httpAbort.abort(); } catch (_) {} tr._httpAbort = null; }
          if (tr.opfsWriters) {
            tr.opfsWriters.forEach(entry => {
              if (entry.writable) { try { entry.writable.abort(); } catch (_) {} entry.writable = null; }
            });
          }
          renderTransferCard(tr);
          if (tr.direction === 'incoming') updateReceiveHero();
        }
        break;
      }

      case 'transfer_complete': {
        const tr = getTransfer(msg.from, msg.transferId);
        if (tr) {
          if (tr.completedFiles && msg.fileId) tr.completedFiles.add(msg.fileId);
          const allAcked = !tr.files || tr.files.length === 0 || (tr.completedFiles && tr.files.every(f => tr.completedFiles.has(f.fileId)));
          if (allAcked) {
            tr.status = 'completed';
            tr.progressPct = 100;
            tr.etaSec = 0;
            renderTransferCard(tr);
          }
        }
        break;
      }

      case 'relay_chunk': {
        handleRelayChunk(msg);
        break;
      }

      case 'relay_ack': {
        const tr = getTransfer(msg.from, msg.transferId);
        if (tr && tr.relayAckedOffsets && msg.fileId && typeof msg.ackedOffset === 'number') {
          const prev = tr.relayAckedOffsets.get(msg.fileId) || 0;
          if (msg.ackedOffset > prev) tr.relayAckedOffsets.set(msg.fileId, msg.ackedOffset);
        }
        break;
      }
    }
  }

  // ── WebRTC Peer Connection + HD2 Binary Framing ──
  function cleanupRtcPeer(peerId) {
    const entry = state.rtc.get(peerId);
    if (!entry) return;
    try { if (entry.dc) entry.dc.close(); } catch (_) {}
    try { if (entry.pc) entry.pc.close(); } catch (_) {}
    state.rtc.delete(peerId);
  }

  function getOrCreateRtcPeer(peerId) {
    let entry = state.rtc.get(peerId);
    if (entry && entry.pc && entry.pc.signalingState !== 'closed') return entry;

    const pc = new RTCPeerConnection({ iceServers: state.iceServers });
    entry = { pc, dc: null, iceQueue: [] };
    state.rtc.set(peerId, entry);

    pc.onicecandidate = ev => {
      if (ev.candidate) {
        wsSend({
          type: 'webrtc_signal',
          to: peerId,
          signalType: 'ice',
          candidate: ev.candidate
        });
      }
    };

    pc.ondatachannel = ev => {
      attachDataChannel(entry, ev.channel, peerId);
    };

    return entry;
  }

  function attachDataChannel(entry, dc, peerId) {
    dc.binaryType = 'arraybuffer';
    dc.bufferedAmountLowThreshold = 1048576; // 1 MiB
    entry.dc = dc;
    dc.onmessage = ev => {
      if (ev.data instanceof ArrayBuffer) {
        handleBinaryHd2Frame(peerId, ev.data);
      }
    };
  }

  async function ensureDataChannel(peerId) {
    if (typeof RTCPeerConnection === 'undefined') return null;
    const entry = getOrCreateRtcPeer(peerId);
    if (entry.dc && entry.dc.readyState === 'open') return entry.dc;

    if (!entry.dc) {
      const dc = entry.pc.createDataChannel('hotdrop', { ordered: true });
      attachDataChannel(entry, dc, peerId);
      const offer = await entry.pc.createOffer();
      await entry.pc.setLocalDescription(offer);
      wsSend({ type: 'webrtc_signal', to: peerId, signalType: 'offer', sdp: offer.sdp });
    }

    // Wait briefly up to 3.5s for DataChannel open; caller falls back to relay/HTTP if unavailable
    return new Promise(resolve => {
      if (entry.dc.readyState === 'open') return resolve(entry.dc);
      const timer = setTimeout(() => resolve(entry.dc.readyState === 'open' ? entry.dc : null), 3500);
      entry.dc.addEventListener('open', () => { clearTimeout(timer); resolve(entry.dc); }, { once: true });
    });
  }

  async function handleWebRtcSignal(msg) {
    const peerId = msg.from;
    if (!peerId || typeof RTCPeerConnection === 'undefined') return;
    const entry = getOrCreateRtcPeer(peerId);

    if (msg.signalType === 'offer') {
      await entry.pc.setRemoteDescription({ type: 'offer', sdp: msg.sdp });
      const answer = await entry.pc.createAnswer();
      await entry.pc.setLocalDescription(answer);
      wsSend({ type: 'webrtc_signal', to: peerId, signalType: 'answer', sdp: answer.sdp });
      while (entry.iceQueue.length) {
        try { await entry.pc.addIceCandidate(entry.iceQueue.shift()); } catch (_) {}
      }
    } else if (msg.signalType === 'answer') {
      await entry.pc.setRemoteDescription({ type: 'answer', sdp: msg.sdp });
      while (entry.iceQueue.length) {
        try { await entry.pc.addIceCandidate(entry.iceQueue.shift()); } catch (_) {}
      }
    } else if (msg.signalType === 'ice' && msg.candidate) {
      if (entry.pc.remoteDescription) {
        try { await entry.pc.addIceCandidate(msg.candidate); } catch (_) {}
      } else {
        entry.iceQueue.push(msg.candidate);
      }
    }
  }

  // ── Transfer Management ((peerId, transferId) Isolated) ──
  function transferKey(peerId, transferId) {
    return `${peerId}:${transferId}`;
  }

  function getTransfer(peerId, transferId) {
    return state.transfers.get(transferKey(peerId, transferId)) || null;
  }

  function startSendingFiles(fileList) {
    const files = Array.from(fileList || []);
    if (files.length === 0) return;

    const totalBatchBytes = files.reduce((sum, f) => sum + f.size, 0);
    const countText = files.length === 1 ? t('filesCountOne') : t('filesCountMany', { count: files.length });
    if ($('send-summary-card') && $('send-summary-text')) {
      $('send-summary-text').textContent = t('selectionSummary', { count: countText, size: formatSize(totalBatchBytes) });
      $('send-summary-card').style.display = 'flex';
    }

    const allOthers = Array.from(state.peers.values()).filter(p => p.peerId !== state.myPeerId);
    if (allOthers.length === 0) {
      showToast(t('toastNoReceivers'), 'error');
      return;
    }

    const targets = state.selectedTarget === 'all'
      ? allOthers
      : allOthers.filter(p => p.peerId === state.selectedTarget);

    if (targets.length === 0) {
      showToast(t('toastNoReceivers'), 'error');
      return;
    }

    for (const targetPeer of targets) {
      const transferId = `tr_${randomHex(6)}`;
      const caps = targetPeer.capabilities || {};
      let transport;
      if (targetPeer.platform === 'android' && state.mode === 'lan' && caps.httpTransfer !== false) {
        transport = 'http';
      } else if (caps.webrtc === false) {
        transport = 'relay';
      } else {
        transport = 'webrtc';
      }
      const initialChunk = transport === 'http'
        ? HTTP_MIN_CHUNK
        : (transport === 'relay' ? RELAY_BINARY_CHUNK : WEBRTC_CHUNK_DEFAULT);
      const thumbUrls = new Map();

      const fileEntries = files.map((file, idx) => {
        const fileId = `f_${idx}_${randomHex(3)}`;
        state.fileObjects.set(`${transferId}:${fileId}`, file);
        if (file.type && file.type.startsWith('image/') && idx < 6) {
          try { thumbUrls.set(fileId, URL.createObjectURL(file)); } catch (_) {}
        }
        return {
          fileId,
          name: file.webkitRelativePath || file.name,
          size: file.size,
          mime: file.type || 'application/octet-stream',
          chunkSize: initialChunk,
          totalChunks: Math.max(1, Math.ceil(file.size / initialChunk))
        };
      });

      const tr = {
        key: transferKey(targetPeer.peerId, transferId),
        peerId: targetPeer.peerId,
        peerName: targetPeer.deviceName || targetPeer.peerId,
        transferId,
        direction: 'outgoing',
        transport,
        files: fileEntries,
        totalBytes: totalBatchBytes,
        transferredBytes: 0,
        progressPct: 0,
        status: 'offered',
        paused: false,
        cancelled: false,
        pumping: false,
        startedAt: 0,
        lastSampleAt: 0,
        lastSampleBytes: 0,
        _flowAnchorAt: 0,
        _flowAnchorBytes: 0,
        speedSamples: [],
        speedBps: 0,
        etaSec: -1,
        currentChunkSize: initialChunk,
        thumbUrls,
        sentOffsets: new Map(),
        uploadedRanges: new Map(),
        relayAckedOffsets: new Map(),
        completedFiles: new Set(),
        chunksByFile: new Map()
      };
      state.transfers.set(tr.key, tr);
      renderTransferCard(tr);

      wsSend({
        type: 'transfer_offer',
        to: targetPeer.peerId,
        transferId,
        transport,
        totalBytes: totalBatchBytes,
        files: fileEntries
      });
    }
  }

  function handleTransferOffer(msg) {
    const sender = state.peers.get(msg.from);
    const files = Array.isArray(msg.files) ? msg.files : [];
    const totalBytes = msg.totalBytes || files.reduce((s, f) => s + (f.size || 0), 0);

    const tr = {
      key: transferKey(msg.from, msg.transferId),
      peerId: msg.from,
      peerName: (sender && sender.deviceName) || msg.from,
      transferId: msg.transferId,
      direction: 'incoming',
      transport: msg.transport || 'webrtc',
      files,
      totalBytes,
      transferredBytes: 0,
      progressPct: 0,
      status: 'offered',
      paused: false,
      cancelled: false,
      startedAt: 0,
      lastSampleAt: 0,
      lastSampleBytes: 0,
      _flowAnchorAt: 0,
      _flowAnchorBytes: 0,
      speedSamples: [],
      speedBps: 0,
      etaSec: -1,
      currentChunkSize: files[0]?.chunkSize || CHUNK_SIZE,
      storageMode: (msg.transport === 'http') ? 'http' : (OPFS_SUPPORTED ? 'opfs' : 'memory'),
      opfsWriters: new Map(),
      chunksByFile: new Map(),
      receivedBytesByFile: new Map(),
      downloadUrls: new Map()
    };
    state.transfers.set(tr.key, tr);
    renderTransferCard(tr);

    // Automatically surface Receive screen if user is still idle or on Receive
    if (state.role === 'idle') {
      selectRole('receive');
    } else if (state.role === 'receive') {
      updateReceiveHero();
    }
  }

  function resolveLanDownloadUrl(rawUrl) {
    if (!rawUrl) return rawUrl;
    try {
      const baseOrigin = HTTP_BASE || location.origin;
      const u = new URL(rawUrl, baseOrigin);
      if ((u.hostname === '127.0.0.1' || u.hostname === '0.0.0.0') &&
          location.hostname !== '127.0.0.1' && location.hostname !== 'localhost' && !HTTP_BASE) {
        u.protocol = location.protocol;
        u.host = location.host;
      }
      return u.toString();
    } catch (_) {
      return rawUrl;
    }
  }

  function acceptIncomingTransfer(tr) {
    tr.status = 'transferring';
    resetTransferSpeedMeter(tr);
    renderTransferCard(tr);
    updateReceiveHero();

    const acceptedFileIds = tr.files.map(f => f.fileId);
    const resumeOffsets = {};
    for (const f of tr.files) resumeOffsets[f.fileId] = tr.receivedBytesByFile.get(f.fileId) || 0;

    wsSend({
      type: 'transfer_accept',
      to: tr.peerId,
      transferId: tr.transferId,
      transport: tr.transport,
      acceptedFileIds,
      resumeOffsets
    });

    // In LAN HTTP mode, if sender supplied direct downloadUrl, stream directly via browser download!
    if (tr.transport === 'http') {
      let receivedSum = 0;
      let dlIdx = 0;
      for (const f of tr.files) {
        if (f.downloadUrl) {
          const url = resolveLanDownloadUrl(f.downloadUrl);
          tr.downloadUrls.set(f.fileId, url);
          const delayMs = dlIdx * 250;
          dlIdx++;
          setTimeout(() => {
            if (tr.cancelled) return;
            const a = document.createElement('a');
            a.href = url;
            a.download = f.name.split('/').pop();
            a.click();
          }, delayMs);
          const fSize = f.size || 0;
          tr.receivedBytesByFile.set(f.fileId, fSize);
          receivedSum += fSize;
          wsSend({
            type: 'transfer_complete',
            to: tr.peerId,
            transferId: tr.transferId,
            fileId: f.fileId,
            receivedBytes: fSize,
            verified: true
          });
        }
      }
      tr.transferredBytes = receivedSum;
      tr.progressPct = tr.totalBytes > 0 ? Math.min(100, Math.round((receivedSum / tr.totalBytes) * 100)) : 100;
      if (tr.files.length > 0 && tr.files.every(f => tr.downloadUrls.has(f.fileId))) {
        tr.progressPct = 100;
        tr.status = 'completed';
      }
      renderTransferCard(tr);
      updateReceiveHero();
    }
  }

  function rejectIncomingTransfer(tr) {
    tr.status = 'rejected';
    renderTransferCard(tr);
    updateReceiveHero();
    wsSend({
      type: 'transfer_reject',
      to: tr.peerId,
      transferId: tr.transferId,
      reason: 'user_declined'
    });
  }

  async function handleTransferAccept(msg) {
    const tr = getTransfer(msg.from, msg.transferId);
    if (!tr || tr.cancelled) return;
    tr.status = 'transferring';
    tr.transport = msg.transport || tr.transport;
    resetTransferSpeedMeter(tr);
    renderTransferCard(tr);
    await pumpOutgoingTransfer(tr, msg.resumeOffsets || {});
  }

  function updateTransferTelemetry(tr, forceDom) {
    const now = Date.now();
    const currentBytes = tr.transferredBytes || 0;
    const anchorBytes = tr._flowAnchorBytes || 0;

    if (currentBytes <= anchorBytes) {
      tr.startedAt = 0;
      tr.speedBps = 0;
      tr.etaSec = -1;
    } else {
      if (!tr.startedAt) {
        const candidateAnchor = tr._flowAnchorAt && (now - tr._flowAnchorAt) < 15000
          ? tr._flowAnchorAt
          : (now - 50);
        tr.startedAt = Math.min(candidateAnchor, now - 50);
        tr.speedSamples = [{ t: tr.startedAt, bytes: anchorBytes }];
        tr.lastDomUpdateAt = 0;
      }
      if (!Array.isArray(tr.speedSamples) || tr.speedSamples.length === 0) {
        tr.speedSamples = [{ t: tr.startedAt, bytes: anchorBytes }];
      }
      const samples = tr.speedSamples;
      const last = samples[samples.length - 1];
      if (last && now - last.t < 40) {
        last.t = now;
        last.bytes = currentBytes;
      } else {
        samples.push({ t: now, bytes: currentBytes });
      }
      while (samples.length > 2 && (now - samples[1].t) >= SPEED_WINDOW_MS) {
        samples.shift();
      }
      const winStart = samples[0];
      const winElapsedSec = Math.max(0.05, (now - winStart.t) / 1000);
      const winBytes = Math.max(0, currentBytes - winStart.bytes);
      tr.speedBps = winBytes > 0
        ? (winBytes / winElapsedSec)
        : ((currentBytes - anchorBytes) / Math.max(0.05, (now - tr.startedAt) / 1000));
      const remaining = Math.max(0, tr.totalBytes - currentBytes);
      tr.etaSec = tr.speedBps > 0 ? (remaining / tr.speedBps) : -1;
      tr.lastSampleAt = now;
      tr.lastSampleBytes = currentBytes;
    }

    const isDone = tr.totalBytes > 0 && tr.transferredBytes >= tr.totalBytes;
    if (forceDom || isDone || now - (tr.lastDomUpdateAt || 0) >= DOM_THROTTLE_MS) {
      tr.lastDomUpdateAt = now;
      if (!tr._rafPending) {
        tr._rafPending = true;
        const flush = () => {
          tr._rafPending = false;
          updateTransferProgressDom(tr);
          if (tr.direction === 'incoming') updateReceiveHero();
        };
        if (typeof global.requestAnimationFrame === 'function') {
          global.requestAnimationFrame(flush);
        } else {
          flush();
        }
      }
    }
  }

  function recomputeOutgoingBytes(tr) {
    let sum = 0;
    if (tr.sentOffsets) {
      for (const v of tr.sentOffsets.values()) sum += v;
    }
    tr.transferredBytes = sum;
    tr.progressPct = tr.totalBytes > 0 ? Math.min(100, Math.round((sum / tr.totalBytes) * 100)) : 100;
    updateTransferTelemetry(tr, false);
  }

  function adaptChunkSize(currentSize, chunkBytes, durationMs, minSize, maxSize) {
    if (durationMs <= 0) return currentSize;
    const throughput = (chunkBytes / durationMs) * 1000;
    if ((durationMs < 550 && throughput > 2 * 1024 * 1024 || durationMs < 180) && currentSize < maxSize) {
      return Math.min(maxSize, currentSize * 2);
    }
    if (durationMs > 2500 && currentSize > minSize) {
      return Math.max(minSize, Math.floor(currentSize / 2));
    }
    return currentSize;
  }

  async function pumpOutgoingTransfer(tr, resumeOffsets) {
    if (tr.pumping) return;
    tr.pumping = true;
    try {
      let dc = null;
      if (tr.transport === 'webrtc') {
        dc = await ensureDataChannel(tr.peerId);
        if (!dc) {
          tr.transport = 'relay';
          tr.currentChunkSize = RELAY_BINARY_CHUNK;
          state.connectionMethod = 'internet-relay';
          updateSessionChrome();
          renderTransferCard(tr);
        }
      }

      for (const fMeta of tr.files) {
        if (tr.cancelled || tr.paused) return;
        const file = state.fileObjects.get(`${tr.transferId}:${fMeta.fileId}`);
        if (!file) continue;

        if (tr.completedFiles && tr.completedFiles.has(fMeta.fileId)) continue;

        const savedOffset = tr.sentOffsets ? (tr.sentOffsets.get(fMeta.fileId) || 0) : 0;
        const requestedOffset = Number((resumeOffsets && resumeOffsets[fMeta.fileId]) || 0);
        let offset = Math.max(savedOffset, requestedOffset);
        if (offset < 0 || offset > file.size) offset = 0;
        if (tr.sentOffsets) tr.sentOffsets.set(fMeta.fileId, offset);
        recomputeOutgoingBytes(tr);

        if (tr.transport === 'http') {
          await uploadFileHttp(tr, fMeta, file, offset);
        } else if (tr.transport === 'webrtc' && dc && dc.readyState === 'open') {
          await streamFileWebRtc(tr, fMeta, file, offset, dc);
        } else {
          await streamFileRelay(tr, fMeta, file, offset);
        }
      }

      if (!tr.cancelled && !tr.paused && tr.status !== 'error') {
        tr.progressPct = 100;
        tr.etaSec = 0;
        tr.status = 'completed';
        renderTransferCard(tr);
        showToast(t('toastSent', { name: tr.files[0]?.name || 'files' }), 'success');
      }
    } catch (_) {
      if (!tr.cancelled && !tr.paused) {
        tr.status = 'error';
        renderTransferCard(tr);
      }
    } finally {
      tr.pumping = false;
    }
  }

  async function queryHttpUploadedOffset(transferId, fileId) {
    try {
      const res = await fetch(
        `${HTTP_BASE}/api/upload/${encodeURIComponent(transferId)}/${encodeURIComponent(fileId)}`,
        {
          method: 'HEAD',
          headers: {
            'X-HotDrop-Session': state.sessionId,
            'X-HotDrop-Token': state.token || ''
          }
        }
      );
      if (res.ok) {
        const val = Number(res.headers.get('X-Received-Bytes') || 0);
        if (Number.isFinite(val) && val >= 0) return val;
      }
    } catch (_) {}
    return null;
  }

  function mergeRanges(ranges) {
    if (!ranges || ranges.length === 0) return [];
    const sorted = ranges.slice().sort((a, b) => a[0] - b[0]);
    const merged = [[sorted[0][0], sorted[0][1]]];
    for (let i = 1; i < sorted.length; i++) {
      const prev = merged[merged.length - 1];
      const cur = sorted[i];
      if (cur[0] <= prev[1]) {
        if (cur[1] > prev[1]) prev[1] = cur[1];
      } else {
        merged.push([cur[0], cur[1]]);
      }
    }
    return merged;
  }

  function recordUploadedRange(tr, fileId, start, end) {
    if (!tr.uploadedRanges) tr.uploadedRanges = new Map();
    const list = tr.uploadedRanges.get(fileId) || [];
    if (end > start) list.push([start, end]);
    const merged = mergeRanges(list);
    tr.uploadedRanges.set(fileId, merged);
    let total = 0;
    for (const r of merged) total += (r[1] - r[0]);
    if (tr.sentOffsets) tr.sentOffsets.set(fileId, total);
    recomputeOutgoingBytes(tr);
    return total;
  }

  function buildRemainingRanges(totalSize, coveredRanges) {
    const merged = mergeRanges(coveredRanges || []);
    const gaps = [];
    let cursor = 0;
    for (const [s, e] of merged) {
      if (s > cursor) gaps.push([cursor, Math.min(totalSize, s)]);
      if (e > cursor) cursor = Math.min(totalSize, e);
    }
    if (cursor < totalSize) gaps.push([cursor, totalSize]);
    return gaps;
  }

  async function uploadFileHttp(tr, fMeta, file, startOffset) {
    let chunkSize = Math.min(HTTP_MAX_CHUNK, Math.max(HTTP_MIN_CHUNK, tr.currentChunkSize || HTTP_MIN_CHUNK));
    if (startOffset > 0) {
      recordUploadedRange(tr, fMeta.fileId, 0, Math.min(file.size, startOffset));
    }

    const baseHeaders = {
      'X-HotDrop-Session': state.sessionId,
      'X-HotDrop-Token': state.token || '',
      'X-Transfer-Id': tr.transferId,
      'X-File-Id': fMeta.fileId,
      'X-File-Name': encodeURIComponent(file.name),
      'X-File-Size': String(file.size),
      'Content-Type': 'application/octet-stream'
    };

    if (file.size === 0) {
      if (tr.cancelled || tr.paused) return;
      if (!tr._flowAnchorAt) {
        tr._flowAnchorAt = Date.now();
        tr._flowAnchorBytes = tr.transferredBytes || 0;
      }
      const res = await fetch(`${HTTP_BASE}/api/upload`, {
        method: 'POST',
        headers: Object.assign({}, baseHeaders, { 'X-Chunk-Offset': '0' }),
        body: file.slice(0, 0)
      }).catch(() => null);
      if (!res || !res.ok) {
        if (!tr.cancelled && !tr.paused) {
          tr.status = 'error';
          renderTransferCard(tr);
        }
        return;
      }
      if (tr.sentOffsets) tr.sentOffsets.set(fMeta.fileId, 0);
      if (tr.completedFiles) tr.completedFiles.add(fMeta.fileId);
      return;
    }

    const covered = (tr.uploadedRanges && tr.uploadedRanges.get(fMeta.fileId)) || [];
    const gaps = buildRemainingRanges(file.size, covered);
    if (gaps.length === 0) {
      if (tr.completedFiles) tr.completedFiles.add(fMeta.fileId);
      return;
    }

    let gapIdx = 0;
    let gapCursor = gaps[0][0];
    let abortedError = false;
    const ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
    tr._httpAbort = ctrl;

    function takeNextSlice() {
      while (gapIdx < gaps.length) {
        const [, gapEnd] = gaps[gapIdx];
        if (gapCursor < gapEnd) {
          const offset = gapCursor;
          const end = Math.min(gapEnd, offset + chunkSize);
          gapCursor = end;
          if (gapCursor >= gapEnd) {
            gapIdx++;
            gapCursor = gapIdx < gaps.length ? gaps[gapIdx][0] : file.size;
          }
          return [offset, end];
        }
        gapIdx++;
        gapCursor = gapIdx < gaps.length ? gaps[gapIdx][0] : file.size;
      }
      return null;
    }

    async function sendChunkWithRetry(offset, end) {
      const slice = file.slice(offset, end);
      const chunkLen = slice.size;
      const headers = Object.assign({}, baseHeaders, {
        'X-Chunk-Offset': String(offset),
        'Content-Range': `bytes ${offset}-${end - 1}/${file.size}`
      });

      for (let attempt = 0; attempt < 3; attempt++) {
        if (tr.cancelled || tr.paused || abortedError) return false;
        const t0 = performance.now();
        let res = null;
        try {
          // Stream Blob slice natively without reading into JS ArrayBuffer heap
          res = await fetch(`${HTTP_BASE}/api/upload`, {
            method: 'POST',
            headers,
            body: slice,
            signal: ctrl ? ctrl.signal : undefined
          });
        } catch (_) {
          res = null;
        }
        if (tr.cancelled || tr.paused) return false;
        if (res && res.ok) {
          const dt = performance.now() - t0;
          chunkSize = adaptChunkSize(chunkSize, chunkLen, dt, HTTP_MIN_CHUNK, HTTP_MAX_CHUNK);
          tr.currentChunkSize = chunkSize;
          recordUploadedRange(tr, fMeta.fileId, offset, end);
          return true;
        }
        const canRetry = !res || res.status >= 500;
        if (!canRetry || attempt >= 2) break;
        await new Promise(r => setTimeout(r, 250 * (attempt + 1)));
      }
      return false;
    }

    if (!tr._flowAnchorAt) {
      tr._flowAnchorAt = Date.now();
      tr._flowAnchorBytes = tr.transferredBytes || 0;
    }

    const totalRemainingBytes = gaps.reduce((acc, [s, e]) => acc + (e - s), 0);
    const workerCount = Math.max(1, Math.min(HTTP_PARALLEL_WORKERS, Math.ceil(totalRemainingBytes / HTTP_MIN_CHUNK)));
    const workers = [];
    for (let w = 0; w < workerCount; w++) {
      workers.push((async () => {
        while (!tr.cancelled && !tr.paused && !abortedError) {
          const next = takeNextSlice();
          if (!next) return;
          const ok = await sendChunkWithRetry(next[0], next[1]);
          if (!ok) {
            if (!tr.cancelled && !tr.paused) {
              abortedError = true;
              if (ctrl) { try { ctrl.abort(); } catch (_) {} }
            }
            return;
          }
        }
      })());
    }

    await Promise.all(workers);
    if (tr._httpAbort === ctrl) tr._httpAbort = null;

    if (tr.cancelled || tr.paused) return;
    if (abortedError) {
      tr.status = 'error';
      renderTransferCard(tr);
      return;
    }
    if (tr.completedFiles) tr.completedFiles.add(fMeta.fileId);
  }

  async function streamFileWebRtc(tr, fMeta, file, startOffset, dc) {
    let offset = startOffset;
    let chunkIndex = Math.floor(startOffset / CHUNK_SIZE);
    const rtcEntry = state.rtc.get(tr.peerId);
    const sctpMax = (rtcEntry && rtcEntry.pc && rtcEntry.pc.sctp && rtcEntry.pc.sctp.maxMessageSize)
      ? rtcEntry.pc.sctp.maxMessageSize
      : 65536;
    const maxWebRtcChunk = Math.max(16384, Math.min(250 * 1024, sctpMax - 1024));
    let chunkSize = Math.min(maxWebRtcChunk, Math.max(CHUNK_SIZE, tr.currentChunkSize || WEBRTC_CHUNK_DEFAULT));
    const enc = new TextEncoder();
    const highWater = 4 * 1024 * 1024; // 4 MiB

    if (!tr._flowAnchorAt) {
      tr._flowAnchorAt = Date.now();
      tr._flowAnchorBytes = tr.transferredBytes || 0;
    }

    while (offset < file.size || (file.size === 0 && offset === 0)) {
      if (tr.cancelled || tr.paused) return;
      if (dc.bufferedAmount > highWater) {
        await new Promise(resolve => {
          const fallback = setTimeout(resolve, 60);
          dc.addEventListener('bufferedamountlow', () => { clearTimeout(fallback); resolve(); }, { once: true });
        });
      }
      if (tr.cancelled || tr.paused) return;
      const t0 = performance.now();
      const end = Math.min(file.size, offset + chunkSize);
      const payload = new Uint8Array(await file.slice(offset, end).arrayBuffer());
      const headerJson = enc.encode(JSON.stringify({
        transferId: tr.transferId,
        fileId: fMeta.fileId,
        chunkIndex,
        offset,
        crc32: crc32Hex(payload)
      }));

      const frame = new Uint8Array(6 + headerJson.byteLength + payload.byteLength);
      frame.set(HD2_MAGIC, 0);
      frame[4] = (headerJson.byteLength >> 8) & 0xff;
      frame[5] = headerJson.byteLength & 0xff;
      frame.set(headerJson, 6);
      frame.set(payload, 6 + headerJson.byteLength);

      dc.send(frame.buffer);
      const dt = performance.now() - t0;
      chunkSize = adaptChunkSize(chunkSize, payload.byteLength, dt, Math.min(CHUNK_SIZE, maxWebRtcChunk), maxWebRtcChunk);
      tr.currentChunkSize = chunkSize;
      offset = end;
      chunkIndex++;
      if (tr.sentOffsets) tr.sentOffsets.set(fMeta.fileId, offset);
      recomputeOutgoingBytes(tr);
      if (file.size === 0) break;
    }
    if (tr.completedFiles) tr.completedFiles.add(fMeta.fileId);
  }

  async function streamFileRelay(tr, fMeta, file, startOffset) {
    const targetPeer = state.peers.get(tr.peerId);
    const peerCaps = (targetPeer && targetPeer.capabilities) || {};
    const useBinaryRelay = peerCaps.binaryRelay !== false;

    let offset = startOffset;
    const maxChunk = useBinaryRelay ? RELAY_BINARY_CHUNK : RELAY_JSON_MAX_CHUNK;
    let chunkIndex = Math.floor(startOffset / maxChunk);
    let chunkSize = maxChunk;
    const enc = new TextEncoder();
    const maxWsBuffered = 3 * 1024 * 1024; // 3 MiB
    const maxInflightBytes = 6 * 1024 * 1024; // 6 MiB sliding window

    if (!tr._flowAnchorAt) {
      tr._flowAnchorAt = Date.now();
      tr._flowAnchorBytes = tr.transferredBytes || 0;
    }

    while (offset < file.size || (file.size === 0 && offset === 0)) {
      if (tr.cancelled || tr.paused) return;
      if (state.ws && state.ws.bufferedAmount > maxWsBuffered) {
        while (state.ws && state.ws.readyState === WebSocket.OPEN && state.ws.bufferedAmount > maxWsBuffered) {
          await new Promise(r => setTimeout(r, 15));
        }
      }
      if (useBinaryRelay && tr.relayAckedOffsets && tr.relayAckedOffsets.has(fMeta.fileId)) {
        const acked = tr.relayAckedOffsets.get(fMeta.fileId) || 0;
        if (offset - acked > maxInflightBytes) {
          await new Promise(r => setTimeout(r, 20));
        }
      }
      if (tr.cancelled || tr.paused) return;

      const t0 = performance.now();
      const end = Math.min(file.size, offset + chunkSize);
      const payload = new Uint8Array(await file.slice(offset, end).arrayBuffer());
      const crcHex = crc32Hex(payload);

      if (useBinaryRelay && state.ws && state.ws.readyState === WebSocket.OPEN) {
        const headerObj = {
          type: 'relay_chunk',
          to: tr.peerId,
          transferId: tr.transferId,
          fileId: fMeta.fileId,
          chunkIndex,
          offset,
          totalChunks: Math.max(1, Math.ceil(file.size / chunkSize)),
          crc32: crcHex,
          encrypted: false
        };
        if (state.myPeerId) headerObj.from = state.myPeerId;
        const headerJson = enc.encode(JSON.stringify(headerObj));
        const frame = new Uint8Array(6 + headerJson.byteLength + payload.byteLength);
        frame.set(HD2_MAGIC, 0);
        frame[4] = (headerJson.byteLength >> 8) & 0xff;
        frame[5] = headerJson.byteLength & 0xff;
        frame.set(headerJson, 6);
        frame.set(payload, 6 + headerJson.byteLength);
        state.ws.send(frame.buffer);
      } else {
        let bin = '';
        for (let i = 0; i < payload.length; i++) bin += String.fromCharCode(payload[i]);
        wsSend({
          type: 'relay_chunk',
          to: tr.peerId,
          transferId: tr.transferId,
          fileId: fMeta.fileId,
          chunkIndex,
          offset,
          totalChunks: fMeta.totalChunks,
          crc32: crcHex,
          encrypted: false,
          dataB64: btoa(bin)
        });
      }

      const dt = performance.now() - t0;
      chunkSize = adaptChunkSize(chunkSize, payload.byteLength, dt, CHUNK_SIZE, maxChunk);
      tr.currentChunkSize = chunkSize;
      offset = end;
      chunkIndex++;
      if (tr.sentOffsets) tr.sentOffsets.set(fMeta.fileId, offset);
      recomputeOutgoingBytes(tr);
      if (file.size === 0) break;
    }
    if (tr.completedFiles) tr.completedFiles.add(fMeta.fileId);
  }

  function parseHd2Envelope(arrayBuffer) {
    const view = new Uint8Array(arrayBuffer);
    if (view.length < 6) return null;
    if (view[0] !== 0x48 || view[1] !== 0x44 || view[2] !== 0x32 || view[3] !== 0x00) return null;
    const headerLen = (view[4] << 8) | view[5];
    if (headerLen <= 0 || 6 + headerLen > view.length) return null;
    const headerStr = new TextDecoder().decode(view.subarray(6, 6 + headerLen));
    let header;
    try { header = JSON.parse(headerStr); } catch { return null; }
    return { header, payload: view.slice(6 + headerLen) };
  }

  function handleBinaryHd2Frame(peerId, arrayBuffer) {
    const parsed = parseHd2Envelope(arrayBuffer);
    if (!parsed) return;
    const { header, payload } = parsed;
    appendIncomingChunk(peerId, header.transferId, header.fileId, payload, header.crc32, header.offset);
  }

  function handleBinaryWsRelayFrame(arrayBuffer) {
    const parsed = parseHd2Envelope(arrayBuffer);
    if (!parsed) return;
    const { header, payload } = parsed;
    if (header.type && header.type !== 'relay_chunk') return;
    const fromPeerId = header.from;
    if (!fromPeerId) return;
    const tr = getTransfer(fromPeerId, header.transferId);
    if (tr) {
      tr.relayMode = 'binary';
      if (tr.transport !== 'relay') {
        tr.transport = 'relay';
        state.connectionMethod = 'internet-relay';
        updateSessionChrome();
      }
    }
    const nextBytes = appendIncomingChunk(fromPeerId, header.transferId, header.fileId, payload, header.crc32, header.offset);
    if (typeof nextBytes === 'number' && typeof header.chunkIndex === 'number' && (header.chunkIndex % 8 === 7)) {
      wsSend({
        type: 'relay_ack',
        to: fromPeerId,
        transferId: header.transferId,
        fileId: header.fileId,
        ackedOffset: nextBytes
      });
    }
  }

  function handleRelayChunk(msg) {
    const tr = getTransfer(msg.from, msg.transferId);
    if (tr) {
      tr.relayMode = 'json';
      if (tr.transport !== 'relay') {
        tr.transport = 'relay';
        state.connectionMethod = 'internet-relay';
        updateSessionChrome();
      }
    }
    const raw = atob(msg.dataB64 || '');
    const payload = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) payload[i] = raw.charCodeAt(i);
    appendIncomingChunk(msg.from, msg.transferId, msg.fileId, payload, msg.crc32, msg.offset);
  }

  function getOrCreateOpfsWriter(tr, fileId) {
    let entry = tr.opfsWriters.get(fileId);
    if (entry) return entry;
    entry = {
      failed: false,
      handle: null,
      writable: null,
      chain: (async () => {
        const root = await global.navigator.storage.getDirectory();
        const dir = await root.getDirectoryHandle('hotdrop-rx', { create: true });
        const safeName = `${tr.transferId}_${fileId}`.replace(/[^a-zA-Z0-9._-]/g, '_');
        const handle = await dir.getFileHandle(safeName, { create: true });
        const writable = await handle.createWritable();
        entry.handle = handle;
        entry.writable = writable;
      })().catch(() => {
        entry.failed = true;
        tr.storageMode = 'memory';
      })
    };
    tr.opfsWriters.set(fileId, entry);
    return entry;
  }

  function appendIncomingChunk(peerId, transferId, fileId, payloadUint8, expectedCrc, offset) {
    const tr = getTransfer(peerId, transferId);
    if (!tr || tr.cancelled) return;
    if (expectedCrc && crc32Hex(payloadUint8) !== expectedCrc.toLowerCase()) return;

    if (!tr._flowAnchorAt) {
      tr._flowAnchorAt = Date.now() - 50;
      tr._flowAnchorBytes = tr.transferredBytes || 0;
    }

    const prevFileBytes = tr.receivedBytesByFile.get(fileId) || 0;
    if (typeof offset === 'number') {
      if (offset < prevFileBytes) return; // Deduplicate resumed/retransmitted chunk
      if (offset > prevFileBytes) return; // Do not corrupt sequential stream on gap
    }

    const writeOffset = typeof offset === 'number' ? offset : prevFileBytes;
    const nextFileBytes = prevFileBytes + payloadUint8.byteLength;
    tr.receivedBytesByFile.set(fileId, nextFileBytes);

    let opfsEntry = null;
    if (tr.storageMode === 'opfs' && OPFS_SUPPORTED) {
      opfsEntry = getOrCreateOpfsWriter(tr, fileId);
      const copy = Uint8Array.from(payloadUint8);
      opfsEntry.chain = opfsEntry.chain.then(async () => {
        if (opfsEntry.failed || !opfsEntry.writable) {
          let chunks = tr.chunksByFile.get(fileId);
          if (!chunks) { chunks = []; tr.chunksByFile.set(fileId, chunks); }
          chunks.push(copy);
          return;
        }
        await opfsEntry.writable.write({ type: 'write', position: writeOffset, data: copy });
      });
    } else {
      let chunks = tr.chunksByFile.get(fileId);
      if (!chunks) { chunks = []; tr.chunksByFile.set(fileId, chunks); }
      chunks.push(payloadUint8);
    }

    let receivedSum = 0;
    for (const v of tr.receivedBytesByFile.values()) receivedSum += v;
    tr.transferredBytes = receivedSum;
    tr.progressPct = tr.totalBytes > 0 ? Math.min(100, Math.round((receivedSum / tr.totalBytes) * 100)) : 100;
    updateTransferTelemetry(tr, false);

    const fMeta = tr.files.find(f => f.fileId === fileId);
    if (fMeta && nextFileBytes >= (fMeta.size || 0)) {
      const finalizeFile = async () => {
        let blobOrFile;
        if (opfsEntry && !opfsEntry.failed && opfsEntry.writable && opfsEntry.handle) {
          await opfsEntry.writable.close();
          opfsEntry.writable = null;
          blobOrFile = await opfsEntry.handle.getFile();
        } else {
          const chunks = tr.chunksByFile.get(fileId) || [];
          blobOrFile = new Blob(chunks, { type: fMeta.mime || 'application/octet-stream' });
          tr.chunksByFile.delete(fileId);
        }

        const url = URL.createObjectURL(blobOrFile);
        tr.downloadUrls.set(fileId, url);

        wsSend({
          type: 'transfer_complete',
          to: peerId,
          transferId,
          fileId,
          receivedBytes: nextFileBytes,
          verified: true
        });

        const allDone = tr.files.every(f => tr.downloadUrls.has(f.fileId));
        if (allDone) {
          tr.status = 'completed';
          tr.progressPct = 100;
          tr.etaSec = 0;
          renderTransferCard(tr);
          updateReceiveHero();
          showToast(t('toastReceived', { name: fMeta.name }), 'success');
        }
      };

      if (opfsEntry) {
        opfsEntry.chain = opfsEntry.chain.then(finalizeFile);
      } else {
        finalizeFile();
      }
    }
    return nextFileBytes;
  }

  // ── Orbital Receive Hero Sync ──
  function updateReceiveHero() {
    const wrap = $('receive-orbital');
    const arc = $('receive-orbital-arc');
    const icon = $('receive-orbital-icon');
    const pctEl = $('receive-orbital-pct');
    const titleEl = $('receive-hero-title');
    const subEl = $('receive-hero-sub');
    if (!wrap || !arc) return;

    const incoming = Array.from(state.transfers.values()).filter(tr => tr.direction === 'incoming');
    const active = incoming.find(tr => tr.status === 'transferring' || tr.status === 'paused');
    const latestDone = incoming.find(tr => tr.status === 'completed');
    const target = active || (incoming.length > 0 ? latestDone : null);

    if (active) {
      wrap.className = 'orbital-wrap';
      const offset = ORBITAL_CIRCUMFERENCE * (1 - Math.max(0, Math.min(100, active.progressPct)) / 100);
      arc.style.strokeDasharray = String(ORBITAL_CIRCUMFERENCE);
      arc.style.strokeDashoffset = String(offset);
      icon.style.display = 'none';
      pctEl.style.display = 'block';
      pctEl.textContent = `${active.progressPct}%`;
      titleEl.textContent = `${t('stReceiving')} · ${active.peerName}`;
      const speedTxt = formatSpeed(active.speedBps);
      const etaTxt = active.etaSec >= 0 ? formatEta(active.etaSec) : t('etaCalc');
      subEl.textContent = t('speedEta', { speed: speedTxt, eta: etaTxt });
    } else if (latestDone && incoming.every(tr => tr.status !== 'offered')) {
      wrap.className = 'orbital-wrap done';
      arc.style.strokeDasharray = String(ORBITAL_CIRCUMFERENCE);
      arc.style.strokeDashoffset = '0';
      icon.style.display = 'none';
      pctEl.style.display = 'block';
      pctEl.textContent = '100%';
      titleEl.textContent = t('stCompleted');
      subEl.textContent = `${latestDone.peerName} · ${formatSize(latestDone.totalBytes)}`;
    } else {
      wrap.className = 'orbital-wrap idle';
      arc.style.strokeDasharray = '85 210';
      arc.style.strokeDashoffset = '0';
      icon.style.display = 'block';
      pctEl.style.display = 'none';
      titleEl.textContent = t('receiveReadyTitle');
      subEl.textContent = t('receiveReadySub');
    }
  }

  // ── Transfer Card Rendering ──
  function statusBadgeMeta(status) {
    switch (status) {
      case 'completed': return ['stCompleted', 'status-done'];
      case 'paused': return ['stPaused', 'status-warn'];
      case 'rejected': return ['stRejected', 'status-err'];
      case 'cancelled': return ['stCancelled', 'status-err'];
      case 'error': return ['stError', 'status-err'];
      case 'transferring': return ['stSending', 'status-active'];
      default: return ['stOffered', 'status-active'];
    }
  }

  function renderTransferCard(tr) {
    const isOut = tr.direction === 'outgoing';
    const wrap = $(isOut ? 'outgoing-wrap' : 'incoming-wrap');
    const list = $(isOut ? 'outgoing-list' : 'incoming-list');
    wrap.style.display = 'block';

    const domId = `tr-card-${tr.key.replace(/[^a-zA-Z0-9_-]/g, '_')}`;
    let el = $(domId);
    if (!el) {
      el = document.createElement('div');
      el.className = 'transfer-item';
      el.id = domId;
      list.prepend(el);
    }

    const firstName = tr.files.length > 1
      ? `${tr.files[0].name} (+${tr.files.length - 1})`
      : (tr.files[0]?.name || 'File');
    const countText = tr.files.length === 1 ? t('filesCountOne') : t('filesCountMany', { count: tr.files.length });
    const [lblKey, lblCls] = statusBadgeMeta(tr.status);
    const displayLblKey = (!isOut && tr.status === 'transferring') ? 'stReceiving' : lblKey;
    const connLabel = connectionMethodLabel(state.connectionMethod, tr.transport);
    const showTelemetry = tr.status === 'transferring' || tr.status === 'paused';
    const telemetryStr = showTelemetry
      ? t('speedEta', { speed: formatSpeed(tr.speedBps), eta: tr.etaSec >= 0 ? formatEta(tr.etaSec) : t('etaCalc') })
      : `${countText} · ${formatSize(tr.totalBytes)}`;

    // Build image thumbnail strip for outgoing batches
    let thumbHtml = '';
    if (isOut && tr.thumbUrls && tr.thumbUrls.size > 0) {
      thumbHtml = '<div class="thumb-strip">';
      for (const f of tr.files.slice(0, 6)) {
        const u = tr.thumbUrls.get(f.fileId);
        thumbHtml += u
          ? `<div class="thumb-item"><img src="${u}" alt="${escHtml(f.name)}" /></div>`
          : `<div class="thumb-item">${fileIconSvg(f.name)}</div>`;
      }
      thumbHtml += '</div>';
    }

    // Build explicit file list on incoming offers or multi-file cards
    let offerListHtml = '';
    if (!isOut && tr.status === 'offered') {
      offerListHtml = '<div class="offer-file-list">';
      for (const f of tr.files.slice(0, 5)) {
        offerListHtml += `<div class="offer-file-row"><span class="offer-file-name">${fileIconSvg(f.name)}<span>${escHtml(f.name)}</span></span><span class="offer-file-size">${formatSize(f.size || 0)}</span></div>`;
      }
      if (tr.files.length > 5) {
        offerListHtml += `<div class="offer-file-row" style="color:var(--muted)">+${tr.files.length - 5}</div>`;
      }
      offerListHtml += '</div>';
    }

    el.innerHTML = `
      <div class="transfer-top">
        <div class="file-badge">${fileIconSvg(tr.files[0]?.name || '')}</div>
        <div class="transfer-meta">
          <div class="transfer-name">${escHtml(!isOut && tr.status === 'offered' ? t('offerFrom', { name: tr.peerName }) : firstName)}</div>
          <div class="transfer-sub">\u2068${escHtml(tr.peerName)}\u2069 · \u2068${escHtml(countText)}\u2069 · \u2068${formatSize(tr.totalBytes)}\u2069</div>
        </div>
        <span class="transfer-status ${lblCls}">${escHtml(t(displayLblKey))}</span>
      </div>
      ${thumbHtml}
      ${offerListHtml}
      <div class="progress-track">
        <div class="progress-fill ${tr.status === 'completed' ? 'done' : ''}" id="${domId}-fill" style="width:${tr.progressPct}%"></div>
      </div>
      <div class="telemetry-row">
        <span id="${domId}-telemetry">${escHtml(telemetryStr)}</span>
        <div style="display:flex;gap:6px;flex-wrap:wrap">
          <span class="meta-pill cobalt" id="${domId}-transport">${escHtml(transportBadgeLabel(tr))}</span>
          <span class="meta-pill">${escHtml(connLabel)}</span>
          ${isOut ? `<span class="meta-pill" id="${domId}-chunk">${escHtml(t('chunkBadge', { size: formatSize(tr.currentChunkSize || CHUNK_SIZE) }))}</span>` : ''}
          ${tr.status === 'completed' ? `<span class="meta-pill green">${escHtml(t('verifiedBadge'))}</span>` : ''}
        </div>
      </div>
      <div class="transfer-actions" id="${domId}-actions"></div>
    `;

    const actions = $(`${domId}-actions`);
    if (!isOut && tr.status === 'offered') {
      const acceptBtn = document.createElement('button');
      acceptBtn.className = 'btn-success';
      acceptBtn.textContent = t('acceptBtn');
      acceptBtn.onclick = () => acceptIncomingTransfer(tr);

      const declineBtn = document.createElement('button');
      declineBtn.className = 'btn-danger-ghost';
      declineBtn.textContent = t('declineBtn');
      declineBtn.onclick = () => rejectIncomingTransfer(tr);

      actions.appendChild(declineBtn);
      actions.appendChild(acceptBtn);
    } else if (!isOut && tr.status === 'completed') {
      for (const f of tr.files) {
        const url = tr.downloadUrls.get(f.fileId);
        if (url) {
          const baseName = f.name.split('/').pop();
          if (isPreviewableMime(f.mime, baseName)) {
            const openA = document.createElement('a');
            openA.className = 'btn-ghost';
            openA.style.textDecoration = 'none';
            openA.href = url;
            openA.target = '_blank';
            openA.rel = 'noopener';
            openA.textContent = tr.files.length > 1 ? `${t('openFileBtn')}: ${baseName}` : t('openFileBtn');
            actions.appendChild(openA);
          }
          const a = document.createElement('a');
          a.className = 'btn-success';
          a.style.textDecoration = 'none';
          a.href = url;
          a.download = baseName;
          a.textContent = tr.files.length > 1 ? `${t('saveFileBtn')}: ${baseName}` : t('saveFileBtn');
          actions.appendChild(a);
        }
      }
    } else if (tr.status === 'transferring' || tr.status === 'paused') {
      const pauseBtn = document.createElement('button');
      pauseBtn.className = 'btn-ghost';
      pauseBtn.textContent = tr.paused ? t('resumeBtn') : t('pauseBtn');
      pauseBtn.onclick = () => {
        if (tr.paused) {
          tr.paused = false;
          tr.status = 'transferring';
          resetTransferSpeedMeter(tr);
          if (isOut) {
            const resumeOffsets = tr.sentOffsets ? Object.fromEntries(tr.sentOffsets.entries()) : {};
            wsSend({ type: 'transfer_resume', to: tr.peerId, transferId: tr.transferId, resumeOffsets });
            renderTransferCard(tr);
            pumpOutgoingTransfer(tr, resumeOffsets);
          } else {
            const resumeOffsets = tr.receivedBytesByFile ? Object.fromEntries(tr.receivedBytesByFile.entries()) : {};
            wsSend({ type: 'transfer_resume', to: tr.peerId, transferId: tr.transferId, resumeOffsets });
            renderTransferCard(tr);
            updateReceiveHero();
          }
        } else {
          tr.paused = true;
          tr.status = 'paused';
          if (tr._httpAbort) { try { tr._httpAbort.abort(); } catch (_) {} tr._httpAbort = null; }
          wsSend({ type: 'transfer_pause', to: tr.peerId, transferId: tr.transferId });
          renderTransferCard(tr);
          if (!isOut) updateReceiveHero();
        }
      };
      actions.appendChild(pauseBtn);

      const cancelBtn = document.createElement('button');
      cancelBtn.className = 'btn-danger-ghost';
      cancelBtn.textContent = t('cancelTransferBtn');
      cancelBtn.onclick = () => {
        tr.cancelled = true;
        tr.status = 'cancelled';
        if (tr._httpAbort) { try { tr._httpAbort.abort(); } catch (_) {} tr._httpAbort = null; }
        if (tr.opfsWriters) {
          tr.opfsWriters.forEach(entry => {
            if (entry.writable) { try { entry.writable.abort(); } catch (_) {} entry.writable = null; }
          });
        }
        wsSend({ type: 'transfer_cancel', to: tr.peerId, transferId: tr.transferId, reason: 'cancelled_by_user' });
        renderTransferCard(tr);
        if (!isOut) updateReceiveHero();
      };
      actions.appendChild(cancelBtn);
    }
  }

  function updateTransferProgressDom(tr) {
    const domId = `tr-card-${tr.key.replace(/[^a-zA-Z0-9_-]/g, '_')}`;
    const fill = $(`${domId}-fill`);
    if (fill) fill.style.width = `${tr.progressPct}%`;
    const tel = $(`${domId}-telemetry`);
    if (tel) {
      const etaTxt = tr.etaSec >= 0 ? formatEta(tr.etaSec) : t('etaCalc');
      tel.textContent = `${tr.progressPct}% · ${t('speedEta', { speed: formatSpeed(tr.speedBps), eta: etaTxt })}`;
    }
    const ch = $(`${domId}-chunk`);
    if (ch && tr.currentChunkSize) {
      ch.textContent = t('chunkBadge', { size: formatSize(tr.currentChunkSize) });
    }
    const trBadge = $(`${domId}-transport`);
    if (trBadge) {
      trBadge.textContent = transportBadgeLabel(tr);
    }
  }

  function clearCompletedTransfers(direction) {
    for (const [k, tr] of state.transfers.entries()) {
      if (tr.direction === direction && ['completed', 'rejected', 'cancelled', 'error'].includes(tr.status)) {
        if (tr.downloadUrls) tr.downloadUrls.forEach(u => { if (u.startsWith('blob:')) URL.revokeObjectURL(u); });
        if (tr.thumbUrls) tr.thumbUrls.forEach(u => { if (u.startsWith('blob:')) URL.revokeObjectURL(u); });
        state.transfers.delete(k);
        const domId = `tr-card-${tr.key.replace(/[^a-zA-Z0-9_-]/g, '_')}`;
        const el = $(domId);
        if (el) el.remove();
      }
    }
    const list = $(direction === 'outgoing' ? 'outgoing-list' : 'incoming-list');
    const wrap = $(direction === 'outgoing' ? 'outgoing-wrap' : 'incoming-wrap');
    if (list && list.children.length === 0) wrap.style.display = 'none';
    if (direction === 'incoming') updateReceiveHero();
  }

  // ── Modals & Clipboard ──
  function openQrModal() {
    const url = getShareUrl();
    $('qr-modal-code').textContent = state.sessionId || '--------';
    $('qr-modal-url').textContent = url;
    try {
      $('qr-frame').innerHTML = renderSvg(url, { fg: '#0F172A', bg: '#FFFFFF', margin: 2 });
    } catch (_) {
      $('qr-frame').textContent = state.sessionId || '';
    }
    $('qr-modal').classList.add('visible');
  }

  function copySessionLink() {
    const url = getShareUrl();
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(url)
        .then(() => showToast(t('toastCopied'), 'success'))
        .catch(() => fallbackCopy(url));
    } else {
      fallbackCopy(url);
    }
  }

  function fallbackCopy(text) {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch (_) {}
    ta.remove();
    showToast(ok ? t('toastCopied') : t('toastCopyFailed'), ok ? 'success' : 'error');
  }

  function leaveSession() {
    state.intentionalLeave = true;
    clearTimeout(state.wsReconnectTimer);
    stopPingLoop();
    for (const peerId of Array.from(state.rtc.keys())) cleanupRtcPeer(peerId);
    if (state.ws) { try { state.ws.close(); } catch (_) {} state.ws = null; }
    state.sessionId = null;
    state.token = null;
    state.myPeerId = null;
    state.role = 'idle';
    state.peers.clear();
    $('reconnect-banner').classList.remove('visible');
    if ($('join-error')) $('join-error').textContent = '';
    updateSessionChrome();
    setConnBadge('badgeIdle', '');
    showScreen('entry');
    try {
      const nextUrl = SERVER_PARAM
        ? `${location.pathname}?${new URLSearchParams({ server: SERVER_PARAM }).toString()}`
        : location.pathname;
      history.replaceState({}, '', nextUrl);
    } catch (_) {}
  }

  // ── Event Bindings ──
  function bindEvents() {
    $('btn-lang-toggle').addEventListener('click', toggleLanguage);

    $('btn-join').addEventListener('click', () => {
      const parsed = parseJoinInput($('code-input').value);
      if (!parsed || !parsed.sessionId) {
        $('join-error').textContent = t('errEmptyCode');
        return;
      }
      if (parsed.sessionId.length < 6) {
        $('join-error').textContent = t('errInvalidCode');
        return;
      }
      $('join-error').textContent = '';
      connectAndHello('join', parsed.sessionId, parsed.token);
    });

    $('code-input').addEventListener('keydown', ev => {
      if (ev.key === 'Enter') $('btn-join').click();
    });

    $('btn-create-session').addEventListener('click', () => {
      $('join-error').textContent = '';
      connectAndHello('create');
    });

    $('btn-role-send').addEventListener('click', () => selectRole('send'));
    $('btn-role-receive').addEventListener('click', () => selectRole('receive'));
    $('btn-back-from-send').addEventListener('click', () => selectRole('idle'));
    $('btn-back-from-receive').addEventListener('click', () => selectRole('idle'));
    $('btn-switch-to-receive').addEventListener('click', () => selectRole('receive'));
    $('btn-switch-to-send').addEventListener('click', () => selectRole('send'));

    $('btn-copy-link').addEventListener('click', copySessionLink);
    $('btn-leave-session').addEventListener('click', leaveSession);
    $('btn-show-qr').addEventListener('click', openQrModal);
    $('qr-modal-copy').addEventListener('click', copySessionLink);
    $('qr-modal-close').addEventListener('click', () => $('qr-modal').classList.remove('visible'));
    $('qr-modal').addEventListener('click', ev => {
      if (ev.target === ev.currentTarget) ev.currentTarget.classList.remove('visible');
    });

    $('btn-edit-name').addEventListener('click', () => {
      $('device-name-input').value = state.deviceName;
      $('name-modal').classList.add('visible');
      $('device-name-input').focus();
    });
    $('name-modal-cancel').addEventListener('click', () => $('name-modal').classList.remove('visible'));
    $('name-modal-save').addEventListener('click', () => {
      const next = $('device-name-input').value.trim().slice(0, 32);
      if (next) {
        state.deviceName = next;
        try { global.localStorage && global.localStorage.setItem('hotdrop_device_name', next); } catch (_) {}
        const selfPeer = state.peers.get(state.myPeerId);
        if (selfPeer) selfPeer.deviceName = next;
        updateSessionChrome();
        renderPeers();
        // Send updated name via role_select without dropping WS or rotating peerId/hostPeerId
        if (state.ws && state.ws.readyState === WebSocket.OPEN && state.sessionId) {
          wsSend({ type: 'role_select', role: state.role, deviceName: next, connectionMethod: state.connectionMethod });
        }
        showToast(t('toastNameUpdated'), 'success');
      }
      $('name-modal').classList.remove('visible');
    });

    $('btn-reconnect-now').addEventListener('click', () => {
      if (state.sessionId) connectAndHello('join', state.sessionId, state.token);
    });

    const dropZone = $('drop-zone');
    const fileInput = $('file-input');
    const folderInput = $('folder-input');
    const folderSupported = Boolean(folderInput && ('webkitdirectory' in folderInput));
    if (!folderSupported && $('folder-compat-note')) {
      $('folder-compat-note').style.display = 'block';
    }
    if ($('btn-pick-files')) {
      $('btn-pick-files').addEventListener('click', () => fileInput.click());
    }
    if ($('btn-pick-folder')) {
      $('btn-pick-folder').addEventListener('click', () => {
        if (folderSupported) folderInput.click();
        else showToast(t('folderUnsupported'), 'error');
      });
    }
    dropZone.addEventListener('dragover', ev => { ev.preventDefault(); dropZone.classList.add('drag-over'); });
    dropZone.addEventListener('dragleave', () => dropZone.classList.remove('drag-over'));
    dropZone.addEventListener('drop', ev => {
      ev.preventDefault();
      dropZone.classList.remove('drag-over');
      startSendingFiles(ev.dataTransfer.files);
    });
    fileInput.addEventListener('change', () => {
      startSendingFiles(fileInput.files);
      fileInput.value = '';
    });
    if (folderInput) {
      folderInput.addEventListener('change', () => {
        startSendingFiles(folderInput.files);
        folderInput.value = '';
      });
    }

    $('btn-clear-outgoing').addEventListener('click', () => clearCompletedTransfers('outgoing'));
    $('btn-clear-incoming').addEventListener('click', () => clearCompletedTransfers('incoming'));

    // PWA Install
    let deferredPrompt = null;
    global.addEventListener('beforeinstallprompt', ev => {
      ev.preventDefault();
      deferredPrompt = ev;
      $('install-banner').classList.add('visible');
    });
    $('install-btn').addEventListener('click', async () => {
      if (!deferredPrompt) return;
      deferredPrompt.prompt();
      const { outcome } = await deferredPrompt.userChoice;
      if (outcome === 'accepted') $('install-banner').classList.remove('visible');
      deferredPrompt = null;
    });
  }

  // Re-render dynamic strings on language toggle
  global.onHotDropLangChange = () => {
    const b = $('conn-badge')._state;
    if (b) setConnBadge(b.textKey, b.cls, b.vars);
    updateSessionChrome();
    renderPeers();
    updateReceiveHero();
    state.transfers.forEach(tr => renderTransferCard(tr));
  };

  // ── Init ──
  applyTranslations();
  updateSessionChrome();
  bindEvents();

  if ('serviceWorker' in navigator && global.isSecureContext) {
    navigator.serviceWorker.register('/sw.js').catch(() => {});
  }

  // Auto-join from QR / share URL (?session=...&token=... or legacy ?join=...)
  const params = new URLSearchParams(location.search);
  const urlSession = params.get('session') || params.get('join');
  const urlToken = params.get('token') || '';
  if (urlSession) {
    const normalized = urlSession.trim().toUpperCase();
    $('code-input').value = normalized;
    connectAndHello('join', normalized, urlToken);
  }
})(window);
