const { app, BrowserWindow, dialog, ipcMain } = require('electron');
const fs = require('fs');
const path = require('path');
const http = require('http');
const https = require('https');
const { execFile } = require('child_process');
const crypto = require('crypto');
const { parseAudioArgs, isAudioPath, registryAddCommands, registryRemoveCommands, registryQueryCommand, parseRegisteredExePath, decideAssocAction } = require('./assoc');

let win = null;
let audioPort = 0;
const audioToken = crypto.randomBytes(32).toString('hex'); // per-launch, never persisted
let rendererReady = false;
let pendingOpenFile = null; // audio path waiting for renderer

function queueOpenFile(file) {
  if (!isAudioPath(file)) return;
  const abs = path.resolve(file);
  if (win && !win.isDestroyed() && rendererReady) {
    try { win.webContents.send('open-file-path', abs); } catch { pendingOpenFile = abs; }
  } else {
    pendingOpenFile = abs;
  }
  if (win && !win.isDestroyed()) {
    if (win.isMinimized()) win.restore();
    win.show();
    win.focus();
  }
}

// macOS: Finder "Open With" / double-click delivers via open-file
// (can fire before ready, so register immediately).
app.on('open-file', (e, file) => {
  e.preventDefault();
  queueOpenFile(file);
});

// Single instance: second launch (e.g. double-clicking another file)
// forwards its argv to the running instance.
if (process.platform === 'win32') { try { app.setAppUserModelId('SpaceKaraDAP'); } catch {} }
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', (_e, argv) => {
    const files = parseAudioArgs(argv);
    if (files.length) queueOpenFile(files[0]);
    else if (win && !win.isDestroyed()) { if (win.isMinimized()) win.restore(); win.show(); win.focus(); }
  });
  // Initial launch argv (Windows double-click / command line)
  const initial = parseAudioArgs(process.argv);
  if (initial.length) pendingOpenFile = path.resolve(initial[0]);
}

const userData = () => app.getPath('userData');
const configPath = () => path.join(userData(), 'config.json');
const indexPath = () => path.join(userData(), 'index.json');
const lyricsPath = () => path.join(userData(), 'lyrics-cache.json');
const resumeQueuePath = () => path.join(userData(), 'resume-queue.json');
const resumeStatePath = () => path.join(userData(), 'resume-state.json');

function readJson(p, fallback) {
  try { return JSON.parse(fs.readFileSync(p, 'utf8')); } catch { return fallback; }
}
function writeJson(p, obj) {
  try { fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, JSON.stringify(obj)); } catch {}
}

// ---------- local audio server (range + CORS for WebAudio analyser) ----------
// Hardened: per-launch random token required, audio-extension whitelist,
// and CORS restricted to the app's opaque file:// origin ("null").
// Requests carrying any other Origin (e.g. a website) are rejected.
function tokenOk(given) {
  if (typeof given !== 'string') return false;
  const a = Buffer.from(given);
  const b = Buffer.from(audioToken);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}
function startAudioServer() {
  return new Promise((resolve) => {
    const server = http.createServer((req, res) => {
      const deny = (code) => { res.writeHead(code); res.end(); };
      try {
        const u = new URL(req.url, 'http://127.0.0.1');
        if (u.pathname !== '/audio') return deny(404);
        const origin = req.headers.origin;
        if (origin !== undefined && origin !== 'null') return deny(403);
        if (!tokenOk(u.searchParams.get('t'))) return deny(403);
        const file = u.searchParams.get('p');
        if (!isAudioPath(file)) return deny(403);
        let stat;
        try { stat = fs.statSync(file); } catch { return deny(404); }
        if (!stat.isFile()) return deny(404);
        const type = ({ flac: 'audio/flac', m4a: 'audio/mp4', aac: 'audio/aac', ogg: 'audio/ogg', oga: 'audio/ogg', opus: 'audio/ogg; codecs=opus', wav: 'audio/wav', webm: 'audio/webm' })[(file.split('.').pop() || '').toLowerCase()] || 'audio/mpeg';
        const range = req.headers.range;
        const headers = {
          'Content-Type': type,
          'Access-Control-Allow-Origin': 'null',
          'Vary': 'Origin',
          'Accept-Ranges': 'bytes',
        };
        if (range) {
          const m = /bytes=(\d*)-(\d*)/.exec(range);
          let start = m && m[1] ? parseInt(m[1], 10) : 0;
          let end = m && m[2] ? parseInt(m[2], 10) : stat.size - 1;
          if (isNaN(start) || start < 0) start = 0;
          if (isNaN(end) || end >= stat.size) end = stat.size - 1;
          if (start > end) return deny(416);
          headers['Content-Range'] = `bytes ${start}-${end}/${stat.size}`;
          headers['Content-Length'] = end - start + 1;
          res.writeHead(206, headers);
          fs.createReadStream(file, { start, end }).pipe(res);
        } else {
          headers['Content-Length'] = stat.size;
          res.writeHead(200, headers);
          fs.createReadStream(file).pipe(res);
        }
      } catch (e) {
        if (!res.headersSent) res.writeHead(500);
        res.end();
      }
    });
    server.listen(0, '127.0.0.1', () => { audioPort = server.address().port; resolve(); });
  });
}

// ---------- folder scan ----------
async function scanFolder(root, onProgress) {
  const songs = [];
  const stack = [''];
  let scannedDirs = 0;
  while (stack.length) {
    const rel = stack.pop();
    let entries;
    try {
      entries = await fs.promises.readdir(path.join(root, rel), { withFileTypes: true });
    } catch { continue; }
    scannedDirs++;
    for (const e of entries) {
      const childRel = rel ? rel + '/' + e.name : e.name;
      if (e.isDirectory()) stack.push(childRel);
      else if (/\.(mp3|flac|m4a|aac|ogg|oga|opus|wav|webm)$/i.test(e.name)) songs.push(childRel);
    }
    if (onProgress && scannedDirs % 50 === 0) onProgress(songs.length);
  }
  songs.sort((a, b) => a.localeCompare(b, 'ja'));
  return songs;
}

// ---------- tag reading (ID3v2 / FLAC vorbis / MP4 atoms), header only ----------
function decodeId3Text(buf) {
  if (!buf.length) return '';
  const enc = buf[0];
  const body = buf.subarray(1);
  try {
    if (enc === 3) return body.toString('utf8').replace(/\0.*$/s, '');
    if (enc === 1) {
      // UTF-16 with BOM
      if (body[0] === 0xff && body[1] === 0xfe) return body.subarray(2).toString('utf16le').replace(/\0.*$/s, '');
      if (body[0] === 0xfe && body[1] === 0xff) {
        const swapped = Buffer.alloc(body.length - 2);
        for (let i = 2; i + 1 < body.length; i += 2) { swapped[i - 2] = body[i + 1]; swapped[i - 1] = body[i]; }
        return swapped.toString('utf16le').replace(/\0.*$/s, '');
      }
      return body.toString('utf16le').replace(/\0.*$/s, '');
    }
    if (enc === 2) {
      const swapped = Buffer.alloc(body.length);
      for (let i = 0; i + 1 < body.length; i += 2) { swapped[i] = body[i + 1]; swapped[i + 1] = body[i]; }
      return swapped.toString('utf16le').replace(/\0.*$/s, '');
    }
    return body.toString('latin1').replace(/\0.*$/s, '');
  } catch { return ''; }
}

function parseId3(fd, base = 0) {
  const head = Buffer.alloc(10);
  if (fs.readSync(fd, head, 0, 10, base) < 10) return null;
  if (head.toString('latin1', 0, 3) !== 'ID3') return null;
  const ver = head[3];
  const size = ((head[6] & 0x7f) << 21) | ((head[7] & 0x7f) << 14) | ((head[8] & 0x7f) << 7) | (head[9] & 0x7f);
  const tagSize = Math.min(size, 4 * 1024 * 1024);
  const buf = Buffer.alloc(tagSize);
  fs.readSync(fd, buf, 0, tagSize, base + 10);
  const out = {};
  let off = 0;
  while (off + 10 <= buf.length) {
    const id = buf.toString('latin1', off, off + 4);
    if (!/^[A-Z0-9]{4}$/.test(id)) break;
    let frameSize;
    if (ver >= 4) frameSize = ((buf[off + 4] & 0x7f) << 21) | ((buf[off + 5] & 0x7f) << 14) | ((buf[off + 6] & 0x7f) << 7) | (buf[off + 7] & 0x7f);
    else frameSize = buf.readUInt32BE(off + 4);
    if (frameSize <= 0 || off + 10 + frameSize > buf.length + 10) break;
    const frame = buf.subarray(off + 10, Math.min(off + 10 + frameSize, buf.length));
    if (id === 'TIT2') out.title = decodeId3Text(frame);
    else if (id === 'TPE1') out.artist = decodeId3Text(frame);
    else if (id === 'TALB') out.album = decodeId3Text(frame);
    off += 10 + frameSize;
  }
  return out;
}

function parseFlac(fd) {
  const head = Buffer.alloc(4);
  if (fs.readSync(fd, head, 0, 4, 0) < 4 || head.toString('latin1') !== 'fLaC') return null;
  const out = {};
  let pos = 4;
  for (let i = 0; i < 32; i++) {
    const bh = Buffer.alloc(4);
    if (fs.readSync(fd, bh, 0, 4, pos) < 4) break;
    const last = (bh[0] & 0x80) !== 0;
    const type = bh[0] & 0x7f;
    const len = (bh[1] << 16) | (bh[2] << 8) | bh[3];
    if (type === 4 && len < 8 * 1024 * 1024) {
      const buf = Buffer.alloc(len);
      fs.readSync(fd, buf, 0, len, pos + 4);
      let o = 0;
      const vendorLen = buf.readUInt32LE(o); o += 4 + vendorLen;
      const count = buf.readUInt32LE(o); o += 4;
      for (let c = 0; c < count && o + 4 <= buf.length; c++) {
        const elen = buf.readUInt32LE(o); o += 4;
        const entry = buf.toString('utf8', o, Math.min(o + elen, buf.length));
        o += elen;
        const eq = entry.indexOf('=');
        if (eq > 0) {
          const k = entry.slice(0, eq).toUpperCase();
          const v = entry.slice(eq + 1);
          if (k === 'TITLE') out.title = v;
          else if (k === 'ARTIST') out.artist = v;
          else if (k === 'ALBUM') out.album = v;
        }
      }
    }
    pos += 4 + len;
    if (last) break;
  }
  return out;
}


// ---------- MP4/M4A atoms (moov>udta>meta>ilst: ©nam/©ART/©alb/covr) ----------
function mp4Boxes(fd, start, end) {
  const boxes = [];
  let pos = start;
  while (pos + 8 <= end && boxes.length < 512) {
    const head = Buffer.alloc(16);
    const got = fs.readSync(fd, head, 0, Math.min(16, end - pos), pos);
    if (got < 8) break;
    let size = head.readUInt32BE(0);
    const type = head.toString('latin1', 4, 8);
    let header = 8;
    if (size === 1) { // 64-bit largesize
      if (got < 16) break;
      size = Number(head.readBigUInt64BE(8));
      header = 16;
    } else if (size === 0) size = end - pos; // to EOF / parent end
    if (size < header || pos + size > end + 8) break;
    boxes.push({ type, start: pos, size: Math.min(size, end - pos), header });
    pos += size;
  }
  return boxes;
}
function mp4FindIlst(fd, fileSize) {
  const moov = mp4Boxes(fd, 0, fileSize).find((b) => b.type === 'moov');
  if (!moov) return null;
  const udta = mp4Boxes(fd, moov.start + moov.header, moov.start + moov.size)
    .find((b) => b.type === 'udta');
  if (!udta) return null;
  const meta = mp4Boxes(fd, udta.start + udta.header, udta.start + udta.size)
    .find((b) => b.type === 'meta');
  if (!meta) return null;
  // meta is a FullBox: 4 bytes version/flags before child boxes
  return mp4Boxes(fd, meta.start + meta.header + 4, meta.start + meta.size)
    .find((b) => b.type === 'ilst') || null;
}
function mp4IlstItems(fd) {
  const fileSize = fs.fstatSync(fd).size;
  const ilst = mp4FindIlst(fd, fileSize);
  if (!ilst) return [];
  return mp4Boxes(fd, ilst.start + ilst.header, ilst.start + ilst.size);
}
function mp4DataPayload(fd, item) {
  const data = mp4Boxes(fd, item.start + item.header, item.start + item.size)
    .find((b) => b.type === 'data');
  if (!data || data.size < data.header + 8) return null;
  const len = data.size - data.header - 8; // type(4)+locale(4)
  if (len <= 0 || len > 16 * 1024 * 1024) return null;
  const head = Buffer.alloc(8);
  fs.readSync(fd, head, 0, 8, data.start + data.header);
  const buf = Buffer.alloc(len);
  fs.readSync(fd, buf, 0, len, data.start + data.header + 8);
  return { dataType: head.readUInt32BE(0), buf };
}
function parseMp4(fd) {
  const out = {};
  for (const item of mp4IlstItems(fd)) {
    const key = { '\xa9nam': 'title', '\xa9ART': 'artist', aART: 'artist', '\xa9alb': 'album' }[item.type];
    if (!key || out[key]) continue;
    const d = mp4DataPayload(fd, item);
    if (d && d.buf.length) out[key] = d.buf.toString('utf8').replace(/\0.*$/s, '');
  }
  return out;
}
function readMp4Cover(fd) {
  for (const item of mp4IlstItems(fd)) {
    if (item.type !== 'covr') continue;
    const d = mp4DataPayload(fd, item);
    if (!d || d.buf.length <= 1000) continue;
    const mime = d.dataType === 14 ? 'image/png' : 'image/jpeg'; // 13=jpeg, 14=png
    if (mimeExt(mime)) return { mime, data: d.buf };
  }
  return null;
}


// ---------- OGG/Opus vorbis comments + WAV RIFF INFO (best effort) ----------
function parseVorbisCommentBuf(buf, out) {
  // buf starts at vendor-length field
  try {
    let o = 0;
    const vendorLen = buf.readUInt32LE(o); o += 4 + vendorLen;
    const count = buf.readUInt32LE(o); o += 4;
    for (let c = 0; c < count && o + 4 <= buf.length; c++) {
      const elen = buf.readUInt32LE(o); o += 4;
      const entry = buf.toString('utf8', o, Math.min(o + elen, buf.length));
      o += elen;
      const eq = entry.indexOf('=');
      if (eq <= 0) continue;
      const k = entry.slice(0, eq).toUpperCase(), v = entry.slice(eq + 1);
      if (k === 'TITLE' && !out.title) out.title = v;
      else if (k === 'ARTIST' && !out.artist) out.artist = v;
      else if (k === 'ALBUM' && !out.album) out.album = v;
      else if (k === 'METADATA_BLOCK_PICTURE' && !out._pictureB64) out._pictureB64 = v;
    }
  } catch {}
  return out;
}
function readOggComment(fd) {
  const out = {};
  const size = Math.min(fs.fstatSync(fd).size, 2 * 1024 * 1024);
  const buf = Buffer.alloc(size);
  fs.readSync(fd, buf, 0, size, 0);
  for (const marker of ['\x03vorbis', 'OpusTags']) {
    const at = buf.indexOf(marker, 0, 'latin1');
    if (at >= 0) return parseVorbisCommentBuf(buf.subarray(at + marker.length), out);
  }
  return out;
}
function parseWav(fd) {
  const head = Buffer.alloc(12);
  if (fs.readSync(fd, head, 0, 12, 0) < 12) return {};
  if (head.toString('latin1', 0, 4) !== 'RIFF' || head.toString('latin1', 8, 12) !== 'WAVE') return {};
  const out = {};
  const fileSize = fs.fstatSync(fd).size;
  let pos = 12;
  while (pos + 8 <= fileSize) {
    const ch = Buffer.alloc(8);
    if (fs.readSync(fd, ch, 0, 8, pos) < 8) break;
    const id = ch.toString('latin1', 0, 4);
    const len = ch.readUInt32LE(4);
    if (id === 'id3 ' || id === 'ID3 ') {
      const t = parseId3(fd, pos + 8);
      if (t) Object.assign(out, t);
    } else if (id === 'LIST' && len < 1024 * 1024) {
      const buf = Buffer.alloc(len);
      fs.readSync(fd, buf, 0, len, pos + 8);
      if (buf.toString('latin1', 0, 4) === 'INFO') {
        let o = 4;
        while (o + 8 <= buf.length) {
          const k = buf.toString('latin1', o, o + 4);
          const vlen = buf.readUInt32LE(o + 4);
          const v = buf.toString('utf8', o + 8, Math.min(o + 8 + vlen, buf.length)).replace(/\0.*$/s, '');
          if (k === 'INAM' && !out.title) out.title = v;
          else if (k === 'IART' && !out.artist) out.artist = v;
          else if (k === 'IPRD' && !out.album) out.album = v;
          o += 8 + vlen + (vlen % 2);
        }
      }
    }
    if (id === 'data') break;
    pos += 8 + len + (len % 2);
  }
  return out;
}

function readTag(file) {
  let fd;
  try {
    fd = fs.openSync(file, 'r');
    if (/\.flac$/i.test(file)) return parseFlac(fd) || {};
    if (/\.m4a$/i.test(file)) return parseMp4(fd) || {};
    if (/\.(ogg|oga|opus)$/i.test(file)) { const t = readOggComment(fd); delete t._pictureB64; return t; }
    if (/\.wav$/i.test(file)) return parseWav(fd) || {};
    if (/\.(aac|webm)$/i.test(file)) return {}; // no standard tags; filename fallback
    return parseId3(fd) || {};
  } catch { return {}; }
  finally { if (fd !== undefined) try { fs.closeSync(fd); } catch {} }
}

// ---------- outbound host allowlist (shared by lrclib + httpRequest) ----------
const HTTP_HOSTS = ['lrclib.net','p1.petitlyrics.com','lyrics.kugou.com','music.163.com',
  'itunes.apple.com','musicbrainz.org','coverartarchive.org','archive.org'];
function hostAllowed(host) {
  return HTTP_HOSTS.includes(host) || host.endsWith('.mzstatic.com') || host.endsWith('.archive.org');
}

// ---------- LRCLIB proxy ----------
function fetchJson(url) {
  return new Promise((resolve) => {
    let u;
    try { u = new URL(url); } catch { return resolve(null); }
    if (u.protocol !== 'https:' || !hostAllowed(u.hostname)) return resolve(null);
    const req = https.get(url, { headers: { 'User-Agent': 'SpaceKaraDAP/7.14 (personal)' } }, (res) => {
      let data = '';
      res.on('data', (c) => { data += c; if (data.length > 4 * 1024 * 1024) req.destroy(); });
      res.on('end', () => {
        if (res.statusCode !== 200) return resolve(null);
        try { resolve(JSON.parse(data)); } catch { resolve(null); }
      });
    });
    req.on('error', () => resolve(null));
    req.setTimeout(15000, () => { req.destroy(); resolve(null); });
  });
}


// ---------- generic allowlisted HTTP (lyrics sources / cover search) ----------
function httpRequest(opts) {
  return new Promise((resolve) => {
    let u;
    try { u = new URL(opts.url); } catch { return resolve(null); }
    if (u.protocol !== 'https:' || !hostAllowed(u.hostname)) return resolve(null);
    const body = opts.body || null;
    const headers = Object.assign({ 'User-Agent': 'SpaceKaraDAP/7.14 (personal)' }, opts.headers || {});
    if (body) headers['Content-Length'] = Buffer.byteLength(body);
    const req = https.request(u, { method: opts.method || 'GET', headers }, (res) => {
      if ([301,302,303,307,308].includes(res.statusCode) && res.headers.location) {
        res.resume();
        return resolve(httpRequest(Object.assign({}, opts, { url: new URL(res.headers.location, u).href, method: 'GET', body: null })));
      }
      const chunks = []; let total = 0;
      res.on('data', (c) => { total += c.length; if (total > 6*1024*1024) req.destroy(); else chunks.push(c); });
      res.on('end', () => {
        if (res.statusCode !== 200) return resolve(null);
        if (opts.binary) return resolve({ contentType: res.headers['content-type'] || '', base64: Buffer.concat(chunks).toString('base64') });
        resolve(Buffer.concat(chunks).toString('utf8'));
      });
    });
    req.on('error', () => resolve(null));
    req.setTimeout(Math.min(15000, opts.timeout || 8000), () => { req.destroy(); resolve(null); });
    if (body) req.write(body);
    req.end();
  });
}

// ---------- album cover: embedded APIC/PICTURE, else web search + cache ----------
const coversDir = () => path.join(userData(), 'covers');
const COVER_CAP = 500 * 1024 * 1024;
function coverCacheFiles() {
  try {
    return fs.readdirSync(coversDir()).map((name) => {
      const p = path.join(coversDir(), name);
      const st = fs.statSync(p);
      return { p, size: st.size, mtime: st.mtimeMs };
    }).filter((f) => f.size > 0);
  } catch { return []; }
}
function pruneCoverCache() {
  const files = coverCacheFiles().sort((a, b) => a.mtime - b.mtime);
  let total = files.reduce((s, f) => s + f.size, 0);
  for (const f of files) {
    if (total <= COVER_CAP) break;
    try { fs.unlinkSync(f.p); total -= f.size; } catch {}
  }
}
function cacheInfo() {
  let lyrics = 0;
  try { lyrics = fs.statSync(lyricsPath()).size; } catch {}
  const covers = coverCacheFiles().reduce((s, f) => s + f.size, 0);
  return { lyricsBytes: lyrics, coverBytes: covers, totalBytes: lyrics + covers };
}
function mimeExt(mime) {
  return { 'image/jpeg': 'jpg', 'image/png': 'png', 'image/webp': 'webp', 'image/gif': 'gif' }[mime] || null;
}
function readEmbeddedCover(file) {
  let fd;
  try {
    fd = fs.openSync(file, 'r');
    if (/\.m4a$/i.test(file)) return readMp4Cover(fd);
    if (/\.(ogg|oga|opus)$/i.test(file)) {
      const t = readOggComment(fd);
      if (!t._pictureB64) return null;
      const buf = Buffer.from(t._pictureB64, 'base64');
      let o = 4;
      const mimeLen = buf.readUInt32BE(o); o += 4;
      const mime = buf.toString('latin1', o, o + mimeLen); o += mimeLen;
      const descLen = buf.readUInt32BE(o); o += 4 + descLen + 16;
      const dataLen = buf.readUInt32BE(o); o += 4;
      if (mimeExt(mime) && dataLen > 1000 && o + dataLen <= buf.length)
        return { mime, data: buf.subarray(o, o + dataLen) };
      return null;
    }
    if (/\.flac$/i.test(file)) {
      const head = Buffer.alloc(4);
      if (fs.readSync(fd, head, 0, 4, 0) < 4 || head.toString('latin1') !== 'fLaC') return null;
      let pos = 4;
      for (let i = 0; i < 32; i++) {
        const bh = Buffer.alloc(4);
        if (fs.readSync(fd, bh, 0, 4, pos) < 4) break;
        const last = (bh[0] & 0x80) !== 0, type = bh[0] & 0x7f;
        const len = (bh[1] << 16) | (bh[2] << 8) | bh[3];
        if (type === 6 && len < 16 * 1024 * 1024) {
          const buf = Buffer.alloc(len);
          fs.readSync(fd, buf, 0, len, pos + 4);
          let o = 4;
          const mimeLen = buf.readUInt32BE(o); o += 4;
          const mime = buf.toString('latin1', o, o + mimeLen); o += mimeLen;
          const descLen = buf.readUInt32BE(o); o += 4 + descLen + 16;
          const dataLen = buf.readUInt32BE(o); o += 4;
          if (mimeExt(mime) && dataLen > 1000 && o + dataLen <= buf.length)
            return { mime, data: buf.subarray(o, o + dataLen) };
        }
        pos += 4 + len;
        if (last) break;
      }
      return null;
    }
    const head = Buffer.alloc(10);
    if (fs.readSync(fd, head, 0, 10, 0) < 10 || head.toString('latin1', 0, 3) !== 'ID3') return null;
    const ver = head[3];
    const size = ((head[6] & 0x7f) << 21) | ((head[7] & 0x7f) << 14) | ((head[8] & 0x7f) << 7) | (head[9] & 0x7f);
    const tagSize = Math.min(size, 16 * 1024 * 1024);
    const buf = Buffer.alloc(tagSize);
    fs.readSync(fd, buf, 0, tagSize, 10);
    let off = 0;
    while (off + 10 <= buf.length) {
      const id = buf.toString('latin1', off, off + 4);
      if (!/^[A-Z0-9]{4}$/.test(id)) break;
      let frameSize;
      if (ver >= 4) frameSize = ((buf[off+4]&0x7f)<<21)|((buf[off+5]&0x7f)<<14)|((buf[off+6]&0x7f)<<7)|(buf[off+7]&0x7f);
      else frameSize = buf.readUInt32BE(off + 4);
      if (frameSize <= 0 || off + 10 + frameSize > buf.length + 10) break;
      const frame = buf.subarray(off + 10, Math.min(off + 10 + frameSize, buf.length));
      if (id === 'APIC' && frame.length > 1000) {
        const enc = frame[0];
        const mimeEnd = frame.indexOf(0, 1);
        if (mimeEnd > 0) {
          const mime = frame.toString('latin1', 1, mimeEnd).toLowerCase();
          let o = mimeEnd + 2; // mime null + picture type
          if (enc === 1 || enc === 2) { while (o + 1 < frame.length && !(frame[o] === 0 && frame[o+1] === 0)) o += 2; o += 2; }
          else { while (o < frame.length && frame[o] !== 0) o++; o++; }
          if (mimeExt(mime) && frame.length - o > 1000) return { mime, data: frame.subarray(o) };
        }
      }
      off += 10 + frameSize;
    }
    return null;
  } catch { return null; }
  finally { if (fd !== undefined) try { fs.closeSync(fd); } catch {} }
}
function normName(s) {
  return String(s || '').toLowerCase().normalize('NFKC').replace(/[\s\-_・:：'’"!?.,~\/]/g, '');
}
async function fetchCoverImage(url) {
  const r = await httpRequest({ url, binary: true, timeout: 10000 });
  if (!r) return null;
  const mime = (r.contentType || '').split(';')[0].trim().toLowerCase();
  if (!mimeExt(mime)) return null;
  const data = Buffer.from(r.base64, 'base64');
  if (data.length < 2000 || data.length > 8 * 1024 * 1024) return null;
  return { mime, data };
}
async function searchWebCover(title, artist) {
  // iTunes Search first
  try {
    const term = encodeURIComponent([artist, title].filter(Boolean).join(' '));
    const txt = await httpRequest({ url: 'https://itunes.apple.com/search?term=' + term + '&media=music&entity=song&limit=5&country=JP', timeout: 8000 });
    const j = txt ? JSON.parse(txt) : null;
    const hit = (j && j.results || []).find((x) => x.artworkUrl100 &&
      normName(x.trackName).includes(normName(title).slice(0, 6)) );
    if (hit) {
      const img = await fetchCoverImage(hit.artworkUrl100.replace('100x100', '600x600'));
      if (img) return img;
    }
  } catch {}
  // MusicBrainz + Cover Art Archive
  try {
    const q = encodeURIComponent('recording:"' + title + '"' + (artist ? ' AND artist:"' + artist + '"' : ''));
    const txt = await httpRequest({ url: 'https://musicbrainz.org/ws/2/recording/?query=' + q + '&fmt=json&limit=3', timeout: 8000 });
    const j = txt ? JSON.parse(txt) : null;
    for (const rec of (j && j.recordings || [])) {
      for (const rel of (rec.releases || []).slice(0, 2)) {
        const img = await fetchCoverImage('https://coverartarchive.org/release/' + rel.id + '/front-250');
        if (img) return img;
      }
    }
  } catch {}
  return null;
}
async function getCover(opts) {
  const { file, title, artist, album } = opts || {};
  if (file) {
    const emb = readEmbeddedCover(file);
    if (emb) return { dataUrl: 'data:' + emb.mime + ';base64,' + emb.data.toString('base64'), source: 'embedded' };
  }
  if (!title) return null;
  const key = crypto.createHash('sha1').update([title, artist || '', album || ''].join('|')).digest('hex');
  try {
    fs.mkdirSync(coversDir(), { recursive: true });
    for (const ext of ['jpg', 'png', 'webp', 'gif']) {
      const p = path.join(coversDir(), key + '.' + ext);
      if (fs.existsSync(p)) {
        const now = new Date(); fs.utimesSync(p, now, now); // LRU touch
        const mime = { jpg: 'image/jpeg', png: 'image/png', webp: 'image/webp', gif: 'image/gif' }[ext];
        return { dataUrl: 'data:' + mime + ';base64,' + fs.readFileSync(p).toString('base64'), source: 'cache' };
      }
    }
  } catch {}
  const img = await searchWebCover(title, artist);
  if (!img) return null;
  try {
    fs.writeFileSync(path.join(coversDir(), key + '.' + mimeExt(img.mime)), img.data);
    pruneCoverCache();
  } catch {}
  return { dataUrl: 'data:' + img.mime + ';base64,' + img.data.toString('base64'), source: 'web' };
}

// ---------- IPC ----------
function loadResume() {
  const queue = readJson(resumeQueuePath(), null);
  const state = readJson(resumeStatePath(), null);
  const clear = () => {
    try { fs.unlinkSync(resumeQueuePath()); } catch {}
    try { fs.unlinkSync(resumeStatePath()); } catch {}
    return { resumeQueue: null, resumeState: null };
  };
  if (!queue || !Array.isArray(queue.queue) || !queue.queue.length || !state) return clear();
  const pos = state.pos;
  if (typeof pos !== 'number' || pos < 0 || pos >= queue.queue.length) return clear();
  const entry = queue.queue[pos];
  const abs = entry.absPath || (queue.rootFolder ? path.join(queue.rootFolder, entry.rel || '') : null);
  if (!abs || !isAudioPath(abs)) return clear();
  try { if (!fs.statSync(abs).isFile()) return clear(); } catch { return clear(); }
  return { resumeQueue: queue, resumeState: state };
}
ipcMain.handle('get-init', () => {
  const initialFile = pendingOpenFile;
  pendingOpenFile = null;
  const resume = loadResume();
  return {
    config: readJson(configPath(), {}),
    index: readJson(indexPath(), null),
    lyricsCache: readJson(lyricsPath(), {}),
    audioPort,
    audioToken,
    platform: process.platform,
    initialFile,
    resumeQueue: resume.resumeQueue,
    resumeState: resume.resumeState,
  };
});
ipcMain.handle('save-resume-queue', (_e, q) => { writeJson(resumeQueuePath(), q); });
ipcMain.on('save-resume-queue-sync', (e, q) => {
  writeJson(resumeQueuePath(), q);
  e.returnValue = true;
});
ipcMain.handle('save-resume-state', (_e, st) => { writeJson(resumeStatePath(), st); });
ipcMain.on('save-resume-state-sync', (e, st) => {
  writeJson(resumeStatePath(), st);
  e.returnValue = true;
});
ipcMain.handle('clear-resume', () => {
  try { fs.unlinkSync(resumeQueuePath()); } catch {}
  try { fs.unlinkSync(resumeStatePath()); } catch {}
});
ipcMain.handle('save-config', (_e, cfg) => { writeJson(configPath(), cfg); });
ipcMain.handle('save-index', (_e, idx) => { writeJson(indexPath(), idx); });
ipcMain.handle('save-lyrics-cache', (_e, cache) => { writeJson(lyricsPath(), cache); });
ipcMain.handle('pick-folder', async () => {
  const r = await dialog.showOpenDialog(win, {
    title: '選擇音樂資料夾',
    properties: ['openDirectory'],
  });
  return r.canceled || !r.filePaths.length ? null : r.filePaths[0];
});
ipcMain.handle('scan', async (e, root) => {
  const songs = await scanFolder(root, (n) => {
    try { e.sender.send('scan-progress', n); } catch {}
  });
  return songs;
});
ipcMain.handle('read-tags', (_e, files) => files.map((f) => readTag(f)));
ipcMain.handle('lrclib', (_e, url) => fetchJson(url));
ipcMain.handle('http-request', (_e, opts) => httpRequest(opts || {}));
ipcMain.handle('get-cover', (_e, opts) => getCover(opts));
ipcMain.handle('cache-info', () => cacheInfo());
ipcMain.handle('clear-cache', () => {
  try { fs.unlinkSync(lyricsPath()); } catch {}
  try { fs.rmSync(coversDir(), { recursive: true, force: true }); } catch {}
  return cacheInfo();
});
ipcMain.handle('pick-font', async () => {
  const r = await dialog.showOpenDialog(win, {
    title: '選擇字型檔',
    properties: ['openFile'],
    filters: [{ name: '字型檔', extensions: ['ttf', 'otf', 'woff', 'woff2'] }],
  });
  return r.canceled || !r.filePaths.length ? null : r.filePaths[0];
});
ipcMain.handle('read-font-file', (_e, file) => {
  try {
    const stat = fs.statSync(file);
    if (stat.size > 40 * 1024 * 1024) return null;
    const ext = (file.split('.').pop() || '').toLowerCase();
    return { name: path.basename(file), ext, base64: fs.readFileSync(file).toString('base64') };
  } catch { return null; }
});
ipcMain.handle('list-folder-audio', async (_e, dir) => {
  try {
    const entries = await fs.promises.readdir(dir, { withFileTypes: true });
    return entries
      .filter((e) => e.isFile() && isAudioPath(e.name))
      .map((e) => e.name)
      .sort((a, b) => a.localeCompare(b, 'ja'));
  } catch { return []; }
});

// ---------- Windows file association (HKCU, no admin) ----------
function runReg(args) {
  return new Promise((resolve) => {
    execFile('reg.exe', args, { windowsHide: true }, (err, stdout) => {
      resolve({ ok: !err, stdout: String(stdout || '') });
    });
  });
}
// If the user already registered the file association but it points at an
// old folder (e.g. after unzipping a new version elsewhere / patching a
// copy), re-point the HKCU registration at THIS exe. Never creates an
// association that was not already registered.
let assocAutoUpdatedFrom = null;
async function syncAssociationPath() {
  if (process.platform !== 'win32') return 'none';
  try {
    const r = await runReg(registryQueryCommand());
    if (!r.ok) return 'none'; // not registered
    const registeredPath = parseRegisteredExePath(r.stdout);
    const action = decideAssocAction(registeredPath, process.execPath);
    if (action === 'none') return action;
    // 'ok' too: re-running add commands is idempotent and registers any
    // newly supported extensions (e.g. .m4a) for existing registrations.
    for (const args of registryAddCommands(process.execPath)) {
      const w = await runReg(args);
      if (!w.ok && args[0] !== 'delete') return 'failed'; // cleanup delete may miss
    }
    if (action === 'update') assocAutoUpdatedFrom = registeredPath;
    return action === 'update' ? 'updated' : 'ok';
  } catch { return 'failed'; }
}
ipcMain.handle('assoc-status', async () => {
  if (process.platform !== 'win32') return { supported: false, registered: false };
  const r = await runReg(registryQueryCommand());
  const registeredPath = r.ok ? parseRegisteredExePath(r.stdout) : null;
  return {
    supported: true,
    registered: !!registeredPath,
    pointsHere: decideAssocAction(registeredPath, process.execPath) === 'ok',
    registeredPath,
    exePath: process.execPath,
    autoUpdatedFrom: assocAutoUpdatedFrom,
  };
});
ipcMain.handle('assoc-register', async () => {
  if (process.platform !== 'win32') return { ok: false, error: 'not-windows' };
  for (const args of registryAddCommands(process.execPath)) {
    const r = await runReg(args);
    if (!r.ok && args[0] !== 'delete') return { ok: false, error: 'reg-failed', detail: args.join(' ') };
  }
  return { ok: true };
});
ipcMain.handle('assoc-unregister', async () => {
  if (process.platform !== 'win32') return { ok: false, error: 'not-windows' };
  for (const args of registryRemoveCommands()) await runReg(args); // ignore missing keys
  return { ok: true };
});
ipcMain.handle('toggle-fullscreen', () => {
  if (!win) return false;
  const next = !win.isFullScreen();
  win.setFullScreen(next);
  return next;
});

async function createWindow() {
  await startAudioServer();
  const cfg = readJson(configPath(), {});
  const b = cfg.bounds || {};
  win = new BrowserWindow({
    width: b.width || 1100,
    height: b.height || 760,
    x: b.x, y: b.y,
    backgroundColor: '#121212',
    autoHideMenuBar: true,
    title: 'Space Kara DAP',
    icon: path.join(__dirname, 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  win.loadFile(path.join(__dirname, 'index.html'));
  win.webContents.on('did-finish-load', () => {
    rendererReady = true;
    if (pendingOpenFile) {
      const f = pendingOpenFile;
      pendingOpenFile = null;
      // get-init may already have consumed it; only send if still pending
      try { win.webContents.send('open-file-path', f); } catch {}
    }
  });
  let saveTimer = null;
  const saveBounds = () => {
    clearTimeout(saveTimer);
    saveTimer = setTimeout(() => {
      if (win.isFullScreen()) return;
      const c = readJson(configPath(), {});
      c.bounds = win.getBounds();
      writeJson(configPath(), c);
    }, 500);
  };
  const sendFs = () => { try { win.webContents.send('fullscreen-changed', win.isFullScreen()); } catch {} };
  win.on('enter-full-screen', sendFs);
  win.on('leave-full-screen', sendFs);
  win.on('resize', saveBounds);
  win.on('move', saveBounds);
}

if (gotLock) app.whenReady().then(() => {
  syncAssociationPath().catch(() => {}); // non-blocking; fix stale exe path
  createWindow();
});
app.on('window-all-closed', () => app.quit());
app.on('activate', () => { if (gotLock && (!win || win.isDestroyed())) { rendererReady = false; createWindow(); } });

// exported for local testing only
if (typeof module !== 'undefined') module.exports = { readTag, scanFolder, readEmbeddedCover, getCover, cacheInfo, httpRequest, fetchJson, hostAllowed, startAudioServer, getAudioPort: () => audioPort, getAudioToken: () => audioToken };
