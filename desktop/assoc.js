'use strict';
// Pure helpers for file association (testable outside Electron).

const AUDIO_RE = /\.(mp3|flac|m4a|aac|ogg|oga|opus|wav|webm)$/i;

function isAudioPath(p) {
  return typeof p === 'string' && AUDIO_RE.test(p.trim());
}

// Extract audio file paths from a process argv array.
// Skips flags and the executable/app path entries naturally (they don't
// end in a supported audio extension). Returns paths as given (may be relative).
function parseAudioArgs(argv) {
  if (!Array.isArray(argv)) return [];
  const out = [];
  for (const a of argv) {
    if (typeof a !== 'string') continue;
    const t = a.trim().replace(/^"+|"+$/g, '');
    if (!t || t.startsWith('-')) continue;
    if (isAudioPath(t)) out.push(t);
  }
  return out;
}

const PROG_ID = 'MusicPlayer.Audio';

// reg.exe argument arrays (run with execFile, no shell -> no quoting issues
// beyond the registry value itself, which must quote exe path and %1).
function exeBaseName(exePath) {
  const m = /[^\\/]+\.exe$/i.exec(String(exePath || ''));
  return m ? m[0] : 'SpaceKaraDAP.exe';
}

function registryAddCommands(exePath) {
  const openCmd = `"${exePath}" "%1"`;
  const icon = `"${exePath}",0`;
  const classes = 'HKCU\\Software\\Classes';
  const exeName = exeBaseName(exePath);
  const cmds = [
    ['add', `${classes}\\${PROG_ID}`, '/ve', '/d', '音樂檔案 (Space Kara DAP)', '/f'],
    ['add', `${classes}\\${PROG_ID}\\DefaultIcon`, '/ve', '/d', icon, '/f'],
    ['add', `${classes}\\${PROG_ID}\\shell\\open\\command`, '/ve', '/d', openCmd, '/f'],
    ['add', `${classes}\\Applications\\${exeName}`, '/v', 'FriendlyAppName', '/d', 'Space Kara DAP', '/f'],
    ['add', `${classes}\\Applications\\${exeName}\\shell\\open\\command`, '/ve', '/d', openCmd, '/f'],
  ];
  for (const ext of ['.mp3', '.flac', '.m4a', '.aac', '.ogg', '.oga', '.opus', '.wav', '.webm']) {
    cmds.push(['add', `${classes}\\${ext}\\OpenWithProgids`, '/v', PROG_ID, '/t', 'REG_NONE', '/f']);
    cmds.push(['add', `${classes}\\Applications\\${exeName}\\SupportedTypes`, '/v', ext, '/t', 'REG_NONE', '/f']);
  }
  // Clean up the pre-rename Applications entry so Open With shows one app.
  if (exeName.toLowerCase() !== 'musicplayer.exe') {
    cmds.push(['delete', `${classes}\\Applications\\MusicPlayer.exe`, '/f']);
  }
  return cmds;
}

function registryRemoveCommands() {
  const classes = 'HKCU\\Software\\Classes';
  const cmds = [
    ['delete', `${classes}\\${PROG_ID}`, '/f'],
    ['delete', `${classes}\\Applications\\SpaceKaraDAP.exe`, '/f'],
    ['delete', `${classes}\\Applications\\MusicPlayer.exe`, '/f'],
  ];
  for (const ext of ['.mp3', '.flac', '.m4a', '.aac', '.ogg', '.oga', '.opus', '.wav', '.webm']) {
    cmds.push(['delete', `${classes}\\${ext}\\OpenWithProgids`, '/v', PROG_ID, '/f']);
  }
  return cmds;
}

function registryQueryCommand() {
  return ['query', `HKCU\\Software\\Classes\\${PROG_ID}\\shell\\open\\command`, '/ve'];
}

// Extract the exe path from `reg query ... /ve` output, e.g.
//   (Default)    REG_SZ    "C:\old\MusicPlayer.exe" "%1"
// Returns null when there is no usable quoted .exe path.
function parseRegisteredExePath(regQueryOutput) {
  if (typeof regQueryOutput !== 'string') return null;
  const m = /"([^"]+\.exe)"/i.exec(regQueryOutput);
  return m ? m[1] : null;
}

function normalizeWinPath(p) {
  return String(p || '').trim().replace(/\//g, '\\').replace(/\\+$/, '').toLowerCase();
}

// Decide what startup should do about an existing registration:
//  'none'   -> not registered; never create an association unasked
//  'ok'     -> registered path already points at this exe
//  'update' -> registered, but points at a different (old) folder
function decideAssocAction(registeredPath, currentExePath) {
  if (!registeredPath) return 'none';
  return normalizeWinPath(registeredPath) === normalizeWinPath(currentExePath) ? 'ok' : 'update';
}

module.exports = {
  AUDIO_RE, isAudioPath, parseAudioArgs, PROG_ID,
  registryAddCommands, registryRemoveCommands, registryQueryCommand,
  parseRegisteredExePath, decideAssocAction, exeBaseName,
};
