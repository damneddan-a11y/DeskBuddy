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
    if (BACKUP_KEYS.indexOf(key) !== -1) scheduleBackup();
  }

  // Everything except the PC address and token is copied to the PC helper, so a
  // reinstall of the app does not mean typing it all in again.
  var BACKUP_KEYS = ['awake', 'alertsOn', 'alertCams', 'alertWords', 'overlock', 'autoclose', 'fallback',
    'directQuality', 'directCams', 'theme', 'density', 'cams', 'order', 'camSound'];
  var restoreDone = false;
  var backupTimer = null;
  function scheduleBackup() {
    if (!restoreDone) return;
    clearTimeout(backupTimer);
    backupTimer = setTimeout(function () {
      if (!cfg.host || !cfg.token) return;
      var snap = {};
      BACKUP_KEYS.forEach(function (k) { snap[k] = cfg[k]; });
      api('/api/settings', { settings: snap }, 10000).catch(function () { /* try again on the next change */ });
    }, 1500);
  }

  function cleanCams(list) {
    var out = [];
    if (Array.isArray(list)) {
      list.forEach(function (c) {
        if (c && typeof c === 'object') {
          out.push({ name: String(c.name || ''), ip: String(c.ip || ''), username: String(c.username || ''), password: String(c.password || '') });
        }
      });
    }
    if (!out.length) {
      out = [{ name: 'Front Door', ip: '', username: '', password: '' }, { name: 'Driveway', ip: '', username: '', password: '' }];
    }
    return out;
  }

  var cfg = {
    host: load('host', ''),
    token: load('token', ''),
    awake: load('awake', true),
    alertsOn: load('alertsOn', true),
    alertCams: load('alertCams', 'Front Door'),
    alertWords: load('alertWords', 'person'),
    overlock: load('overlock', true),
    autoclose: load('autoclose', '30'),
    fallback: load('fallback', 'direct'),
    directQuality: load('directQuality', 'high'),
    directCams: cleanCams(load('directCams', null)),
    theme: load('theme', 'midnight'),
    density: load('density', 'comfortable'),
    cams: load('cams', 'auto'),
    order: load('order', 'cameras')
  };
  var LOOKS = {
    theme: ['midnight', 'daylight', 'black', 'terminal', 'sunset', 'glass'],
    density: ['compact', 'comfortable', 'large'],
    cams: ['auto', '1', '2'],
    order: ['cameras', 'controls'],
    autoclose: ['15', '30', '60', '0'],
    fallback: ['direct', 'tapo', 'none'],
    directQuality: ['high', 'low'],
    camSound: ['off', 'full']
  };
  var DEFAULT_LOOK = { theme: 'midnight', density: 'comfortable', cams: 'auto', order: 'cameras', autoclose: '30', fallback: 'direct', directQuality: 'high', camSound: 'off' };
  var THEME_COLOURS = { midnight: '#0f1216', daylight: '#f2f4f7', black: '#000000',
    terminal: '#000000', sunset: '#1a1020', glass: '#1b2a49' };
  var info = null;       // { cameras, go2rtc_port }
  var audio = null;      // last audio state
  var dragging = false;
  var layer = null;      // 'full' | 'settings' | null
  var fullTile = null;
  var online = false;
  var autoTimer = null;
  var seenAlerts = {};
  var waitingAlert = null;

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

  var bannerDismissed = false;
  function setOnline(ok, message) {
    online = ok;
    $('#dot').className = 'dot ' + (ok ? 'ok' : 'bad');
    var banner = $('#banner');
    if (ok) bannerDismissed = false;
    banner.hidden = ok || bannerDismissed;
    if (!ok) {
      var text = message || 'Cannot reach the PC helper.';
      if (!/[.!?]$/.test(text)) text += '.';
      if (usableCams().length && plugin()) text += ' Direct camera view still works.';
      $('#banner-text').textContent = text;
    }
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
    if (layer === 'full') clearTimeout(autoTimer);
    if (layer === 'full' && fullTile) {
      resetZoom();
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
      encodeURIComponent(stream) + '&mode=webrtc,mse,hls&width=100%';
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
    // Silent by default. With "Sound in full view" the expanded camera keeps its audio.
    var big = main && cfg.camSound === 'full' && tile.dataset.audio ? tile.dataset.audio : tile.dataset.main;
    setFrame(tile, camUrl(main ? big : tile.dataset.sub));
  }
  // Pinch to zoom, drag to move and double tap to zoom in or out, only in the expanded camera.
  var zoom = { s: 1, x: 0, y: 0 };
  function resetZoom() {
    zoom = { s: 1, x: 0, y: 0 };
    var f = fullTile && fullTile.querySelector('iframe');
    if (f) f.style.transform = '';
  }
  function applyZoom() {
    var f = fullTile && fullTile.querySelector('iframe');
    if (!f) return;
    var w = fullTile.clientWidth, h = fullTile.clientHeight;
    zoom.s = Math.max(1, Math.min(6, zoom.s));
    zoom.x = Math.max(w - w * zoom.s, Math.min(0, zoom.x));
    zoom.y = Math.max(h - h * zoom.s, Math.min(0, zoom.y));
    f.style.transform = zoom.s === 1 ? '' : 'translate(' + zoom.x + 'px,' + zoom.y + 'px) scale(' + zoom.s + ')';
  }
  function attachZoom(el, tile) {
    var pts = {};
    var start = null;
    var lastTap = 0;
    function list() { return Object.keys(pts).map(function (k) { return pts[k]; }); }
    function begin() {
      var a = list();
      if (a.length >= 2) {
        start = { dist: Math.hypot(a[0].x - a[1].x, a[0].y - a[1].y) || 1, mx: (a[0].x + a[1].x) / 2,
          my: (a[0].y + a[1].y) / 2, s: zoom.s, x: zoom.x, y: zoom.y };
      } else if (a.length === 1) {
        start = { px: a[0].x, py: a[0].y, s: zoom.s, x: zoom.x, y: zoom.y, moved: false };
      } else {
        start = null;
      }
    }
    el.addEventListener('pointerdown', function (e) {
      if (fullTile !== tile) return;
      pts[e.pointerId] = { x: e.clientX, y: e.clientY };
      try { el.setPointerCapture(e.pointerId); } catch (err) { /* not needed for synthetic pointers */ }
      begin();
    });
    el.addEventListener('pointermove', function (e) {
      if (!pts[e.pointerId] || !start) return;
      pts[e.pointerId] = { x: e.clientX, y: e.clientY };
      var a = list();
      if (a.length >= 2 && start.dist) {
        var d = Math.hypot(a[0].x - a[1].x, a[0].y - a[1].y);
        var mx = (a[0].x + a[1].x) / 2, my = (a[0].y + a[1].y) / 2;
        var s = Math.max(1, Math.min(6, start.s * d / start.dist));
        var cx = (start.mx - start.x) / start.s, cy = (start.my - start.y) / start.s;
        zoom.s = s; zoom.x = mx - cx * s; zoom.y = my - cy * s;
        applyZoom();
      } else if (a.length === 1 && start.px !== undefined) {
        var dx = a[0].x - start.px, dy = a[0].y - start.py;
        if (Math.abs(dx) + Math.abs(dy) > 6) start.moved = true;
        if (zoom.s > 1) { zoom.x = start.x + dx; zoom.y = start.y + dy; applyZoom(); }
      }
    });
    function end(e) {
      if (!pts[e.pointerId]) return;
      var wasTap = start && start.px !== undefined && !start.moved && Object.keys(pts).length === 1;
      delete pts[e.pointerId];
      if (wasTap) {
        var now = Date.now();
        if (now - lastTap < 320) {
          lastTap = 0;
          if (zoom.s > 1) { zoom.s = 1; zoom.x = 0; zoom.y = 0; }
          else { zoom.s = 2.5; zoom.x = e.clientX - e.clientX * 2.5; zoom.y = e.clientY - e.clientY * 2.5; }
          applyZoom();
        } else { lastTap = now; }
      }
      begin();
    }
    el.addEventListener('pointerup', end);
    el.addEventListener('pointercancel', end);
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
      tile.dataset.audio = c.audio || '';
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
        resetZoom();
        showStream(tile, true);
        openLayer('full');
      });
      close.addEventListener('click', closeLayer);
      var zl = document.createElement('div');
      zl.className = 'zoom';
      attachZoom(zl, tile);
      tile.appendChild(label);
      tile.appendChild(tap);
      tile.appendChild(zl);
      tile.appendChild(close);
      box.appendChild(tile);
      showStream(tile, false);
    });
    if (waitingAlert) { var w = waitingAlert; waitingAlert = null; handleAlert(w); }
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
  function applySettings(s) {
    BACKUP_KEYS.forEach(function (k) {
      if (!Object.prototype.hasOwnProperty.call(s, k)) return;
      cfg[k] = k === 'directCams' ? cleanCams(s[k]) : s[k];
      save(k, cfg[k]);
    });
    applyLook();
    updateWake();
    pushAlertConfig();
    renderDirectButtons();
    if (!$('#settings').hidden) setupAlerts();
  }

  // On a fresh install (nothing saved on this phone yet) pull the settings back from the PC
  function syncSettings(force) {
    var fresh = load('directCams', null) === null && load('theme', null) === null;
    if (!force && !fresh) { restoreDone = true; return Promise.resolve(); }
    return api('/api/settings').then(function (r) {
      var s = r && r.settings;
      if (s && Object.keys(s).length) {
        applySettings(s);
        toast('Settings restored from the PC');
      } else if (force) {
        toast('No saved settings on the PC yet');
      }
      restoreDone = true;
      scheduleBackup();
    }).catch(function (e) {
      if (force) toast(e.message);
    });
  }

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
      pushAlertConfig();
      syncSettings(false);
      refreshScreen();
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
      if (['fallback', 'directQuality', 'autoclose'].indexOf(b.dataset.pref) !== -1) pushAlertConfig();
    });
  });

  // ---------- settings
  function openSettings() {
    $('#set-host').value = cfg.host;
    $('#set-token').value = cfg.token;
    $('#set-awake').checked = !!cfg.awake;
    $('#set-msg').textContent = '';
    setupAlerts();
    $('#settings').hidden = false;
    if (layer !== 'settings') openLayer('settings');
  }


  // ---------- Tapo alerts (Android app only)
  function plugin() {
    try {
      var c = window.Capacitor;
      if (c && c.isNativePlatform && c.isNativePlatform() && c.Plugins && c.Plugins.Deskbuddy) return c.Plugins.Deskbuddy;
    } catch (e) { /* not the Android app */ }
    return null;
  }

  function closeAll(done) {
    if (!layer) { done(); return; }
    var finished = false;
    function finish() { if (!finished) { finished = true; done(); } }
    function onPop() { window.removeEventListener('popstate', onPop); setTimeout(finish, 0); }
    window.addEventListener('popstate', onPop);
    history.back();
    setTimeout(finish, 400);
  }

  function findTile(name) {
    var tiles = [].slice.call(document.querySelectorAll('.cam'));
    if (!tiles.length) return null;
    var want = (name || '').trim().toLowerCase();
    var i;
    if (want) {
      for (i = 0; i < tiles.length; i++) if (tiles[i].dataset.name.toLowerCase() === want) return tiles[i];
      for (i = 0; i < tiles.length; i++) {
        var n = tiles[i].dataset.name.toLowerCase();
        if (n.indexOf(want) !== -1 || want.indexOf(n) !== -1) return tiles[i];
      }
    }
    // Unknown name: fall back to the first camera named in the settings
    var wanted = (cfg.alertCams || '').split(',');
    for (var k = 0; k < wanted.length; k++) {
      var w = wanted[k].trim().toLowerCase();
      if (!w) continue;
      for (i = 0; i < tiles.length; i++) if (tiles[i].dataset.name.toLowerCase().indexOf(w) !== -1) return tiles[i];
    }
    return tiles[0];
  }

  function scheduleAutoClose(tile) {
    clearTimeout(autoTimer);
    var secs = parseInt(cfg.autoclose, 10) || 0;
    if (secs > 0) {
      autoTimer = setTimeout(function () { if (fullTile === tile && layer === 'full') closeLayer(); }, secs * 1000);
    }
  }

  function handleAlert(a) {
    if (!a) return;
    var id = String(a.id || Date.now());
    if (seenAlerts[id]) return;
    seenAlerts[id] = true;
    var tile = findTile(a.camera);
    if (!tile) {
      waitingAlert = a;            // cameras not loaded yet, try again once they are
      seenAlerts[id] = false;
      toast('Alert: ' + (a.camera || 'camera'));
      return;
    }
    if (fullTile === tile && layer === 'full') { scheduleAutoClose(tile); return; }
    closeAll(function () {
      tile.classList.add('full');
      fullTile = tile;
      showStream(tile, true);
      openLayer('full');
      scheduleAutoClose(tile);
    });
  }

  function pushAlertConfig() {
    var p = plugin();
    if (!p) return;
    p.setConfig({
      enabled: !!cfg.alertsOn,
      cameras: cfg.alertCams,
      words: cfg.alertWords,
      overlock: !!cfg.overlock,
      helperHost: hostname(),
      go2rtcPort: (info && info.go2rtc_port) || 1984,
      fallback: cfg.fallback,
      autoclose: parseInt(cfg.autoclose, 10) || 0,
      directQuality: cfg.directQuality,
      directCams: cfg.directCams
    }).catch(function () { /* ignore */ });
  }

  function pollPending() {
    var p = plugin();
    if (!p || document.visibilityState !== 'visible') return;
    p.getPending().then(function (r) { if (r && r.alert) handleAlert(r.alert); }, function () { /* ignore */ });
  }

  function refreshAlertStatus() {
    var p = plugin();
    if (!p) return;
    p.status().then(function (s) {
      var t = function (v) { return v ? 'on' : 'OFF'; };
      $('#al-status').textContent = 'Notification access: ' + t(s.listener) +
        '. Display over other apps: ' + t(s.overlay) + '. Background running: ' + t(s.battery) + '.' +
        (s.localNetNeeded ? ' Local network: ' + t(s.localNet) + '.' : '');
      $('#al-local').hidden = !(s.localNetNeeded && !s.localNet);
    }, function () { /* ignore */ });
  }

  function setupAlerts() {
    var p = plugin();
    $('#alerts-section').hidden = !p;
    if (!p) return;
    $('#al-on').checked = !!cfg.alertsOn;
    $('#al-cams').value = cfg.alertCams;
    $('#al-words').value = cfg.alertWords;
    $('#al-lock').checked = !!cfg.overlock;
    renderDirectEditor();
    refreshAlertStatus();
  }

  function saveAlertFields() {
    cfg.alertsOn = $('#al-on').checked;
    cfg.alertCams = $('#al-cams').value.trim();
    cfg.alertWords = $('#al-words').value.trim();
    cfg.overlock = $('#al-lock').checked;
    save('alertsOn', cfg.alertsOn);
    save('alertCams', cfg.alertCams);
    save('alertWords', cfg.alertWords);
    save('overlock', cfg.overlock);
    pushAlertConfig();
  }

  ['#al-on', '#al-lock'].forEach(function (s) { $(s).addEventListener('change', saveAlertFields); });
  ['#al-cams', '#al-words'].forEach(function (s) { $(s).addEventListener('input', saveAlertFields); });
  [['#al-listener', 'listener'], ['#al-overlay', 'overlay'], ['#al-battery', 'battery']].forEach(function (pair) {
    $(pair[0]).addEventListener('click', function () {
      var p = plugin();
      if (p) p.open({ what: pair[1] }).catch(function (e) { toast(e.message || 'Could not open settings'); });
    });
  });
  $('#al-local').addEventListener('click', function () {
    var p = plugin();
    if (!p || !p.askLocalNet) return;
    p.askLocalNet().then(function () {
      toast('If no prompt appears: Android settings, Apps, Deskbuddy, Permissions, Nearby devices, Allow');
      setTimeout(refreshAlertStatus, 1500);
    }, function () { /* ignore */ });
  });

  $('#net-test').addEventListener('click', function () {
    var p = plugin();
    var out = $('#net-result');
    if (!p || !p.checkHosts) { toast('Needs the newest app'); return; }
    var targets = [];
    var host = (cfg.host || '').trim().replace(/^https?:\/\//i, '').replace(/[\/].*$/, '');
    var hostName = host.replace(/:\d+$/, '');
    var hostPort = /:(\d+)$/.test(host) ? parseInt(RegExp.$1, 10) : 8765;
    if (hostName) {
      targets.push({ label: 'PC helper', host: hostName, port: hostPort });
      targets.push({ label: 'PC camera streams', host: hostName, port: 1984 });
    }
    usableCams().forEach(function (c) {
      targets.push({ label: (c.name || c.ip) + ' camera', host: c.ip, port: 554 });
    });
    out.hidden = false;
    if (!targets.length) { out.textContent = 'Nothing to test yet. Add the PC address or a camera IP first.'; return; }
    out.textContent = 'Testing...';
    p.checkHosts({ targets: targets }).then(function (r) {
      var lines = r.results.map(function (x) {
        return (x.ok ? 'OK    ' : 'FAIL  ') + x.label + ' (' + x.host + ':' + x.port + ') ' +
          (x.ok ? x.ms + ' ms' : (x.error || 'no answer'));
      });
      lines.push('');
      if (r.localNetNeeded && !r.localNet) {
        lines.push('Local network access is BLOCKED for this app. Tap "0. Allow local network access" above.');
        lines.push('');
      }
      lines.push('VPN: ' + (r.vpn ? 'ON' : 'off') + '. Wi-Fi: ' + (r.wifi ? 'connected' : 'not found') +
        (r.viaWifi ? '. Using Wi-Fi directly.' : '.'));
      out.textContent = lines.join('\n');
    }, function (e) { out.textContent = 'Test failed: ' + (e && e.message ? e.message : 'unknown error'); });
  });

  (function showBuild() {
    var el = $('#build-info');
    var b = el.getAttribute('data-build');
    el.textContent = 'Build ' + (b && b.indexOf('__') !== 0 ? b : 'dev');
  })();

  $('#al-test').addEventListener('click', function () {
    var first = (cfg.alertCams || '').split(',')[0].trim();
    var p = plugin();
    if (p && p.testAlert) {
      // Same path as a real alert: checks the PC, then opens Deskbuddy or the Tapo app
      pushAlertConfig();
      p.testAlert({ camera: first }).then(function () { toast('Test alert sent'); },
        function () { handleAlert({ id: 'test-' + Date.now(), camera: first }); });
    } else {
      handleAlert({ id: 'test-' + Date.now(), camera: first });
    }
  });

  (function startAlerts() {
    var p = plugin();
    if (!p) return;
    try {
      p.addListener('alert', handleAlert);
    } catch (e) { /* polling below still works */ }
    pushAlertConfig();
    renderDirectButtons();
    pollPending();
    setInterval(pollPending, 1500);
  })();


  // ---------- direct camera view (Android app): camera list and buttons
  function usableCams() {
    return cfg.directCams.filter(function (c) { return c.ip; });
  }

  function cleanIp(v) {
    return v.trim().replace(/^rtsp:\/\//i, '').replace(/\/.*$/, '').replace(/:\d+$/, '');
  }

  var directTimer = null;
  function saveDirect() {
    save('directCams', cfg.directCams);
    renderDirectButtons();
    clearTimeout(directTimer);
    directTimer = setTimeout(pushAlertConfig, 300);
  }

  function renderDirectButtons() {
    var p = plugin();
    var cams = usableCams();
    var box = $('#direct-btns');
    box.innerHTML = '';
    $('#direct').hidden = !(p && cams.length);
    if (!p) return;
    cams.forEach(function (c) {
      var b = document.createElement('button');
      b.className = 'btn';
      b.textContent = c.name || c.ip;
      b.addEventListener('click', function () {
        p.openCamera({ name: c.name || c.ip }).catch(function (e) { toast(e.message || 'Could not open the camera'); });
      });
      box.appendChild(b);
    });
  }

  function renderDirectEditor() {
    var box = $('#dc-list');
    box.innerHTML = '';
    cfg.directCams.forEach(function (c, idx) {
      var row = document.createElement('div');
      row.className = 'dc-row';
      [['name', 'Name', 'text'], ['ip', 'Camera IP address', 'text'],
       ['username', 'Camera account username', 'text'], ['password', 'Camera account password', 'password']].forEach(function (f) {
        var lab = document.createElement('label');
        lab.appendChild(document.createTextNode(f[1]));
        var inp = document.createElement('input');
        inp.type = f[2];
        inp.value = c[f[0]] || '';
        inp.setAttribute('autocomplete', 'off');
        inp.setAttribute('autocapitalize', 'off');
        inp.setAttribute('spellcheck', 'false');
        if (f[0] === 'ip') inp.setAttribute('inputmode', 'decimal');
        inp.addEventListener('input', function () {
          var v = inp.value;
          c[f[0]] = f[0] === 'password' ? v : (f[0] === 'ip' ? cleanIp(v) : v.trim());
          saveDirect();
        });
        lab.appendChild(inp);
        row.appendChild(lab);
      });
      var rm = document.createElement('button');
      rm.className = 'btn';
      rm.textContent = 'Remove ' + (c.name || 'this camera');
      rm.addEventListener('click', function () {
        cfg.directCams.splice(idx, 1);
        if (!cfg.directCams.length) cfg.directCams = cleanCams(null).slice(0, 1);
        saveDirect();
        renderDirectEditor();
      });
      row.appendChild(rm);
      box.appendChild(row);
    });
  }

  $('#dc-add').addEventListener('click', function () {
    var first = cfg.directCams[0] || {};
    cfg.directCams.push({ name: 'Camera ' + (cfg.directCams.length + 1), ip: '', username: first.username || '', password: first.password || '' });
    saveDirect();
    renderDirectEditor();
  });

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
  $('#banner-close').addEventListener('click', function () { bannerDismissed = true; $('#banner').hidden = true; });
  $('#set-save').addEventListener('click', function () {
    cfg.host = normaliseHost($('#set-host').value);
    cfg.token = $('#set-token').value.trim();
    cfg.awake = $('#set-awake').checked;
    save('host', cfg.host);
    save('token', cfg.token);
    save('awake', cfg.awake);
    updateWake();
    pushAlertConfig();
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

  function markScreen(mode) {
    document.querySelectorAll('[data-mode]').forEach(function (b) {
      b.classList.toggle('on', !!mode && b.dataset.mode === mode);
    });
  }
  function refreshScreen() {
    return api('/api/screen', null, 20000).then(function (r) { markScreen(r && r.mode); },
      function () { /* an older helper cannot say, leave it as it is */ });
  }
  document.querySelectorAll('[data-mode]').forEach(function (b) {
    b.addEventListener('click', function () {
      api('/api/screen', { mode: b.dataset.mode }).then(function () {
        toast(b.textContent);
        markScreen(b.dataset.mode);
        setTimeout(refreshScreen, 3000);
      }).catch(function (e) { toast(e.message); });
    });
  });
  $('#set-restore').addEventListener('click', function () {
    if (!cfg.host || !cfg.token) { toast('Enter the address and token first, then Save'); return; }
    syncSettings(true);
  });

  document.addEventListener('visibilitychange', function () {
    var visible = document.visibilityState === 'visible';
    pauseCameras(!visible);
    updateWake();
    if (visible && cfg.host && cfg.token) { refreshAudio(); refreshScreen(); }
    if (visible) pollPending();
  });

  setInterval(function () {
    if (document.visibilityState === 'visible' && !dragging && cfg.host && cfg.token) refreshAudio();
  }, 8000);

  applyLook();
  updateWake();
  connect();
})();
