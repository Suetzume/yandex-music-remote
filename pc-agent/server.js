const http = require('node:http');
const dgram = require('node:dgram');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const { spawn } = require('node:child_process');
const { YandexMusicClient } = require('./yandex');
const { YnisonClient } = require('./ynison');

const PORT = Number(process.env.PORT || 3847);
const DISCOVERY_PORT = Number(process.env.DISCOVERY_PORT || 3848);
const PUBLIC_DIR = path.join(__dirname, 'public');
const BRIDGE_SCRIPT = path.join(__dirname, 'bridge.ps1');
const CONFIG_PATH = path.join(__dirname, 'config.json');
const VERSION = 'бета 1.6';
const STARTED_AT = Date.now();
let localAudioSlot = 0;
let currentLocalTrack = null;
const playHistory = [];
let waveModeActive = false;
let isAdvancingQueue = false;

function saveConfig(cfg) {
  try {
    fs.writeFileSync(CONFIG_PATH, JSON.stringify(cfg, null, 2), 'utf8');
  } catch {}
}

function loadConfig() {
  let cfg = { pinEnabled: false, pin: '', yandexToken: '' };
  try {
    if (fs.existsSync(CONFIG_PATH)) {
      cfg = { ...cfg, ...JSON.parse(fs.readFileSync(CONFIG_PATH, 'utf8')) };
    }
  } catch {}
  if (!cfg.pin || !/^\d{4,8}$/.test(String(cfg.pin))) {
    cfg.pin = String(crypto.randomInt(1000, 10000));
  }
  saveConfig(cfg);
  return cfg;
}

const config = loadConfig();
const ym = new YandexMusicClient(() => config, saveConfig);
const ynison = new YnisonClient(() => config.yandexToken);
let lastAutoAdvanceKey = '';

let bridgeReady = false;
let reqCounter = 1;
const pending = new Map();
let stdoutBuffer = '';

// Cache last thumbnail per track key
let cachedThumbKey = '';
let cachedThumbUrl = '';
let lastStateJson = '';
let lastStateObj = null;

// SSE subscribers for instant real-time updates
const sseClients = new Set();

const ps = spawn('powershell.exe', [
  '-STA',
  '-NoProfile',
  '-ExecutionPolicy', 'Bypass',
  '-File', BRIDGE_SCRIPT
], {
  stdio: ['pipe', 'pipe', 'pipe']
});

ps.stdout.setEncoding('utf8');
ps.stdout.on('data', (chunk) => {
  stdoutBuffer += chunk;
  let idx;
  while ((idx = stdoutBuffer.indexOf('\n')) !== -1) {
    const line = stdoutBuffer.slice(0, idx).trim();
    stdoutBuffer = stdoutBuffer.slice(idx + 1);
    if (!line) continue;
    try {
      const msg = JSON.parse(line);
      if (msg.ready) {
        bridgeReady = true;
        console.log('[SMTC] Мост Windows SMTC + громкость готов.');
        startWatcher();
        continue;
      }
      if (msg.id && pending.has(msg.id)) {
        const { resolve, timer } = pending.get(msg.id);
        clearTimeout(timer);
        pending.delete(msg.id);
        resolve(msg);
      }
    } catch (err) {
      console.error('[SMTC] Ошибка разбора JSON:', err.message);
    }
  }
});

ps.stderr.setEncoding('utf8');
ps.stderr.on('data', (data) => {
  const text = data.trim();
  if (text) console.error('[SMTC stderr]', text);
});

ps.on('exit', (code) => {
  bridgeReady = false;
  console.error(`[SMTC] Процесс завершился с кодом ${code}`);
  for (const [, entry] of pending) {
    clearTimeout(entry.timer);
    entry.reject(new Error('Bridge process exited'));
  }
  pending.clear();
});

function callBridge(payload) {
  return new Promise((resolve, reject) => {
    if (!bridgeReady) {
      return reject(new Error('Мост Windows ещё запускается, попробуйте через секунду.'));
    }
    const id = reqCounter++;
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error('Таймаут ответа от Windows SMTC'));
    }, 5000);

    pending.set(id, { resolve, reject, timer });
    ps.stdin.write(JSON.stringify({ ...payload, id }) + '\n');
  });
}

async function playTrackViaLocalEngine(track, pushHistory = true) {
  const trackId = String(track.trackId || track.id || '').trim();
  if (!trackId) throw new Error('Не указан trackId');
  const stream = await ym.getStreamUrl(trackId);
  const res = await fetch(stream.url, { signal: AbortSignal.timeout(20000) });
  if (!res.ok) throw new Error(`Stream HTTP ${res.status}`);
  const buf = Buffer.from(await res.arrayBuffer());
  localAudioSlot = (localAudioSlot + 1) % 2;
  const tempPath = path.join(os.tmpdir(), `ymremote_track_${localAudioSlot}.mp3`);
  fs.writeFileSync(tempPath, buf);

  if (pushHistory && currentLocalTrack && currentLocalTrack.trackId !== trackId) {
    playHistory.push(currentLocalTrack);
    if (playHistory.length > 30) playHistory.shift();
  }
  currentLocalTrack = {
    trackId,
    id: trackId,
    albumId: String(track.albumId || ''),
    title: String(track.title || 'Без названия'),
    artist: String(track.artist || ''),
    album: String(track.album || ''),
    durationMs: Number(track.durationMs || 0),
    cover: String(track.cover || track.coverSmall || '')
  };

  if (currentLocalTrack.cover) {
    cachedThumbKey = `local|${trackId}|${currentLocalTrack.title}|${currentLocalTrack.artist}`;
    cachedThumbUrl = currentLocalTrack.cover;
  }

  const resp = await callBridge({
    action: 'playfile',
    path: tempPath,
    trackId,
    title: currentLocalTrack.title,
    artist: currentLocalTrack.artist,
    album: currentLocalTrack.album,
    durationMs: currentLocalTrack.durationMs
  });
  return { ok: true, method: 'local-320kbps', bitrate: stream.bitrate, state: resp.state };
}

async function advanceFromQueue() {
  if (isAdvancingQueue) return null;
  isAdvancingQueue = true;
  try {
    // Auto-refill queue when in "My Wave" mode and queue runs low
    if (waveModeActive && ym.getQueue().length <= 2 && config.yandexToken) {
      try {
        const more = await ym.getWaveTracks();
        for (const t of more.slice(0, 6)) {
          ym.addToQueue(t, false);
        }
      } catch {}
    }

    const next = ym.popNextFromQueue();
    if (!next) return null;

    if (config.yandexToken) {
      const playRes = await playTrackViaLocalEngine(next, true);
      const fullState = await fetchFullState('');
      lastStateObj = fullState;
      broadcastSse({ ok: true, host: os.hostname(), version: VERSION, state: fullState, queueCount: ym.getQueue().length });
      return { queued: next, playRes, state: fullState };
    } else {
      ym.launchOnPc({ trackId: next.id, albumId: next.albumId });
      return { queued: next };
    }
  } finally {
    isAdvancingQueue = false;
  }
}

async function fetchFullState(includeThumbForKey = '') {
  const firstResp = await callBridge({ action: 'state', includeThumb: false });
  const state = firstResp.state || {};

  if (state.thumbKey && state.thumbKey !== cachedThumbKey) {
    const thumbResp = await callBridge({ action: 'state', includeThumb: true });
    cachedThumbKey = thumbResp.state?.thumbKey || state.thumbKey;
    cachedThumbUrl = thumbResp.state?.thumbnail || '';

    // Fallback: if Windows SMTC returned no cover art, fetch HD cover directly from Yandex Music API
    if (!cachedThumbUrl && state.title) {
      try {
        const q = `${state.title} ${state.artist || ''}`.trim();
        const found = await ym.search(q, 0);
        if (found.tracks && found.tracks[0] && found.tracks[0].cover) {
          cachedThumbUrl = found.tracks[0].cover;
        }
      } catch {}
    }
  }

  const out = { ...state };
  if (out.thumbKey && out.thumbKey !== includeThumbForKey) {
    out.thumbnail = cachedThumbUrl;
  } else if (out.thumbKey && out.thumbKey === includeThumbForKey) {
    out.thumbnailUnchanged = true;
    delete out.thumbnail;
  }
  return out;
}

function broadcastSse(payloadObj) {
  if (sseClients.size === 0) return;
  const data = `event: state\ndata: ${JSON.stringify(payloadObj)}\n\n`;
  for (const client of sseClients) {
    try {
      client.write(data);
    } catch {
      sseClients.delete(client);
    }
  }
}

let watcherTimer = null;
function startWatcher() {
  if (watcherTimer) return;
  watcherTimer = setInterval(async () => {
    if (!bridgeReady || sseClients.size === 0) return;
    try {
      const state = await fetchFullState(lastStateObj?.thumbKey || '');
      const compareObj = {
        found: state.found,
        title: state.title,
        artist: state.artist,
        status: state.status,
        volume: state.volume,
        muted: state.muted,
        posSec: Math.floor((state.positionMs || 0) / 1000),
        durationMs: state.durationMs,
        thumbKey: state.thumbKey
      };
      const nextJson = JSON.stringify(compareObj);
      if (nextJson !== lastStateJson) {
        lastStateJson = nextJson;
        lastStateObj = state;
        broadcastSse({ ok: true, host: os.hostname(), version: VERSION, state, queueCount: ym.getQueue().length });
      }

      // Smart Queue auto-advance on track end (works for both MCI local engine and SMTC!)
      const nearEnd = state.found && state.status === 'Playing' && state.durationMs > 10000 && (state.durationMs - state.positionMs <= 1600);
      const localFinished = state.found && state.localEngine && state.ended;
      if ((nearEnd || localFinished) && (ym.getQueue().length > 0 || waveModeActive) && state.thumbKey !== lastAutoAdvanceKey) {
        lastAutoAdvanceKey = state.thumbKey;
        advanceFromQueue().catch((e) => console.error('[AutoAdvance]', e.message));
      }
    } catch {}
  }, 500);
}

function getNetworkAddresses() {
  const nets = os.networkInterfaces();
  const lan = [];
  const hotspot = [];
  const tailscale = [];
  for (const name of Object.keys(nets)) {
    for (const net of nets[name] || []) {
      if (net.family !== 'IPv4' || net.internal) continue;
      if (net.address.startsWith('100.')) {
        tailscale.push({ name, ip: net.address });
      } else if (
        net.address.startsWith('192.168.43.') ||
        net.address.startsWith('172.20.10.') ||
        net.address.startsWith('192.168.137.')
      ) {
        hotspot.push({ name, ip: net.address });
      } else {
        lan.push({ name, ip: net.address });
      }
    }
  }
  return { lan, hotspot, tailscale };
}

function isAuthorized(req, url) {
  if (!config.pinEnabled) return true;
  const supplied = req.headers['x-pin'] || url.searchParams.get('pin') || '';
  return String(supplied) === String(config.pin);
}

function sendJson(res, status, obj) {
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store'
  });
  res.end(JSON.stringify(obj));
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let raw = '';
    req.on('data', (chunk) => {
      raw += chunk;
      if (raw.length > 1024 * 64) {
        reject(new Error('Payload too large'));
        req.destroy();
      }
    });
    req.on('end', () => {
      if (!raw) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch {
        reject(new Error('Invalid JSON'));
      }
    });
    req.on('error', reject);
  });
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);

  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type, X-Pin');
  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    return res.end();
  }

  try {
    if (req.method === 'GET' && url.pathname === '/api/health') {
      return sendJson(res, 200, {
        ok: true,
        version: VERSION,
        bridgeReady,
        uptimeSec: Math.floor((Date.now() - STARTED_AT) / 1000)
      });
    }

    if (req.method === 'GET' && url.pathname === '/api/info') {
      return sendJson(res, 200, {
        ok: true,
        host: os.hostname(),
        version: VERSION,
        port: PORT,
        pinEnabled: !!config.pinEnabled,
        addresses: getNetworkAddresses()
      });
    }

    if (url.pathname.startsWith('/api/') && !isAuthorized(req, url)) {
      return sendJson(res, 401, { ok: false, error: 'Неверный PIN-код', pinRequired: true });
    }

    if (req.method === 'GET' && url.pathname === '/api/state') {
      const clientThumbKey = url.searchParams.get('thumbKey') || '';
      const state = await fetchFullState(clientThumbKey);
      return sendJson(res, 200, {
        ok: true,
        host: os.hostname(),
        version: VERSION,
        state
      });
    }

    if (req.method === 'GET' && url.pathname === '/api/events') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive'
      });
      res.write(': connected\n\n');
      sseClients.add(res);

      // Push initial state right away
      try {
        const state = await fetchFullState('');
        res.write(`event: state\ndata: ${JSON.stringify({ ok: true, host: os.hostname(), version: VERSION, state })}\n\n`);
      } catch {}

      req.on('close', () => {
        sseClients.delete(res);
      });
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/action') {
      const body = await readBody(req);
      const allowed = new Set(['toggle', 'play', 'pause', 'next', 'prev', 'seek', 'volume', 'mute']);
      if (!allowed.has(body.action)) {
        return sendJson(res, 400, { ok: false, error: 'Неизвестное действие' });
      }
      // If user hits Next and local Queue / My Wave has tracks, play next via 320kbps MCI engine!
      if (body.action === 'next' && (ym.getQueue().length > 0 || waveModeActive)) {
        const adv = await advanceFromQueue();
        if (adv) {
          return sendJson(res, 200, { ok: true, queued: adv.queued, state: adv.state, queue: ym.getQueue() });
        }
      }
      // If user hits Prev and we have local playback history, play previous track!
      if (body.action === 'prev' && lastStateObj?.localEngine && playHistory.length > 0) {
        const prevTrack = playHistory.pop();
        if (currentLocalTrack) ym.addToQueue(currentLocalTrack, true);
        const playRes = await playTrackViaLocalEngine(prevTrack, false);
        const fullState = await fetchFullState('');
        lastStateObj = fullState;
        broadcastSse({ ok: true, host: os.hostname(), version: VERSION, state: fullState, queueCount: ym.getQueue().length });
        return sendJson(res, 200, { ok: true, queued: prevTrack, state: fullState, queue: ym.getQueue() });
      }
      // If user hits Play/Toggle and no media session exists, open Yandex Music on PC automatically!
      if ((body.action === 'toggle' || body.action === 'play') && (!lastStateObj || !lastStateObj.found)) {
        try { ym.openApp(); } catch {}
      }
      const resp = await callBridge({ action: body.action, value: body.value });
      if (resp.state) {
        const fullState = await fetchFullState(lastStateObj?.thumbKey || '');
        lastStateObj = fullState;
        broadcastSse({ ok: true, host: os.hostname(), version: VERSION, state: fullState, queueCount: ym.getQueue().length });
      }
      return sendJson(res, 200, resp);
    }

    // ---- Yandex Music API & Smart Queue endpoints (beta 0.7) ----
    if (req.method === 'GET' && url.pathname === '/api/ym/status') {
      const st = await ym.getAccountStatus();
      return sendJson(res, 200, { ok: true, ...st });
    }

    if (req.method === 'POST' && url.pathname === '/api/ym/token') {
      const body = await readBody(req);
      ym.setToken(body.token || '');
      const st = await ym.getAccountStatus();
      return sendJson(res, 200, { ok: true, ...st });
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/search') {
      const q = url.searchParams.get('q') || '';
      const page = Number(url.searchParams.get('page') || 0);
      const data = await ym.search(q, page);
      return sendJson(res, 200, { ok: true, ...data });
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/feed') {
      const data = await ym.getFeed();
      return sendJson(res, 200, { ok: true, ...data });
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/wave') {
      waveModeActive = true;
      const tracks = await ym.getWaveTracks();
      return sendJson(res, 200, { ok: true, tracks });
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/likes') {
      const tracks = await ym.getLikes(150);
      return sendJson(res, 200, { ok: true, tracks });
    }

    if (req.method === 'POST' && url.pathname === '/api/ym/like') {
      const body = await readBody(req);
      const resLike = await ym.setLike(body.trackId, body.albumId, body.liked !== false);
      return sendJson(res, 200, resLike);
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/playlists') {
      const playlists = await ym.getPlaylists();
      return sendJson(res, 200, { ok: true, playlists });
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/playlist') {
      const owner = url.searchParams.get('owner') || '';
      const kind = url.searchParams.get('kind') || '';
      const playlist = await ym.getPlaylistTracks(owner, kind);
      return sendJson(res, 200, { ok: true, playlist });
    }

    if (req.method === 'POST' && url.pathname === '/api/ym/playlist/add') {
      const body = await readBody(req);
      const out = await ym.addToPlaylist(body.kind, body.trackId, body.albumId);
      return sendJson(res, 200, out);
    }

    if (req.method === 'POST' && url.pathname === '/api/ym/play') {
      const body = await readBody(req);
      if (body.fromWave) {
        waveModeActive = true;
      } else {
        waveModeActive = false;
      }
      // Primary: built-in 320kbps Windows MCI engine — plays ANY searched track instantaneously!
      if (config.yandexToken && (body.trackId || body.id)) {
        try {
          const playRes = await playTrackViaLocalEngine(body);
          const fullState = await fetchFullState('');
          lastStateObj = fullState;
          broadcastSse({ ok: true, host: os.hostname(), version: VERSION, state: fullState, queueCount: ym.getQueue().length });
          return sendJson(res, 200, playRes);
        } catch (err) {
          console.error('[LocalEngine] fallback to URI:', err.message);
        }
      }

      // Fallback: open via yandexmusic:// protocol
      const out = ym.launchOnPc(body);
      return sendJson(res, 200, out);
    }

    if (req.method === 'GET' && url.pathname === '/api/ym/devices') {
      const devs = await ynison.getActiveDevices();
      return sendJson(res, 200, { ok: true, ...devs });
    }

    if (req.method === 'POST' && url.pathname === '/api/ym/open-app') {
      return sendJson(res, 200, ym.openApp());
    }

    if (req.method === 'GET' && url.pathname === '/api/queue') {
      return sendJson(res, 200, { ok: true, queue: ym.getQueue() });
    }

    if (req.method === 'POST' && url.pathname === '/api/queue/add') {
      const body = await readBody(req);
      const queue = ym.addToQueue(body.track, !!body.front);
      return sendJson(res, 200, { ok: true, queue });
    }

    if (req.method === 'POST' && url.pathname === '/api/queue/remove') {
      const body = await readBody(req);
      const queue = ym.removeFromQueue(body.index);
      return sendJson(res, 200, { ok: true, queue });
    }

    if (req.method === 'POST' && url.pathname === '/api/queue/clear') {
      const queue = ym.clearQueue();
      return sendJson(res, 200, { ok: true, queue });
    }

    if (req.method === 'POST' && url.pathname === '/api/queue/play-next') {
      const adv = await advanceFromQueue();
      return sendJson(res, 200, { ok: true, queued: adv?.queued || null, state: adv?.state, queue: ym.getQueue() });
    }

    if (req.method === 'GET' && (url.pathname === '/' || url.pathname === '/index.html')) {
      const filePath = path.join(PUBLIC_DIR, 'index.html');
      const html = fs.readFileSync(filePath, 'utf8');
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      return res.end(html);
    }

    sendJson(res, 404, { ok: false, error: 'Not found' });
  } catch (err) {
    sendJson(res, 500, { ok: false, error: err.message });
  }
});

server.listen(PORT, '0.0.0.0', () => {
  const { lan, hotspot, tailscale } = getNetworkAddresses();
  console.log('');
  console.log('===============================================');
  console.log(`  Yandex Music Remote — ПК-агент (${VERSION})`);
  console.log('===============================================');
  console.log(`  На этом ПК:      http://localhost:${PORT}`);
  for (const a of lan) {
    console.log(`  Wi-Fi (LAN):     http://${a.ip}:${PORT}  (${a.name})`);
  }
  for (const a of hotspot) {
    console.log(`  Точка доступа:   http://${a.ip}:${PORT}  (${a.name})`);
  }
  if (tailscale.length) {
    for (const a of tailscale) {
      console.log(`  Tailscale:       http://${a.ip}:${PORT}  (${a.name})`);
    }
  } else {
    console.log('  Tailscale:       не обнаружен');
  }
  if (config.pinEnabled) {
    console.log(`  PIN-код:         ${config.pin}  (защита включена в config.json)`);
  } else {
    console.log('  PIN-код:         выключен (включить: pc-agent/config.json)');
  }
  console.log(`  Автопоиск UDP:   порт ${DISCOVERY_PORT} (Wi-Fi и Точка доступа)`);
  console.log('===============================================');
  console.log('  SSE-поток активен: /api/events');
  console.log('');
});

// UDP discovery responder for automatic connection on Wi-Fi and phone Hotspot
const discoverySocket = dgram.createSocket('udp4');
discoverySocket.on('message', (msg, rinfo) => {
  if (msg.toString('utf8').trim() === 'YM_REMOTE_DISCOVER') {
    const reply = JSON.stringify({
      ok: true,
      service: 'yandex-music-remote',
      host: os.hostname(),
      port: PORT,
      version: VERSION
    });
    discoverySocket.send(reply, rinfo.port, rinfo.address);
  }
});
discoverySocket.on('error', () => {});
discoverySocket.bind(DISCOVERY_PORT, '0.0.0.0');

process.on('SIGINT', () => {
  try { discoverySocket.close(); } catch {}
  ps.kill();
  process.exit(0);
});
process.on('SIGTERM', () => {
  try { discoverySocket.close(); } catch {}
  ps.kill();
  process.exit(0);
});
