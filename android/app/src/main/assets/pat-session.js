// Session map, injected with pat-theme.js and pat-mail.js (in the app and on
// the remote page). While Pat calls a station and exchanges mail, a sheet shows
// both stations on a map, a line for the data flow, and a short description.
// Everything comes from what Pat already sends its web page: the live
// websocket (Status, Progress and log lines), /api/config (our locator) and
// /api/rmslist (the gateway's grid square). Pat is not modified.
(function () {
  if (window.__patSession) return;
  if (window.top !== window) return;
  if (location.pathname.indexOf('/api/') === 0) return;
  window.__patSession = true;

  var TRANSPORT = {
    varafm: 'VARA FM', varahf: 'VARA HF', ardop: 'ARDOP', telnet: 'Internet (telnet)',
    'ax25': 'Packet', 'ax25+agwpe': 'Packet', 'ax25+linux': 'Packet', 'ax25+serial-tnc': 'Packet',
    pactor: 'PACTOR',
  };
  var COLOR = { call: 'var(--muted)', out: '#5b9dff', in: '#f5a524', done: '#22c55e', fail: 'var(--danger)', idle: 'var(--muted)' };
  var STEPS = ['Calling', 'Connected', 'Sending', 'Receiving', 'Done'];
  var DONE_CLOSE_MS = 10000;

  // ---- Session state, fed by Pat's websocket ------------------------------------------
  var s = null;          // the current or last session
  var seenWs = false;

  function newSession(target, scheme) {
    s = {
      target: target, scheme: scheme, phase: 'call', started: Date.now(), connectedAt: 0,
      msgs: {}, current: null, error: '', where: null, tx: null,
      offers: [], block: 0, announced: {}, samples: [], finishAt: 0,
    };
    locate(s);
    watchRadio();
    show(true);
  }

  // Who is on the air: our radio keyed (PTT) or not. In the app it asks the app; on the
  // remote page, /pat-remote/radio. During a session data goes both ways (ARQ turns),
  // so the line follows the radio rather than only the message transfers.
  var radioTimer = 0, tickTimer = 0, radioSource = null;
  function readTx(done) {
    var b = window.PatAndroidTheme;
    if (b && typeof b.transmitting === 'function') { try { done(!!b.transmitting()); } catch (e) { done(null); } return; }
    if (radioSource === false) { done(null); return; }
    var x = new XMLHttpRequest();
    x.open('GET', '/pat-remote/radio');
    x.onload = function () {
      if (x.status !== 200) { radioSource = false; done(null); return; }
      try { done(!!JSON.parse(x.responseText).tx); } catch (e) { radioSource = false; done(null); }
    };
    x.onerror = function () { done(null); };
    x.send();
  }
  function watchRadio() {
    clearInterval(radioTimer);
    radioTimer = setInterval(function () {
      if (!s) return;
      readTx(function (tx) { if (s && tx !== s.tx) { s.tx = tx; render(); } });
    }, 250);
    clearInterval(tickTimer);
    tickTimer = setInterval(tick, 1000);
  }

  // Pat replays its whole log file when the page connects: lines in that first
  // burst are history. Live lines start after a short quiet gap.
  var replaying = true, quietTimer = 0, lastConnect = null;
  function quiet() { clearTimeout(quietTimer); quietTimer = setTimeout(function () { replaying = false; }, 600); }

  function onLogLine(line) {
    var m = /Connecting to (\S+) \(([^)]+)\)\.\.\./.exec(line);
    if (replaying) { quiet(); if (m) lastConnect = { target: m[1], scheme: m[2] }; return; }
    if (m) { newSession(m[1], m[2]); return; }
    if (!s) return;
    if (onOffer(line)) return;
    if ((m = /Unable to establish connection to remote: (.*)/.exec(line))) finish('fail', m[1]);
    else if (/Connect cancelled/.test(line)) finish('fail', 'Cancelled');
    else if ((m = /Exchange failed: (.*)/.exec(line))) finish('fail', m[1]);
    else if (/Disconnected\./.test(line)) finish('done', '');
  }

  // ---- Time left -------------------------------------------------------------------------
  // The session log lists each block of messages before it is sent, with compressed sizes
  // ("FC EM <mid> <size> <compressed> 0", ours with a ">" in front), then the other end's
  // answer ("FS YNY"). Those are the bytes to move; how fast they go is measured, so it
  // works the same for every mode, with the turnarounds counted in.
  var WINDOW_MS = 90000;  // the speed is that of the last 90 s: HF modes change pace
  var BLOCK_MAX = 5;      // messages per block: after a full one, more may follow

  function getMsg(dir, mid, subject) {
    var key = dir + ':' + mid;
    return s.msgs[key] || (s.msgs[key] = { dir: dir, subject: subject || '', total: 0, done: 0, finished: false, started: false, wanted: false });
  }

  function onOffer(line) {
    var m;
    if ((m = /^(>?)F[A-D] \S+ (\S+) \d+ (\d+)/.exec(line))) {
      if (!s.offers.length || s.offers[0].dir !== (m[1] ? 'out' : 'in')) s.offers = [];
      var msg = getMsg(m[1] ? 'out' : 'in', m[2]);
      msg.total = parseInt(m[3], 10);
      s.offers.push(msg);
      delete s.announced[m[2]];
      return true;
    }
    if ((m = /^(>?)FS (\S+)/.exec(line))) {
      // The answer comes from the receiving end: ours (">") is about messages to us.
      if (s.offers.length && s.offers[0].dir === (m[1] ? 'in' : 'out')) {
        var answers = m[2].match(/[Aa!]\d+|[^\d]/g) || [];
        s.offers.forEach(function (o, i) {
          var a = answers[i] || '';
          o.wanted = /^[Yy+Aa!]/.test(a);
          if (/^[Aa!]\d/.test(a)) o.total = Math.max(0, o.total - parseInt(a.slice(1), 10)); // resumed part way
        });
        s.block = s.offers.length;
        s.offers = [];
        sample();
        s.finishAt = 0;
        tick();
      }
      return true;
    }
    // Messages waiting at the gateway, announced before they are offered.
    if ((m = /^;PM: \S+ (\S+) \d+/.exec(line))) { if (!s.msgs['in:' + m[1]]) s.announced[m[1]] = true; return true; }
    return false;
  }

  function moved() { return Object.keys(s.msgs).reduce(function (a, k) { return a + s.msgs[k].done; }, 0); }
  function bytesLeft() {
    return Object.keys(s.msgs).reduce(function (a, k) {
      var m = s.msgs[k];
      return a + (m.finished || !(m.wanted || m.started) ? 0 : Math.max(0, m.total - m.done));
    }, 0);
  }
  function sample() {
    var b = moved(), last = s.samples[s.samples.length - 1];
    if (!last || last.b !== b) s.samples.push({ t: Date.now(), b: b });
  }

  // Bytes per second on the air, and whether it was measured now or remembered.
  function speed() {
    var a = s.samples;
    if (!a.length) return null;
    var now = Date.now(), from = a[0], lastB = a[a.length - 1].b;
    if (now - a[a.length - 1].t > WINDOW_MS) return { stalled: now - a[a.length - 1].t };
    for (var i = 0; i < a.length && a[i].t <= now - WINDOW_MS; i++) from = a[i];
    var secs = (now - Math.max(from.t, now - WINDOW_MS)) / 1000;
    if (secs < 4 || lastB <= from.b) return null;
    return { rate: (lastB - from.b) / secs };
  }

  // The last speed with this station (or in this mode) gives an estimate until there is a measured one.
  var RATES = 'pat-session-rates';
  function rates() { try { return JSON.parse(localStorage.getItem(RATES)) || {}; } catch (e) { return {}; } }
  function remembered() { var r = rates(); return r[s.scheme + '|' + s.target] || r[s.scheme] || 0; }
  function remember() {
    var a = s.samples;
    if (a.length < 2) return;
    var b = a[a.length - 1].b - a[0].b, secs = (a[a.length - 1].t - a[0].t) / 1000;
    if (b < 300 || secs < 2) return;
    var r = rates(), keys = Object.keys(r);
    if (keys.length > 60) r = {};
    r[s.scheme] = r[s.scheme + '|' + s.target] = Math.round(b / secs * 10) / 10;
    try { localStorage.setItem(RATES, JSON.stringify(r)); } catch (e) { /* private mode */ }
  }

  // Once a second while connected: moves the finish time gently toward the new estimate.
  function tick() {
    if (!s || s.phase === 'call' || s.phase === 'done' || s.phase === 'fail') return;
    var left = bytesLeft(), v = left ? speed() : null, rate = v && v.rate || (!v && remembered()) || 0;
    if (left && rate) {
      var at = Date.now() + left / rate * 1000;
      s.finishAt = s.finishAt && s.measured === !!v ? s.finishAt + (at - s.finishAt) * 0.25 : at;
      s.measured = !!v;
    } else s.finishAt = 0;
    render();
  }

  function rough(ms) {
    var t = Math.max(0, ms / 1000);
    if (t < 10) return 'a few seconds';
    if (t < 60) return Math.ceil(t / 5) * 5 + ' s';
    if (t < 600) { var q = Math.round(t / 15) * 15; return Math.floor(q / 60) + ' min' + (q % 60 ? ' ' + (q % 60) + ' s' : ''); }
    var m = Math.round(t / 60);
    return m < 60 ? m + ' min' : Math.floor(m / 60) + ' h ' + (m % 60) + ' min';
  }

  // { text, short } for the panel and the folded bar, or null when there is nothing to say.
  function timeLeft() {
    if (!s.samples.length && !bytesLeft()) return null;
    var left = bytesLeft();
    if (!left) return { text: 'All offered messages moved, finishing up', short: '' };
    var v = speed();
    if (v && v.stalled) return { text: 'No data for ' + dur(v.stalled) + ', waiting for the link', short: 'waiting' };
    if (!s.finishAt) return { text: 'Working out the time left\u2026', short: '' };
    var ms = s.finishAt - Date.now(), r = rough(ms);
    var more = s.block >= BLOCK_MAX || Object.keys(s.announced).length > 0;
    var clock = new Date(s.finishAt).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
    return {
      text: (more ? 'At least ' : 'About ') + r + ' left' + (ms >= 60000 ? ' \u00b7 done around ' + clock : '') + ' \u00b7 ' +
        (v ? (v.rate >= 1024 ? (v.rate / 1024).toFixed(1) + ' kB/s' : Math.max(1, Math.round(v.rate)) + ' bytes/s') : 'going by your last session'),
      short: ms < 10000 ? '' : r,
    };
  }

  var lastStatus = {};
  function onStatus(st) {
    lastStatus = st;
    if (s && !st.dialing && !st.connected && s.phase !== 'done' && s.phase !== 'fail') {
      // Normally a log line ends the session; this is the fallback.
      setTimeout(function () {
        if (!lastStatus.dialing && !lastStatus.connected) finish(s.phase === 'call' ? 'fail' : 'done', s.phase === 'call' ? 'No connection.' : '');
      }, 2500);
    }
    if (!s) {
      if (!st.dialing && !st.connected) return;
      // A session already running when the page opened.
      var t = (st.remote_addr || '').split(':');
      if (lastConnect) newSession(lastConnect.target, lastConnect.scheme);
      else newSession(t.length > 1 ? t.slice(1).join(':') : '', t[0] || '');
    }
    if (st.connected && (s.phase === 'call')) { s.phase = 'conn'; s.connectedAt = Date.now(); render(); }
  }

  function onProgress(p) {
    if (!s) return;
    if (s.phase === 'call') { s.phase = 'conn'; s.connectedAt = Date.now(); }
    var dir = p.receiving ? 'in' : p.sending ? 'out' : null;
    if (!dir) return;
    var msg = getMsg(dir, p.mid || p.subject);
    if (!s.samples.length) sample(); // the clock starts here when the log did not say earlier
    msg.subject = p.subject || '(no subject)';
    msg.started = true;
    msg.total = p.bytes_total || msg.total;
    msg.done = Math.max(msg.done, p.bytes_transferred || 0);
    if (p.done) { msg.finished = true; msg.done = Math.max(msg.done, msg.total); }
    sample();
    s.phase = dir;
    s.current = msg;
    render();
  }

  function finish(how, why) {
    if (!s || s.phase === 'done' || s.phase === 'fail') return;
    clearInterval(radioTimer);
    clearInterval(tickTimer);
    remember();
    s.phase = how;
    s.error = why;
    s.ended = Date.now();
    render();
    clearTimeout(closeTimer);
    if (how === 'done' && !pinned) closeTimer = setTimeout(function () { show(false); }, DONE_CLOSE_MS);
  }

  function onMessage(e) {
    var msg;
    try { msg = JSON.parse(e.data); } catch (err) { return; }
    if (msg.LogLine) onLogLine(msg.LogLine);
    else if (msg.Status) onStatus(msg.Status);
    else if (msg.Progress) onProgress(msg.Progress);
  }

  // Listen in on Pat's own websocket (this runs before Pat's page script).
  var NativeWS = window.WebSocket;
  if (NativeWS) {
    var Wrapped = function (url, protocols) {
      var ws = protocols === undefined ? new NativeWS(url) : new NativeWS(url, protocols);
      if (/\/ws(\?|$)/.test(String(url))) { seenWs = true; replaying = true; quiet(); ws.addEventListener('message', onMessage); }
      return ws;
    };
    Wrapped.prototype = NativeWS.prototype;
    ['CONNECTING', 'OPEN', 'CLOSING', 'CLOSED'].forEach(function (k) { Wrapped[k] = NativeWS[k]; });
    window.WebSocket = Wrapped;
  }

  // ---- Where the stations are ----------------------------------------------------------
  function gridToLatLon(g) {
    g = (g || '').trim();
    if (!/^[A-Ra-r]{2}[0-9]{2}([A-Xa-x]{2})?/.test(g)) return null;
    g = g.toUpperCase();
    var lon = (g.charCodeAt(0) - 65) * 20 - 180 + (g.charCodeAt(2) - 48) * 2;
    var lat = (g.charCodeAt(1) - 65) * 10 - 90 + (g.charCodeAt(3) - 48);
    if (g.length >= 6) {
      lon += (g.charCodeAt(4) - 65) * (5 / 60) + 2.5 / 60;
      lat += (g.charCodeAt(5) - 65) * (2.5 / 60) + 1.25 / 60;
    } else { lon += 1; lat += 0.5; }
    return { lat: lat, lon: lon };
  }

  function getJSON(url, ok) {
    var x = new XMLHttpRequest();
    x.open('GET', url);
    x.onload = function () { if (x.status === 200) { try { ok(JSON.parse(x.responseText)); } catch (e) { /* ignore */ } } };
    x.send();
  }

  var myGrid = null;
  function locate(sess) {
    var base = sess.target.split('-')[0];
    getJSON('/api/config', function (c) {
      myGrid = c.locator || null;
      if (sess.scheme === 'telnet' || !base) { render(); return; }
      getJSON('/api/rmslist?prefix=' + encodeURIComponent(base), function (list) {
        if (!Array.isArray(list)) return;
        var t = sess.target.toUpperCase(), hit = null;
        list.forEach(function (r) { if (!hit && r.callsign && r.callsign.toUpperCase() === t) hit = r; });
        list.forEach(function (r) { if (!hit && r.callsign && r.callsign.toUpperCase().split('-')[0] === base.toUpperCase()) hit = r; });
        if (hit) sess.where = { grid: hit.gridsquare, km: hit.distance, az: hit.azimuth };
        if (s === sess) { mapKey = ''; render(); }
      });
    });
  }

  function compass(az) {
    var n = ['N', 'NNE', 'NE', 'ENE', 'E', 'ESE', 'SE', 'SSE', 'S', 'SSW', 'SW', 'WSW', 'W', 'WNW', 'NW', 'NNW'];
    return n[Math.round(((az % 360) + 360) % 360 / 22.5) % 16];
  }
  function km(d) { return d < 10 ? d.toFixed(1) : String(Math.round(d)); }
  function kB(b) { return (b / 1024).toFixed(1) + ' kB'; }
  function dur(ms) {
    var t = Math.max(1, Math.round(ms / 1000)), m = Math.floor(t / 60);
    return m ? m + ' min ' + (t % 60) + ' s' : t + ' s';
  }

  // ---- The sheet ---------------------------------------------------------------------------
  var CSS =
    '#ps-scrim{position:fixed;inset:0;z-index:2040;background:rgba(0,0,0,.45);display:none}' +
    '#ps-sheet{position:fixed;left:0;right:0;bottom:0;z-index:2041;max-width:560px;margin:0 auto;box-sizing:border-box;' +
    'background:var(--surface);color:var(--fg);border-radius:22px 22px 0 0;border:1px solid var(--border);border-bottom:0;' +
    'padding:10px 16px 18px;display:none;flex-direction:column;gap:12px;box-shadow:0 -10px 30px rgba(0,0,0,.35);' +
    'font:15px/1.35 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}' +
    '#ps-sheet.open{display:flex}#ps-scrim.open{display:block}' +
    '#ps-sheet .ps-handle{width:36px;height:4px;border-radius:2px;background:var(--border);align-self:center;border:0;padding:0;cursor:pointer}' +
    '#ps-sheet .ps-head{display:flex;align-items:center;gap:12px}' +
    '#ps-sheet .ps-title{font-size:18px;font-weight:700;margin:0}' +
    '#ps-sheet .ps-sub{font-size:13px;color:var(--muted)}' +
    '#ps-sheet .ps-abort{height:40px;padding:0 16px;border-radius:999px;border:1px solid var(--danger);background:transparent;color:var(--danger);font:inherit;font-weight:500;cursor:pointer}' +
    '#ps-sheet .ps-close{width:44px;height:44px;border-radius:50%;border:1px solid var(--border);background:var(--surface-2);color:var(--fg);cursor:pointer;display:flex;align-items:center;justify-content:center;padding:0}' +
    '#ps-map{position:relative;height:200px;border-radius:14px;overflow:hidden;background-color:var(--surface-2);' +
    'background-image:linear-gradient(var(--border) 1px,transparent 1px),linear-gradient(90deg,var(--border) 1px,transparent 1px);background-size:32px 32px}' +
    '#ps-map img{position:absolute;width:256px;height:256px;user-select:none;pointer-events:none}' +
    'html[data-pat-theme="dark"] #ps-map img{filter:invert(1) hue-rotate(180deg) brightness(.85) contrast(.9)}' +
    '#ps-map svg{position:absolute;inset:0;width:100%;height:100%}' +
    '#ps-map .ps-attr{position:absolute;right:6px;bottom:4px;font-size:10px;color:var(--muted);background:var(--surface);padding:1px 5px;border-radius:6px;opacity:.9}' +
    '#ps-map .ps-attr a{color:inherit}' +
    '#ps-text{display:flex;flex-direction:column;gap:4px}#ps-head{font-size:17px;font-weight:500}#ps-desc{font-size:14px;color:var(--muted);overflow-wrap:anywhere}' +
    '#ps-eta{font-size:14px;font-weight:500}#ps-eta:empty{display:none}#ps-bar{height:6px;border-radius:3px;background:var(--border);overflow:hidden}#ps-bar>div{height:6px;border-radius:3px;transition:width .3s}' +
    '#ps-steps{list-style:none;margin:0;padding:0;display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:4px}' +
    '#ps-steps li{display:flex;flex-direction:column;align-items:center;gap:6px;font-size:11px;color:var(--muted)}' +
    '#ps-steps li span{width:12px;height:12px;border-radius:50%;box-sizing:border-box;border:3px solid var(--border)}' +
    '#ps-steps li.done span{background:var(--accent);border-color:var(--accent)}#ps-steps li.now{color:var(--fg);font-weight:600}' +
    '#ps-sheet .ps-btns{display:flex;gap:10px}#ps-sheet .ps-btns button{flex:1;height:44px;border-radius:999px;border:1px solid var(--border);' +
    'background:transparent;color:var(--fg);font:inherit;font-weight:500;cursor:pointer}' +
    '#ps-mini{position:fixed;left:12px;right:12px;bottom:calc(var(--pm-footer-h,48px) + 12px);z-index:2039;max-width:536px;margin:0 auto;' +
    'display:none;align-items:center;gap:10px;padding:10px 14px;border-radius:16px;border:1px solid var(--border);background:var(--surface);' +
    'color:var(--fg);box-shadow:var(--shadow);font:14px/1.3 system-ui,sans-serif;cursor:pointer;text-align:left}' +
    '#ps-mini.open{display:flex}#ps-mini i{width:10px;height:10px;border-radius:50%;flex:none}#ps-mini b{font-weight:500;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}' +
    '.ps-flow-out{stroke-dasharray:6 10;animation:ps-dash .7s linear infinite}' +
    '.ps-pulse{animation:ps-pulse 1.4s ease-out infinite;transform-box:fill-box;transform-origin:center}' +
    '@keyframes ps-dash{to{stroke-dashoffset:-16}}' +
    '@keyframes ps-pulse{from{opacity:.9;transform:scale(.6)}to{opacity:0;transform:scale(1.7)}}' +
    '@media (prefers-reduced-motion:reduce){.ps-flow-out,.ps-pulse{animation:none}}';

  var ui = null, pinned = false, closeTimer = 0, expanded = true, mapKey = '';
  var mapOn = localStorage.getItem('pat-session-map') !== 'off';

  function h(tag, attrs, html) {
    var e = document.createElement(tag);
    for (var k in attrs || {}) e.setAttribute(k, attrs[k]);
    if (html) e.innerHTML = html;
    return e;
  }

  function build() {
    if (ui || !document.body) return;
    var st = h('style'); st.textContent = CSS; document.head.appendChild(st);
    var scrim = h('div', { id: 'ps-scrim' });
    var sheet = h('section', { id: 'ps-sheet', 'aria-label': 'Session', 'aria-live': 'polite' });
    sheet.innerHTML =
      '<button type="button" class="ps-handle" aria-label="Fold the session panel"></button>' +
      '<div class="ps-head"><div style="flex:1;min-width:0"><h2 class="ps-title" id="ps-title"></h2><div class="ps-sub" id="ps-sub"></div></div>' +
      '<button type="button" class="ps-abort" id="ps-abort">Abort</button>' +
      '<button type="button" class="ps-close" id="ps-close" aria-label="Close"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg></button></div>' +
      '<div id="ps-map" role="img"></div>' +
      '<div id="ps-text"><span id="ps-head"></span><span id="ps-desc"></span><span id="ps-eta" aria-live="off"></span></div>' +
      '<div id="ps-bar" aria-hidden="true"><div></div></div>' +
      '<ol id="ps-steps" aria-label="Session steps">' + STEPS.map(function (n) { return '<li><span></span>' + n + '</li>'; }).join('') + '</ol>' +
      '<div class="ps-btns"><button type="button" id="ps-log">Show log</button><button type="button" id="ps-maptoggle"></button></div>';
    var mini = h('button', { type: 'button', id: 'ps-mini', 'aria-label': 'Open the session panel' }, '<i></i><b></b><span></span>');
    document.body.appendChild(scrim); document.body.appendChild(sheet); document.body.appendChild(mini);
    ui = {
      scrim: scrim, sheet: sheet, mini: mini, map: sheet.querySelector('#ps-map'),
      title: sheet.querySelector('#ps-title'), sub: sheet.querySelector('#ps-sub'),
      head: sheet.querySelector('#ps-head'), desc: sheet.querySelector('#ps-desc'), eta: sheet.querySelector('#ps-eta'),
      bar: sheet.querySelector('#ps-bar'), steps: sheet.querySelectorAll('#ps-steps li'),
      abort: sheet.querySelector('#ps-abort'), close: sheet.querySelector('#ps-close'),
      mapBtn: sheet.querySelector('#ps-maptoggle'),
    };
    function fold() { expanded = false; render(); }
    scrim.addEventListener('click', fold);
    sheet.querySelector('.ps-handle').addEventListener('click', fold);
    mini.addEventListener('click', function () { expanded = true; pinned = true; clearTimeout(closeTimer); render(); });
    sheet.addEventListener('pointerdown', function () { pinned = true; clearTimeout(closeTimer); });
    ui.close.addEventListener('click', function () { show(false); });
    ui.abort.addEventListener('click', function () {
      var x = new XMLHttpRequest(); x.open('POST', '/api/disconnect?dirty=false'); x.send();
      ui.abort.disabled = true;
    });
    sheet.querySelector('#ps-log').addEventListener('click', function () {
      expanded = false; render();
      var footer = document.querySelector('.footer'), bar = document.getElementById('pm-log-bar');
      if (bar && footer && !footer.classList.contains('pm-open')) bar.click();
    });
    ui.mapBtn.addEventListener('click', function () {
      mapOn = !mapOn;
      try { localStorage.setItem('pat-session-map', mapOn ? 'on' : 'off'); } catch (e) { /* private mode */ }
      mapKey = ''; render();
    });
    document.addEventListener('keydown', function (e) { if (e.key === 'Escape' && expanded && visible) fold(); });
    window.addEventListener('resize', function () { mapKey = ''; render(); });
  }

  var visible = false;
  function show(on) {
    visible = on;
    if (on) { pinned = false; expanded = true; mapKey = ''; clearTimeout(closeTimer); }
    if (!document.body) { document.addEventListener('DOMContentLoaded', render); return; }
    render();
  }

  function render() {
    if (!s) return;
    build();
    if (!ui) return;
    var ph = s.phase, open = visible && expanded;
    ui.sheet.classList.toggle('open', open);
    ui.scrim.classList.toggle('open', open);
    ui.mini.classList.toggle('open', visible && !expanded);

    var mode = TRANSPORT[s.scheme] || s.scheme || 'Winlink';
    var w = s.where, far = w && w.km ? km(w.km) + ' km to the ' + compass(w.az) + ' (' + Math.round(w.az) + '\u00b0)' : '';
    ui.title.textContent = s.target ? 'Session with ' + s.target : 'Winlink session';
    ui.sub.textContent = [mode, far].filter(Boolean).join(' \u00b7 ');

    var list = Object.keys(s.msgs).map(function (k) { return s.msgs[k]; });
    var queued = { out: 0, in: 0 };
    list.forEach(function (m) { if (m.wanted || m.started) queued[m.dir]++; });
    list = list.filter(function (m) { return m.started; });
    var outs = list.filter(function (m) { return m.dir === 'out'; }), ins = list.filter(function (m) { return m.dir === 'in'; });
    var head, desc, pct = -1, color = COLOR.idle;
    if (ph === 'call') { head = 'Calling ' + (s.target || 'the station') + '\u2026'; desc = 'Waiting for an answer.'; color = COLOR.call; }
    else if (ph === 'conn') { head = 'Connected'; desc = 'Comparing message lists with ' + (s.target || 'the station') +
        (s.tx === true ? ' \u00b7 your radio is sending' : s.tx === false ? ' \u00b7 listening' : '\u2026'); color = COLOR.out; }
    else if (ph === 'out' || ph === 'in') {
      var c = s.current, n = (ph === 'out' ? outs : ins).indexOf(c) + 1;
      head = (ph === 'out' ? 'Sending ' : 'Receiving ') + '\u201c' + c.subject + '\u201d';
      desc = (c.total ? kB(c.done) + ' of ' + kB(c.total) + ' \u00b7 ' : '') + 'message ' + n + (queued[ph] > 1 ? ' of ' + queued[ph] : '') + (ph === 'out' ? ' out' : ' in');
      pct = c.total ? Math.min(100, Math.round(c.done * 100 / c.total)) : 0;
      color = COLOR[ph];
    } else if (ph === 'done') {
      var bytes = list.reduce(function (a, m) { return a + (m.total || m.done); }, 0);
      head = 'Session finished';
      desc = outs.length + ' sent \u00b7 ' + ins.length + ' received' + (bytes ? ' \u00b7 ' + kB(bytes) : '') +
        ' in ' + dur((s.ended || Date.now()) - (s.connectedAt || s.started)) + '.';
      color = COLOR.done;
    } else {
      head = 'Session failed'; desc = s.error || 'The connection ended.'; color = COLOR.fail;
    }
    ui.head.textContent = head;
    ui.desc.textContent = desc;
    var eta = ph === 'conn' || ph === 'out' || ph === 'in' ? timeLeft() : null;
    ui.eta.textContent = eta ? eta.text : '';
    ui.bar.style.display = pct < 0 ? 'none' : '';
    ui.bar.firstChild.style.width = Math.max(0, pct) + '%';
    ui.bar.firstChild.style.background = color;
    var live = ph !== 'done' && ph !== 'fail';
    ui.abort.style.display = live ? '' : 'none';
    ui.close.style.display = live ? 'none' : '';
    if (live) ui.abort.disabled = false;

    var at = { call: 0, conn: 1, out: 2, in: 3, done: 5, fail: -1 }[ph];
    Array.prototype.forEach.call(ui.steps, function (li, i) {
      li.className = i < at ? 'done' : i === at ? 'now' : '';
      li.firstChild.style.borderColor = i === at ? color : '';
    });

    ui.mini.querySelector('i').style.background = color;
    ui.mini.querySelector('b').textContent = head;
    ui.mini.querySelector('span').textContent = [pct >= 0 ? pct + '%' : '', eta && eta.short].filter(Boolean).join(' \u00b7 ');

    ui.mapBtn.textContent = mapOn ? 'Hide map' : 'Show map';
    drawMap(color, ph);
  }

  // ---- The map: OpenStreetMap tiles that fit both stations, the flow line over them ----------
  function project(p, z) {
    var n = 256 * Math.pow(2, z), r = Math.PI / 180;
    var y = Math.log(Math.tan(Math.PI / 4 + p.lat * r / 2));
    return { x: (p.lon + 180) / 360 * n, y: (1 - y / Math.PI) / 2 * n };
  }

  function drawMap(color, ph) {
    var me = gridToLatLon(myGrid), them = s.where && gridToLatLon(s.where.grid);
    var box = ui.map, show = mapOn && me && them && s.scheme !== 'telnet';
    box.style.display = show ? '' : 'none';
    if (!show || !ui.sheet.classList.contains('open')) return;
    var W = box.clientWidth || 358, H = box.clientHeight || 200;
    var key = [W, H, s.where.grid, myGrid].join('|');
    if (key !== mapKey) {
      mapKey = key;
      box.innerHTML = '';
      var z = 16;
      for (; z > 2; z--) {
        var a = project(me, z), b = project(them, z);
        if (Math.abs(a.x - b.x) <= W - 90 && Math.abs(a.y - b.y) <= H - 80) break;
      }
      var pa = project(me, z), pb = project(them, z);
      var cx = (pa.x + pb.x) / 2, cy = (pa.y + pb.y) / 2, x0 = cx - W / 2, y0 = cy - H / 2;
      var n = Math.pow(2, z);
      for (var tx = Math.floor(x0 / 256); tx <= Math.floor((x0 + W) / 256); tx++) {
        for (var ty = Math.floor(y0 / 256); ty <= Math.floor((y0 + H) / 256); ty++) {
          if (ty < 0 || ty >= n) continue;
          var img = h('img', { alt: '', src: 'https://tile.openstreetmap.org/' + z + '/' + (((tx % n) + n) % n) + '/' + ty + '.png' });
          img.style.left = Math.round(tx * 256 - x0) + 'px';
          img.style.top = Math.round(ty * 256 - y0) + 'px';
          img.onerror = function () { this.remove(); }; // offline: the grid shows through
          box.appendChild(img);
        }
      }
      var A = { x: pa.x - x0, y: pa.y - y0 }, B = { x: pb.x - x0, y: pb.y - y0 };
      // A gentle arc, bowed upward, so the line reads as a radio path.
      var mx = (A.x + B.x) / 2, my = (A.y + B.y) / 2, dx = B.x - A.x, dy = B.y - A.y, len = Math.hypot(dx, dy) || 1;
      var bow = Math.min(40, len * 0.18), nx = -dy / len, ny = dx / len;
      if (ny > 0) { nx = -nx; ny = -ny; }
      var C = { x: mx + nx * bow, y: my + ny * bow };
      // Two lanes: sending bows up from you to the gateway, receiving bows down from the gateway to you.
      var D = { x: mx - nx * bow, y: my - ny * bow };
      var dOut = 'M' + A.x + ' ' + A.y + ' Q' + C.x + ' ' + C.y + ' ' + B.x + ' ' + B.y;
      var dIn = 'M' + B.x + ' ' + B.y + ' Q' + D.x + ' ' + D.y + ' ' + A.x + ' ' + A.y;
      var label = function (p, text, below) {
        var w = text.length * 7 + 16, y = below ? p.y + 14 : p.y - 36;
        y = Math.max(4, Math.min(H - 26, y));
        var x = Math.max(4, Math.min(W - w - 4, p.x - w / 2));
        return '<rect x="' + x + '" y="' + y + '" width="' + w + '" height="22" rx="11" fill="var(--surface)" opacity=".92"/>' +
          '<text x="' + (x + w / 2) + '" y="' + (y + 15) + '" fill="var(--fg)" font-size="12" text-anchor="middle">' + text + '</text>';
      };
      var esc = function (t) { return String(t).replace(/[&<>"]/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]; }); };
      box.insertAdjacentHTML('beforeend',
        '<svg viewBox="0 0 ' + W + ' ' + H + '" aria-hidden="true">' +
        // Arrowhead at the receiving end, set back from the station dot.
        '<defs><marker id="ps-arrow" viewBox="0 0 10 10" refX="19" refY="5" markerWidth="4" markerHeight="4" orient="auto"><path d="M0 0L10 5L0 10z"/></marker></defs>' +
        '<path id="ps-line" data-out="' + dOut + '" data-in="' + dIn + '" d="' + dOut + '" fill="none" stroke-width="3" stroke-linecap="round"/>' +
        '<circle id="ps-pulse" cx="' + B.x + '" cy="' + B.y + '" r="14" fill="none" stroke="#f5a524" stroke-width="2"/>' +
        '<circle cx="' + A.x + '" cy="' + A.y + '" r="7" fill="#5b9dff" stroke="var(--surface)" stroke-width="3"/>' +
        '<circle cx="' + B.x + '" cy="' + B.y + '" r="7" fill="var(--fg)" stroke="var(--surface)" stroke-width="3"/>' +
        label(A, 'You', A.y >= B.y) + label(B, esc(s.target || 'Gateway'), B.y > A.y) +
        '</svg><div class="ps-attr">&copy; <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener">OpenStreetMap</a></div>');
    }
    var line = box.querySelector('#ps-line'), pulse = box.querySelector('#ps-pulse');
    if (!line) return;
    // Connected: the line follows the radio (keyed: toward the gateway, else toward us).
    var dir = ph === 'in' ? 'in' : 'out';
    if ((ph === 'conn' || ph === 'out' || ph === 'in') && s.tx !== null) {
      dir = s.tx ? 'out' : 'in';
      color = COLOR[dir];
    }
    line.style.stroke = color; // a style, as var() does not work in SVG attributes
    // The path always runs from sender to receiver, so the dashes flow and the arrow points that way.
    line.setAttribute('d', line.getAttribute(dir === 'in' ? 'data-in' : 'data-out'));
    line.setAttribute('class', (ph === 'done' || ph === 'fail') ? '' : 'ps-flow-out');
    var arrow = ph === 'call' || ph === 'conn' || ph === 'out' || ph === 'in';
    if (arrow) { line.setAttribute('marker-end', 'url(#ps-arrow)'); box.querySelector('#ps-arrow path').style.fill = color; }
    else line.removeAttribute('marker-end');
    line.setAttribute('stroke-dasharray', ph === 'fail' ? '2 6' : '');
    pulse.setAttribute('class', ph === 'call' ? 'ps-pulse' : '');
    pulse.style.display = ph === 'call' ? '' : 'none';
    var tip = ph === 'done' || ph === 'fail' || ph === 'call' ? '' : dir === 'in' ? 'Data flows from ' + s.target + ' to you' : 'Data flows from you to ' + s.target;
    box.setAttribute('aria-label', 'Map of you and ' + (s.target || 'the gateway') + (tip ? '. ' + tip : ''));
  }
})();
