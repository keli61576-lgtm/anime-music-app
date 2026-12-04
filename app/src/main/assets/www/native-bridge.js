(function () {
  if (!window.AndroidApp) return;

  window.__amdNativeApp = true;
  window.__amdIsNativePlaying = false;
  window.__amdNativePosSec = 0;
  window.__amdNativeDurSec = 0;
  window.__amdAppReadySignaled = false;

  function signalAppReady() {
    if (window.__amdAppReadySignaled) return;
    window.__amdAppReadySignaled = true;
    try {
      window.AndroidApp.onAppReady();
    } catch {}
  }

  // Handle initial deep link (?deep=/anime/... or /u/... or /p/...)
  try {
    const sp = new URLSearchParams(window.location.search);
    const deep = sp.get('deep');
    if (deep && (deep.startsWith('/anime/') || deep.startsWith('/u/') || deep.startsWith('/p/'))) {
      window.history.replaceState(null, '', deep);
    } else if (window.location.pathname === '/assets/www/index.html') {
      window.history.replaceState({ view: 'home' }, '', '/');
    }
  } catch {}

  const pendingApi = new Map();
  const pendingRenew = new Map();
  const pendingDownloads = new Map();
  let nextReqSeq = 1;

  function base64ToUint8(b64) {
    if (!b64) return new Uint8Array(0);
    const bin = atob(b64);
    const len = bin.length;
    const bytes = new Uint8Array(len);
    for (let i = 0; i < len; i++) {
      bytes[i] = bin.charCodeAt(i);
    }
    return bytes;
  }

  window.__amdNativeResponse = function (reqId, status, contentType, bodyBase64) {
    const entry = pendingApi.get(reqId);
    if (!entry) return;
    pendingApi.delete(reqId);
    try {
      const bytes = base64ToUint8(bodyBase64);
      const res = new Response(bytes, {
        status: Number(status) || 200,
        headers: {
          'Content-Type': contentType || 'application/json; charset=utf-8',
        },
      });
      entry.resolve(res);
    } catch (err) {
      entry.reject(err);
    }
  };

  window.__amdNativeRenewCallback = function (reqId, ok) {
    const entry = pendingRenew.get(reqId);
    if (!entry) return;
    pendingRenew.delete(reqId);
    entry.resolve(Boolean(ok));
  };

  window.__amdNativeRenewSession = function () {
    return new Promise((resolve) => {
      const reqId = 'r_' + nextReqSeq++;
      const timer = setTimeout(() => {
        pendingRenew.delete(reqId);
        resolve(false);
      }, 15000);
      pendingRenew.set(reqId, {
        resolve: (val) => {
          clearTimeout(timer);
          resolve(val);
        },
      });
      try {
        window.AndroidApp.renewSession(reqId);
      } catch {
        clearTimeout(timer);
        pendingRenew.delete(reqId);
        resolve(false);
      }
    });
  };

  window.__amdNativeDownloadProgress = function (reqId, pct, done, errorMsg) {
    const entry = pendingDownloads.get(reqId);
    if (!entry) return;
    try {
      if (typeof entry.onProgress === 'function') {
        entry.onProgress(pct, done, errorMsg);
      }
    } catch {}
    if (done) {
      pendingDownloads.delete(reqId);
      if (errorMsg) {
        entry.reject(new Error(errorMsg));
      } else {
        entry.resolve();
      }
    }
  };

  window.__amdNativeDownload = function (file, btnEl, setBtnProgress) {
    return new Promise((resolve, reject) => {
      const reqId = 'd_' + nextReqSeq++;
      let lastPct = -1;
      pendingDownloads.set(reqId, {
        resolve,
        reject,
        onProgress: (pct, done, errMsg) => {
          if (!done && !errMsg && typeof setBtnProgress === 'function') {
            if (pct !== lastPct) {
              lastPct = pct;
              setBtnProgress((pct > 0 ? pct : 0) + '%');
            }
          } else if (done && !errMsg && typeof setBtnProgress === 'function') {
            setBtnProgress('100%');
          }
        },
      });
      try {
        window.AndroidApp.downloadTrack(reqId, String(file.id || ''), String(file.name || 'audio.mp3'));
      } catch (e) {
        pendingDownloads.delete(reqId);
        reject(e);
      }
    });
  };

  const origFetch = window.fetch.bind(window);
  window.fetch = function (input, init) {
    const rawUrl = typeof input === 'string' ? input : (input && input.url) || '';
    let isNativeTarget = false;
    let targetPathOrUrl = rawUrl;

    if (rawUrl.startsWith('/api/')) {
      isNativeTarget = true;
      targetPathOrUrl = rawUrl;
    } else if (
      rawUrl.startsWith('https://appassets.androidplatform.net/api/') ||
      rawUrl.startsWith('https://am.animemusictm.workers.dev/api/')
    ) {
      isNativeTarget = true;
      try {
        const u = new URL(rawUrl);
        targetPathOrUrl = u.pathname + u.search;
      } catch {
        targetPathOrUrl = rawUrl;
      }
    } else if (rawUrl.startsWith('https://graphql.anilist.co')) {
      isNativeTarget = true;
      targetPathOrUrl = rawUrl;
    }

    if (!isNativeTarget) {
      return origFetch(input, init);
    }

    const method = ((init && init.method) || (typeof input !== 'string' && input && input.method) || 'GET').toUpperCase();
    let bodyStr = null;
    if (init && init.body !== undefined && init.body !== null) {
      if (typeof init.body === 'string') {
        bodyStr = init.body;
      } else {
        try {
          bodyStr = JSON.stringify(init.body);
        } catch {
          bodyStr = String(init.body);
        }
      }
    }

    return new Promise((resolve, reject) => {
      const reqId = 'a_' + nextReqSeq++;
      const signal = init && init.signal;
      if (signal && signal.aborted) {
        const abortErr = new Error('Aborted');
        abortErr.name = 'AbortError';
        reject(abortErr);
        return;
      }
      const onAbort = () => {
        pendingApi.delete(reqId);
        const abortErr = new Error('Aborted');
        abortErr.name = 'AbortError';
        reject(abortErr);
      };
      if (signal && typeof signal.addEventListener === 'function') {
        signal.addEventListener('abort', onAbort, { once: true });
      }
      pendingApi.set(reqId, {
        resolve: (res) => {
          if (signal && typeof signal.removeEventListener === 'function') {
            signal.removeEventListener('abort', onAbort);
          }
          if (targetPathOrUrl === '/api/list') {
            setTimeout(signalAppReady, 60);
          }
          resolve(res);
        },
        reject: (err) => {
          if (signal && typeof signal.removeEventListener === 'function') {
            signal.removeEventListener('abort', onAbort);
          }
          reject(err);
        },
      });
      try {
        window.AndroidApp.apiRequest(reqId, method, targetPathOrUrl, bodyStr);
      } catch (e) {
        pendingApi.delete(reqId);
        reject(e);
      }
    });
  };

  // Load runtime public config (Pusher key/cluster) cleanly from worker/cache
  (function bootstrapAppConfig() {
    window.fetch('/api/app/config', { method: 'GET' })
      .then((r) => (r.ok ? r.json() : null))
      .then((cfg) => {
        if (!cfg || !document.body) return;
        if (cfg.pusherKey) document.body.dataset.pusherKey = cfg.pusherKey;
        if (cfg.pusherCluster) document.body.dataset.pusherCluster = cfg.pusherCluster;
      })
      .catch(() => {});
  })();

  window.addEventListener('DOMContentLoaded', () => {
    setTimeout(signalAppReady, 1800);
  });

  window.__amdNativePlayerState = function (st) {
    if (!st) return;
    window.__amdIsNativePlaying = Boolean(st.isPlaying);
    const posSec = Math.max(0, Number(st.positionMs || 0) / 1000);
    const durSec = Math.max(0, Number(st.durationMs || 0) / 1000);
    window.__amdNativePosSec = posSec;
    window.__amdNativeDurSec = durSec;

    try {
      if (typeof window.__amdOnNativePlayerState === 'function') {
        window.__amdOnNativePlayerState(st, posSec, durSec);
      }
    } catch {}
  };

  window.__amdNativePlayerAction = function (action) {
    try {
      if (typeof window.__amdOnNativePlayerAction === 'function') {
        window.__amdOnNativePlayerAction(action);
      }
    } catch {}
  };

  window.__amdHandleAndroidBack = function () {
    try {
      if (typeof window.__amdCheckBackAction === 'function') {
        return window.__amdCheckBackAction();
      }
    } catch {}
    return 'exit';
  };
})();
