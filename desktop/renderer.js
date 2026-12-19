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

const TEMPLATES = ['glow', 'spectrum', 'ripple'];
const TEMPLATE_NAMES = { glow: '光暈', spectrum: '頻譜', ripple: '漣漪' };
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
  if (id === 'karaoke') { startFx(); syncPlayButtons(); } else stopFx();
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
function syncPlayButtons() {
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
  if (template === 'glow') pos += 0.2; // glow lyrics 0.2s early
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
function refreshKaraokeLines(force) {
  const has = !!effectiveLyrics();
  $('k-nolyrics').style.display = has ? 'none' : 'flex';
  $('k-prev').style.display = has ? '' : 'none';
  $('k-cur').style.display = has ? '' : 'none';
  $('k-next').style.display = has ? '' : 'none';
  if (!has) { lastLineIdx = -2; return; }
  const idx = currentLineIndex(lyricPos());
  if (!force && idx === lastLineIdx) return;
  const first = lastLineIdx === -2;
  lastLineIdx = idx;
  const cur = $('k-cur');
  const apply = () => {
    $('k-prev').textContent = lineText(idx - 1);
    cur.textContent = idx < 0 ? '♪' : lineText(idx);
    $('k-next').textContent = lineText(idx + 1);
    $('np-lyric').textContent = idx < 0 ? '' : lineText(idx);
  };
  if (first || force) { apply(); cur.style.opacity = 1; return; }
  if (template === 'glow') {
    cur.style.transition = 'opacity .16s';
    cur.style.opacity = 0;
    setTimeout(() => { apply(); cur.style.opacity = 1; }, 160);
  } else {
    apply();
    cur.classList.remove('slide-in');
    void cur.offsetWidth;
    cur.classList.add('slide-in');
  }
}

// ---------- effects ----------
let audioCtx = null, analyser = null, mediaSource = null;
let fxRaf = 0, fxRunning = false;
let ripples = [];
let smoothLevel = 0;
let tdData = null, freqData = null;
let zeroDataSince = null, lastAnalyserReconnect = 0;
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
    freqData = new Uint8Array(analyser.frequencyBinCount);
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
      drawFx();
      refreshKaraokeLines(false);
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

  let level = 0;
  let freq = null;
  if (analyser && !audio.paused) {
    analyser.getByteTimeDomainData(tdData);
    let sum = 0;
    for (let i = 0; i < tdData.length; i++) { const v = (tdData[i] - 128) / 128; sum += v * v; }
    level = Math.sqrt(sum / tdData.length);
    analyser.getByteFrequencyData(freqData);
    freq = freqData;
    // Watchdog: playing but analyser returns pure silence for a while
    // (suspended context / broken graph) -> resume + reconnect, throttled.
    // A genuinely silent passage just gets a harmless reconnect.
    const nowSec = performance.now() / 1000;
    if (level === 0) {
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
  smoothLevel += (level - smoothLevel) * (level > smoothLevel ? 0.8 : 0.32);
  const [r, g, b] = hexToRgb(accent);
  const cur = $('k-cur');
  const nlTitle = $('k-nl-title');
  const setTextTransform = (t) => { cur.style.transform = t; nlTitle.style.transform = t; };
  const now = performance.now() / 1000;

  if (template === 'glow') {
    const cx = w * 0.42, cy = h * 0.42;
    const radius = Math.max(w, h) * (0.35 + smoothLevel * 1.35); // glow x1.5
    const alpha = Math.min(0.665, (0.03 + Math.pow(Math.min(1, smoothLevel * 2.6), 1.6) * 1.125) * 0.7); // glow brightness 70% of x1.5 (~x1.05)
    const grad = ctx.createRadialGradient(cx, cy, 0, cx, cy, radius);
    grad.addColorStop(0, `rgba(${r},${g},${b},${alpha})`);
    grad.addColorStop(1, `rgba(${r},${g},${b},0)`);
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, w, h);
    // gentle sway, no jitter/scale
    const sway = 6 + smoothLevel * 26;
    const dx = Math.sin(now * 0.9) * sway;
    const dy = Math.cos(now * 0.7) * sway * 0.45;
    const rot = Math.sin(now * 0.6) * 0.6;
    setTextTransform(`translate(${dx}px, ${dy}px) rotate(${rot}deg)`);
  } else if (template === 'spectrum') {
    setTextTransform('');
    if (freq) {
      const bars = 36;
      const bw = w / bars;
      ctx.fillStyle = `rgba(${r},${g},${b},0.5)`;
      const nyq = (audioCtx ? audioCtx.sampleRate : 48000) / 2;
      for (let i = 0; i < bars; i++) {
        const f0 = 40 * Math.pow(12000 / 40, i / bars);
        const f1 = 40 * Math.pow(12000 / 40, (i + 1) / bars);
        const b0 = Math.max(1, Math.floor(f0 / nyq * freq.length));
        const b1 = Math.max(b0 + 1, Math.floor(f1 / nyq * freq.length));
        let mx = 0;
        for (let k = b0; k < b1 && k < freq.length; k++) mx = Math.max(mx, freq[k]);
        const bh = (mx / 255) * h * 0.57;
        ctx.fillRect(i * bw + 2, h - bh, bw - 4, bh);
      }
    }
  } else if (template === 'ripple') {
    // jitter halved + scale pulse
    const j = smoothLevel;
    const dx = (Math.random() - 0.5) * 14 * j;
    const dy = (Math.random() - 0.5) * 10 * j + j * 4;
    const rot = (Math.random() - 0.5) * 1.4 * j;
    const scale = 1 + Math.min(0.09, smoothLevel * 0.35);
    setTextTransform(`translate(${dx}px, ${dy}px) rotate(${rot}deg) scale(${scale})`);
    if (freq && !audio.paused) {
      const nyq = (audioCtx ? audioCtx.sampleRate : 48000) / 2;
      const bands = [[40, 160], [300, 2000], [4000, 10000]];
      const energies = bands.map(([f0, f1]) => {
        const b0 = Math.max(1, Math.floor(f0 / nyq * freq.length));
        const b1 = Math.max(b0 + 1, Math.floor(f1 / nyq * freq.length));
        let sum = 0;
        for (let k = b0; k < b1 && k < freq.length; k++) sum += freq[k] / 255;
        return sum / (b1 - b0);
      });
      const fired = rippleTrigger.update(energies, level, now);
      if (fired.length && now - lastRippleSpawn >= 0.08) {
        // At most the two strongest bands per beat, so the screen
        // stays lively without filling up.
        const floors = [0.09, 0.075, 0.055];
        fired.sort((a, b2) => energies[b2] / floors[b2] - energies[a] / floors[a]);
        for (const bi of fired.slice(0, 2)) {
          if (ripples.length >= 6) break;
          ripples.push({
            x: w * (0.12 + Math.random() * 0.76),
            y: h * (0.12 + Math.random() * 0.7),
            t0: now,
            speed: bi === 2 ? 1.5 : bi === 1 ? 1.15 : 0.9,
            light: bi > 0,
          });
          lastRippleSpawn = now;
        }
      }
    }
    ripples = ripples.filter((rp) => now - rp.t0 < 1.3);
    for (const rp of ripples) {
      const age = now - rp.t0;
      const rad = age * Math.min(w, h) * 0.55 * rp.speed;
      const alpha = Math.max(0, 0.65 * (1 - age / 1.3));
      ctx.beginPath();
      ctx.arc(rp.x, rp.y, rad, 0, Math.PI * 2);
      ctx.strokeStyle = rp.light
        ? `rgba(${Math.min(255, r + 70)},${Math.min(255, g + 70)},${Math.min(255, b + 70)},${alpha})`
        : `rgba(${r},${g},${b},${alpha})`;
      ctx.lineWidth = 5;
      ctx.stroke();
    }
  }
}

// ---------- karaoke interaction ----------
let dragStart = null, scrubIdx = -1;
const karaokeEl = $('karaoke');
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
    if (template === 'glow') t = Math.max(0, t - 0.2);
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
  if (['1', '2', '3'].includes(e.key) && $('karaoke').classList.contains('active')) {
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
const FONT_TARGETS = ['k-prev', 'k-cur', 'k-next', 'k-nl-title', 'k-scrub', 'np-lyric'];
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
  $('k-cur').style.transform = '';
  $('k-nl-title').style.transform = '';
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
