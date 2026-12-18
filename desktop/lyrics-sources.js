'use strict';
/* Sequential synced-lyrics fallback: LRCLIB -> PetitLyrics -> Kugou -> Netease.
Only title/artist/duration leave the machine. UMD so node tests can load it. */
(function (root, factory) {
const api = factory();
if (typeof module!== 'undefined' && module.exports) module.exports = api;
root.LyricsSources = api;
})(typeof self!== 'undefined'? self: this, function () {

function stripPrefix(title) {
const m = /^(?:S\d+)?(?:OP|ED|IN|CH|MOP)\d*\s*[-_:：]\s*(.+)$/i.exec(title || '');
return m? m[1].trim(): (title || '').trim();
}
function cleanPart(s) {
return (s || '').replace(/\.(mp3|flac|m4a|aac|ogg|oga|opus|wav|webm)$/i, '').replace(/[_]+/g, ' ').trim()
.replace(/^[-–—\s]+|[-–—\s]+$/g, '').trim();
}
const VERSION_WORDS = /^(tv|short|full|off vocal|instrumental|inst|karaoke|remix|live|acoustic|ver\.?|version|edit|size|op|ed|主題歌|挿入歌).*$/i;
// Parse "artist - title" style filenames. Returns [{title,artist}] both orders.
function parseFilename(name) {
let base = cleanPart(String(name || '').split(/[\\/]/).pop());
base = stripPrefix(base);
const out = [];
const push = (title, artist) => {
title = cleanPart(stripPrefix(title)); artist = cleanPart(artist);
if (title && artist && title!== artist &&!out.some((x) => x.title === title && x.artist === artist)) out.push({ title, artist});
};
let m;
    if ((m = /^\u3010([^\u3011]+)\u3011\s*(.+)$/.exec(base))) push(m[2], m[1]);
    else if ((m = /^\[([^\]]+)\]\s*(.+)$/.exec(base))) push(m[2], m[1]);
    else if ((m = /^(.+?)\s*\u300c(.+)\u300d\s*$/.exec(base))) push(m[2], m[1]);
else if ((m = /^(.+?)\s*[（(]([^）)]+)[）)]\s*$/.exec(base)) &&!VERSION_WORDS.test(m[2].trim())) { push(m[1], m[2]); push(m[2], m[1]);}
const seps = [' - ', ' – ', ' — ', '／', ' / ', '・', ' -', '- ', '～', '~'];
for (const sep of seps) {
const i = base.indexOf(sep);
if (i > 0) {
const a = base.slice(0, i), b = base.slice(i + sep.length);
// "OP1-歌名" already stripped; a bare hyphen with a short left side is a prefix, not an artist
if (sep.includes('-') && a.trim().length <= 6 && /^[A-Za-z0-9]+$/.test(a.trim())) continue;
push(b, a); push(a, b);
break;
}
}
return out;
}
function titleCandidates(title) {
const out = [];
const push = (t) => { t = (t || '').trim(); if (t &&!out.includes(t)) out.push(t);};
push(stripPrefix(title));
const hy = (title || '').indexOf('-');
if (hy > 0) push(title.slice(hy + 1));
push(title);
return out;
}
// Build ordered search queries: tag first, then filename parses (both orders).
function buildQueries(song) {
const queries = [];
const seen = new Set();
const push = (title, artist) => {
title = (title || '').trim(); artist = (artist || '').trim();
if (!title) return;
const k = title.toLowerCase() + '|' + artist.toLowerCase();
if (!seen.has(k)) { seen.add(k); queries.push({ title, artist});}
};
for (const t of titleCandidates(song.title)) push(t, song.artist || '');
const fileBase = song.fileName || (song.rel? String(song.rel).split('/').pop(): song.title);
for (const p of parseFilename(fileBase)) push(p.title, p.artist);
// title-only last resort (artist unknown / wrong tag)
for (const t of titleCandidates(song.title)) push(t, '');
return queries.slice(0, 8);
}
function norm(s) {
return String(s || '').toLowerCase().normalize('NFKC')
.replace(/\(.*?\)|（.*?）|\[.*?\]/g, '')
.replace(/feat\.?.*$/i, '')
.replace(/[\s\-_・･:：'’"“”!?！？.,、。~～/／|]/g, '');
}
function sim(a, b) {
a = norm(a); b = norm(b);
if (!a ||!b) return 0;
if (a === b) return 1;
if (a.includes(b) || b.includes(a)) return 0.85;
// bigram dice
const grams = (s) => { const g = new Set(); for (let i = 0; i + 1 < s.length; i++) g.add(s.slice(i, i + 2)); return g;};
const ga = grams(a), gb = grams(b);
if (!ga.size ||!gb.size) return 0;
let hit = 0; for (const g of ga) if (gb.has(g)) hit++;
return 2 * hit / (ga.size + gb.size);
}
function langScore(text) {
let kana = 0, kanji = 0, latin = 0;
for (const ch of text) {
const c = ch.codePointAt(0);
if ((c >= 0x3040 && c <= 0x30ff) || (c >= 0xff66 && c <= 0xff9f)) kana++;
else if (c >= 0x4e00 && c <= 0x9fff) kanji++;
else if ((c >= 0x41 && c <= 0x5a) || (c >= 0x61 && c <= 0x7a)) latin++;
}
if (kana > 10) return 45;
if (kanji > 10 && kanji > latin) return 20;
return 0;
}
function parseLrc(lrc) {
if (!lrc) return null;
const lines = [];
for (const raw of String(lrc).split('\n')) {
const times = [...raw.matchAll(/\[(\d+):(\d+(?:\.\d+)?)\]/g)];
if (!times.length) continue;
const text = raw.replace(/\[[^\]]*\]/g, '').replace(/<[^>]*>/g, '').trim();
if (/^(作詞|作曲|編曲|作词|作曲|编曲|詞|曲)\s*[:：]/.test(text)) continue;
for (const t of times) lines.push([parseInt(t[1], 10) * 60 + parseFloat(t[2]), text]);
}
lines.sort((a, b) => a[0] - b[0]);
const real = lines.filter((l) => l[1] && l[1]!== '♪');
return real.length >= 3? lines: null;
}
function durationOk(dur, candDur) {
if (!dur ||!candDur) return true;
return Math.abs(dur - candDur) <= Math.max(45, dur * 0.4);
}
function matchOk(q, candTitle, candArtist, dur, candDur) {
if (!durationOk(dur, candDur)) return false;
const ts = sim(q.title, candTitle);
if (ts < 0.55) return false;
if (q.artist && candArtist) {
const as = sim(q.artist, candArtist);
if (as < 0.4 && ts < 0.95) return false;
}
return true;
}
const enc = encodeURIComponent;
function b64decodeUtf8(b64) {
try {
if (typeof Buffer!== 'undefined') return Buffer.from(b64, 'base64').toString('utf8');
const bin = atob(b64); const bytes = new Uint8Array(bin.length);
for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
return new TextDecoder('utf-8').decode(bytes);
} catch { return null;}
}
function b64decodeBytes(b64) {
try {
if (typeof Buffer!== 'undefined') return new Uint8Array(Buffer.from(b64, 'base64'));
const bin = atob(b64); const bytes = new Uint8Array(bin.length);
for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
return bytes;
} catch { return null;}
}
function xmlUnescape(s) {
return String(s || '').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"')
.replace(/&apos;/g, "'").replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(+n)).replace(/&amp;/g, '&');
}
function xmlTag(xml, tag) {
const m = new RegExp('<' + tag + '>([\\s\\S]*?)</' + tag + '>').exec(xml);
return m? xmlUnescape(m[1]).trim(): '';
}

// ---- providers: each returns {lines, bonus, source} or null ----
async function fromLrclib(http, queries, dur, album) {
let fallback = null;
for (const q of queries) {
if (q.artist) {
const p = new URLSearchParams({ track_name: q.title, artist_name: q.artist});
if (album) p.set('album_name', album);
if (dur) p.set('duration', String(dur));
const txt = await http({ url: 'https://lrclib.net/api/get?' + p, timeout: 8000});
const item = safeJson(txt);
if (item && item.syncedLyrics && matchOk(q, item.trackName || q.title, item.artistName, dur, item.duration)) {
const lines = parseLrc(item.syncedLyrics);
if (lines) {
const bonus = langScore(item.syncedLyrics);
if (bonus > 0) return { lines, bonus, source: 'LRCLIB'};
if (!fallback) fallback = { lines, bonus, source: 'LRCLIB'};
}
}
}
const sp = new URLSearchParams({ track_name: q.title});
if (q.artist) sp.set('artist_name', q.artist);
const txt = await http({ url: 'https://lrclib.net/api/search?' + sp, timeout: 8000});
const results = safeJson(txt);
if (Array.isArray(results)) {
let best = null;
for (const item of results.slice(0, 20)) {
if (!item.syncedLyrics) continue;
if (!matchOk(q, item.trackName, item.artistName, dur, item.duration)) continue;
const dd = dur && item.duration? Math.abs(item.duration - dur): 30;
const bonus = langScore(item.syncedLyrics);
const score = dd - bonus;
if (!best || score < best.score) best = { item, score, bonus};
}
if (best) {
const lines = parseLrc(best.item.syncedLyrics);
if (lines) {
if (best.bonus > 0) return { lines, bonus: best.bonus, source: 'LRCLIB'};
if (!fallback) fallback = { lines, bonus: 0, source: 'LRCLIB'};
}
}
}
if (fallback && q.artist) break; // romaji found with artist; still try other sources for Japanese
}
return fallback;
}
function safeJson(txt) { try { return txt? JSON.parse(txt): null;} catch { return null;}}

async function petitPost(http, fields) {
const body = new URLSearchParams(Object.assign(
{ clientAppId: 'p1110417', terminalType: '10'}, fields)).toString();
return http({
url: 'https://p1.petitlyrics.com/api/GetPetitLyricsData.php',
method: 'POST', body, timeout: 9000,
headers: { 'Content-Type': 'application/x-www-form-urlencoded'},
});
}
function parsePetitSongs(xml) {
if (!xml) return [];
return [...xml.matchAll(/<song>([\s\S]*?)<\/song>/g)].map((m) => ({
lyricsId: xmlTag(m[1], 'lyricsId'),
title: xmlTag(m[1], 'title'),
artist: xmlTag(m[1], 'artist'),
album: xmlTag(m[1], 'album'),
availableLyricsType: parseInt(xmlTag(m[1], 'availableLyricsType') || '0', 10),
lyricsType: parseInt(xmlTag(m[1], 'lyricsType') || '0', 10),
lyricsData: xmlTag(m[1], 'lyricsData'),
duration: parseFloat(xmlTag(m[1], 'duration')) || 0,
}));
}
function parsePetitWsy(b64) {
const xml = b64decodeUtf8(b64);
if (!xml) return null;
const lines = [];
for (const m of xml.matchAll(/<line>([\s\S]*?)<\/line>/g)) {
const text = xmlTag(m[1], 'linestring');
const wm = /<word>([\s\S]*?)<\/word>/.exec(m[1]);
const start = wm? parseInt(xmlTag(wm[1], 'starttime') || '0', 10): 0;
lines.push([start / 1000, text]);
}
lines.sort((a, b) => a[0] - b[0]);
return lines.filter((l) => l[1] && l[1]!== '♪').length >= 3? lines: null;
}
function decodePetitLsy(lsyB64, plainB64) {
const encBytes = b64decodeBytes(lsyB64);
const plain = b64decodeUtf8(plainB64);
if (!encBytes || plain == null || encBytes.length < 0xce) return null;
const u16 = (o) => encBytes[o] | (encBytes[o + 1] << 8);
const u32 = (o) => (encBytes[o] | (encBytes[o + 1] << 8) | (encBytes[o + 2] << 16) | (encBytes[o + 3] << 24)) >>> 0;
const count = u32(0x38);
if (!count || count > 10000 || 0xcc + count * 2 > encBytes.length) return null;
let key = u16(0x1a);
if (encBytes[0x19]!== 0) {
key = ((key & 0x0003) | ((key & 0x000c) << 2) | ((key & 0x0030) >> 2) | ((key & 0x00c0) << 2) |
((key & 0x0300) >> 2) | ((key & 0x0c00) << 2) | ((key & 0x3000) >> 2) | (key & 0xc000)) & 0xffff;
}
const textLines = plain.replace(/\r\n?/g, '\n').split('\n');
const lines = [];
let epoch = 0, prev = -1;
for (let i = 0; i < count; i++) {
const decoded = u16(0xcc + i * 2) ^ key;
let cs = decoded + epoch * 65536;
if (prev >= 0 && cs < prev) { epoch++; cs = decoded + epoch * 65536;}
prev = cs;
lines.push([cs / 100, (textLines[i] || '').trim() || '♪']);
}
return lines.filter((l) => l[1] && l[1]!== '♪').length >= 3? lines: null;
}
async function fromPetit(http, queries, dur) {
for (const q of queries) {
if (!q.artist) continue;
const xml = await petitPost(http, { key_title: q.title, key_artist: q.artist, max_count: '5'});
const songs = parsePetitSongs(xml)
.filter((s) => s.availableLyricsType >= 2 && matchOk(q, s.title || q.title, s.artist, dur, s.duration > 1000? s.duration / 1000: s.duration))
.sort((a, b) => b.availableLyricsType - a.availableLyricsType);
for (const s of songs.slice(0, 3)) {
let lines = null;
if (s.availableLyricsType === 3) {
const x2 = await petitPost(http, { key_lyricsId: s.lyricsId, lyricsType: '3'});
const got = parsePetitSongs(x2)[0];
if (got) lines = parsePetitWsy(got.lyricsData);
} else if (s.availableLyricsType === 2) {
const x2 = await petitPost(http, { key_lyricsId: s.lyricsId, lyricsType: '2'});
const x1 = await petitPost(http, { key_lyricsId: s.lyricsId, lyricsType: '1'});
const g2 = parsePetitSongs(x2)[0], g1 = parsePetitSongs(x1)[0];
if (g2 && g1) lines = decodePetitLsy(g2.lyricsData, g1.lyricsData);
}
if (lines) return { lines, bonus: langScore(lines.map((l) => l[1]).join('')), source: 'PetitLyrics'};
}
}
return null;
}
async function fromKugou(http, queries, dur) {
for (const q of queries) {
const kw = q.artist? q.artist + ' - ' + q.title: q.title;
let url = 'https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=' + enc(kw);
if (dur) url += '&duration=' + dur * 1000;
const j = safeJson(await http({ url, timeout: 8000}));
const cands = (j && j.candidates) || [];
const ok = cands.filter((c) => matchOk(q, c.song, c.singer, dur, c.duration? c.duration / 1000: 0))
.sort((a, b) => Math.abs((a.duration || 0) / 1000 - dur) - Math.abs((b.duration || 0) / 1000 - dur));
for (const c of ok.slice(0, 3)) {
const dl = safeJson(await http({
url: 'https://lyrics.kugou.com/download?ver=1&client=pc&id=' + enc(c.id) +
'&accesskey=' + enc(c.accesskey) + '&fmt=lrc&charset=utf8', timeout: 8000,
}));
if (dl && dl.content) {
const text = b64decodeUtf8(dl.content);
const lines = parseLrc(text);
if (lines) return { lines, bonus: langScore(text), source: 'Kugou'};
}
}
if (ok.length) break;
}
return null;
}
async function fromNetease(http, queries, dur) {
for (const q of queries) {
const s = q.artist? q.artist + ' ' + q.title: q.title;
const j = safeJson(await http({
url: 'https://music.163.com/api/search/get/web?csrf_token=&s=' + enc(s) + '&type=1&offset=0&limit=5',
timeout: 6000, headers: { Referer: 'https://music.163.com/'},
}));
const list = (j && j.result && j.result.songs) || [];
const ok = list.filter((x) => matchOk(q, x.name, (x.artists || []).map((a) => a.name).join(' '), dur, x.duration? x.duration / 1000: 0));
for (const x of ok.slice(0, 3)) {
const lj = safeJson(await http({
url: 'https://music.163.com/api/song/lyric?id=' + x.id + '&lv=-1&kv=-1&tv=-1',
timeout: 6000, headers: { Referer: 'https://music.163.com/'},
}));
const text = lj && lj.lrc && lj.lrc.lyric;
const lines = parseLrc(text);
if (lines) return { lines, bonus: langScore(text), source: 'Netease'};
}
if (ok.length) break;
}
return null;
}

// Sequential: next source only if previous found nothing usable.
// A romaji-only hit is kept as fallback while later sources are tried for Japanese.
async function fetchLyrics(http, song, dur) {
const queries = buildQueries(song);
const providers = [
() => fromLrclib(http, queries, dur, song.album),
() => fromPetit(http, queries, dur),
() => fromKugou(http, queries, dur),
() => fromNetease(http, queries, dur),
];
let fallback = null;
for (const run of providers) {
let hit = null;
try { hit = await run();} catch { hit = null;}
if (hit && hit.lines) {
if (hit.bonus > 0) return hit;
if (!fallback) fallback = hit;
}
}
return fallback;
}
return { parseFilename, titleCandidates, buildQueries, sim, langScore, parseLrc, fetchLyrics,
_providers: { fromLrclib, fromPetit, fromKugou, fromNetease}};
});
