import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const appRoot = path.resolve(__dirname, '..');
const workerPath = path.resolve(appRoot, '..', 'anime-music-drive', 'worker.js');
const outHtmlPath = path.resolve(appRoot, 'app', 'src', 'main', 'assets', 'www', 'index.html');

if (!fs.existsSync(workerPath)) {
  throw new Error(`worker.js not found at: ${workerPath}`);
}

const workerSrc = fs.readFileSync(workerPath, 'utf8');
const startMarker = 'const HTML_PAGE = `<!DOCTYPE html>';
const endMarker = '</html>`;';

const startIdx = workerSrc.indexOf(startMarker);
if (startIdx < 0) {
  throw new Error('Could not find HTML_PAGE start marker in worker.js');
}
const endIdx = workerSrc.indexOf(endMarker, startIdx);
if (endIdx < 0) {
  throw new Error('Could not find HTML_PAGE end marker in worker.js');
}

const declCode = workerSrc
  .slice(startIdx, endIdx + endMarker.length)
  .replace(/^const HTML_PAGE\s*=/, 'HTML_PAGE =');

const sandbox = { HTML_PAGE: '' };
vm.runInNewContext(declCode, sandbox);
let html = sandbox.HTML_PAGE;

if (!html || !html.includes('<!DOCTYPE html>')) {
  throw new Error('Extracted HTML_PAGE is empty or invalid');
}

function replaceRequired(str, target, replacement, label) {
  const idx = str.indexOf(target);
  if (idx < 0) {
    throw new Error(`Sync hook anchor not found for: ${label}`);
  }
  return str.slice(0, idx) + replacement + str.slice(idx + target.length);
}

// 1. Update page title and body dataset for local verified native shell
html = replaceRequired(
  html,
  '<title>Anime Music Drive</title>',
  '<title>Anime Music™</title>',
  'title'
);

html = replaceRequired(
  html,
  '<body>',
  '<body data-verified="1" data-sitekey="" data-pusher-key="" data-pusher-cluster="" data-native-app="1">\n<script src="./native-bridge.js"></script>',
  'body + native-bridge.js'
);

// 2. Make trySilentSessionRenewal use native /api/app/session inside the APK
html = replaceRequired(
  html,
  'async function trySilentSessionRenewal() {\n  if (silentRenewPromise) return silentRenewPromise;',
  'async function trySilentSessionRenewal() {\n  if (window.AndroidApp && typeof window.__amdNativeRenewSession === \'function\') {\n    if (silentRenewPromise) return silentRenewPromise;\n    silentRenewPromise = (async () => {\n      try {\n        const ok = await window.__amdNativeRenewSession();\n        if (ok) {\n          folderCache.clear();\n          playlistTokenCache.clear();\n        }\n        return Boolean(ok);\n      } finally {\n        silentRenewPromise = null;\n      }\n    })();\n    return silentRenewPromise;\n  }\n  if (silentRenewPromise) return silentRenewPromise;',
  'trySilentSessionRenewal'
);

// 3. Ensure copyTextToClipboard works natively and maps appassets URL to live domain
html = replaceRequired(
  html,
  'async function copyTextToClipboard(text) {',
  'async function copyTextToClipboard(text) {\n  if (window.AndroidApp && typeof window.AndroidApp.copyToClipboard === \'function\') {\n    window.AndroidApp.copyToClipboard(String(text || \'\'));\n    showToast(t(\'copiedLink\'));\n    return;\n  }',
  'copyTextToClipboard'
);

// 4. Bridge downloadFile to native Android MediaStore Music/Anime Music download
html = replaceRequired(
  html,
  '  setBtnProgress(\'0%\');\n\n  try {',
  '  setBtnProgress(\'0%\');\n\n  if (window.AndroidApp && typeof window.__amdNativeDownload === \'function\') {\n    try {\n      await window.__amdNativeDownload(file, btnEl, setBtnProgress);\n      showToast(t(\'downloadDone\'));\n    } catch (err) {\n      showToast((err && err.message) || t(\'downloadError\'));\n    } finally {\n      activeDownloads.delete(file.id);\n      if (btnEl) {\n        btnEl.classList.remove(\'is-downloading\');\n        btnEl.disabled = false;\n        btnEl.innerHTML = ICON_DOWNLOAD;\n      }\n    }\n    return;\n  }\n\n  try {',
  'downloadFile'
);

// 5. Adjust syncPlayUI playing state check for native ExoPlayer
html = replaceRequired(
  html,
  'const isPlaying = Boolean(activeId && !audioEl.paused && !audioEl.ended);',
  'const isPlaying = window.AndroidApp ? Boolean(activeId && window.__amdIsNativePlaying) : Boolean(activeId && !audioEl.paused && !audioEl.ended);',
  'syncPlayUI isPlaying'
);

// 6. Bridge cleanupAudioSource & closeAudioPlayer to native ExoPlayer
html = replaceRequired(
  html,
  'function cleanupAudioSource(audioEl) {\n  if (activePlayAbort) {',
  'function cleanupAudioSource(audioEl) {\n  window.__amdIsNativePlaying = false;\n  window.__amdNativePosSec = 0;\n  window.__amdNativeDurSec = 0;\n  if (activePlayAbort) {',
  'cleanupAudioSource'
);

html = replaceRequired(
  html,
  'function closeAudioPlayer() {\n  const audioEl = document.getElementById(\'audioEl\');',
  'function closeAudioPlayer() {\n  if (window.AndroidApp && typeof window.AndroidApp.stopPlayback === \'function\') {\n    try { window.AndroidApp.stopPlayback(); } catch {}\n  }\n  const audioEl = document.getElementById(\'audioEl\');',
  'closeAudioPlayer'
);

// 7. Bridge togglePlayTrack to MediaPlaybackService (ExoPlayer) when AndroidApp is present
html = replaceRequired(
  html,
  'async function togglePlayTrack(file, options = {}) {\n  const audioEl = document.getElementById(\'audioEl\');\n  if (!options._forceRestart && playingFile && playingFile.id === file.id) {\n    if (audioEl.paused) {\n      audioEl.play().catch(() => {});\n    } else {\n      audioEl.pause();\n    }\n    return;\n  }',
  'async function togglePlayTrack(file, options = {}) {\n  const audioEl = document.getElementById(\'audioEl\');\n  if (!options._forceRestart && playingFile && playingFile.id === file.id) {\n    if (window.AndroidApp && typeof window.AndroidApp.togglePlayPause === \'function\') {\n      window.AndroidApp.togglePlayPause();\n      return;\n    }\n    if (audioEl.paused) {\n      audioEl.play().catch(() => {});\n    } else {\n      audioEl.pause();\n    }\n    return;\n  }',
  'togglePlayTrack resume/pause'
);

html = replaceRequired(
  html,
  '  player.classList.add(\'show\');\n  document.body.classList.add(\'has-player\');\n  syncPlayUI();\n\n  const controller = new AbortController();',
  `  player.classList.add('show');
  document.body.classList.add('has-player');
  syncPlayUI();

  if (window.AndroidApp && typeof window.AndroidApp.playTrack === 'function') {
    const initTitle = (cachedPlayerMeta && cachedPlayerMeta.title) || formatTrackDisplayName(file.name);
    const initArtist = (cachedPlayerMeta && cachedPlayerMeta.artist) || '';
    const coverPath = '/api/cover?id=' + encodeURIComponent(file.id);
    const fbCover = options.fallbackCover || (currentAnime && currentAnime.cover ? currentAnime.cover : '');
    window.AndroidApp.playTrack(String(file.id || ''), String(initTitle || ''), String(initArtist || ''), coverPath, String(fbCover || ''));
    if (!hasTrackMetaCached(activeUid, file.id)) {
      fetchTrackMetadataBatch([{
        id: file.id,
        uid: activeUid,
        fallbackName: file.name,
        onMeta: (m) => {
          if (playingFile && playingFile.id === file.id) {
            const nt = (m && m.title) || formatTrackDisplayName(file.name);
            const na = (m && m.artist) || '';
            setPlayerTrackText(nt, na);
            if (window.AndroidApp && typeof window.AndroidApp.updateTrackMetadata === 'function') {
              window.AndroidApp.updateTrackMetadata(String(nt || ''), String(na || ''), coverPath);
            }
          }
        },
      }]);
    }
    return;
  }

  const controller = new AbortController();`,
  'togglePlayTrack native start'
);

// 8. Bridge volume, seek bar, native player callbacks, share button, and Android Back handling
const nativeBottomGlue = `
if (window.AndroidApp) {
  const _origApplyAudioVolume = applyAudioVolume;
  applyAudioVolume = function (vol, muted, persist = false) {
    _origApplyAudioVolume(vol, muted, persist);
    const targetVol = isAudioMuted ? 0 : savedVol;
    try {
      if (typeof window.AndroidApp.setVolume === 'function') {
        window.AndroidApp.setVolume(targetVol);
      }
    } catch {}
  };
  try {
    if (typeof window.AndroidApp.setVolume === 'function') {
      window.AndroidApp.setVolume(isAudioMuted ? 0 : savedVol);
    }
  } catch {}

  playerRange.addEventListener('input', () => {
    const dur = window.__amdNativeDurSec || 0;
    if (dur > 0) {
      const targetSec = (Number(playerRange.value) / 100) * dur;
      document.getElementById('playerCurTime').textContent = formatTime(targetSec);
    }
  });
  playerRange.addEventListener('change', () => {
    const dur = window.__amdNativeDurSec || 0;
    if (dur > 0 && typeof window.AndroidApp.seekTo === 'function') {
      const targetMs = Math.round(((Number(playerRange.value) / 100) * dur) * 1000);
      window.AndroidApp.seekTo(targetMs);
    }
    isSeeking = false;
  });

  window.__amdOnNativePlayerState = function (st, posSec, durSec) {
    if (!playingFile) return;
    isLoadingAudio = Boolean(st.isLoading);
    if (st.error) {
      isLoadingAudio = false;
      syncPlayUI();
      showToast(t('playError'));
      return;
    }
    if (st.ended) {
      if (activePlayStat && activePlayStat.runId === activePlayRunId && !activePlayStat.logged && activePlayStat.listenedSec >= 5) {
        reportCurrentPlayStat();
      }
      isLoadingAudio = false;
      window.__amdIsNativePlaying = false;
      syncPlayUI();
      return;
    }
    if (!isSeeking) {
      document.getElementById('playerCurTime').textContent = formatTime(posSec);
      if (durSec > 0) {
        document.getElementById('playerDurTime').textContent = formatTime(durSec);
        playerRange.value = String((posSec / durSec) * 100);
      }
    }
    if (st.isPlaying && activePlayStat && activePlayStat.runId === activePlayRunId && !activePlayStat.logged) {
      const delta = posSec - activePlayStat.lastPos;
      if (delta > 0 && delta < 3) {
        activePlayStat.listenedSec += delta;
      }
      activePlayStat.lastPos = posSec;
      if (activePlayStat.listenedSec >= 15) {
        reportCurrentPlayStat();
      }
    }
    syncPlayUI();
  };

  window.__amdOnNativePlayerAction = function (action) {
    if (action === 'next' || action === 'ended') {
      const queue = activeQueueTracks.length > 0 ? activeQueueTracks : playlistTracks;
      if (playingFromPlaylist && queue.length > 0) {
        playNextPlaylistTrack();
      }
    } else if (action === 'prev') {
      const queue = activeQueueTracks.length > 0 ? activeQueueTracks : playlistTracks;
      if (playingFromPlaylist && queue.length > 0) {
        playPrevPlaylistTrack();
      }
    }
  };

  window.__amdNavigateDeepLink = async function (deepPath) {
    if (!deepPath) return;
    if (deepPath.startsWith('/anime/')) {
      const target = await resolveAnimeByPath(deepPath);
      if (target) openAnime(target, { historyMode: 'push' });
    } else if (deepPath.startsWith('/u/')) {
      const u = deepPath.slice('/u/'.length).split('/')[0];
      if (u) openPublicProfile(decodeURIComponent(u), { historyMode: 'push' });
    } else if (deepPath.startsWith('/p/')) {
      const pid = Number(deepPath.slice('/p/'.length).split('/')[0]);
      if (Number.isInteger(pid) && pid > 0) openPublicPlaylist(pid, { historyMode: 'push' });
    }
  };

  window.__amdCheckBackAction = function () {
    const searchOv = document.getElementById('searchOverlay');
    if (searchOv && searchOv.classList.contains('open')) {
      closeSearchOverlay();
      return 'handled';
    }
    const charOv = document.getElementById('charPickerOverlay');
    if (charOv && charOv.classList.contains('open')) {
      closeCharPicker();
      return 'handled';
    }
    const createOv = document.getElementById('createPubPlOverlay');
    if (createOv && createOv.classList.contains('open')) {
      closeCreatePubPlModal();
      return 'handled';
    }
    const drawerOv = document.getElementById('navDrawerOverlay');
    if (drawerOv && drawerOv.classList.contains('open')) {
      closeNavDrawer();
      return 'handled';
    }
    const fv = document.getElementById('folderView');
    if (fv && fv.style.display === 'block') {
      goBack(false);
      return 'handled';
    }
    if (activeTab === 'publicPlaylistDetail') {
      switchMainTab('publicPlaylists');
      return 'handled';
    }
    if (activeTab === 'publicProfile') {
      switchMainTab('users');
      return 'handled';
    }
    if (activeTab && activeTab !== 'home') {
      switchMainTab('home');
      return 'handled';
    }
    return 'exit';
  };
}
`;

html = replaceRequired(
  html,
  'fetchCurrentUser();',
  nativeBottomGlue + '\nfetchCurrentUser();',
  'nativeBottomGlue before boot'
);

// 9. Share button uses copyTextToClipboard cleanly on Android
html = replaceRequired(
  html,
  "document.getElementById('shareBtn').addEventListener('click', async () => {\n  const url = window.location.href;",
  "document.getElementById('shareBtn').addEventListener('click', async () => {\n  if (window.AndroidApp) {\n    await copyTextToClipboard(window.location.href);\n    return;\n  }\n  const url = window.location.href;",
  'shareBtn'
);

fs.mkdirSync(path.dirname(outHtmlPath), { recursive: true });
fs.writeFileSync(outHtmlPath, html, 'utf8');
console.log('Synced local APK web UI to:', outHtmlPath, '(' + html.length + ' chars)');
