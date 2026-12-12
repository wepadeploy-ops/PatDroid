// Added after pat-theme.js and pat-mail.js when Pat's web UI is opened from
// another device over Wi-Fi (Remote access, patmobile/remote.go). Inside the
// app the toolbar menu offers these actions; a browser has no app around the
// page, so this adds a menu button with the same items.
(function () {
  if (window.__patRemote) return;
  if (window.top !== window) return;
  if (location.pathname.indexOf('/api/') === 0) return;
  if (window.PatAndroidTheme) return; // inside the app: it has its own menu
  window.__patRemote = true;

  var MENU = 'M4 6h16 M4 12h16 M4 18h16';
  var CSS =
    '#pr-menu-btn{float:right;width:40px;height:40px;margin:8px 6px 8px 0;border-radius:50%;' +
    'border:1px solid var(--border);background:var(--surface-2);color:var(--fg);display:flex;' +
    'align-items:center;justify-content:center;padding:0;cursor:pointer}' +
    '#pr-menu-btn:active{transform:scale(.94)}#pr-menu-btn svg{width:20px;height:20px}' +
    '#pr-menu-btn.pr-float{position:fixed;top:10px;right:12px;z-index:2001;margin:0;float:none;box-shadow:var(--shadow)}' +
    '#pr-scrim{position:fixed;inset:0;z-index:2050;background:transparent;display:none}' +
    '#pr-scrim.open{display:block}' +
    '#pr-menu{position:fixed;top:56px;right:10px;z-index:2051;min-width:240px;max-width:calc(100vw - 20px);' +
    'max-height:calc(100vh - 70px);overflow:auto;padding:6px 0;border-radius:14px;background:var(--surface);' +
    'color:var(--fg);border:1px solid var(--border);box-shadow:0 10px 30px rgba(0,0,0,.25);display:none;' +
    'font:15px/1.3 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}' +
    '#pr-menu.open{display:block}' +
    '#pr-menu button{display:block;width:100%;text-align:left;padding:12px 18px;border:0;background:none;' +
    'color:inherit;font:inherit;cursor:pointer}' +
    '#pr-menu button:hover,#pr-menu button:focus-visible{background:var(--hover);outline:none}' +
    '#pr-menu hr{margin:6px 0;border:0;border-top:1px solid var(--border)}' +
    '#pr-menu .pr-note{padding:8px 18px 10px;color:var(--muted);font-size:13px}' +
    '#pr-toast{position:fixed;left:50%;bottom:96px;transform:translateX(-50%);z-index:2100;max-width:90vw;' +
    'padding:10px 16px;border-radius:10px;background:var(--console-bg);color:var(--console-fg);' +
    'box-shadow:var(--shadow);font:14px/1.3 system-ui,sans-serif;display:none}';

  function patMenu(target) { return document.querySelector('.navbar a[data-target="' + target + '"]'); }
  function onMailbox() { return !!document.getElementById('folder'); }

  function toast(msg) {
    var t = document.getElementById('pr-toast');
    if (!t) { t = document.createElement('div'); t.id = 'pr-toast'; document.body.appendChild(t); }
    t.textContent = msg;
    t.style.display = 'block';
    clearTimeout(t._h);
    t._h = setTimeout(function () { t.style.display = 'none'; }, 3000);
  }

  // A Pat dialog lives on the mailbox page; elsewhere go there first.
  function patDialog(target) {
    var m = patMenu(target);
    if (m && onMailbox()) { m.click(); return; }
    location.href = '/#pr-open=' + encodeURIComponent(target);
  }

  var ITEMS = [
    { label: 'Mailbox', show: function () { return !onMailbox(); }, run: function () { location.href = '/'; } },
    { label: 'Connect…', run: function () { patDialog('#connectModal'); } },
    { label: 'Position report…', run: function () { patDialog('#posModal'); } },
    null,
    { label: 'Advanced Pat settings', run: function () { location.href = '/ui/config'; } },
    { label: 'Theme: light / dark', run: function () { var b = document.getElementById('pat-theme-toggle'); if (b) b.click(); } },
    { label: 'Reload', run: function () { location.reload(); } },
    { label: 'Abort connection', run: abort },
    { label: 'About Pat', run: function () { patDialog('#aboutModal'); } },
    null,
    { label: 'Sign out', run: function () { location.href = '/pat-remote/logout'; } },
  ];

  function abort() {
    var x = new XMLHttpRequest();
    x.open('POST', '/api/disconnect?dirty=false');
    x.onload = function () { toast(x.status < 300 ? 'Connection aborted.' : 'No connection to abort.'); };
    x.onerror = function () { toast('Could not reach Pat.'); };
    x.send();
  }

  function build() {
    if (document.getElementById('pr-menu-btn')) return;
    var style = document.createElement('style');
    style.textContent = CSS;
    document.head.appendChild(style);

    var btn = document.createElement('button');
    btn.type = 'button';
    btn.id = 'pr-menu-btn';
    btn.setAttribute('aria-label', 'Menu');
    btn.setAttribute('aria-haspopup', 'menu');
    btn.title = 'Menu';
    btn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="' + MENU + '"/></svg>';

    var scrim = document.createElement('div');
    scrim.id = 'pr-scrim';
    var menu = document.createElement('div');
    menu.id = 'pr-menu';
    menu.setAttribute('role', 'menu');

    function close() { menu.classList.remove('open'); scrim.classList.remove('open'); btn.setAttribute('aria-expanded', 'false'); }
    function open() {
      menu.innerHTML = '';
      ITEMS.forEach(function (it) {
        if (!it) { menu.appendChild(document.createElement('hr')); return; }
        if (it.show && !it.show()) return;
        var b = document.createElement('button');
        b.type = 'button';
        b.setAttribute('role', 'menuitem');
        b.textContent = it.label;
        b.addEventListener('click', function () { close(); it.run(); });
        menu.appendChild(b);
      });
      var note = document.createElement('div');
      note.className = 'pr-note';
      note.textContent = 'Remote access to Pat on ' + location.host;
      menu.appendChild(note);
      menu.classList.add('open'); scrim.classList.add('open');
      btn.setAttribute('aria-expanded', 'true');
      var first = menu.querySelector('button'); if (first) first.focus();
    }
    btn.addEventListener('click', function (e) {
      e.preventDefault();
      if (menu.classList.contains('open')) close(); else open();
    });
    scrim.addEventListener('click', close);
    document.addEventListener('keydown', function (e) { if (e.key === 'Escape') close(); });

    // Rightmost in the top bar, where Pat's own (hidden) menu button was.
    var header = document.querySelector('.navbar-header');
    var theme = document.getElementById('pat-theme-toggle');
    if (theme && theme.parentNode && getComputedStyle(theme).position !== 'fixed') {
      // Floats right: placed before the theme switch, so it sits to its right.
      theme.parentNode.insertBefore(btn, theme);
    } else if (header) {
      header.insertBefore(btn, header.firstChild);
    } else {
      btn.classList.add('pr-float');
      document.body.appendChild(btn);
    }
    document.body.appendChild(scrim);
    document.body.appendChild(menu);

    // Pat's menu is hidden only on the mailbox page (pat-mail.js); hide it
    // everywhere so this one is the only menu.
    var s2 = document.createElement('style');
    s2.textContent = '.navbar-toggle,.navbar-collapse{display:none!important}';
    document.head.appendChild(s2);

    var m = /#pr-open=([^&]+)/.exec(location.hash);
    if (m) {
      history.replaceState(null, '', location.pathname + location.search);
      setTimeout(function () { var l = patMenu(decodeURIComponent(m[1])); if (l) l.click(); }, 300);
    }
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', build);
  else build();
})();
