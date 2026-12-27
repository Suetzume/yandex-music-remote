// Zero-dependency Yandex Music REST client + local queue + yandexmusic:// launcher
const { spawn } = require('node:child_process');
const crypto = require('node:crypto');

const API_BASE = 'https://api.music.yandex.net';
const CLIENT_HEADER = 'YandexMusicAndroid/24023621';

function coverUrlFromUri(uri, size = '400x400') {
  if (!uri) return '';
  return 'https://' + String(uri).replace('%%', size);
}

function normalizeTrack(t) {
  if (!t || !t.id) return null;
  const albums = Array.isArray(t.albums) ? t.albums : [];
  const primaryAlbum = albums[0] || {};
  const artists = Array.isArray(t.artists) ? t.artists.map((a) => a.name).filter(Boolean).join(', ') : '';
  return {
    id: String(t.id),
    albumId: primaryAlbum.id ? String(primaryAlbum.id) : '',
    title: t.title || 'Без названия',
    artist: artists || 'Неизвестный исполнитель',
    album: primaryAlbum.title || '',
    durationMs: Number(t.durationMs || 0),
    cover: coverUrlFromUri(t.coverUri || primaryAlbum.coverUri || t.ogImage, '400x400'),
    coverSmall: coverUrlFromUri(t.coverUri || primaryAlbum.coverUri || t.ogImage, '100x100')
  };
}

class YandexMusicClient {
  constructor(getConfig, saveConfig) {
    this.getConfig = getConfig;
    this.saveConfig = saveConfig;
    this.account = null;
    this.queue = [];
    this.feedCache = null;
    this.feedCacheAt = 0;
  }

  getToken() {
    return String(this.getConfig().yandexToken || '').trim();
  }

  setToken(token) {
    const clean = String(token || '').trim();
    const cfg = this.getConfig();
    cfg.yandexToken = clean;
    this.saveConfig(cfg);
    this.account = null;
    this.feedCache = null;
    this.feedCacheAt = 0;
    return clean.length > 0;
  }

  async api(endpoint, opts = {}) {
    const token = this.getToken();
    const headers = {
      'Accept': 'application/json',
      'Accept-Language': 'ru',
      'X-Yandex-Music-Client': CLIENT_HEADER,
      ...(opts.headers || {})
    };
    if (token) {
      headers['Authorization'] = `OAuth ${token}`;
    }

    const url = endpoint.startsWith('http') ? endpoint : `${API_BASE}${endpoint}`;
    const res = await fetch(url, {
      method: opts.method || 'GET',
      headers,
      body: opts.body,
      signal: AbortSignal.timeout(8000)
    });

    const text = await res.text();
    let json;
    try {
      json = JSON.parse(text);
    } catch {
      throw new Error(`Yandex API HTTP ${res.status}`);
    }
    if (!res.ok) {
      const msg = json?.error?.message || json?.error?.name || `HTTP ${res.status}`;
      const err = new Error(msg);
      err.status = res.status;
      throw err;
    }
    return json.result !== undefined ? json.result : json;
  }

  async getAccountStatus() {
    const hasToken = this.getToken().length > 0;
    if (!hasToken) {
      return { configured: false, authorized: false, user: null };
    }
    try {
      const res = await this.api('/account/status');
      const acc = res?.account || {};
      this.account = {
        uid: acc.uid,
        login: acc.login || '',
        displayName: acc.displayName || acc.fullName || acc.login || 'Пользователь'
      };
      return { configured: true, authorized: true, user: this.account };
    } catch (err) {
      return { configured: true, authorized: false, error: err.message, user: null };
    }
  }

  async ensureUid() {
    if (this.account?.uid) return this.account.uid;
    const status = await this.getAccountStatus();
    if (!status.authorized || !status.user?.uid) {
      throw new Error('Нужен токен Яндекс.Музыки (Настройки -> Токен)');
    }
    return status.user.uid;
  }

  async search(query, page = 0) {
    const q = String(query || '').trim();
    if (!q) return { tracks: [], best: null };
    const qs = new URLSearchParams({
      text: q,
      type: 'track',
      page: String(page),
      nocorrect: 'false'
    });
    const res = await this.api(`/search?${qs.toString()}`);
    const rawTracks = res?.tracks?.results || [];
    const tracks = rawTracks.map(normalizeTrack).filter(Boolean);
    const best = res?.best?.type === 'track' ? normalizeTrack(res.best.result) : null;
    return { tracks, best, total: res?.tracks?.total || tracks.length };
  }

  async getFeed() {
    if (this.feedCache && Date.now() - this.feedCacheAt < 5 * 60 * 1000) {
      return this.feedCache;
    }

    const uid = this.getToken() ? await this.ensureUid().catch(() => null) : null;
    if (!uid) {
      // Fast public chart (works immediately without login!)
      const chart = await this.api('/landing3/chart/russia');
      const items = (chart?.chart?.tracks || []).slice(0, 30).map((it) => normalizeTrack(it.track || it)).filter(Boolean);
      const result = {
        authorized: false,
        title: 'Чарт и популярное сейчас',
        waveAvailable: false,
        playlists: [],
        tracks: items
      };
      this.feedCache = result;
      this.feedCacheAt = Date.now();
      return result;
    }

    const [feed, likesData] = await Promise.all([
      this.api('/feed').catch(() => null),
      this.api(`/users/${uid}/likes/tracks?if-modified-since-revision=0`).catch(() => null)
    ]);

    const generated = [];
    for (const gp of (feed?.generatedPlaylists || [])) {
      const p = gp.data;
      if (!p) continue;
      generated.push({
        uid: p.owner?.uid || uid,
        kind: p.kind,
        title: p.title || gp.type || 'Подборка',
        description: p.description || '',
        trackCount: p.trackCount || 0,
        cover: coverUrlFromUri(p.cover?.uri || (p.cover?.itemsUri && p.cover.itemsUri[0]) || p.ogImage, '300x300')
      });
    }

    const likeIds = (likesData?.library?.tracks || []).slice(0, 12).map((t) => `${t.id}:${t.albumId || ''}`).filter((x) => !x.endsWith(':'));
    let tracks = [];
    if (likeIds.length > 0) {
      // Try recommendations based on recent liked tracks
      const firstId = (likesData?.library?.tracks || [])[0]?.id;
      if (firstId) {
        try {
          const sim = await this.api(`/tracks/${firstId}/similar`);
          tracks = (sim?.similarTracks || []).slice(0, 25).map(normalizeTrack).filter(Boolean);
        } catch {}
      }
    }

    if (tracks.length === 0) {
      try {
        const chart = await this.api('/landing3/chart/world');
        tracks = (chart?.chart?.tracks || []).slice(0, 25).map((it) => normalizeTrack(it.track || it)).filter(Boolean);
      } catch {}
    }

    const result = {
      authorized: true,
      title: 'Моя волна и рекомендации',
      waveAvailable: true,
      playlists: generated,
      tracks
    };
    this.feedCache = result;
    this.feedCacheAt = Date.now();
    return result;
  }

  async getWaveTracks() {
    // Rotor personal wave tracks ("Моя волна")
    const res = await this.api('/rotor/station/user:onyourwave/tracks');
    const seq = res?.sequence || [];
    return seq.map((item) => normalizeTrack(item.track)).filter(Boolean);
  }

  async getLikes(limit = 100) {
    const uid = await this.ensureUid();
    const res = await this.api(`/users/${uid}/likes/tracks`);
    const refs = (res?.library?.tracks || []).slice(0, limit);
    if (refs.length === 0) return [];
    const ids = refs.map((r) => (r.albumId ? `${r.id}:${r.albumId}` : String(r.id)));
    const form = new URLSearchParams({ 'track-ids': ids.join(','), 'with-positions': 'false' });
    const full = await this.api('/tracks', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: form.toString()
    });
    return (Array.isArray(full) ? full : []).map(normalizeTrack).filter(Boolean);
  }

  async setLike(trackId, albumId, liked) {
    const uid = await this.ensureUid();
    const ref = albumId ? `${trackId}:${albumId}` : String(trackId);
    const form = new URLSearchParams({ 'track-ids': ref });
    const path = liked
      ? `/users/${uid}/likes/tracks/add-multiple`
      : `/users/${uid}/likes/tracks/remove`;
    await this.api(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: form.toString()
    });
    return { ok: true, liked: !!liked };
  }

  async getPlaylists() {
    const uid = await this.ensureUid();
    const res = await this.api(`/users/${uid}/playlists/list`);
    const list = Array.isArray(res) ? res : [];
    return list.map((p) => ({
      uid: p.owner?.uid || uid,
      kind: p.kind,
      title: p.title || 'Плейлист',
      description: p.description || '',
      trackCount: p.trackCount || 0,
      revision: p.revision || 0,
      cover: coverUrlFromUri(p.cover?.uri || (p.cover?.itemsUri && p.cover.itemsUri[0]) || p.ogImage, '300x300')
    }));
  }

  async getPlaylistTracks(ownerUid, kind) {
    const uid = ownerUid || await this.ensureUid();
    const res = await this.api(`/users/${uid}/playlists/${kind}`);
    const tracks = (res?.tracks || []).map((it) => normalizeTrack(it.track || it)).filter(Boolean);
    return {
      uid: res?.owner?.uid || uid,
      kind: res?.kind || kind,
      title: res?.title || 'Плейлист',
      trackCount: res?.trackCount || tracks.length,
      revision: res?.revision || 0,
      cover: coverUrlFromUri(res?.cover?.uri || (res?.cover?.itemsUri && res?.cover.itemsUri[0]) || res?.ogImage, '300x300'),
      tracks
    };
  }

  async addToPlaylist(kind, trackId, albumId) {
    const uid = await this.ensureUid();
    const meta = await this.api(`/users/${uid}/playlists/${kind}`);
    const revision = meta?.revision ?? 0;
    const diff = JSON.stringify([
      {
        op: 'insert',
        at: 0,
        tracks: [{ id: String(trackId), albumId: albumId ? String(albumId) : undefined }]
      }
    ]);
    const form = new URLSearchParams({
      diff,
      revision: String(revision)
    });
    await this.api(`/users/${uid}/playlists/${kind}/change-relative`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: form.toString()
    });
    return { ok: true, kind, title: meta?.title || 'Плейлист' };
  }

  // Resolve direct 320kbps (or best MP3) playable stream URL using user's OAuth token
  async getStreamUrl(trackId) {
    const id = String(trackId || '').trim();
    if (!id) throw new Error('Не указан trackId');
    const infoList = await this.api(`/tracks/${encodeURIComponent(id)}/download-info`);
    const list = Array.isArray(infoList) ? infoList : [];
    const mp3s = list.filter((x) => x.codec === 'mp3' && x.downloadInfoUrl);
    if (mp3s.length === 0) throw new Error('Не удалось получить MP3-поток для этого трека');
    mp3s.sort((a, b) => Number(b.bitrateInKbps || 0) - Number(a.bitrateInKbps || 0));
    const best = mp3s[0];

    const xmlRes = await fetch(best.downloadInfoUrl, { signal: AbortSignal.timeout(8000) });
    if (!xmlRes.ok) throw new Error(`downloadInfoUrl HTTP ${xmlRes.status}`);
    const xml = await xmlRes.text();
    const tag = (name) => {
      const m = xml.match(new RegExp(`<${name}>([^<]*)</${name}>`));
      return m ? m[1].trim() : '';
    };
    const host = tag('host');
    const path = tag('path');
    const ts = tag('ts');
    const s = tag('s');
    if (!host || !path || !ts || !s) throw new Error('Неверный формат download-info XML');

    const sign = crypto
      .createHash('md5')
      .update('XGRlBW9FXlekgbPrRHuSiA' + path.slice(1) + s)
      .digest('hex');

    return {
      url: `https://${host}/get-mp3/${sign}/${ts}${path}`,
      bitrate: Number(best.bitrateInKbps || 0),
      codec: best.codec
    };
  }

  openApp() {
    const child = spawn('rundll32.exe', ['url.dll,FileProtocolHandler', 'yandexmusic://'], {
      detached: true,
      stdio: 'ignore'
    });
    child.unref();
    return { ok: true, uri: 'yandexmusic://' };
  }

  // Launch track / album / playlist directly in the official Windows Yandex Music app
  launchOnPc({ trackId, albumId, playlistOwner, playlistKind }) {
    let uri = '';
    if (trackId && albumId) {
      uri = `yandexmusic://album/${encodeURIComponent(albumId)}/track/${encodeURIComponent(trackId)}?play=true`;
    } else if (trackId) {
      uri = `yandexmusic://track/${encodeURIComponent(trackId)}?play=true`;
    } else if (playlistOwner && playlistKind) {
      uri = `yandexmusic://users/${encodeURIComponent(playlistOwner)}/playlists/${encodeURIComponent(playlistKind)}?play=true`;
    } else {
      throw new Error('Не указан трек или плейлист');
    }

    // Safely invoke Windows protocol handler without shell injection
    const child = spawn('rundll32.exe', ['url.dll,FileProtocolHandler', uri], {
      detached: true,
      stdio: 'ignore'
    });
    child.unref();
    return { ok: true, uri };
  }

  // Local Queue (Spotify Connect style)
  getQueue() {
    return this.queue;
  }

  addToQueue(track, front = false) {
    if (!track || !track.id) return this.queue;
    const clean = {
      id: String(track.id),
      albumId: track.albumId ? String(track.albumId) : '',
      title: String(track.title || 'Без названия'),
      artist: String(track.artist || ''),
      cover: String(track.cover || track.coverSmall || ''),
      durationMs: Number(track.durationMs || 0)
    };
    if (front) {
      this.queue.unshift(clean);
    } else {
      this.queue.push(clean);
    }
    return this.queue;
  }

  removeFromQueue(index) {
    const i = Number(index);
    if (i >= 0 && i < this.queue.length) {
      this.queue.splice(i, 1);
    }
    return this.queue;
  }

  clearQueue() {
    this.queue = [];
    return this.queue;
  }

  popNextFromQueue() {
    if (this.queue.length === 0) return null;
    return this.queue.shift();
  }

  playNextFromQueue() {
    const next = this.popNextFromQueue();
    if (!next) return null;
    this.launchOnPc({ trackId: next.id, albumId: next.albumId });
    return next;
  }
}

module.exports = { YandexMusicClient };
