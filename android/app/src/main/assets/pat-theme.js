// Injected by the Android app into Pat's web UI at document start.
// Applies pat-theme.css and adds a light/dark switch to the navbar.
// __CSS__ is replaced with the stylesheet (a JS string) by PatTheme.kt.
(function () {
  if (window.__patTheme) return;               // already injected
  if (window.top !== window) return;           // forms in frames keep their own look
  if (location.pathname.indexOf('/api/') === 0) return; // Winlink forms, attachments

  var CSS = __CSS__;
  var bridge = window.PatAndroidTheme;          // see MainActivity.ThemeBridge
  var root = document.documentElement;

  var SUN = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="12" r="4.5"/><path d="M12 2v2.5M12 19.5V22M4.2 4.2l1.8 1.8M18 18l1.8 1.8M2 12h2.5M19.5 12H22M4.2 19.8L6 18M18 6l1.8-1.8"/></svg>';
  var MOON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linejoin="round"><path d="M20.5 14.5A8.5 8.5 0 0 1 9.5 3.5a8.5 8.5 0 1 0 11 11z"/></svg>';

  function current() {
    return root.getAttribute('data-pat-theme') === 'dark' ? 'dark' : 'light';
  }

  function updateButton() {
    var b = document.getElementById('pat-theme-toggle');
    if (!b) return;
    var dark = current() === 'dark';
    b.innerHTML = dark ? SUN : MOON;
    b.setAttribute('aria-label', dark ? 'Switch to light theme' : 'Switch to dark theme');
    b.title = b.getAttribute('aria-label');
  }

  // fromApp: the app already knows (it asked us to switch), so don't echo back.
  function set(theme, fromApp) {
    root.setAttribute('data-pat-theme', theme === 'dark' ? 'dark' : 'light');
    updateButton();
    if (!fromApp && bridge) {
      try { bridge.set(current()); } catch (e) { /* app side gone */ }
    }
    if (!fromApp && !bridge) {
      try { localStorage.setItem("pat-theme", current()); } catch (e) { /* private mode */ }
    }
  }

  function initial() {
    try { if (bridge) return bridge.current(); } catch (e) { /* fall through */ }
    try { var saved = localStorage.getItem("pat-theme"); if (saved) return saved; } catch (e) { /* private mode */ }
    return window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
  }

  // Style + theme before first paint, so there is no white flash.
  var style = document.createElement('style');
  style.id = 'pat-theme-css';
  style.textContent = CSS;
  (document.head || root).appendChild(style);
  set(initial(), true);

  function addButton() {
    if (document.getElementById('pat-theme-toggle')) return;
    var b = document.createElement('button');
    b.type = 'button';
    b.id = 'pat-theme-toggle';
    b.addEventListener('click', function (e) {
      e.preventDefault();
      set(current() === 'dark' ? 'light' : 'dark');
    });
    var header = document.querySelector('.navbar-header');
    var bar = document.querySelector('.navbar > .container');
    if (header) {
      // Floats right, just left of the menu (hamburger) button.
      var toggle = header.querySelector('.navbar-toggle');
      header.insertBefore(b, toggle ? toggle.nextSibling : header.firstChild);
    } else if (bar) {
      bar.insertBefore(b, bar.firstChild);
    } else {
      b.style.cssText = 'position:fixed;right:14px;bottom:14px;z-index:2000;float:none;margin:0;box-shadow:var(--shadow)';
      document.body.appendChild(b);
    }
    updateButton();
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', addButton);
  } else {
    addButton();
  }

  // Called by the app when the theme is changed from its menu.
  window.__patTheme = { set: function (t) { set(t, true); } };
})();
