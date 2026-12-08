(function () {
  'use strict';

  var $ = function (s) { return document.querySelector(s); };

  // ---------- storage (wrapped, can throw in odd contexts)
  function load(key, fallback) {
    try {
      var v = localStorage.getItem(key);
      return v === null ? fallback : JSON.parse(v);
    } catch (e) { return fallback; }
  }
  function save(key, value) {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch (e) { /* ignore */ }
  }

  var cfg = {
    host: load('host', ''),
    token: load('token', ''),
    awake: load('awake', true),
    theme: load('theme', 'midnight'),
    density: load('density', 'comfortable'),
    cams: load('cams', 'auto'),
    order: load('order', 'cameras')
  };
  var LOOKS = {
    theme: ['midnight', 'daylight', 'black', 'terminal', 'sunset', 'glass'],
    density: ['compact', 'comfortable', 'large'],
    cams: ['auto', '1', '2'],
    order: ['cameras', 'controls']
  };
  var DEFAULT_LOOK = { theme: 'midnight', density: 'comfortable', cams: 'auto', order: 'cameras' };
  var THEME_COLOURS = { midnight: '#0f1216', daylight: '#f2f4f7', black: '#000000',
    terminal: '#000000', sunset: '#1a1020', glass: '#1b2a49' };
  var info = null;       // { cameras, go2rtc_port }
  var audio = null;      // last audio state
  var dragging = false;
  var layer = null;      // 'full' | 'settings' | null
  var fullTile = null;
  var online = false;

  // ---------- helpers
  function normaliseHost(h) {
    h = (h || '').trim().replace(/^https?:\/\//i, '').replace(/\/+$/, '');
    if (h && !/:\d+$/.test(h)) h += ':8765';
    return h;
  }
  function hostname() { return cfg.host.replace(/:\d+$/, ''); }

  var toastTimer = null;
  function toast(msg) {
    var t = $('#toast');
    t.textContent = msg;
    t.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.hidden = true; }, 2200);
  }

  function setOnline(ok, message) {
    online = ok;
    $('#dot').className = 'dot ' + (ok ? 'ok' : 'bad');
    var banner = $('#banner');
    banner.hidden = ok;
    if (!ok) $('#banner-text').textContent = message || 'Cannot reach the PC helper.';
  }

  function api(path, body, timeout) {
    var ctl = new AbortController();
    var timer = setTimeout(function () { ctl.abort(); }, timeout || 8000);
    var headers = { 'X-Token': cfg.token };
    if (body) headers['Content-Type'] = 'application/json';
    return fetch('http://' + cfg.host + path, {
      method: body ? 'POST' : 'GET',
      headers: headers,
      body: body ? JSON.stringify(body) : undefined,
      signal: ctl.signal
    }).then(function (res) {
      clearTimeout(timer);
      if (res.status === 401) throw new Error('Wrong token');
      return res.json().catch(function () { return {}; }).then(function (data) {
        if (!res.ok) throw new Error(data.error || ('Error ' + res.status));
        return data;
      });
    }, function (err) {
      clearTimeout(timer);
      throw new Error(err && err.name === 'AbortError' ? 'PC helper is not answering' : 'Cannot reach the PC helper');
    });
  }

  // ---------- layers and the Android back button
  function openLayer(name) {
    layer = name;
    history.pushState({ layer: name }, '');
  }
  function closeLayerUI() {
    if (layer === 'settings') $('#settings').hidden = true;
    if (layer === 'full' && fullTile) {
      fullTile.classList.remove('full');
      showStream(fullTile, false);
      fullTile = null;
    }
    layer = null;
  }
  window.addEventListener('popstate', function () { if (layer) closeLayerUI(); });
  function closeLayer() { if (layer) history.back(); }

  // ---------- cameras
  function camUrl(stream) {
    return 'http://' + hostname() + ':' + info.go2rtc_port + '/stream.html?src=' +
      encodeURIComponent(stream) + '&mode=webrtc,mse,hls';
  }
  // A fresh iframe each time: changing the src of a live iframe adds a browser
  // history entry, which would make the Android back button step through
  // streams instead of closing the expanded view.
  function setFrame(tile, url) {
    var old = tile.querySelector('iframe');
    if (old && old.dataset.url === url) return;
    var frame = document.createElement('iframe');
    frame.setAttribute('allow', 'autoplay; fullscreen');
    frame.setAttribute('title', tile.dataset.name || 'Camera');
    frame.dataset.url = url;
    frame.src = url;
    if (old) tile.replaceChild(frame, old);
    else tile.insertBefore(frame, tile.firstChild);
  }
  function showStream(tile, main) {
    setFrame(tile, camUrl(main ? tile.dataset.main : tile.dataset.sub));
  }
  function renderCameras() {
    var box = $('#cams');
    box.innerHTML = '';
    var cams = (info && info.cameras) || [];
    $('#cams-empty').hidden = cams.length > 0;
    cams.forEach(function (c) {
      var tile = document.createElement('div');
      tile.className = 'cam';
      tile.dataset.main = c.main;
      tile.dataset.sub = c.sub;
      tile.dataset.name = c.name;
      var label = document.createElement('span');
      label.className = 'label';
      label.textContent = c.name;
      var tap = document.createElement('button');
      tap.className = 'tap';
      tap.setAttribute('aria-label', 'Expand ' + c.name);
      var close = document.createElement('button');
      close.className = 'close';
      close.textContent = 'Close';
      tap.addEventListener('click', function () {
        tile.classList.add('full');
        fullTile = tile;
        showStream(tile, true);
        openLayer('full');
      });
      close.addEventListener('click', closeLayer);
      tile.appendChild(label);
      tile.appendChild(tap);
      tile.appendChild(close);
      box.appendChild(tile);
      showStream(tile, false);
    });
  }
  function pauseCameras(pause) {
    document.querySelectorAll('.cam').forEach(function (tile) {
      if (pause) setFrame(tile, 'about:blank');
      else showStream(tile, tile.classList.contains('full'));
    });
  }

  // ---------- audio
  function renderAudio() {
    if (!audio) return;
    var box = $('#devices');
    box.innerHTML = '';
    (audio.devices || []).forEach(function (d) {
      var b = document.createElement('button');
      b.className = 'btn' + (d.default ? ' on' : '');
      b.textContent = (d.default ? '✓ ' : '') + d.name;
      b.addEventListener('click', function () {
        if (d.default) return;
        api('/api/audio/default', { id: d.id }, 20000).then(function () {
          toast('Output: ' + d.name);
          return refreshAudio();
        }).catch(function (e) { toast(e.message); });
      });
      box.appendChild(b);
    });
    if (!dragging) {
      $('#vol').value = audio.volume == null ? 0 : audio.volume;
      $('#vol-val').textContent = audio.volume == null ? '--' : audio.volume;
    }
    var m = $('#mute');
    m.textContent = audio.muted ? 'Unmute' : 'Mute';
    m.classList.toggle('muted-on', !!audio.muted);
  }

  function refreshAudio() {
    return api('/api/audio', null, 20000).then(function (a) {
      audio = a;
      setOnline(true);
      renderAudio();
    }).catch(function (e) {
      setOnline(false, e.message);
    });
  }

  var volTimer = null;
  function sendVolume(level, immediate) {
    clearTimeout(volTimer);
    var go = function () {
      api('/api/audio/volume', { level: level }, 20000).catch(function (e) { toast(e.message); });
    };
    if (immediate) go(); else volTimer = setTimeout(go, 200);
  }
  function nudgeVolume(delta) {
    var v = Math.max(0, Math.min(100, (parseInt($('#vol').value, 10) || 0) + delta));
    $('#vol').value = v;
    $('#vol-val').textContent = v;
    if (audio) audio.volume = v;
    sendVolume(v, false);
  }

  // ---------- connect
  function connect() {
    if (!cfg.host || !cfg.token) {
      setOnline(false, 'Add the PC helper address and token in Settings.');
      openSettings();
      return Promise.resolve();
    }
    return api('/api/info').then(function (i) {
      info = i;
      setOnline(true);
      renderCameras();
      return refreshAudio();
    }).catch(function (e) {
      setOnline(false, e.message);
    });
  }

  // ---------- look (theme, spacing, layout): applied straight away and remembered
  function applyLook() {
    var root = document.documentElement;
    Object.keys(LOOKS).forEach(function (k) {
      if (LOOKS[k].indexOf(String(cfg[k])) === -1) cfg[k] = DEFAULT_LOOK[k];
      root.setAttribute('data-' + k, String(cfg[k]));
    });
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', THEME_COLOURS[cfg.theme] || '#0f1216');
    document.querySelectorAll('[data-pref]').forEach(function (b) {
      b.classList.toggle('on', String(cfg[b.dataset.pref]) === b.dataset.val);
    });
  }
  document.querySelectorAll('[data-pref]').forEach(function (b) {
    b.addEventListener('click', function () {
      cfg[b.dataset.pref] = b.dataset.val;
      save(b.dataset.pref, b.dataset.val);
      applyLook();
    });
  });

  // ---------- settings
  function openSettings() {
    $('#set-host').value = cfg.host;
    $('#set-token').value = cfg.token;
    $('#set-awake').checked = !!cfg.awake;
    $('#set-msg').textContent = '';
    $('#settings').hidden = false;
    if (layer !== 'settings') openLayer('settings');
  }

  // ---------- keep screen on
  var wakeLock = null;
  function updateWake() {
    try {
      if (cfg.awake && 'wakeLock' in navigator && document.visibilityState === 'visible') {
        navigator.wakeLock.request('screen').then(function (l) { wakeLock = l; }, function () { /* ignore */ });
      } else if (wakeLock) {
        wakeLock.release();
        wakeLock = null;
      }
    } catch (e) { /* ignore */ }
  }

  // ---------- wiring
  $('#btn-settings').addEventListener('click', openSettings);
  $('#set-close').addEventListener('click', closeLayer);
  $('#banner-retry').addEventListener('click', function () { connect(); });
  $('#set-save').addEventListener('click', function () {
    cfg.host = normaliseHost($('#set-host').value);
    cfg.token = $('#set-token').value.trim();
    cfg.awake = $('#set-awake').checked;
    save('host', cfg.host);
    save('token', cfg.token);
    save('awake', cfg.awake);
    updateWake();
    $('#set-host').value = cfg.host;
    $('#set-msg').textContent = 'Testing ...';
    api('/api/ping').then(function () {
      $('#set-msg').textContent = 'Connected.';
      closeLayer();
      return connect();
    }).catch(function (e) { $('#set-msg').textContent = e.message; });
  });

  $('#mute').addEventListener('click', function () {
    if (!audio) return;
    audio.muted = !audio.muted;
    renderAudio();
    api('/api/audio/mute', { muted: audio.muted }, 20000).catch(function (e) { toast(e.message); });
  });
  $('#vol-down').addEventListener('click', function () { nudgeVolume(-5); });
  $('#vol-up').addEventListener('click', function () { nudgeVolume(5); });
  $('#vol').addEventListener('input', function (e) {
    dragging = true;
    var v = parseInt(e.target.value, 10) || 0;
    $('#vol-val').textContent = v;
    sendVolume(v, false);
  });
  $('#vol').addEventListener('change', function (e) {
    dragging = false;
    var v = parseInt(e.target.value, 10) || 0;
    if (audio) audio.volume = v;
    sendVolume(v, true);
  });

  document.querySelectorAll('[data-mode]').forEach(function (b) {
    b.addEventListener('click', function () {
      api('/api/screen', { mode: b.dataset.mode }).then(function () {
        toast(b.textContent);
      }).catch(function (e) { toast(e.message); });
    });
  });

  document.addEventListener('visibilitychange', function () {
    var visible = document.visibilityState === 'visible';
    pauseCameras(!visible);
    updateWake();
    if (visible && cfg.host && cfg.token) refreshAudio();
  });

  setInterval(function () {
    if (document.visibilityState === 'visible' && !dragging && cfg.host && cfg.token) refreshAudio();
  }, 8000);

  applyLook();
  updateWake();
  connect();
})();
