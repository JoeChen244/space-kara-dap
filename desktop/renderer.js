'use strict';
const $ = (id) => document.getElementById(id);
const audio = $('audio');

let config = {};
let audioPort = 0;
let audioToken = '';
let rootFolder = null;
let songs = []; // {rel, title, artist, album, folder}
let folderMap = new Map(); // folder -> [songIndex]
let subfolderMap = new Map(); // folder -> Set(childFolderName)
let currentFolder = '';
let searchText = '';
let lyricsCache = {};
let lyricsSaveTimer = null;

// playback queue (holds song objects, so external files work too)
let queue = []; // song objects in play order
let queueBase = []; // unshuffled folder/external list for reshuffle
let queuePos = -1;
let queueMode = 'folder'; // 'all' | 'folder' | 'external'
let queueFolder = '';
let platform = '';
let initDone = false;
let pendingExternalFile = null;
let currentSong = null;
let resumeCandidate = null; // {queueData, state} from previous session
let resumeQueueDirty = true; // queue file needs (re)writing
let lastResumeSaveAt = 0;
let resumeFinished = false; // stopped after every queued file failed to load
let audioErrorStreak = 0;
let currentLyrics = null; // [[sec, text], ...] | null
let lyricsToken = 0;
let lastLineIdx = -2;

const TEMPLATES = ['glow', 'spectrum', 'ripple', 'starlight', 'dash'];
const TEMPLATE_NAMES = { glow: '光暈', spectrum: '頻譜', ripple: '漣漪', starlight: '星光', dash: '疾走' };
// Starlight edge softening (v7.20, preview option D): radial gradient
// fill, solid at the centre fading to transparent at the tips.
// Stops are [position 0..1 of star radius, alpha factor].
const STAR_EDGE_FADE_STOPS = [[0, 1], [0.35, 0.92], [0.7, 0.45], [1, 0]];
// Star size scale (v7.21): main stars and sparkles at 80% radius.
const STAR_SIZE_SCALE = 0.8;
let template = 'glow';
let lyricScale = 1; // 1.0 - 1.5
let accent = '#4ade80';

// ---------- helpers ----------
function fmtTime(s) {
  if (!isFinite(s) || s < 0) s = 0;
  const m = Math.floor(s / 60), sec = Math.floor(s % 60);
  return m + ':' + String(sec).padStart(2, '0');
}
function shuffleArr(a) {
  const r = a.slice();
  for (let i = r.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [r[i], r[j]] = [r[j], r[i]];
  }
  return r;
}
function baseName(rel) {
  const name = rel.split('/').pop();
  return name.replace(/\.(mp3|flac|m4a|aac|ogg|oga|opus|wav|webm)$/i, '');
}
function folderOf(rel) {
  const i = rel.lastIndexOf('/');
  return i < 0 ? '' : rel.slice(0, i);
}
function parsedArtist(song) {
  if (!song) return '';
  if (song.artist) return song.artist;
  try {
    const fileBase = song.rel ? String(song.rel).split('/').pop() : song.title;
    const parsed = window.LyricsSources.parseFilename(fileBase);
    if (parsed.length) return parsed[0].artist;
  } catch {}
  return '';
}
function folderDisplay(folder) {
  if (!folder) return rootFolder ? rootFolder.split(/[\\/]/).pop() : '';
  return folder.split('/').pop();
}
function saveConfig() {
  if (rootFolder) config.rootFolder = rootFolder;
  config.template = template;
  config.accent = accent;
  config.folderShuffle = !!config.folderShuffle;
  config.volume = audio.volume;
  window.api.saveConfig(config);
}
let toastTimer = null;
function showToast(text) {
  const t = $('toast');
  t.textContent = text;
  t.style.opacity = 1;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.style.opacity = 0; }, 900);
}
function syncVolumeUI() {
  const pct = Math.round(audio.volume * 100);
  $('vol-slider').value = pct;
  $('vol-pct').textContent = pct + '%';
  $('vol-icon').textContent = pct === 0 ? '🔇' : pct < 50 ? '🔉' : '🔊';
}
function applyLyricScale(pct, save) {
  pct = Math.max(100, Math.min(150, Math.round(pct)));
  lyricScale = pct / 100;
  document.documentElement.style.setProperty('--lyric-scale', lyricScale);
  $('lyric-size-slider').value = pct;
  $('lyric-size-pct').textContent = pct + '%';
  if (save) { config.lyricScale = lyricScale; saveConfig(); }
}
function setVolume(v, toast) {
  audio.volume = Math.max(0, Math.min(1, v));
  syncVolumeUI();
  if (toast) showToast('🔊 音量 ' + Math.round(audio.volume * 100) + '%');
  saveConfig();
}
function seekBy(delta) {
  if (!currentSong) return;
  const dur = isFinite(audio.duration) ? audio.duration : Infinity;
  audio.currentTime = Math.max(0, Math.min(dur, audio.currentTime + delta));
  lastLineIdx = -2;
  showToast((delta > 0 ? '⏩ +' : '⏪ ') + delta + ' 秒　' + fmtTime(audio.currentTime) + (isFinite(dur) ? ' / ' + fmtTime(dur) : ''));
}
function showPage(id) {
  document.querySelectorAll('.page').forEach((p) => p.classList.remove('active'));
  $(id).classList.add('active');
  if (id === 'karaoke') { startFx(); syncPlayButtons(); } else { stopFx(); updateCursorHide(); }
}
function setStatus(t) { $('status').textContent = t || ''; }

// ---------- index ----------
function buildIndex(relPaths, tagData) {
  songs = relPaths.map((rel, i) => {
    const tag = (tagData && tagData[rel]) || {};
    return {
      rel,
      title: tag.title || baseName(rel),
      artist: tag.artist || '',
      album: tag.album || '',
      folder: folderOf(rel),
      tagged: !!tagData && rel in tagData,
    };
  });
  rebuildFolderMaps();
}
function rebuildFolderMaps() {
  folderMap = new Map();
  subfolderMap = new Map();
  songs.forEach((s, i) => {
    if (!folderMap.has(s.folder)) folderMap.set(s.folder, []);
    folderMap.get(s.folder).push(i);
    let f = s.folder;
    while (true) {
      const parent = folderOf(f);
      if (f === '') break;
      if (!subfolderMap.has(parent)) subfolderMap.set(parent, new Set());
      subfolderMap.get(parent).add(f.split('/').pop());
      f = parent;
    }
  });
}
function countInFolder(folder) {
  let n = 0;
  const prefix = folder ? folder + '/' : '';
  for (const [f, idxs] of folderMap) {
    if (f === folder || f.startsWith(prefix)) n += idxs.length;
  }
  return n;
}
function saveIndex() {
  const tagData = {};
  for (const s of songs) {
    if (s.tagged) tagData[s.rel] = { title: s.title, artist: s.artist, album: s.album };
  }
  window.api.saveIndex({ root: rootFolder, relPaths: songs.map((s) => s.rel), tagData });
}

async function scanAndLoad(isFirst) {
  setStatus('掃描中…');
  const relPaths = await window.api.scan(rootFolder);
  const oldTags = {};
  for (const s of songs) if (s.tagged) oldTags[s.rel] = { title: s.title, artist: s.artist, album: s.album };
  buildIndex(relPaths, oldTags);
  setStatus(`共 ${songs.length.toLocaleString()} 首`);
  renderBrowse();
  saveIndex();
  readTagsInBackground();
}

let tagJob = 0;
async function readTagsInBackground() {
  const job = ++tagJob;
  const pending = songs.filter((s) => !s.tagged);
  if (!pending.length) return;
  let done = 0;
  for (let i = 0; i < pending.length; i += 200) {
    if (job !== tagJob) return;
    const chunk = pending.slice(i, i + 200);
    const files = chunk.map((s) => rootFolder + '/' + s.rel);
    let tags;
    try { tags = await window.api.readTags(files); } catch { tags = chunk.map(() => ({})); }
    chunk.forEach((s, k) => {
      const t = tags[k] || {};
      if (t.title) s.title = t.title;
      if (t.artist) s.artist = t.artist;
      if (t.album) s.album = t.album;
      s.tagged = true;
    });
    done += chunk.length;
    if (done % 2000 < 200) {
      setStatus(`共 ${songs.length.toLocaleString()} 首（讀取標籤 ${done.toLocaleString()}/${pending.length.toLocaleString()}）`);
      saveIndex();
    }
    await new Promise((r) => setTimeout(r, 0));
  }
  setStatus(`共 ${songs.length.toLocaleString()} 首`);
  saveIndex();
  renderBrowse();
}

// ---------- browse UI ----------
function renderBrowse() {
  const bar = $('path-bar');
  bar.innerHTML = '';
  const parts = currentFolder ? currentFolder.split('/') : [];
  const rootCrumb = document.createElement('span');
  rootCrumb.className = 'crumb';
  rootCrumb.textContent = '🏠 ' + (rootFolder || '');
  rootCrumb.onclick = () => { currentFolder = ''; searchText = ''; $('search').value = ''; renderBrowse(); };
  bar.appendChild(rootCrumb);
  parts.forEach((p, i) => {
    bar.appendChild(document.createTextNode(' › '));
    const c = document.createElement('span');
    c.className = 'crumb';
    c.textContent = p;
    c.onclick = () => { currentFolder = parts.slice(0, i + 1).join('/'); renderBrowse(); };
    bar.appendChild(c);
  });

  const list = $('list');
  list.innerHTML = '';
  const frag = document.createDocumentFragment();

  if (searchText) {
    const q = searchText.toLowerCase();
    // Folder results first: match folder name or relative path.
    const folderPaths = new Set();
    for (const [parent, subs] of subfolderMap) {
      for (const name of subs) folderPaths.add(parent ? parent + '/' + name : name);
    }
    for (const f of folderMap.keys()) if (f) folderPaths.add(f);
    let folderShown = 0;
    [...folderPaths].sort((a, b) => a.localeCompare(b, 'ja')).forEach((fp) => {
      if (folderShown >= 200) return;
      const name = fp.split('/').pop();
      if (name.toLowerCase().includes(q) || fp.toLowerCase().includes(q)) {
        const row = document.createElement('div');
        row.className = 'row folder-result';
        row.innerHTML = `<div class="main">📁 ${escapeHtml(name)}<div class="sub">${escapeHtml(fp)}</div></div><div class="count">${countInFolder(fp).toLocaleString()} 首</div>`;
        row.onclick = () => {
          currentFolder = fp;
          searchText = '';
          $('search').value = '';
          renderBrowse();
          $('list').scrollTop = 0;
        };
        frag.appendChild(row);
        folderShown++;
      }
    });
    let shown = 0;
    for (let i = 0; i < songs.length && shown < 1000; i++) {
      const s = songs[i];
      if (s.title.toLowerCase().includes(q) || s.artist.toLowerCase().includes(q)) {
        frag.appendChild(songRow(i, true));
        shown++;
      }
    }
    if (!shown && !folderShown) frag.appendChild(noteRow('找不到符合的歌曲或資料夾'));
    else if (shown >= 1000) frag.appendChild(noteRow('歌曲只顯示前 1000 筆，請縮小搜尋範圍'));
    list.appendChild(frag);
    return;
  }

  const subs = subfolderMap.get(currentFolder);
  if (subs) {
    [...subs].sort((a, b) => a.localeCompare(b, 'ja')).forEach((name) => {
      const childPath = currentFolder ? currentFolder + '/' + name : name;
      const row = document.createElement('div');
      row.className = 'row';
      row.innerHTML = `<div class="main">📁 ${escapeHtml(name)}</div><div class="count">${countInFolder(childPath).toLocaleString()} 首</div>`;
      row.onclick = () => { currentFolder = childPath; renderBrowse(); $('list').scrollTop = 0; };
      frag.appendChild(row);
    });
  }
  const idxs = folderMap.get(currentFolder) || [];
  idxs.slice(0, 2000).forEach((i) => frag.appendChild(songRow(i, false)));
  if (idxs.length > 2000) frag.appendChild(noteRow(`此資料夾共 ${idxs.length} 首，只顯示前 2000 首`));
  if (!subs && !idxs.length) frag.appendChild(noteRow('這個資料夾沒有歌曲'));
  list.appendChild(frag);
}
function noteRow(t) {
  const d = document.createElement('div');
  d.className = 'row';
  d.innerHTML = `<div class="main" style="color:#888">${escapeHtml(t)}</div>`;
  return d;
}
function songRow(i, showFolder) {
  const s = songs[i];
  const row = document.createElement('div');
  row.className = 'row' + (currentSong === s ? ' playing' : '');
  const sub = [s.artist, showFolder ? folderDisplay(s.folder) : ''].filter(Boolean).join(' · ');
  row.innerHTML = `<div class="main">🎵 ${escapeHtml(s.title)}${sub ? `<div class="sub">${escapeHtml(sub)}</div>` : ''}</div>`;
  row.onclick = () => playFromFolder(i);
  return row;
}
function escapeHtml(t) {
  return String(t).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}


// ---------- resume last played ----------
function serializeSong(song) {
  return {
    rel: song.rel,
    absPath: song.absPath || null,
    title: song.title || '',
    artist: song.artist || '',
    album: song.album || '',
    folder: song.folder || '',
    external: !!song.external,
  };
}
function saveResumeQueue(sync) {
  if (!queue.length) return;
  resumeQueueDirty = false;
  const data = {
    version: 1,
    mode: queueMode,
    folder: queueFolder,
    rootFolder: rootFolder || null,
    queue: queue.map(serializeSong),
    // 'all' base is the whole library; rebuild from index on restore
    base: queueMode === 'all' ? null : queueBase.map(serializeSong),
  };
  if (sync) { try { window.api.saveResumeQueueSync(data); } catch { resumeQueueDirty = true; } }
  else window.api.saveResumeQueue(data).catch(() => { resumeQueueDirty = true; });
}
function resumeStateData() {
  return {
    pos: queuePos,
    position: audio.currentTime || 0,
    folderShuffle: !!config.folderShuffle,
    title: currentSong ? currentSong.title : '',
    artist: currentSong ? (currentSong.artist || '') : '',
    savedAt: Date.now(),
  };
}
function saveResumeState(force, sync) {
  if (resumeFinished) return;
  if (!currentSong || !queue.length || queuePos < 0) return;
  const now = Date.now();
  if (!force && now - lastResumeSaveAt < 4500) return;
  lastResumeSaveAt = now;
  if (resumeQueueDirty) saveResumeQueue(sync);
  const data = resumeStateData();
  if (sync) { try { window.api.saveResumeStateSync(data); } catch {} }
  else window.api.saveResumeState(data).catch(() => {});
}
function clearResume() {
  resumeCandidate = null;
  resumeQueueDirty = true;
  window.api.clearResume().catch(() => {});
  updateResumeCard();
}
function updateResumeCard() {
  const card = $('resume-card');
  if (!card) return;
  if (!resumeCandidate || currentSong) { card.classList.remove('show'); return; }
  const { queueData, state } = resumeCandidate;
  const entry = queueData.queue[state.pos] || {};
  $('resume-title').textContent = entry.title || baseName(entry.rel || '');
  const parts = [];
  if (entry.artist) parts.push(entry.artist);
  if (state.position > 1) parts.push('播到 ' + fmtTime(state.position));
  parts.push(`佇列 ${state.pos + 1} / ${queueData.queue.length} 首`);
  $('resume-sub').textContent = parts.join(' · ');
  card.classList.add('show');
}
function deserializeSong(entry, savedRoot, cache) {
  const key = entry.absPath || entry.rel;
  if (cache && cache.has(key)) return cache.get(key);
  let song = null;
  // Reuse the indexed song object when it is in the current library
  if (!entry.external && savedRoot && rootFolder && savedRoot === rootFolder) {
    song = songs.find((x) => x.rel === entry.rel) || null;
  }
  if (!song) song = {
    rel: entry.rel,
    absPath: entry.absPath || (savedRoot ? savedRoot + '/' + entry.rel : null),
    title: entry.title || baseName(entry.rel || ''),
    artist: entry.artist || '',
    album: entry.album || '',
    folder: entry.folder || folderOf(entry.rel || ''),
    external: !!entry.external,
    tagged: !!(entry.title || entry.artist),
  };
  if (cache) cache.set(key, song);
  return song;
}
function restoreResume() {
  if (!resumeCandidate) return;
  const { queueData, state } = resumeCandidate;
  const savedRoot = queueData.rootFolder || null;
  const cache = new Map();
  queue = queueData.queue.map((e) => deserializeSong(e, savedRoot, cache));
  if (Array.isArray(queueData.base) && queueData.base.length) {
    queueBase = queueData.base.map((e) => deserializeSong(e, savedRoot, cache));
  } else if (queueData.mode === 'all' && savedRoot && savedRoot === rootFolder && songs.length) {
    queueBase = songs.slice();
  } else {
    queueBase = queue.slice();
  }
  queueMode = queueData.mode || 'folder';
  queueFolder = queueData.folder || '';
  queuePos = Math.max(0, Math.min(queue.length - 1, state.pos || 0));
  if (typeof state.folderShuffle === 'boolean') {
    config.folderShuffle = state.folderShuffle;
    updateFolderShuffleBtn();
  }
  resumeCandidate = null;
  resumeFinished = false;
  resumeQueueDirty = true; // rewrite queue file from restored objects
  playCurrent({ autoplay: false, position: state.position || 0 });
  showPage('karaoke');
  showToast('⏯ 已回到上次播放位置，點畫面繼續');
}
window.addEventListener('beforeunload', () => saveResumeState(true, true));
document.addEventListener('visibilitychange', () => {
  if (document.hidden) saveResumeState(true);
});

// ---------- playback ----------
function audioUrl(song) {
  const full = song.absPath || (rootFolder + '/' + song.rel);
  return `http://127.0.0.1:${audioPort}/audio?t=${audioToken}&p=${encodeURIComponent(full)}`;
}
function startQueue(base, startSong, mode, folder) {
  resumeCandidate = null;
  resumeFinished = false;
  resumeQueueDirty = true;
  queueMode = mode;
  queueFolder = folder || '';
  queueBase = base.slice();
  if (config.folderShuffle && mode !== 'all') {
    const rest = shuffleArr(queueBase.filter((x) => x !== startSong));
    queue = [startSong, ...rest];
    queuePos = 0;
  } else if (mode === 'all') {
    queue = shuffleArr(queueBase);
    queuePos = 0;
  } else {
    queue = queueBase.slice();
    queuePos = queue.indexOf(startSong);
    if (queuePos < 0) queuePos = 0;
  }
  playCurrent();
  showPage('karaoke');
}
function playFromFolder(songIdx) {
  const s = songs[songIdx];
  const base = (folderMap.get(s.folder) || []).map((i) => songs[i]);
  startQueue(base, s, 'folder', s.folder);
}
function playShuffleAll() {
  if (!songs.length) return;
  startQueue(songs.slice(), null, 'all', '');
}

// Double-clicked / externally opened file
async function openExternalFile(absPath) {
  if (!initDone) { pendingExternalFile = absPath; return; }
  const norm = absPath.replace(/\\/g, '/');
  // Inside the chosen root folder? Use existing index/folder queue.
  if (rootFolder) {
    const rootNorm = rootFolder.replace(/\\/g, '/').replace(/\/$/, '');
    const ci = platform === 'win32';
    const hay = ci ? norm.toLowerCase() : norm;
    const needle = (ci ? rootNorm.toLowerCase() : rootNorm) + '/';
    if (hay.startsWith(needle)) {
      const rel = norm.slice(rootNorm.length + 1);
      const relCmp = ci ? rel.toLowerCase() : rel;
      const idx = songs.findIndex((x) => (ci ? x.rel.toLowerCase() : x.rel) === relCmp);
      if (idx >= 0) { playFromFolder(idx); return; }
    }
  }
  // Outside root (or no root yet): queue = audio files in same folder
  const dir = norm.slice(0, norm.lastIndexOf('/')) || '/';
  const fileName = norm.split('/').pop();
  let names = [];
  try { names = await window.api.listFolderAudio(dir); } catch {}
  if (!names.length) names = [fileName];
  const dirName = dir.split('/').filter(Boolean).pop() || dir;
  const base = names.map((name) => ({
    rel: name,
    absPath: dir + '/' + name,
    title: baseName(name),
    artist: '',
    album: '',
    folder: dirName,
    external: true,
    tagged: false,
  }));
  let start = base.find((x) => x.rel === fileName)
    || base.find((x) => x.rel.toLowerCase() === fileName.toLowerCase())
    || base[0];
  // Tag for the clicked song first (lyrics lookup), rest in background
  try {
    const tags = await window.api.readTags([start.absPath]);
    const t = tags && tags[0];
    if (t) {
      if (t.title) start.title = t.title;
      if (t.artist) start.artist = t.artist;
      if (t.album) start.album = t.album;
      start.tagged = true;
    }
  } catch {}
  startQueue(base, start, 'external', dirName);
  // background tags for the rest of the folder queue
  (async () => {
    const rest = base.filter((x) => x !== start);
    for (let i = 0; i < rest.length; i += 200) {
      const chunk = rest.slice(i, i + 200);
      let tags;
      try { tags = await window.api.readTags(chunk.map((x) => x.absPath)); } catch { return; }
      chunk.forEach((x, k) => {
        const t = tags[k] || {};
        if (t.title) x.title = t.title;
        if (t.artist) x.artist = t.artist;
        if (t.album) x.album = t.album;
        x.tagged = true;
      });
    }
  })();
}
function reshuffleCurrent() {
  // main-screen reshuffle: whole library
  playShuffleAll();
}
function playCurrent(opts) {
  const autoplay = !opts || opts.autoplay !== false;
  const startAt = (opts && opts.position) || 0;
  const song = queue[queuePos];
  if (!song) return;
  currentSong = song;
  audio.src = audioUrl(currentSong);
  if (startAt > 0) {
    const seekOnce = () => {
      audio.removeEventListener('loadedmetadata', seekOnce);
      const dur = audio.duration;
      audio.currentTime = (isFinite(dur) && dur > 0 && startAt >= dur - 1) ? 0 : startAt;
      lastLineIdx = -2;
      refreshKaraokeLines(true);
      saveResumeState(true);
    };
    audio.addEventListener('loadedmetadata', seekOnce);
    try { audio.currentTime = startAt; } catch {}
  }
  ensureAnalyser();
  resetRippleTrigger();
  if (autoplay) audio.play().catch(() => {});
  else audio.pause();
  lastLineIdx = -2;
  currentLyrics = null;
  updateNowPlaying();
  updateKaraokeStatic();
  updateMiniBar();
  loadLyrics(currentSong);
  loadCover(currentSong);
  updateResumeCard();
  saveResumeState(true);

if ('mediaSession' in navigator) {
    navigator.mediaSession.metadata = new MediaMetadata({
      title: currentSong.title, artist: currentSong.artist, album: currentSong.album,
    });
  }
}
  // ---------- file association UI ----------
function setAssocStatus(t) { $('assoc-status').textContent = t || ''; }
async function refreshAssocUI() {
  if (platform === 'darwin') {
    $('btn-assoc-register').style.display = 'none';
    $('btn-assoc-unregister').style.display = 'none';
    $('assoc-help').textContent = 'Mac：在 Finder 對音樂檔案按右鍵 →「打開檔案的應用程式」→ Space Kara DAP；想設成預設，右鍵 →「取得資訊」→「打開檔案的應用程式」選 Space Kara DAP →「全部更改」。';
    return;
  }
  if (platform !== 'win32') {
    $('assoc-row').style.display = 'none';
    return;
  }
  $('assoc-help').textContent = '註冊後，在檔案上按右鍵 →「開啟方式」→ 選擇 Space Kara DAP →「一律使用此應用程式」即可雙擊播放（Windows 不允許程式直接改預設，需手動選一次）。';
  try {
    const st = await window.api.assocStatus();
    if (st && st.registered) {
      setAssocStatus('已註冊（可在「開啟方式」選 Space Kara DAP）' +
        (st.autoUpdatedFrom ? '；已自動把關聯路徑更新到目前版本' : '') +
        '\n關聯指向：' + (st.registeredPath || '') +
        '\n目前程式：' + (st.exePath || ''));
      $('assoc-status').style.whiteSpace = 'pre-line';
      $('assoc-status').style.wordBreak = 'break-all';
    } else setAssocStatus('尚未註冊');
  } catch { setAssocStatus(''); }
}
$('btn-assoc-register').onclick = async () => {
  setAssocStatus('註冊中…');
  try {
    const r = await window.api.assocRegister();
    setAssocStatus(r && r.ok
      ? '已註冊。請在音樂檔案上按右鍵 →「開啟方式」→ Space Kara DAP →「一律使用」'
      : '註冊失敗');
  } catch { setAssocStatus('註冊失敗'); }
};
$('btn-assoc-unregister').onclick = async () => {
  try {
    const r = await window.api.assocUnregister();
    setAssocStatus(r && r.ok ? '已取消註冊' : '取消失敗');
  } catch { setAssocStatus('取消失敗'); }
};
window.api.onOpenFilePath((f) => { openExternalFile(f); });
async function refreshCacheSize() {
  try {
    const info = await window.api.cacheInfo();
    const mb = (info.totalBytes / 1024 / 1024).toFixed(1);
    $('cache-size').textContent = '快取約 ' + mb + ' MB（歌詞 ' +
      (info.lyricsBytes / 1024).toFixed(0) + ' KB / 封面 ' +
      (info.coverBytes / 1024 / 1024).toFixed(1) + ' MB）';
  } catch {}
}
$('btn-clear-cache').onclick = async () => {
  try {
    await window.api.clearCache();
    lyricsCache = {};
    $('cache-size').textContent = '已清除快取';
    showToast('已清除歌詞與封面快取');
  } catch { $('cache-size').textContent = '清除失敗'; }
};

function nextSong(auto) {
  if (!queue.length) return;
  if (queuePos < queue.length - 1) {
    queuePos++;
    playCurrent();
    return;
  }
  // at last song
  if (queueMode === 'all') {
    const last = queue[queuePos];
    resumeQueueDirty = true;
    queue = shuffleArr(songs.slice());
    if (queue.length > 1 && queue[0] === last) [queue[0], queue[1]] = [queue[1], queue[0]];
    queuePos = 0;
    playCurrent();
  } else if (config.folderShuffle) {
    const last = queue[queuePos];
    resumeQueueDirty = true;
    queue = shuffleArr(queueBase);
    if (queue.length > 1 && queue[0] === last) [queue[0], queue[1]] = [queue[1], queue[0]];
    queuePos = 0;
    playCurrent();
  } else {
    // sequential folder/external: loop back to the first song, whether the
    // last song finished on its own (auto) or next was pressed manually.
    // playCurrent() also saves resume state at pos 0.
    queuePos = 0;
    playCurrent();
  }
}
function prevSong(force) {
  if (!queue.length) return;
  if ((!force && audio.currentTime > 3) || queuePos === 0) { audio.currentTime = 0; return; }
  queuePos--;
  playCurrent();
}
function togglePlay() {
  if (!currentSong) return;
  if (audio.paused) { ensureAnalyser(); audio.play().catch(() => {}); }
  else audio.pause();
}

audio.addEventListener('ended', () => nextSong(true));
audio.addEventListener('error', () => {
  if (!currentSong || !queue.length) return;
  // Guard against stale errors from a src that was just replaced
  const errSong = currentSong;
  const errSrc = audio.src;
  setTimeout(() => {
    if (currentSong !== errSong || audio.src !== errSrc || !audio.error) return;
    handleAudioError();
  }, 400);
}, true);
function handleAudioError() {
  if (!currentSong || !queue.length) return;
  audioErrorStreak++;
  // Queues loop in every mode now, so stop only after every song in the
  // queue has failed in a row; otherwise skip ahead (wrapping at the end).
  if (audioErrorStreak >= Math.max(1, queue.length)) {
    resumeFinished = true;
    showToast('⚠ 檔案讀不到，已停止');
    return;
  }
  showToast('⚠ 檔案讀不到，跳到下一首');
  nextSong(false);
}
audio.addEventListener('play', () => {
  audioErrorStreak = 0;
  if (resumeFinished) { resumeFinished = false; resumeQueueDirty = true; }
  ensureAnalyser();
  resetRippleTrigger();
  if ($('karaoke').classList.contains('active')) startFx();
  syncPlayButtons();
});
audio.addEventListener('pause', () => { syncPlayButtons(); saveResumeState(true); });
audio.addEventListener('seeked', () => saveResumeState(false));
// v7.22: hide the mouse cursor on the karaoke page while playing
// after 2s without movement; any move shows it and re-arms the
// timer. Paused or on other pages the cursor always stays visible.
let cursorHideTimer = 0;
function updateCursorHide() {
  const el = $('karaoke');
  clearTimeout(cursorHideTimer); cursorHideTimer = 0;
  el.classList.remove('cursor-hidden');
  if (!audio.paused && el.classList.contains('active')) {
    cursorHideTimer = setTimeout(() => el.classList.add('cursor-hidden'), 2000);
  }
}
function syncPlayButtons() {
  updateCursorHide();
  if (audio.paused && typeof resetFxText === 'function') { /* settled in drawFx */ }
  const icon = audio.paused ? '▶' : '⏸';
  $('btn-play').textContent = icon;
  $('mini-play').textContent = icon;
  const hint = $('k-paused-hint');
  const show = audio.paused && $('karaoke').classList.contains('active');
  hint.style.opacity = show ? 1 : 0;
  $('btn-page').classList.toggle('fade-out', !audio.paused);
  $('btn-template').classList.toggle('fade-out', !audio.paused);
  $('k-track-btns').classList.toggle('fade-out', !audio.paused);
  $('k-volume').classList.toggle('fade-out', !audio.paused);
  $('k-lyric-size').classList.toggle('fade-out', !audio.paused);
  $('k-font-row').classList.toggle('fade-out', !audio.paused);
  $('btn-fullscreen').classList.toggle('fade-out', !audio.paused);
}
function updateMiniBar() {
  if (!currentSong) { $('mini-bar').classList.remove('show'); return; }
  $('mini-bar').classList.add('show');
  $('mini-title').textContent = `♪ ${currentSong.title}${currentSong.artist ? ' — ' + currentSong.artist : ''}`;
  syncPlayButtons();
}
function updateNowPlaying() {
  if (!currentSong) return;
  $('np-folder').textContent = folderDisplay(currentSong.folder);
  $('np-title').textContent = currentSong.title;
  $('np-artist').textContent = parsedArtist(currentSong);
  $('np-lyric').textContent = lyricsOffFor(currentSong) ? '歌詞已關閉' : (currentLyrics ? '' : '無歌詞');
  $('np-lyric').style.color = accent;
  updateFolderShuffleBtn();
}
function updateFolderShuffleBtn() {
  const b = $('btn-folder-shuffle');
  b.textContent = config.folderShuffle ? '資料夾隨機' : '資料夾順播';
  b.classList.toggle('on', !!config.folderShuffle);
}
function updateKaraokeStatic() {
  if (!currentSong) return;
  $('k-nl-folder').textContent = folderDisplay(currentSong.folder);
  $('k-nl-title').textContent = currentSong.title;
  $('k-nl-artist').textContent = parsedArtist(currentSong);
  $('k-cur').style.color = accent;
  $('k-nl-title').style.color = accent;
  syncLyricsToggleBtn();
  refreshKaraokeLines(true);
}
// Per-song lyrics on/off (wrong-lyrics case): remembered by file path in
// config.lyricsOff; when off, karaoke shows the no-lyrics title screen.
function songPathKey(song) {
  if (!song) return '';
  const full = song.absPath || (rootFolder && song.rel ? rootFolder + '/' + song.rel : song.rel || song.title || '');
  return String(full).replace(/\\/g, '/').toLowerCase();
}
function lyricsOffFor(song) {
  return !!(config.lyricsOff && config.lyricsOff[songPathKey(song)]);
}
function effectiveLyrics() {
  return (currentLyrics && !lyricsOffFor(currentSong)) ? currentLyrics : null;
}
function syncLyricsToggleBtn() {
  $('btn-lyrics-toggle').textContent = lyricsOffFor(currentSong) ? '開啟歌詞' : '關閉歌詞';
}
$('btn-lyrics-toggle').onclick = (e) => {
  e.stopPropagation();
  if (!currentSong) return;
  if (!config.lyricsOff || typeof config.lyricsOff !== 'object') config.lyricsOff = {};
  const key = songPathKey(currentSong);
  if (config.lyricsOff[key]) delete config.lyricsOff[key];
  else config.lyricsOff[key] = true;
  saveConfig();
  syncLyricsToggleBtn();
  lastLineIdx = -2;
  updateNowPlaying();
  refreshKaraokeLines(true);
  showToast(lyricsOffFor(currentSong) ? '歌詞已關閉（這首）' : '歌詞已開啟（這首）');
};

// ---------- lyrics ----------
function titleCandidates(title) {
  const out = [];
  const push = (t) => { t = (t || '').trim(); if (t && !out.includes(t)) out.push(t); };
  const m = /^(?:S\d+)?(?:OP|ED|IN|CH|MOP)\d*\s*[-_:：]\s*(.+)$/i.exec(title);
  if (m) push(m[1]);
  const hy = title.indexOf('-');
  if (hy > 0) push(title.slice(hy + 1));
  push(title);
  return out;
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
  const lines = [];
  for (const raw of lrc.split('\n')) {
    const times = [...raw.matchAll(/\[(\d+):(\d+(?:\.\d+)?)\]/g)];
    if (!times.length) continue;
    const text = raw.replace(/\[[^\]]*\]/g, '').trim();
    for (const t of times) lines.push([parseInt(t[1], 10) * 60 + parseFloat(t[2]), text]);
  }
  lines.sort((a, b) => a[0] - b[0]);
  return lines.length ? lines : null;
}
async function loadLyrics(song) {
  const token = ++lyricsToken;
  const fileBase = song.rel ? String(song.rel).split('/').pop() : song.title;
  const key = 'v4|' + song.title + '|' + (song.artist || '') + '|' + fileBase;
  if (key in lyricsCache) {
    currentLyrics = lyricsCache[key];
    if (token === lyricsToken) { updateNowPlaying(); refreshKaraokeLines(true); }
    return;
  }
  const dur = isFinite(audio.duration) && audio.duration > 0 ? Math.round(audio.duration) : 0;
  let lines = null;
  try {
    // Sequential fallback inside LyricsSources: next source only on miss.
    const hit = await window.LyricsSources.fetchLyrics(
      (opts) => window.api.httpRequest(opts),
      { title: song.title, artist: song.artist || '', album: song.album || '', rel: song.rel, fileName: fileBase },
      dur);
    if (hit && hit.lines) lines = hit.lines;
  } catch (e) { console.error('lyrics fetch', e); }
  if (token !== lyricsToken) return;
  currentLyrics = lines;
  lyricsCache[key] = currentLyrics; // hits and misses cached, no expiry
  clearTimeout(lyricsSaveTimer);
  lyricsSaveTimer = setTimeout(() => window.api.saveLyricsCache(lyricsCache), 1000);
  updateNowPlaying();
  refreshKaraokeLines(true);
}

// ---------- album cover ----------
let coverToken = 0;
async function loadCover(song) {
  const token = ++coverToken;
  const img = $('np-cover'), ph = $('np-cover-ph');
  img.style.display = 'none'; img.removeAttribute('src'); ph.style.display = '';
  if (!song || !window.api.getCover) return;
  try {
    const file = song.absPath || (rootFolder ? rootFolder + '/' + song.rel : null);
    const r = await window.api.getCover({
      file, title: song.title, artist: parsedArtist(song), album: song.album || '',
    });
    if (token !== coverToken || currentSong !== song) return;
    if (r && r.dataUrl) { img.src = r.dataUrl; img.style.display = 'block'; ph.style.display = 'none'; }
  } catch (e) { console.error('cover', e); }
}

// ---------- karaoke lines ----------
function lyricPos() {
  let pos = audio.currentTime || 0;
  // duration-header correction: scale up if player duration shorter than last timestamp
  if (currentLyrics && currentLyrics.length && isFinite(audio.duration) && audio.duration > 0) {
    const last = currentLyrics[currentLyrics.length - 1][0];
    if (audio.duration < last) pos = pos * Math.min(1.5, last / audio.duration);
  }
  if (template === 'glow') pos += 0.2; else if (template === 'starlight') pos += 1.0; else if (template === 'dash') pos += 1.5;
  return pos;
}
function currentLineIndex(pos) {
  if (!currentLyrics) return -1;
  let lo = 0, hi = currentLyrics.length - 1, ans = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (currentLyrics[mid][0] <= pos) { ans = mid; lo = mid + 1; } else hi = mid - 1;
  }
  return ans;
}
function lineText(i) {
  if (!currentLyrics || i < 0 || i >= currentLyrics.length) return '';
  return currentLyrics[i][1] || '♪';
}
let fxLineStart = 0, fxLineGap = 0, fxStarSeed = 0;
function lineGapSec(idx) {
  if (!currentLyrics || idx < 0 || idx + 1 >= currentLyrics.length) return 0;
  return Math.max(0, currentLyrics[idx + 1][0] - currentLyrics[idx][0]);
}
function refreshKaraokeLines(force) {
  const has = !!effectiveLyrics();
  $('karaoke').classList.toggle('dash-lyrics', template === 'dash' && has);
  $('k-nolyrics').style.display = has ? 'none' : 'flex';
  $('k-prev').style.display = has ? '' : 'none';
  $('k-cur').style.display = has ? '' : 'none';
  $('k-next').style.display = has ? '' : 'none';
  if (!has) {
    if (lastLineIdx !== -2 || force) {
      lastLineIdx = -2; fxLineStart = performance.now() / 1000; fxStarSeed++;
      resetFxText();
    }
    return;
  }
  const idx = currentLineIndex(lyricPos());
  if (!force && idx === lastLineIdx) return;
  const first = lastLineIdx === -2;
  const oldText = $('k-cur').textContent;
  const oldIdx = lastLineIdx;
  lastLineIdx = idx;
  fxLineStart = performance.now() / 1000;
  fxLineGap = lineGapSec(idx);
  fxStarSeed = idx;
  const cur = $('k-cur');
  const apply = () => {
    $('k-prev').textContent = lineText(idx - 1);
    cur.textContent = idx < 0 ? '♪' : lineText(idx);
    $('k-next').textContent = lineText(idx + 1);
    $('np-lyric').textContent = idx < 0 ? '' : lineText(idx);
    if (template === 'starlight') setupStarChars();
  };
  if (template === 'dash') {
    if (!first && !force && oldIdx >= 0 && oldText && oldText !== '♪') startDashGhost(oldText);
    triggerDustBoost();
    apply(); cur.style.transition = ''; cur.style.opacity = 0; cur.style.transform = 'scale(0.3)'; dashScaleNow = 0.3;
    return;
  }
  if (template === 'starlight') { apply(); cur.style.transition = ''; return; }
  if (first || force) { apply(); cur.style.opacity = 1; return; }
  if (template === 'glow') {
    cur.style.transition = 'opacity .16s'; cur.style.opacity = 0;
    setTimeout(() => { apply(); cur.style.opacity = 1; }, 160);
  } else {
    apply(); cur.classList.remove('slide-in'); void cur.offsetWidth; cur.classList.add('slide-in');
  }
}
function setupStarChars() {
  const cur = $('k-cur');
  if (((fxStarSeed % 6) + 6) % 6 !== 3) return;
  const text = cur.textContent;
  if (text.length < 2 || text.length > 40) return;
  cur.textContent = '';
  for (const ch of text) {
    const s = document.createElement('span');
    s.textContent = ch; s.style.display = 'inline-block'; s.style.opacity = '0';
    // v7.22: a lone space in an inline-block collapses to zero
    // width, eating the gap in lyrics like 「傷つき 悲しみ」
    if (/\s/.test(ch)) s.style.whiteSpace = 'pre';
    cur.appendChild(s);
  }
}
function resetFxText() {
  for (const id of ['k-cur', 'k-nl-title', 'k-ghost', 'k-nolyrics']) {
    const el = $(id); if (!el) continue;
    el.style.transform = ''; el.style.opacity = ''; el.style.textShadow = '';
    el.style.letterSpacing = ''; el.style.clipPath = '';
  }
  $('k-cur').style.color = accent; $('k-nl-title').style.color = accent;
  $('k-prev').style.opacity = ''; $('k-next').style.opacity = '';
  $('k-prev').style.transform = ''; $('k-next').style.transform = '';
  dashGhost = null; $('k-ghost').style.display = 'none';
}

// ---------- effects ----------
let audioCtx = null, analyser = null, mediaSource = null;
let fxRaf = 0, fxRunning = false;
let ripples = [];
let smoothLevel = 0;
let tdData = null, freqData = null;
let specBars = new Array(24).fill(0); // v7.26: per-bar smoothed levels, phone parity
let zeroDataSince = null, lastAnalyserReconnect = 0;
let lastFxNow = 0, fxAmp = 0;
let stars = [], sparkles = [], streaks = [], dust = [];
let starAcc = 0, sparkleAcc = 0, streakAcc = 0, dustAcc = 0;
let starAmp = 0, starLevel = 0, dashAmp = 0, dashLevel = 0;
let dashRotation = 0, dashTime = 0, dustTime = 0, starTime = 0;
let dashGhost = null, dashCruiseVel = 0.16, dashScaleNow = 1;
let dustBoostT = -1, dustBoostMul = 1;
// v7.23: auto-gain removed from all templates (spectrum already
// raw since v7.17). v7.24: raw amplified x2.5 before the mapping
// (fixed reference 0.15 -> 0.06) so effects reach the old
// full-volume feel around 60% volume; amp = 0.82 + relDb/42
// against 0.06, i.e. +0.19 over v7.23, clamped at 1. Silence
// check uses the ORIGINAL raw (<= 0.0006 = 0).
const FX_GAIN = 2.5;
function rawNormalize(raw) {
  if (raw <= 0.0006) return 0;
  return Math.max(0, Math.min(1, 0.82 + (20 * Math.log10(raw * FX_GAIN / 0.15)) / 42));
}
// v7.26: phone smoothing coefficients are per-frame at its 30fps
// tick; desktop rAF runs ~60fps, so convert a per-1/30s coefficient
// to the actual frame dt or every time constant halves.
function smoothCoeff(c, dt) { return 1 - Math.pow(1 - c, dt * 30); }
// v7.26: WebAudio float-frequency magnitude (|DFT|/fftSize through
// a Blackman window, coherent gain ~0.42) reads ~2.5x smaller than
// Android Visualizer magnitude for the same signal; calibrate so
// spectrum bar heights land in the phone's range (simulated on the
// user's clip: mean bar 0.28 at 60% volume vs phone 0.26-0.39).
const SPEC_MAG_CAL = 2.5;
function gatedLevel(amp, gamma) {
  const g = Math.max(0, Math.min(1, (amp - 0.24) / (0.72 - 0.24)));
  return Math.pow(g, gamma);
}
function smoothstep(x) { x = Math.max(0, Math.min(1, x)); return x * x * (3 - 2 * x); }
function triggerDustBoost() {
  if (template !== 'dash') return;
  const s = Math.max(0, Math.min(1, (dustBoostMul - 1) / 2));
  const x = 0.5 - Math.sin(Math.asin(1 - 2 * s) / 3);
  dustBoostT = x * 0.35;
}
function dustBoostEnvelope(t) {
  if (t < 0.35) return 1 + 2 * smoothstep(t / 0.35);
  if (t < 1.0) return 3;
  if (t < 1.5) return 1 + 2 * (1 - smoothstep((t - 1.0) / 0.5));
  return 1;
}
function startDashGhost(text) {
  dashGhost = { text, t0: performance.now() / 1000, fromScale: Math.max(0.3, dashScaleNow), fromAlpha: parseFloat($('k-cur').style.opacity || '1') || 1 };
  const g = $('k-ghost'); g.textContent = text; g.style.display = 'flex'; g.style.color = accent;
  // v7.16: initialize ghost paint state synchronously. Previously
  // it kept the previous ghost's end state (opacity~0, scale~2.9)
  // for the handoff frame while the new line was opacity 0, so
  // the lyric vanished/flickered for exactly one frame.
  g.style.transform = `scale(${dashGhost.fromScale})`;
  g.style.opacity = dashGhost.fromAlpha;
  g.style.textShadow = $('k-cur').style.textShadow;
}
function accentHsl() {
  const [r, g, b] = hexToRgb(accent).map((v) => v / 255);
  const mx = Math.max(r, g, b), mn = Math.min(r, g, b); let h = 0;
  const d = mx - mn;
  if (d) {
    if (mx === r) h = ((g - b) / d) % 6; else if (mx === g) h = (b - r) / d + 2; else h = (r - g) / d + 4;
    h *= 60; if (h < 0) h += 360;
  }
  const l = (mx + mn) / 2;
  const s = d ? d / (1 - Math.abs(2 * l - 1)) : 0;
  return [h, s, l];
}
function hsla(h, s, l, a) { return `hsla(${((h % 360) + 360) % 360},${Math.round(Math.max(0, Math.min(1, s)) * 100)}%,${Math.round(Math.max(0, Math.min(1, l)) * 100)}%,${a})`; }
function mixWhiteCss(f) {
  const c = hexToRgb(accent).map((v) => Math.round(v + (255 - v) * f));
  return `rgb(${c.join(',')})`;
}

const rippleTrigger = new window.RippleTrigger();
let lastRippleSpawn = 0;

function resetRippleTrigger() {
  rippleTrigger.reset(performance.now() / 1000);
}

// Single MediaElementSource + Analyser for the audio element's whole
// lifetime (createMediaElementSource may only be called once per element;
// changing audio.src per track is fine and keeps feeding the same graph).
// Safe to call on every play/track change: it just resumes the context.
function ensureAnalyser(allowCreate) {
  if (audioCtx) {
    if (audioCtx.state !== 'running') audioCtx.resume().catch(() => {});
    return;
  }
  // Only create the graph from the karaoke screen (a user-gesture path);
  // creating it while suspended would silence playback until resumed.
  // Play/track-change handlers call this without allowCreate and simply
  // resume the existing context.
  if (!allowCreate) return;
  try {
    audioCtx = new (window.AudioContext || window.webkitAudioContext)();
    mediaSource = audioCtx.createMediaElementSource(audio);
    analyser = audioCtx.createAnalyser();
    analyser.fftSize = 2048;
    analyser.smoothingTimeConstant = 0.45;
    mediaSource.connect(analyser);
    analyser.connect(audioCtx.destination);
    tdData = new Uint8Array(analyser.fftSize);
    freqData = new Float32Array(analyser.frequencyBinCount); // v7.26: float dB, not byte
    if (audioCtx.state !== 'running') audioCtx.resume().catch(() => {});
  } catch { analyser = null; }
}
function reconnectAnalyser() {
  if (!audioCtx || !mediaSource || !analyser) return;
  try {
    mediaSource.disconnect();
    analyser.disconnect();
    mediaSource.connect(analyser);
    analyser.connect(audioCtx.destination);
  } catch {}
  if (audioCtx.state !== 'running') audioCtx.resume().catch(() => {});
}
function startFx() {
  ensureAnalyser(true);
  if (fxRunning) return;
  fxRunning = true;
  const loop = () => {
    if (!fxRunning) return;
    // Schedule next frame first so an exception in drawing can never
    // permanently kill the effect loop.
    fxRaf = requestAnimationFrame(loop);
    try {
      refreshKaraokeLines(false);
      drawFx();
    } catch (err) {
      console.error('fx loop error', err);
    }
  };
  loop();
}
function stopFx() {
  fxRunning = false;
  cancelAnimationFrame(fxRaf);
}
document.addEventListener('visibilitychange', () => {
  if (!document.hidden && $('karaoke').classList.contains('active')) startFx();
});
function hexToRgb(hex) {
  const m = /^#?([0-9a-f]{6})$/i.exec(hex);
  if (!m) return [74, 222, 128];
  const n = parseInt(m[1], 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}
function drawFx() {
  const canvas = $('fx');
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth, h = canvas.clientHeight;
  if (canvas.width !== w * dpr || canvas.height !== h * dpr) {
    canvas.width = w * dpr; canvas.height = h * dpr;
  }
  const ctx = canvas.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);

  let level = 0, rawLevel = 0;
  let freqDb = null;   // float dB spectrum (ripple + spectrum)
  const fxNow0 = performance.now() / 1000;
  const fxDt = lastFxNow ? Math.min(0.05, Math.max(0, fxNow0 - lastFxNow)) : 0.016;
  lastFxNow = fxNow0;
  if (analyser && !audio.paused) {
    analyser.getByteTimeDomainData(tdData);
    let sum = 0;
    for (let i = 0; i < tdData.length; i++) { const v = (tdData[i] - 128) / 128; sum += v * v; }
    rawLevel = Math.sqrt(sum / tdData.length);
    // v7.26: the app volume slider already feeds the analyser
    // (verified in Electron: RMS scales 1 / 0.5 / 0.25 with
    // audio.volume), same as phone AS_PLAYED reading device
    // volume. Do NOT multiply audio.volume in again or volume
    // would count twice. Windows system volume is downstream of
    // the graph and cannot be read; use the app slider to match
    // the phone's listening level.
    level = rawNormalize(rawLevel);
    analyser.getFloatFrequencyData(freqData);
    // No auto-gain anywhere: ripple and spectrum both read the
    // raw spectrum; silence reads 0.
    freqDb = rawLevel > 0.0006 ? freqData : null;
    // Watchdog: playing but analyser returns pure silence for a while
    // (suspended context / broken graph) -> resume + reconnect, throttled.
    // A genuinely silent passage just gets a harmless reconnect.
    const nowSec = performance.now() / 1000;
    if (rawLevel === 0) {
      if (zeroDataSince === null) zeroDataSince = nowSec;
      else if (nowSec - zeroDataSince > 2 && nowSec - lastAnalyserReconnect > 5) {
        lastAnalyserReconnect = nowSec;
        zeroDataSince = nowSec;
        reconnectAnalyser();
      }
    } else {
      zeroDataSince = null;
    }
  }
  // fast attack, slower release
  fxAmp = level;
  smoothLevel += (level - smoothLevel) * smoothCoeff(level > smoothLevel ? 0.8 : 0.32, fxDt);
  const [r, g, b] = hexToRgb(accent);
  const cur = $('k-cur');
  const nlTitle = $('k-nl-title');
  const setTextTransform = (t) => { cur.style.transform = t; nlTitle.style.transform = t; };
  const now = performance.now() / 1000;

  if (template === 'glow') {
    // v7.26: phone formula verbatim (Effects.kt). The old desktop
    // alpha capped out at smoothLevel>=0.385, so the glow sat at a
    // constant 0.465 all song -- a fixed fog that never followed
    // volume, which read as averaging. Radius is min(w,h)-based
    // like the phone, not 1.7x the long edge.
    const cx = w * 0.42, cy = h * 0.44;
    const gLevel = Math.pow(smoothLevel, 1.6);
    const radius = Math.min(w, h) * 0.55 * (0.62 + 0.8 * gLevel);
    const alpha = (5 + 195 * gLevel) / 255;
    const grad = ctx.createRadialGradient(cx, cy, 0, cx, cy, radius);
    grad.addColorStop(0, `rgba(${r},${g},${b},${alpha})`);
    grad.addColorStop(1, `rgba(${r},${g},${b},0)`);
    ctx.fillStyle = grad;
    ctx.beginPath(); ctx.arc(cx, cy, radius, 0, Math.PI * 2); ctx.fill();
    // gentle sway, phone amplitudes (7px/4px/1.1deg, widened by amp)
    const sway = 0.45 + 0.55 * smoothLevel;
    const dx = Math.sin(now * 0.9) * 7 * sway;
    const dy = Math.sin(now * 0.65 + 1.3) * 4 * sway;
    const rot = Math.sin(now * 0.8 + 0.5) * 1.1 * sway;
    setTextTransform(`translate(${dx}px, ${dy}px) rotate(${rot}deg)`);
  } else if (template === 'spectrum') {
    setTextTransform('');
    // v7.26: phone parity -- 24 log-spaced bars (40Hz..12kHz),
    // single-bin linear magnitude through the same rawNormalize
    // (42dB range, ref 0.06), per-bar attack/release smoothing.
    // The old byte data was a -100..-30dB compressed map read at
    // band maximum, ~10x hotter than the phone: a wall of full
    // bars. Float dB -> linear magnitude, SPEC_MAG_CAL for the
    // WebAudio/Android scale difference. Silence: freqDb null,
    // targets 0, bars decay to the 4px floor like the phone.
    const bars = 24;
    const bw = w / bars;
    const maxH = h * 0.57;
    const bottom = h - 8;
    const nyq = (audioCtx ? audioCtx.sampleRate : 48000) / 2;
    ctx.fillStyle = `rgba(${r},${g},${b},0.5)`;
    for (let i = 0; i < bars; i++) {
      let target = 0;
      if (freqDb) {
        const f = 40 * Math.pow(12000 / 40, i / (bars - 1));
        const bin = Math.min(freqDb.length - 1, Math.round(f / nyq * freqDb.length));
        const mag = Math.pow(10, freqDb[bin] / 20) * SPEC_MAG_CAL;
        target = rawNormalize(mag);
      }
      specBars[i] += (target - specBars[i]) *
        smoothCoeff(target > specBars[i] ? 0.6 : 0.18, fxDt);
      const bh = Math.max(4, specBars[i] * maxH);
      const x = i * bw + bw * 0.18, bwBar = bw * 0.64;
      ctx.beginPath();
      if (ctx.roundRect) ctx.roundRect(x, bottom - bh, bwBar, bh, 6);
      else ctx.rect(x, bottom - bh, bwBar, bh);
      ctx.fill();
    }
  } else if (template === 'ripple') {
    // jitter halved + scale pulse; v7.17: text jitter strength x0.7
    // (displacement/rotation only); v7.27: whole text jitter x0.7
    // again, scale pulse included (0.7*0.7=0.49 displacement,
    // dy bias 4->2.8, scale cap 0.09->0.063, slope 0.35->0.245)
    const j = smoothLevel;
    const dx = (Math.random() - 0.5) * 14 * 0.49 * j;
    const dy = (Math.random() - 0.5) * 10 * 0.49 * j + j * 2.8;
    const rot = (Math.random() - 0.5) * 1.4 * 0.49 * j;
    const scale = 1 + Math.min(0.063, smoothLevel * 0.245);
    setTextTransform(`translate(${dx}px, ${dy}px) rotate(${rot}deg) scale(${scale})`);
    if (freqDb && !audio.paused) {
      const nyq = (audioCtx ? audioCtx.sampleRate : 48000) / 2;
      const bands = [[40, 160], [300, 2000], [4000, 10000]];
      // v7.26: float dB back to the byte-frac scale fx-trigger.js
      // was calibrated on ((dB+100)/70, clamped) so v7.25 trigger
      // sensitivity is unchanged.
      const energies = bands.map(([f0, f1]) => {
        const b0 = Math.max(1, Math.floor(f0 / nyq * freqDb.length));
        const b1 = Math.max(b0 + 1, Math.floor(f1 / nyq * freqDb.length));
        let sum = 0;
        for (let k = b0; k < b1 && k < freqDb.length; k++) {
          sum += Math.max(0, Math.min(1, (freqDb[k] + 100) / 70));
        }
        return sum / (b1 - b0);
      });
      const fired = rippleTrigger.update(energies, level, now);
      if (fired.length && now - lastRippleSpawn >= 0.2) {
        // v7.25: global spawn cooldown 200ms like phone v55
        // (was 80ms); at most the two strongest bands per beat,
        // so the screen stays lively without filling up.
        const floors = [0.035, 0.03, 0.018]; // v7.25: keep in sync with fx-trigger.js
        fired.sort((a, b2) => energies[b2] / floors[b2] - energies[a] / floors[a]);
        for (const bi of fired.slice(0, 2)) {
          if (ripples.length >= 6) break;
          // v7.26: strength like phone (energy over baseline /3);
          // positions/speeds phone parity (band speed 1/1.25/1.6).
          const base = rippleTrigger.baseline[bi] || energies[bi];
          ripples.push({
            x: w * (0.14 + Math.random() * 0.64),
            y: h * (0.14 + Math.random() * 0.54),
            t0: now,
            band: bi,
            strength: Math.min(1, energies[bi] / Math.max(base, 1e-6) / 3),
            speed: bi === 2 ? 1.6 : bi === 1 ? 1.25 : 1,
          });
          lastRippleSpawn = now;
        }
      }
    }
    // v7.26: phone ring drawing -- soft ambient glow behind the
    // rings, alpha/line-width from strength, inner echo ring,
    // expansion max(w,h)*0.8/1.3s with per-frame alpha x0.945
    // decay (dt-corrected). Old desktop rings were fixed alpha
    // 0.65 / width 5 / slower min-edge expansion: thin and faint.
    {
      const gr = Math.min(w, h) * 0.5 * (0.8 + 0.45 * smoothLevel);
      const grad = ctx.createRadialGradient(w * 0.42, h * 0.44, 0, w * 0.42, h * 0.44, gr);
      grad.addColorStop(0, `rgba(${r},${g},${b},${(26 + 95 * smoothLevel) / 255})`);
      grad.addColorStop(1, `rgba(${r},${g},${b},0)`);
      ctx.fillStyle = grad;
      ctx.beginPath(); ctx.arc(w * 0.42, h * 0.44, gr, 0, Math.PI * 2); ctx.fill();
    }
    const maxR = Math.max(w, h) * 0.8;
    ripples = ripples.filter((rp) => {
      rp.rad = (rp.rad || 30) + maxR / 1.3 * rp.speed * fxDt;
      rp.alpha = (rp.alpha === undefined ? 0.75 + 0.25 * rp.strength : rp.alpha) *
        Math.pow(0.945, fxDt * 30);
      return rp.alpha >= 0.02 && rp.rad <= maxR;
    });
    for (const rp of ripples) {
      const lighten = rp.band === 0 ? 0 : rp.band === 1 ? 0.3 : 0.55;
      const lr = Math.round(r + (255 - r) * lighten);
      const lg = Math.round(g + (255 - g) * lighten);
      const lb = Math.round(b + (255 - b) * lighten);
      ctx.beginPath();
      ctx.arc(rp.x, rp.y, rp.rad, 0, Math.PI * 2);
      ctx.strokeStyle = `rgba(${lr},${lg},${lb},${rp.alpha})`;
      ctx.lineWidth = 6 + 13 * rp.strength;
      ctx.stroke();
      if (rp.rad > 70) {
        ctx.beginPath();
        ctx.arc(rp.x, rp.y, rp.rad * 0.72, 0, Math.PI * 2);
        ctx.strokeStyle = `rgba(${lr},${lg},${lb},${rp.alpha * 130 / 255})`;
        ctx.lineWidth = 3 + 6 * rp.strength;
        ctx.stroke();
      }
    }
  } else if (template === 'starlight') {
    drawStarlight(ctx, w, h, r, g, b, now, fxDt);
  } else if (template === 'dash') {
    drawDash(ctx, w, h, r, g, b, now, fxDt);
  }
  if (template !== 'starlight' && template !== 'dash') {
    $('k-cur').style.textShadow = ''; $('k-nl-title').style.textShadow = '';
  }
}

function starEntranceTransform(el, isTitle) {
  const gap = isTitle ? 2.6 : (fxLineGap || 2.6);
  const dur = Math.max(0.84, Math.min(2.16, Math.min(gap * 2, Math.max(0.84, gap * 4 / 3))));
  const elapsed = performance.now() / 1000 - fxLineStart;
  const f = Math.max(0, Math.min(1, elapsed / dur));
  const e = 1 - Math.pow(1 - f, 2.6); // decelerate
  const variant = ((fxStarSeed % 6) + 6) % 6;
  el.style.clipPath = ''; el.style.letterSpacing = '';
  const pf = Math.max(0, Math.min(1, (e - 0.25) / 0.75));
  if (!isTitle) {
    $('k-prev').style.opacity = 0.25 + 0.75 * pf;
    $('k-next').style.opacity = 0.25 + 0.75 * pf;
    $('k-prev').style.transform = `translateY(${10 * (1 - pf)}px)`;
    $('k-next').style.transform = `translateY(${10 * (1 - pf)}px)`;
  }
  if (f >= 1) {
    el.style.transform = `translateY(${Math.sin(performance.now() / 1000 * 0.8) * 2}px)`;
    el.style.opacity = 1;
    if (variant === 3 && el.children.length) el.textContent = el.textContent;
    return;
  }
  if (variant === 0) {
    el.style.opacity = 1;
    el.style.transform = `translateX(${-46 * (1 - e)}px)`;
    el.style.clipPath = `inset(-20% ${(1 - (0.08 + 0.92 * e)) * 100}% -20% -5%)`;
  } else if (variant === 1) {
    const o = 1 + 2.4 * Math.pow(e - 1, 3) + 1.4 * Math.pow(e - 1, 2); // overshoot-ish
    const sc = 0.68 + 0.32 * Math.max(0, o);
    el.style.transform = `scale(${sc})`; el.style.opacity = Math.min(1, e * 2.2);
  } else if (variant === 2) {
    el.style.letterSpacing = `${0.42 * (1 - e)}em`;
    el.style.transform = `translateY(${14 * (1 - e)}px)`; el.style.opacity = Math.min(1, e * 1.8);
  } else if (variant === 3) {
    el.style.opacity = 1; el.style.transform = '';
    const spans = el.children;
    if (spans.length) {
      const n = spans.length;
      for (let i = 0; i < n; i++) {
        const cf = Math.max(0, Math.min(1, (e * (n + 4) - i) / 4));
        const ce = 1 - (1 - cf) * (1 - cf);
        spans[i].style.opacity = ce;
        spans[i].style.transform = `translateY(${26 * (1 - ce)}px)`;
      }
    } else { el.style.opacity = e; el.style.transform = `translateY(${20 * (1 - e)}px)`; }
  } else if (variant === 4) {
    el.style.transform = `translateX(${72 * (1 - e)}px) skewX(${-18 * (1 - e)}deg)`;
    el.style.opacity = Math.min(1, e * 2);
  } else {
    const o = 1 + 1.8 * Math.pow(e - 1, 3) + 0.8 * Math.pow(e - 1, 2);
    el.style.transform = `translateY(${-54 * (1 - o)}px) rotate(${-3.2 * (1 - o)}deg)`;
    el.style.opacity = Math.min(1, e * 2.2);
  }
}
function drawStarShape(ctx, x, y, rad, hue, sat, light, alpha) {
  const wdt = rad * 0.22;
  // D edge fade: radial gradient so tips dissolve instead of ending hard
  const gr = ctx.createRadialGradient(x, y, 0, x, y, rad);
  for (const [pos, f] of STAR_EDGE_FADE_STOPS) gr.addColorStop(pos, hsla(hue, sat, light, alpha * f));
  ctx.fillStyle = gr;
  ctx.beginPath();
  ctx.moveTo(x, y - rad); ctx.quadraticCurveTo(x, y, x + wdt, y);
  ctx.quadraticCurveTo(x, y, x, y + rad); ctx.quadraticCurveTo(x, y, x - wdt, y);
  ctx.quadraticCurveTo(x, y, x, y - rad); ctx.closePath(); ctx.fill();
}
function drawStarlight(ctx, w, h, r, g, b, now, dt) {
  const playing = !audio.paused;
  if (playing) {
    starTime += dt;
    const target = fxAmp;
    starAmp += (target - starAmp) * smoothCoeff(target > starAmp ? 0.85 : target < 0.24 ? 0.45 : 0.22, dt);
  }
  if (!playing) starAmp = 0;
  starLevel = gatedLevel(starAmp, 1.8);
  // soft orbiting background (drifts even paused, never pure black)
  ctx.fillStyle = `rgba(${r},${g},${b},0.047)`; ctx.fillRect(0, 0, w, h);
  const breathe = 0.88 + 0.12 * Math.sin(now * 2 * Math.PI / 9);
  const theta = now * 2 * Math.PI / 24;
  const cx = w / 2 + Math.cos(theta) * w * 0.34;
  const cy = h / 2 + Math.sin(theta) * h * 0.34;
  for (const [gx, gy, rad, a] of [[w - cx, h - cy, Math.max(w, h) * 0.52, 0.12], [cx, cy, Math.max(w, h) * 0.72, 0.22]]) {
    const gr = ctx.createRadialGradient(gx, gy, 0, gx, gy, rad);
    gr.addColorStop(0, `rgba(${r},${g},${b},${a * breathe})`);
    gr.addColorStop(0.5, `rgba(${r},${g},${b},${a * 0.45 * breathe})`);
    gr.addColorStop(1, `rgba(${r},${g},${b},0)`);
    ctx.fillStyle = gr; ctx.fillRect(0, 0, w, h);
  }
  if (starLevel > 0) {
    const wash = ctx.createLinearGradient(0, 0, 0, h);
    wash.addColorStop(0, `rgba(${r},${g},${b},${0.27 * starLevel})`);
    wash.addColorStop(1, `rgba(${r},${g},${b},0)`);
    ctx.fillStyle = wash; ctx.fillRect(0, 0, w, h);
  }
  const [baseHue, baseSat] = accentHsl();
  if (playing) {
    if (starLevel <= 0) starAcc = 0; else starAcc += 114 * starLevel * dt; // 3.8/frame@30
    while (starAcc >= 1) {
      starAcc -= 1; if (stars.length >= 260) break;
      const big = Math.random() < 0.30;
      stars.push({
        x: Math.random() * w, y: -20 - Math.random() * h * 0.08,
        vy: h * (0.09 + 0.20 * Math.random()) * (0.25 + 1.30 * starLevel),
        size: ((big ? 24 : 11) + Math.random() * 16 * (0.15 + 1.75 * starLevel)) * Math.max(0.7, Math.min(w, h) / 900) * STAR_SIZE_SCALE,
        hueShift: -90 + Math.random() * 220, phase: Math.random() * 6.283,
        twinkleHz: 1.6 + Math.random() * 4.4, life: 0, maxLife: 1.8 + Math.random() * 1.8,
        initBrightness: 0.30 + 0.70 * starLevel, hueDriftRate: 45 * (0.05 + 1.95 * starLevel),
      });
    }
    // v7.21: stars fall straight down, no horizontal sway/drift
    for (const st of stars) {
      st.life += dt; st.y += st.vy * dt;
    }
    stars = stars.filter((st) => st.life < st.maxLife && st.y <= h + 30);
    // sparkles around current line when loud
    const el = effectiveLyrics() ? $('k-cur') : $('k-nl-title');
    const rect = el.getBoundingClientRect();
    if (starLevel < 0.25) sparkleAcc = 0;
    else sparkleAcc += 27 * (starLevel - 0.25) / 0.75 * dt;
    while (sparkleAcc >= 1) {
      sparkleAcc -= 1; if (sparkles.length >= 48) break;
      const m = 56;
      let x = rect.left - m + Math.random() * (rect.width + 2 * m);
      let y = rect.top - m + Math.random() * (rect.height + 2 * m);
      if (x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom) {
        const dl = x - rect.left, dr = rect.right - x, dtp = y - rect.top, db = rect.bottom - y;
        const mn = Math.min(dl, dr, dtp, db);
        if (mn === dl) x = rect.left - Math.random() * m;
        else if (mn === dr) x = rect.right + Math.random() * m;
        else if (mn === dtp) y = rect.top - Math.random() * m;
        else y = rect.bottom + Math.random() * m;
      }
      sparkles.push({ x, y, size: (7 + Math.random() * 11) * (0.6 + 0.7 * starLevel) * STAR_SIZE_SCALE, hueShift: -60 + Math.random() * 120, phase: Math.random() * 6.283, life: 0, maxLife: 0.35 + Math.random() * 0.45, initBrightness: 0.45 + 0.55 * starLevel });
    }
    for (const sp of sparkles) sp.life += dt;
    sparkles = sparkles.filter((sp) => sp.life < sp.maxLife);
  }
  for (const st of stars) {
    const lifeFrac = Math.min(1, st.life / st.maxLife);
    const fallFrac = Math.max(0, Math.min(1, st.y / h));
    const progress = Math.max(lifeFrac, fallFrac);
    const fadeIn = Math.min(1, lifeFrac / 0.08);
    const decay = Math.pow(1 - progress, 1.25);
    const twinkle = 0.85 + 0.15 * Math.sin(starTime * st.twinkleHz * 6.283 + st.phase);
    const alpha = st.initBrightness * fadeIn * decay * twinkle;
    if (alpha <= 0.01) continue;
    const hueDir = st.hueShift >= 0 ? 1 : -1;
    const hue = baseHue + st.hueShift * (0.2 + 1.3 * fallFrac) + st.life * st.hueDriftRate * hueDir;
    const starRad = st.size * (0.85 + 0.30 * twinkle);
    drawStarShape(ctx, st.x, st.y, starRad, hue, baseSat * (1 - 0.25 * fallFrac), 0.72, alpha);
    ctx.fillStyle = `rgba(255,255,255,${alpha})`;
    ctx.beginPath(); ctx.arc(st.x, st.y, Math.max(1.2, st.size * 0.14), 0, 6.283); ctx.fill();
  }
  for (const sp of sparkles) {
    const frac = Math.min(1, sp.life / sp.maxLife);
    const env = Math.sin(frac * Math.PI);
    const alpha = sp.initBrightness * env;
    if (alpha <= 0.01) continue;
    const spRad = sp.size * (0.5 + 0.5 * env);
    drawStarShape(ctx, sp.x, sp.y, spRad, baseHue + sp.hueShift, baseSat * 0.55, 0.78, alpha);
    ctx.fillStyle = `rgba(255,255,255,${alpha})`;
    ctx.beginPath(); ctx.arc(sp.x, sp.y, Math.max(1, sp.size * 0.16), 0, 6.283); ctx.fill();
  }
  // text: motion entrance + edge-only glow
  const has = !!effectiveLyrics();
  const el = has ? $('k-cur') : $('k-nl-title');
  if (playing) starEntranceTransform(el, !has);
  else { el.style.transform = ''; el.style.opacity = 1; el.style.clipPath = ''; el.style.letterSpacing = ''; }
  const edgeGlow = starLevel > 0.01 ? `0 0 ${2 + 5 * starLevel}px rgba(${r},${g},${b},${(28 + 72 * starLevel) / 255})` : '';
  el.style.textShadow = edgeGlow;
}
function dashLineScale(elapsed, gap) {
  const fadeIn = gap <= 0 ? 1.5 : Math.min(1.5, gap / 2);
  const span = Math.max(0.1, gap - fadeIn);
  const cruiseVel = gap <= 0 ? 0.05 : Math.min(1.4 / span, Math.max(0.16, 0.35 / span));
  dashCruiseVel = cruiseVel;
  const cruiseEnd = 1 + cruiseVel * span;
  if (elapsed < fadeIn) {
    const f = elapsed / fadeIn;
    const k = cruiseVel * fadeIn / 0.7;
    const e = 1.8 * f + (-0.6 - k) * f * f + (k - 0.2) * f * f * f;
    return { scale: 0.3 + 0.7 * e, alpha: f };
  }
  if (gap <= 0 || elapsed < gap) return { scale: 1 + cruiseVel * (elapsed - fadeIn), alpha: 1 };
  const f = Math.max(0, Math.min(1, (elapsed - gap) / 1.5));
  const delta = Math.max(0.2, 2.9 - cruiseEnd);
  const p = Math.max(0.15, Math.min(0.65, cruiseVel * 1.5 / delta));
  const e = p * f + (1 - p) * f * f * f;
  return { scale: cruiseEnd + delta * e, alpha: 1 - Math.pow(f, 1.4) };
}
function drawDash(ctx, w, h, r, g, b, now, dt) {
  const playing = !audio.paused;
  ctx.fillStyle = `rgba(${r},${g},${b},0.04)`; ctx.fillRect(0, 0, w, h); // no bg circle glow
  const [baseHue, baseSat] = accentHsl();
  const cx = w * 0.5, cy = h * 0.5;
  if (playing) {
    dashTime += dt;
    const target = fxAmp;
    dashAmp += (target - dashAmp) * smoothCoeff(target > dashAmp ? 0.85 : target < 0.24 ? 0.45 : 0.22, dt);
  }
  if (!playing) dashAmp = 0;
  dashLevel = gatedLevel(dashAmp, 1.35);
  if (playing) {
    dashRotation += (0.06 + 1.55 * dashLevel) * dt;
    const maxR = Math.hypot(w, h) * 0.62;
    if (dashLevel <= 0.01) streakAcc = 0; else streakAcc += (0.25 + 3.1 * dashLevel) * 30 * dt;
    while (streakAcc >= 1) {
      streakAcc -= 1; if (streaks.length >= 140) break;
      streaks.push({ angle: Math.random() * 6.283, radius: maxR * (0.30 + 0.45 * Math.random()), len: maxR * (0.10 + 0.22 * Math.random()) * (0.45 + dashLevel), phase: Math.random() * 6.283, life: 0, maxLife: 0.28 + Math.random() * 0.5, hueShift: -35 + Math.random() * 70 });
    }
    for (const st of streaks) { st.life += dt; st.radius += maxR * (0.25 + 0.9 * dashLevel) * dt; }
    streaks = streaks.filter((st) => st.life < st.maxLife && st.radius <= maxR);
    // dust with transition boost x3 curve
    if (dustBoostT >= 0) {
      dustBoostT += dt; dustBoostMul = dustBoostEnvelope(dustBoostT);
      if (dustBoostT >= 1.5) { dustBoostT = -1; dustBoostMul = 1; }
    }
    const dtEff = dt * dustBoostMul;
    dustTime += dtEff;
    dustAcc += (0.45 + 0.55 * dashLevel) * dustBoostMul * 30 * dt;
    while (dustAcc >= 1) {
      dustAcc -= 1; if (dust.length >= 90) break;
      let dx = Math.random() * 2 - 1, dy = Math.random() * 2 - 1;
      if (Math.abs(dx) < 0.62 && Math.abs(dy) < 0.34) dy = (dy >= 0 ? 1 : -1) * (0.38 + 0.55 * Math.random());
      dust.push({ dx, dy, z: 0.30 + 0.70 * Math.random(), vz: 0.05 + 0.09 * Math.random(), heart: Math.random() < 0.35, phase: Math.random() * 6.283, rot: (Math.random() - 0.5) * 0.7, hueShift: -25 + Math.random() * 50, bright: 0.55 + 0.45 * Math.random(), age: 0 });
    }
    const speedMul = 0.75 + 0.7 * dashLevel;
    for (const d of dust) {
      d.age += dt; d.z -= d.vz * speedMul * dtEff;
      d.rot += Math.sin(dustTime * 0.9 + d.phase) * 0.15 * dtEff;
    }
    dust = dust.filter((d) => d.z > 0.02);
  }
  // dust behind text/lines, fade in + out, distributed
  const sorted = dust.slice().sort((a, b2) => b2.z - a.z);
  for (const d of sorted) {
    const near = 1 - d.z;
    const spread = 0.58 + 0.72 * near * near;
    const swayX = Math.sin(dustTime * 0.7 + d.phase) * 10 * (0.3 + near);
    const swayY = Math.cos(dustTime * 0.55 + d.phase * 1.7) * 8 * (0.3 + near);
    const x = cx + d.dx * w * 0.52 * spread + swayX;
    const y = cy + d.dy * h * 0.52 * spread + swayY;
    if (x < -30 || x > w + 30 || y < -30 || y > h + 30) continue;
    const fade = smoothstep(d.age / 1.1) * Math.max(0, Math.min(1, (1 - near) / 0.22));
    if (fade <= 0.01) continue;
    const alpha = fade * d.bright * (0.55 + 0.45 * dashLevel) * (175 / 255);
    const scale = Math.max(0.8, Math.min(w, h) / 900);
    if (d.heart) {
      const s = (3.5 + 11 * near) * scale;
      const hue = baseHue * 0.35 + 335 * 0.65 + d.hueShift;
      ctx.save(); ctx.translate(x, y); ctx.rotate(d.rot);
      const heart = (ss) => {
        ctx.beginPath(); ctx.moveTo(0, ss * 0.85);
        ctx.bezierCurveTo(-ss * 1.15, ss * 0.05, -ss * 0.62, -ss * 0.95, 0, -ss * 0.32);
        ctx.bezierCurveTo(ss * 0.62, -ss * 0.95, ss * 1.15, ss * 0.05, 0, ss * 0.85);
        ctx.closePath(); ctx.fill();
      };
      ctx.fillStyle = hsla(hue, 0.35 + 0.4 * baseSat, 0.75, alpha * 0.22); heart(s * 1.9);
      ctx.fillStyle = hsla(hue, 0.35 + 0.4 * baseSat, 0.75, alpha); heart(s);
      ctx.restore();
    } else {
      const rad = (1.2 + 6 * near) * scale;
      ctx.fillStyle = hsla(baseHue + d.hueShift, baseSat * 0.35, 0.85, alpha * 0.20);
      ctx.beginPath(); ctx.arc(x, y, rad * 2.4, 0, 6.283); ctx.fill();
      ctx.fillStyle = hsla(baseHue + d.hueShift, baseSat * 0.35, 0.85, alpha);
      ctx.beginPath(); ctx.arc(x, y, rad, 0, 6.283); ctx.fill();
    }
  }
  // speed lines: 0.3s grow, flicker, thicker/brighter/rotate with volume
  ctx.lineCap = 'round';
  for (const st of streaks) {
    const frac = Math.max(0, Math.min(1, st.life / st.maxLife));
    const envelope = Math.sin(frac * Math.PI);
    const growRaw = Math.max(0, Math.min(1, st.life / 0.3));
    const grow = 1 - (1 - growRaw) * (1 - growRaw);
    if (grow <= 0.01) continue;
    const flicker = 0.45 + 0.55 * Math.abs(Math.sin(dashTime * 22 + st.phase));
    const alpha = Math.max(0, Math.min(1, (0.22 + 1.05 * dashLevel) * envelope * flicker));
    if (alpha <= 0.01) continue;
    const a = st.angle + dashRotation;
    const cos = Math.cos(a), sin = Math.sin(a);
    const x1 = cx + cos * st.radius, y1 = cy + sin * st.radius;
    const x2 = cx + cos * (st.radius + st.len * grow), y2 = cy + sin * (st.radius + st.len * grow);
    const coreW = (1.5 + 9 * dashLevel * envelope) * grow;
    const sat = baseSat * 0.65 * (1 - 0.55 * dashLevel);
    if (dashLevel > 0.03) {
      ctx.strokeStyle = hsla(baseHue + st.hueShift, sat, 0.75, alpha * 0.38 * dashLevel);
      ctx.lineWidth = coreW * 3.4;
      ctx.beginPath(); ctx.moveTo(x1, y1); ctx.lineTo(x2, y2); ctx.stroke();
    }
    ctx.strokeStyle = hsla(baseHue + st.hueShift, sat, 0.82, alpha);
    ctx.lineWidth = coreW;
    ctx.beginPath(); ctx.moveTo(x1, y1); ctx.lineTo(x2, y2); ctx.stroke();
  }
  // text glow dazzling with volume
  const glowShadow = `0 0 ${3 + 27 * dashLevel}px rgba(${r},${g},${b},${(60 + 195 * dashLevel) / 255})`;
  const hot = mixWhiteCss(dashLevel * 0.50);
  const has = !!effectiveLyrics();
  if (has) {
    const cur = $('k-cur');
    $('k-nolyrics').style.transform = '';
    if (playing) {
      const elapsed = now - fxLineStart;
      const { scale, alpha } = dashLineScale(elapsed, fxLineGap);
      dashScaleNow = scale;
      cur.style.transform = `scale(${scale})`;
      cur.style.opacity = alpha;
    } else { cur.style.transform = 'scale(1)'; cur.style.opacity = 1; dashScaleNow = 1; }
    cur.style.color = hot; cur.style.textShadow = glowShadow;
  } else {
    // no-lyrics/off: same 3-line layout, breathing 1.0->1.2->1.0 7s
    const box = $('k-nolyrics');
    if (playing) {
      const phase = ((now - fxLineStart) % 7) / 7;
      const e = 0.5 - 0.5 * Math.cos(phase * 2 * Math.PI);
      box.style.transform = `scale(${1 + 0.2 * e})`;
    } else box.style.transform = 'scale(1)';
    $('k-nl-title').style.color = hot; $('k-nl-title').style.textShadow = glowShadow;
  }
  // ghost flies out +1.5s centered, crossing new line
  const ghostEl = $('k-ghost');
  if (dashGhost) {
    const f = (now - dashGhost.t0) / 1.5;
    if (f >= 1 || !playing) { dashGhost = null; ghostEl.style.display = 'none'; }
    else {
      const delta = Math.max(0.2, 2.9 - dashGhost.fromScale);
      const p = Math.max(0.15, Math.min(0.65, dashCruiseVel * 1.5 / delta));
      const e = p * f + (1 - p) * f * f * f;
      const sc = dashGhost.fromScale + delta * e;
      ghostEl.style.display = 'flex';
      ghostEl.style.transform = `scale(${sc})`;
      ghostEl.style.opacity = dashGhost.fromAlpha * (1 - Math.pow(f, 1.4));
      ghostEl.style.color = hot; ghostEl.style.textShadow = glowShadow;
    }
  }
}

// ---------- karaoke interaction ----------
let dragStart = null, scrubIdx = -1;
const karaokeEl = $('karaoke');
karaokeEl.addEventListener('mousemove', updateCursorHide);
karaokeEl.addEventListener('pointerdown', (e) => {
  if (e.button !== undefined && e.button !== 0) return;
  if (e.target.closest('button, input, select, #k-volume, #k-font-row')) return;
  try { karaokeEl.setPointerCapture(e.pointerId); } catch {}
  dragStart = { y: e.clientY, idx: currentLineIndex(lyricPos()), moved: false };
});
karaokeEl.addEventListener('pointermove', (e) => {
  if (!dragStart || !effectiveLyrics()) return;
  const dy = dragStart.y - e.clientY;
  if (Math.abs(dy) < 14 && !dragStart.moved) return;
  dragStart.moved = true;
  const step = Math.round(dy / 46);
  scrubIdx = Math.max(0, Math.min(currentLyrics.length - 1, Math.max(0, dragStart.idx) + step));
  const box = $('k-scrub');
  box.style.display = 'flex';
  $('scrub-time').textContent = fmtTime(currentLyrics[scrubIdx][0]);
  const linesEl = $('scrub-lines');
  linesEl.innerHTML = '';
  for (let i = scrubIdx - 3; i <= scrubIdx + 3; i++) {
    const d = document.createElement('div');
    d.className = 'scrub-line' + (i === scrubIdx ? ' focus' : '');
    if (i === scrubIdx) d.style.color = accent;
    d.textContent = lineText(i) || ' ';
    linesEl.appendChild(d);
  }
});
karaokeEl.addEventListener('pointerup', (e) => {
  if (e.button !== undefined && e.button !== 0) return;
  if (e.target.closest('button, input, select, #k-volume, #k-font-row')) { dragStart = null; return; }
  if (dragStart && dragStart.moved && effectiveLyrics() && scrubIdx >= 0) {
    let t = currentLyrics[scrubIdx][0];
    t = Math.max(0, t - (template === 'glow' ? 0.2 : template === 'starlight' ? 1.0 : template === 'dash' ? 1.5 : 0));
    audio.currentTime = t;
    audio.play().catch(() => {});
    lastLineIdx = -2;
  } else if (dragStart) {
    togglePlay();
  }
  $('k-scrub').style.display = 'none';
  dragStart = null;
  scrubIdx = -1;
});
karaokeEl.addEventListener('pointercancel', () => {
  $('k-scrub').style.display = 'none';
  dragStart = null;
});
// Mouse wheel in karaoke adjusts volume (list scrolling is on browse page).
karaokeEl.addEventListener('wheel', (e) => {
  if (e.target.closest('select')) return;
  e.preventDefault();
  setVolume(audio.volume + (e.deltaY < 0 ? 0.05 : -0.05), true);
}, { passive: false });
// Right-click cycles template.
karaokeEl.addEventListener('contextmenu', (e) => {
  e.preventDefault();
  cycleTemplate(1);
});

let isFullscreen = false;
document.addEventListener('keydown', (e) => {
  if ($('color-modal').classList.contains('show')) return;
  if (e.target.tagName === 'INPUT' && e.target.type === 'text') return;
  if (e.target.tagName === 'TEXTAREA' || e.target.isContentEditable) return;
  if (e.target.tagName === 'SELECT') return;
  if (e.key === 'Enter') {
    // Enter toggles fullscreen on every page (SpaceKara / SongInfo /
    // FileSetting; not while typing: guarded above; range sliders keep
    // native behavior via INPUT check below)
    if (e.target.tagName === 'INPUT') return;
    e.preventDefault();
    if (!e.repeat) toggleFullscreen();
    return;
  }
  if (['1', '2', '3', '4', '5'].includes(e.key) && $('karaoke').classList.contains('active')) {
    e.preventDefault(); setTemplate(TEMPLATES[parseInt(e.key, 10) - 1]); return;
  }
  if (e.code === 'Space') { e.preventDefault(); togglePlay(); }
  else if (e.key === 'ArrowRight') { e.preventDefault(); seekBy(5); }
  else if (e.key === 'ArrowLeft') { e.preventDefault(); seekBy(-5); }
  else if (e.key === 'ArrowUp') { e.preventDefault(); setVolume(audio.volume + 0.05, true); }
  else if (e.key === 'ArrowDown') { e.preventDefault(); setVolume(audio.volume - 0.05, true); }
  else if (e.key === 'Escape') {
    if (isFullscreen) toggleFullscreen();
    else showPage('browse');
  }
});
function syncFullscreenBtn() {
  $('btn-fullscreen').textContent = isFullscreen ? '⛶ 離開全螢幕' : '⛶ 全螢幕';
}
async function toggleFullscreen() {
  if (window.api && window.api.toggleFullscreen) {
    isFullscreen = await window.api.toggleFullscreen();
  } else if (document.fullscreenElement) {
    await document.exitFullscreen().catch(() => {});
    isFullscreen = false;
  } else {
    await document.documentElement.requestFullscreen().catch(() => {});
    isFullscreen = !!document.fullscreenElement;
  }
  syncFullscreenBtn();
}
document.addEventListener('fullscreenchange', () => {
  if (!(window.api && window.api.toggleFullscreen)) isFullscreen = !!document.fullscreenElement;
  syncFullscreenBtn();
});
if (window.api && window.api.onFullscreenChanged) {
  window.api.onFullscreenChanged((fs) => { isFullscreen = !!fs; syncFullscreenBtn(); });
}

// seek bar + time
setInterval(() => {
  if (!currentSong) return;
  const dur = audio.duration || 0;
  $('time-cur').textContent = fmtTime(audio.currentTime);
  $('time-dur').textContent = fmtTime(dur);
  if (document.activeElement !== $('seek') && dur > 0) {
    $('seek').value = Math.round(audio.currentTime / dur * 1000);
  }
  if ($('nowplaying').classList.contains('active')) refreshKaraokeLines(false);
  if (!audio.paused) saveResumeState(false);
}, 250);
$('seek').addEventListener('input', () => {
  const dur = audio.duration || 0;
  if (dur > 0) audio.currentTime = $('seek').value / 1000 * dur;
});

// ---------- color picker ----------
const PRESETS = ['#4ade80', '#f472b6', '#22d3ee', '#facc15', '#fb923c', '#c084fc', '#f87171', '#ffffff'];
function applyAccent() {
  // Now-playing bar: darkened shade of the chosen accent, live-updated.
  const [ar, ag, ab] = hexToRgb(accent);
  const dark = [ar, ag, ab].map((v) => Math.round(v * 0.35));
  const border = [ar, ag, ab].map((v) => Math.round(v * 0.55));
  const lum = (0.2126 * dark[0] + 0.7152 * dark[1] + 0.0722 * dark[2]) / 255;
  const root = document.documentElement.style;
  root.setProperty('--accent-dark', `rgb(${dark.join(',')})`);
  root.setProperty('--accent-border', `rgb(${border.join(',')})`);
  root.setProperty('--accent-dark-text', lum > 0.55 ? '#111' : '#fff');
  $('color-circle').style.background = accent;
  $('color-preview').style.background = accent;
  $('k-cur').style.color = accent;
  $('k-nl-title').style.color = accent;
  $('np-lyric').style.color = accent;
  document.querySelectorAll('.preset').forEach((p) => p.classList.toggle('sel', p.dataset.color === accent));
}
function hslToHex(h, s, l) {
  s /= 100; l /= 100;
  const k = (n) => (n + h / 30) % 12;
  const a = s * Math.min(l, 1 - l);
  const f = (n) => l - a * Math.max(-1, Math.min(k(n) - 3, Math.min(9 - k(n), 1)));
  return '#' + [f(0), f(8), f(4)].map((v) => Math.round(v * 255).toString(16).padStart(2, '0')).join('');
}
PRESETS.forEach((c) => {
  const b = document.createElement('button');
  b.className = 'preset';
  b.dataset.color = c;
  b.style.background = c;
  b.onclick = () => { accent = c; applyAccent(); saveConfig(); };
  $('presets').appendChild(b);
});
function sliderColor() {
  accent = hslToHex(parseInt($('hue').value, 10), 85, parseInt($('bright').value, 10));
  applyAccent();
  saveConfig();
}
$('hue').addEventListener('input', sliderColor);
$('bright').addEventListener('input', sliderColor);
$('color-circle').onclick = () => $('color-modal').classList.add('show');
$('color-close').onclick = () => $('color-modal').classList.remove('show');
$('color-modal').addEventListener('click', (e) => {
  if (e.target === $('color-modal')) $('color-modal').classList.remove('show');
});


// ---------- lyric font ----------
const FONT_PRESETS = {
  default: '"Microsoft JhengHei", "PingFang TC", "Noto Sans TC", sans-serif',
  jhenghei: '"Microsoft JhengHei", "PingFang TC", sans-serif',
  yugothic: '"Yu Gothic", "YuGothic", "Hiragino Sans", sans-serif',
  meiryo: '"Meiryo", "Hiragino Sans", sans-serif',
  nototc: '"Noto Sans TC", "Microsoft JhengHei", "PingFang TC", sans-serif',
  notojp: '"Noto Sans JP", "Yu Gothic", "Hiragino Sans", sans-serif',
  pingfang: '"PingFang TC", "Microsoft JhengHei", sans-serif',
  hiragino: '"Hiragino Sans", "Hiragino Kaku Gothic ProN", "Yu Gothic", sans-serif',
  mincho: '"PMingLiU", "Yu Mincho", "Hiragino Mincho ProN", "Noto Serif TC", serif',
};
const FONT_TARGETS = ['k-prev', 'k-cur', 'k-next', 'k-nl-title', 'k-ghost', 'k-scrub', 'np-lyric'];
function applyLyricFontFamily(family) {
  for (const id of FONT_TARGETS) { const el = $(id); if (el) el.style.fontFamily = family; }
}
function setFontStatus(t) { $('font-status').textContent = t || ''; }
async function loadCustomFont(fontCfg, silent) {
  const data = await window.api.readFontFile(fontCfg.path);
  if (!data) {
    if (!silent) setFontStatus('字型檔讀不到，已回預設');
    applyLyricFontFamily(FONT_PRESETS.default);
    $('font-select').value = 'default';
    return false;
  }
  try {
    const mime = { ttf: 'font/ttf', otf: 'font/otf', woff: 'font/woff', woff2: 'font/woff2' }[data.ext] || 'font/ttf';
    const face = new FontFace('CustomLyricFont', `url(data:${mime};base64,${data.base64})`);
    await face.load();
    document.fonts.add(face);
    applyLyricFontFamily(`"CustomLyricFont", ${FONT_PRESETS.default}`);
    const opt = $('font-custom-opt');
    opt.hidden = false;
    opt.textContent = '自訂：' + (fontCfg.name || data.name);
    $('font-select').value = 'custom';
    setFontStatus('使用中：' + (fontCfg.name || data.name));
    return true;
  } catch {
    if (!silent) setFontStatus('這個字型檔載入失敗，已回預設');
    applyLyricFontFamily(FONT_PRESETS.default);
    $('font-select').value = 'default';
    return false;
  }
}
async function applySavedLyricFont() {
  const f = config.lyricFont;
  if (f && f.type === 'custom' && f.path) {
    const ok = await loadCustomFont(f, false);
    if (!ok) { config.lyricFont = { type: 'preset', key: 'default' }; saveConfig(); }
  } else if (f && f.type === 'preset' && FONT_PRESETS[f.key]) {
    applyLyricFontFamily(FONT_PRESETS[f.key]);
    $('font-select').value = f.key;
  }
}
$('font-select').addEventListener('change', async () => {
  const v = $('font-select').value;
  if (v === 'custom') {
    if (config.lyricFont && config.lyricFont.type === 'custom') await loadCustomFont(config.lyricFont, false);
    return;
  }
  config.lyricFont = { type: 'preset', key: v };
  applyLyricFontFamily(FONT_PRESETS[v] || FONT_PRESETS.default);
  setFontStatus('');
  saveConfig();
});
$('btn-pick-font').onclick = async () => {
  const file = await window.api.pickFont();
  if (!file) return;
  const name = file.split(/[\\/]/).pop();
  const cfg = { type: 'custom', path: file, name };
  const ok = await loadCustomFont(cfg, false);
  if (ok) { config.lyricFont = cfg; saveConfig(); }
};
$('btn-font-default').onclick = () => {
  config.lyricFont = { type: 'preset', key: 'default' };
  applyLyricFontFamily(FONT_PRESETS.default);
  $('font-select').value = 'default';
  setFontStatus('');
  saveConfig();
};

// ---------- buttons ----------
$('resume-card').onclick = restoreResume;
$('btn-resume-play').onclick = (e) => { e.stopPropagation(); restoreResume(); };
$('btn-resume-clear').onclick = (e) => { e.stopPropagation(); clearResume(); };
$('btn-shuffle-all').onclick = playShuffleAll;
$('btn-reshuffle').onclick = reshuffleCurrent;
$('search').addEventListener('input', () => { searchText = $('search').value.trim(); renderBrowse(); });
$('mini-bar').onclick = (e) => { if (!e.target.closest('button')) showPage('karaoke'); };
$('mini-play').onclick = togglePlay;
$('mini-next').onclick = () => nextSong(false);
$('btn-back').onclick = () => { showPage('browse'); renderBrowse(); };
$('btn-to-karaoke').onclick = () => showPage('karaoke');
$('btn-prev').onclick = () => prevSong();
$('btn-next').onclick = () => nextSong(false);
$('btn-play').onclick = togglePlay;
$('np-lyric').onclick = () => showPage('karaoke');
$('btn-folder-shuffle').onclick = () => {
  config.folderShuffle = !config.folderShuffle;
  updateFolderShuffleBtn();
  saveConfig();
  // re-order upcoming queue without interrupting current song
  if ((queueMode === 'folder' || queueMode === 'external') && currentSong && queueBase.length) {
    const cur = queue[queuePos];
    if (config.folderShuffle) {
      const rest = shuffleArr(queueBase.filter((x) => x !== cur));
      queue = [cur, ...rest];
      queuePos = 0;
    } else {
      queue = queueBase.slice();
      queuePos = queue.indexOf(cur);
      if (queuePos < 0) queuePos = 0;
    }
    resumeQueueDirty = true;
    saveResumeState(true);
  }
};
$('btn-page').onclick = () => { updateNowPlaying(); showPage('nowplaying'); refreshCacheSize(); };
$('btn-k-prev').onclick = (e) => {
  e.stopPropagation();
  prevSong(true);
  ensureAnalyser();
  audio.play().catch(() => {});
};
$('btn-k-next').onclick = (e) => {
  e.stopPropagation();
  nextSong(false);
  ensureAnalyser();
  audio.play().catch(() => {});
};
$('vol-slider').addEventListener('input', () => setVolume($('vol-slider').value / 100, false));
$('lyric-size-slider').addEventListener('input', () => applyLyricScale(parseInt($('lyric-size-slider').value, 10), true));
$('btn-fullscreen').onclick = (e) => { e.stopPropagation(); toggleFullscreen(); };
function setTemplate(name) {
  if (!TEMPLATES.includes(name)) return;
  template = name;
  $('btn-template').textContent = '✨ ' + TEMPLATE_NAMES[template];
  resetFxText();
  stars = []; sparkles = []; streaks = []; dust = [];
  starAmp = 0; dashAmp = 0; dustBoostT = -1; dustBoostMul = 1;
  resetRippleTrigger();
  ensureAnalyser();
  lastLineIdx = -2;
  refreshKaraokeLines(true);
  saveConfig();
  showToast('✨ ' + TEMPLATE_NAMES[template]);
}
function cycleTemplate(step) {
  const i = TEMPLATES.indexOf(template);
  setTemplate(TEMPLATES[(i + step + TEMPLATES.length) % TEMPLATES.length]);
}
$('btn-template').onclick = () => cycleTemplate(1);
async function pickAndScan() {
  const folder = await window.api.pickFolder();
  if (!folder) return;
  rootFolder = folder;
  currentFolder = '';
  songs = [];
  saveConfig();
  showPage('browse');
  await scanAndLoad(true);
}
$('btn-pick-first').onclick = pickAndScan;
$('btn-change-folder').onclick = pickAndScan;

if ('mediaSession' in navigator) {
  navigator.mediaSession.setActionHandler('play', () => audio.play());
  navigator.mediaSession.setActionHandler('pause', () => audio.pause());
  navigator.mediaSession.setActionHandler('nexttrack', () => nextSong(false));
  navigator.mediaSession.setActionHandler('previoustrack', () => prevSong());
}

// ---------- init ----------
(async function init() {
  const init = await window.api.getInit();
  config = init.config || {};
  if (!config.lyricsOff || typeof config.lyricsOff !== 'object') config.lyricsOff = {};
  audioPort = init.audioPort;
  audioToken = init.audioToken || '';
  platform = init.platform || '';
  lyricsCache = init.lyricsCache || {};
  template = TEMPLATES.includes(config.template) ? config.template : 'glow';
  audio.volume = (typeof config.volume === 'number') ? Math.max(0, Math.min(1, config.volume)) : 1;
  syncVolumeUI();
  applyLyricScale((typeof config.lyricScale === 'number' ? config.lyricScale : 1) * 100, false);
  accent = config.accent || '#4ade80';
  $('btn-template').textContent = '✨ ' + TEMPLATE_NAMES[template];
  applyAccent();
  applySavedLyricFont();
  updateFolderShuffleBtn();
  window.api.onScanProgress((n) => setStatus(`掃描中…已找到 ${n.toLocaleString()} 首`));

  rootFolder = config.rootFolder || null;
  if (init.resumeQueue && init.resumeState) {
    resumeCandidate = { queueData: init.resumeQueue, state: init.resumeState };
  }
  try { refreshAssocUI(); } catch (e) { console.error('assoc UI', e); }
  const startFile = init.initialFile || pendingExternalFile;
  pendingExternalFile = null;
  // Startup page: file-association open plays in SpaceKara; a saved resume
  // state (played before / paused midway) opens SpaceKara paused at the
  // saved position; never played -> FileSetting (browse, or welcome first run).
  const hasResume = !!(resumeCandidate && resumeCandidate.queueData &&
    Array.isArray(resumeCandidate.queueData.queue) && resumeCandidate.queueData.queue.length);
  if (!rootFolder) {
    initDone = true;
    if (startFile) { await openExternalFile(startFile); }
    else if (hasResume) restoreResume();
    else showPage('welcome');
    return;
  }
  if (init.index && init.index.root === rootFolder && Array.isArray(init.index.relPaths)) {
    buildIndex(init.index.relPaths, init.index.tagData || {});
    setStatus(`共 ${songs.length.toLocaleString()} 首（背景更新中）`);
    renderBrowse();
  }
  initDone = true;
  if (startFile) await openExternalFile(startFile);
  else if (hasResume) restoreResume();
  else showPage('browse');
  updateResumeCard();
  scanAndLoad(false).then(() => updateResumeCard());
})().catch((err) => {
  console.error('init failed', err);
  if (window.showFatalError) window.showFatalError(err);
  try { showPage(rootFolder ? 'browse' : 'welcome'); } catch {}
});
