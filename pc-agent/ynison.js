// Zero-dependency Ynison (Yandex Music Connect) client using pure Node.js tls + RFC6455 framing.
// Lets us command the official Windows Yandex Music Desktop app to play ANY track/queue instantly!

const tls = require('node:tls');
const crypto = require('node:crypto');

function makeWsFrame(str, opcode = 0x1) {
  const payload = Buffer.from(str, 'utf8');
  const len = payload.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  const mask = crypto.randomBytes(4);
  const masked = Buffer.alloc(len);
  for (let i = 0; i < len; i++) {
    masked[i] = payload[i] ^ mask[i & 3];
  }
  return Buffer.concat([header, mask, masked]);
}

function connectWs({ host, path, token, protoObj, onMessage, onOpen, onClose }) {
  const key = crypto.randomBytes(16).toString('base64');
  const sock = tls.connect(443, host, { servername: host });
  let upgraded = false;
  let buf = Buffer.alloc(0);
  let fragBuf = Buffer.alloc(0);

  sock.on('secureConnect', () => {
    const req = [
      `GET ${path} HTTP/1.1`,
      `Host: ${host}`,
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Key: ${key}`,
      'Sec-WebSocket-Version: 13',
      `Sec-WebSocket-Protocol: Bearer, v2, ${encodeURIComponent(JSON.stringify(protoObj))}`,
      `Authorization: OAuth ${token}`,
      'Origin: https://music.yandex.ru',
      '',
      ''
    ].join('\r\n');
    sock.write(req);
  });

  sock.on('data', (chunk) => {
    buf = Buffer.concat([buf, chunk]);
    if (!upgraded) {
      const idx = buf.indexOf('\r\n\r\n');
      if (idx === -1) return;
      const headers = buf.subarray(0, idx).toString('utf8');
      if (!headers.includes('101')) {
        sock.destroy(new Error('WS upgrade failed: ' + headers.split('\r\n')[0]));
        return;
      }
      upgraded = true;
      buf = buf.subarray(idx + 4);
      if (onOpen) onOpen(sendText, close);
    }

    while (buf.length >= 2) {
      const b0 = buf[0];
      const b1 = buf[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (buf.length < 4) return;
        payloadLen = buf.readUInt16BE(2);
        offset = 4;
      } else if (payloadLen === 127) {
        if (buf.length < 10) return;
        payloadLen = Number(buf.readBigUInt64BE(2));
        offset = 10;
      }

      const maskBytes = masked ? 4 : 0;
      if (buf.length < offset + maskBytes + payloadLen) return;

      let payload = buf.subarray(offset + maskBytes, offset + maskBytes + payloadLen);
      if (masked) {
        const mask = buf.subarray(offset, offset + 4);
        const out = Buffer.alloc(payloadLen);
        for (let i = 0; i < payloadLen; i++) out[i] = payload[i] ^ mask[i & 3];
        payload = out;
      }
      buf = buf.subarray(offset + maskBytes + payloadLen);

      if (opcode === 0x9) {
        // Ping -> Pong
        sock.write(makeWsFrame('', 0xA));
      } else if (opcode === 0x8) {
        sock.end();
        return;
      } else if (opcode === 0x1 || opcode === 0x0) {
        fragBuf = Buffer.concat([fragBuf, payload]);
        if (fin) {
          const text = fragBuf.toString('utf8');
          fragBuf = Buffer.alloc(0);
          if (onMessage) onMessage(text, sendText, close);
        }
      }
    }
  });

  function sendText(str) {
    if (!sock.destroyed && upgraded) {
      sock.write(makeWsFrame(str, 0x1));
    }
  }

  function close() {
    if (!sock.destroyed) {
      try { sock.end(); } catch {}
    }
  }

  sock.on('close', () => { if (onClose) onClose(); });
  sock.on('error', () => { if (onClose) onClose(); });

  return { sendText, close };
}

class YnisonClient {
  constructor(getToken) {
    this.getToken = getToken;
    this.deviceId = 'ymremote-pc-' + crypto.randomBytes(6).toString('hex');
  }

  async getRedirect(token) {
    return new Promise((resolve, reject) => {
      let done = false;
      const timer = setTimeout(() => {
        if (!done) { done = true; conn.close(); reject(new Error('Ynison redirect timeout')); }
      }, 6000);

      const conn = connectWs({
        host: 'ynison.music.yandex.ru',
        path: '/redirector.YnisonRedirectService/GetRedirectToYnison',
        token,
        protoObj: {
          'Ynison-Device-Id': this.deviceId,
          'Ynison-Device-Info': JSON.stringify({ app_name: 'Chrome', type: 1 })
        },
        onMessage: (text, _send, close) => {
          if (done) return;
          done = true;
          clearTimeout(timer);
          close();
          try {
            const json = JSON.parse(text);
            if (!json.host || !json.redirect_ticket) {
              return reject(new Error('Invalid Ynison redirect response'));
            }
            resolve(json);
          } catch (e) {
            reject(e);
          }
        },
        onClose: () => {
          if (!done) {
            done = true;
            clearTimeout(timer);
            reject(new Error('Ynison redirect closed'));
          }
        }
      });
    });
  }

  async withStateSession(fn) {
    const token = String(this.getToken() || '').trim();
    if (!token) throw new Error('Нужен токен Яндекс.Музыки для мгновенного запуска треков');
    const redirect = await this.getRedirect(token);

    return new Promise((resolve, reject) => {
      let done = false;
      let latestState = null;

      const finish = (err, val) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        conn.close();
        if (err) reject(err); else resolve(val);
      };

      const timer = setTimeout(() => {
        finish(new Error('Ynison state timeout'));
      }, 8000);

      let handled = false;
      const conn = connectWs({
        host: redirect.host,
        path: '/ynison_state.YnisonStateService/PutYnisonState',
        token,
        protoObj: {
          'Ynison-Device-Id': this.deviceId,
          'Ynison-Device-Info': JSON.stringify({ app_name: 'Chrome', type: 1 }),
          'Ynison-Redirect-Ticket': redirect.redirect_ticket
        },
        onOpen: (sendText) => {
          // Send minimal initial empty player state to receive the current active device state
          const initMsg = {
            update_full_state: {
              player_state: {
                status: {
                  duration_ms: '0',
                  paused: true,
                  playback_speed: 1,
                  progress_ms: '0',
                  version: { device_id: this.deviceId, version: String(Date.now()), timestamp_ms: '0' }
                },
                player_queue: {
                  current_playable_index: -1,
                  entity_id: '',
                  entity_type: 'VARIOUS',
                  playable_list: [],
                  options: { repeat_mode: 'NONE' },
                  entity_context: 'BASED_ON_ENTITY_BY_DEFAULT',
                  version: { device_id: this.deviceId, version: String(Date.now()), timestamp_ms: '0' },
                  from_optional: ''
                }
              },
              device: {
                capabilities: { can_be_player: false, can_be_remote_controller: true, volume_granularity: 16 },
                info: { device_id: this.deviceId, type: 'WEB', title: 'YandexMusicRemote', app_name: 'YandexMusicRemote' },
                volume_info: { volume: 1 },
                is_shadow: true
              },
              is_currently_active: false
            },
            rid: crypto.randomUUID(),
            player_action_timestamp_ms: String(Date.now()),
            activity_interception_type: 'DO_NOT_INTERCEPT_BY_DEFAULT'
          };
          sendText(JSON.stringify(initMsg));
        },
        onMessage: async (text, sendText) => {
          try {
            const msg = JSON.parse(text);
            if (!handled && msg.player_state) {
              handled = true;
              latestState = msg;
              const result = await fn(msg, sendText);
              // Give server a moment to deliver the update to the desktop app
              setTimeout(() => finish(null, result), 500);
            }
          } catch (e) {
            finish(e);
          }
        },
        onClose: () => {
          if (!done) finish(latestState ? null : new Error('Ynison connection closed'), latestState);
        }
      });
    });
  }

  async getActiveDevices() {
    return this.withStateSession(async (state) => {
      return {
        activeDeviceId: state.active_device_id_optional || '',
        devices: (state.devices || []).map((d) => ({
          id: d.info?.device_id,
          title: d.info?.title || d.info?.app_name,
          type: d.info?.type,
          isOffline: !!d.is_offline,
          isShadow: !!d.is_shadow
        })),
        currentTrack: state.player_state?.player_queue?.playable_list?.[
          state.player_state?.player_queue?.current_playable_index
        ] || null
      };
    });
  }

  async playTrack(track) {
      const playable = {
      playable_id: String(track.trackId || track.id),
      playable_type: 'TRACK',
      from: 'search',
      title: String(track.title || '')
    };
    if (track.albumId) {
      playable.album_id_optional = String(track.albumId);
    }

    return this.withStateSession(async (state, sendText) => {
      const nowMs = String(Date.now());
      const activeId = state.active_device_id_optional || '';
      const queue = state.player_state?.player_queue || {};
      const status = state.player_state?.status || {};
      const existingList = Array.isArray(queue.playable_list) ? queue.playable_list : [];
      const curIdx = Number(queue.current_playable_index ?? -1);

      // Ynison ignores updates whose version <= current version (64-bit integer!).
      const nextVer = (vObj) => {
        const prev = vObj?.version ? BigInt(String(vObj.version)) : 0n;
        const candidate = BigInt(nowMs) * 1000000n;
        return (candidate > prev ? candidate : prev + 1n).toString();
      };

      const newList = [playable];
      if (curIdx >= 0 && curIdx + 1 < existingList.length) {
        newList.push(...existingList.slice(curIdx + 1, curIdx + 6));
      }

      const targetDeviceId = status.version?.device_id || activeId || this.deviceId;
      const cmd = {
        update_player_state: {
          player_queue: {
            current_playable_index: 0,
            entity_id: track.albumId ? String(track.albumId) : String(playable.playable_id),
            entity_type: track.albumId ? 'ALBUM' : 'VARIOUS',
            playable_list: newList,
            options: queue.options || { repeat_mode: 'NONE' },
            entity_context: 'BASED_ON_ENTITY_BY_DEFAULT',
            version: { device_id: targetDeviceId, version: nextVer(queue.version), timestamp_ms: nowMs },
            from_optional: 'search'
          },
          status: {
            duration_ms: String(track.durationMs || 0),
            paused: false,
            playback_speed: 1,
            progress_ms: '0',
            version: { device_id: targetDeviceId, version: nextVer(status.version), timestamp_ms: nowMs }
          }
        },
        rid: crypto.randomUUID(),
        player_action_timestamp_ms: nowMs,
        activity_interception_type: 'DO_NOT_INTERCEPT_BY_DEFAULT'
      };

      sendText(JSON.stringify(cmd));
      return { ok: true, method: 'ynison', activeDeviceId: activeId, trackId: playable.playable_id };
    });
  }
}

module.exports = { YnisonClient };
