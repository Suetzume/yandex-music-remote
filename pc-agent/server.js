const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { spawn } = require('node:child_process');

const PORT = Number(process.env.PORT || 3847);
const PUBLIC_DIR = path.join(__dirname, 'public');
const BRIDGE_SCRIPT = path.join(__dirname, 'bridge.ps1');

let bridgeReady = false;
let reqCounter = 1;
const pending = new Map();
let stdoutBuffer = '';

// Cache last thumbnail per track key so polling stays fast & lightweight
let cachedThumbKey = '';
let cachedThumbUrl = '';

const ps = spawn('powershell.exe', [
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
        continue;
      }
      if (msg.id && pending.has(msg.id)) {
        const { resolve, timer } = pending.get(msg.id);
        clearTimeout(timer);
        pending.delete(msg.id);
        resolve(msg);
      }
    } catch (err) {
      console.error('[SMTC] Ошибка разбора JSON:', err.message, line.slice(0, 120));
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

function getNetworkAddresses() {
  const nets = os.networkInterfaces();
  const lan = [];
  const tailscale = [];
  for (const name of Object.keys(nets)) {
    for (const net of nets[name] || []) {
      if (net.family !== 'IPv4' || net.internal) continue;
      if (net.address.startsWith('100.')) {
        tailscale.push({ name, ip: net.address });
      } else {
        lan.push({ name, ip: net.address });
      }
    }
  }
  return { lan, tailscale };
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

  // CORS for quick local experiments
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    return res.end();
  }

  try {
    if (req.method === 'GET' && url.pathname === '/api/state') {
      const clientThumbKey = url.searchParams.get('thumbKey') || '';
      const firstResp = await callBridge({ action: 'state', includeThumb: false });
      const state = firstResp.state || {};

      // Fetch thumbnail only when track changed
      if (state.thumbKey && state.thumbKey !== cachedThumbKey) {
        const thumbResp = await callBridge({ action: 'state', includeThumb: true });
        cachedThumbKey = thumbResp.state?.thumbKey || state.thumbKey;
        cachedThumbUrl = thumbResp.state?.thumbnail || '';
      }

      if (state.thumbKey && state.thumbKey !== clientThumbKey) {
        state.thumbnail = cachedThumbUrl;
      } else if (state.thumbKey === clientThumbKey) {
        state.thumbnailUnchanged = true;
        delete state.thumbnail;
      }

      return sendJson(res, 200, {
        ok: true,
        host: os.hostname(),
        version: 'бета 0.3',
        state
      });
    }

    if (req.method === 'POST' && url.pathname === '/api/action') {
      const body = await readBody(req);
      const allowed = new Set(['toggle', 'play', 'pause', 'next', 'prev', 'volume', 'mute']);
      if (!allowed.has(body.action)) {
        return sendJson(res, 400, { ok: false, error: 'Неизвестное действие' });
      }
      const resp = await callBridge({ action: body.action, value: body.value });
      return sendJson(res, 200, resp);
    }

    if (req.method === 'GET' && url.pathname === '/api/info') {
      return sendJson(res, 200, {
        ok: true,
        host: os.hostname(),
        version: 'бета 0.3',
        port: PORT,
        addresses: getNetworkAddresses()
      });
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
  const { lan, tailscale } = getNetworkAddresses();
  console.log('');
  console.log('===============================================');
  console.log('  Yandex Music Remote — ПК-агент (бета 0.3)');
  console.log('===============================================');
  console.log(`  На этом ПК:   http://localhost:${PORT}`);
  if (lan.length) {
    for (const a of lan) {
      console.log(`  Wi-Fi (LAN):  http://${a.ip}:${PORT}  (${a.name})`);
    }
  }
  if (tailscale.length) {
    for (const a of tailscale) {
      console.log(`  Tailscale:    http://${a.ip}:${PORT}  (${a.name})`);
    }
  } else {
    console.log('  Tailscale:    не обнаружен (для доступа вне дома)');
  }
  console.log('===============================================');
  console.log('  Открой ссылку на телефоне для быстрой проверки!');
  console.log('');
});

process.on('SIGINT', () => {
  ps.kill();
  process.exit(0);
});
process.on('SIGTERM', () => {
  ps.kill();
  process.exit(0);
});
