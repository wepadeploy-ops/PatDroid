// Injected by the Android app after pat-theme.js: gives Pat's mailbox page
// the layout of a phone email app (Gmail / Outlook). Pat is not modified:
// every new control clicks Pat's own link or button, so behaviour stays
// Pat's. Styles are in pat-mail.css.
(function () {
  if (window.__patMail) return;
  if (window.top !== window) return;
  if (location.pathname.indexOf('/api/') === 0) return;
  window.__patMail = true;

  var FOLDERS = [
    { id: 'in', name: 'Inbox', icon: 'M3 13l3-8h12l3 8v6a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1z M3 13h5l1 3h6l1-3h5' },
    { id: 'out', name: 'Outbox', icon: 'M12 15V4 M7.5 8.5L12 4l4.5 4.5 M4 14v5a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-5' },
    { id: 'sent', name: 'Sent', icon: 'M21 3L10 14 M21 3l-7 18-4-7-7-4z' },
    { id: 'archive', name: 'Archive', icon: 'M3 4h18v4H3z M5 8v11a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V8 M10 12h4' },
  ];
  var ICON = {
    compose: 'M4 20h4L19 9l-4-4L4 16z M14 6l4 4',
    connect: 'M12 11v10 M9 21h6 M8.5 6.5a5 5 0 0 0 0 7 M15.5 6.5a5 5 0 0 1 0 7 M5.6 3.6a9 9 0 0 0 0 12.8 M18.4 3.6a9 9 0 0 1 0 12.8',
    chevron: 'M6 15l6-6 6 6',
    clip: 'M20 11.5l-8 8a5 5 0 0 1-7-7l8.5-8.5a3.5 3.5 0 0 1 5 5L10 17.5a2 2 0 0 1-3-3L14.5 7',
    reply: 'M9 14L4 9l5-5 M4 9h10a6 6 0 0 1 6 6v4',
    replyAll: 'M7 14L2 9l5-5 M12 14L7 9l5-5 M7 9h7a6 6 0 0 1 6 6v4',
    forward: 'M15 14l5-5-5-5 M20 9H10a6 6 0 0 0-6 6v4',
    archive: 'M3 4h18v4H3z M5 8v11a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V8 M10 12h4',
    trash: 'M4 7h16 M10 11v6 M14 11v6 M6 7l1 13h10l1-13 M9 7V4h6v3',
  };

  function svg(d) {
    return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" ' +
      'stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="' + d + '"/></svg>';
  }
  function el(tag, attrs, html) {
    var e = document.createElement(tag);
    for (var k in attrs) e.setAttribute(k, attrs[k]);
    if (html != null) e.innerHTML = html;
    return e;
  }
  function text(tag, cls, s) {
    var e = document.createElement(tag);
    e.className = cls;
    e.textContent = s;
    return e;
  }

  // ---- Senders: initials and a steady colour per address ---------------------------
  function bare(addr) { return (addr || '').replace(/^[A-Za-z]+:/, '').trim(); }
  function initials(addr) {
    var a = bare(addr);
    if (!a) return '?';
    if (a.indexOf('@') < 0 && /\d/.test(a)) return a.replace(/-.*$/, '').slice(0, 2).toUpperCase(); // callsign
    return a.charAt(0).toUpperCase();
  }
  function colour(addr) {
    var s = bare(addr).toUpperCase(), h = 0;
    for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) >>> 0;
    return 'hsl(' + (h % 360) + ', 45%, 42%)';
  }

  // Today: 10:31. This year: Dec 10. Older: Dec 10, 2024.
  function shortDate(s) {
    var d = new Date(s);
    if (isNaN(d.getTime())) return s;
    var now = new Date();
    if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
    if (d.getFullYear() === now.getFullYear()) return d.toLocaleDateString([], { month: 'short', day: 'numeric' });
    return d.toLocaleDateString([], { year: 'numeric', month: 'short', day: 'numeric' });
  }

  var folder, table, chips = {}, inboxCount, current = 'in';

  function ready(fn) {
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', fn);
    else fn();
  }

  ready(function () {
    folder = document.getElementById('folder');
    if (!folder) return; // not the mailbox page (e.g. settings)
    table = folder.querySelector('table');
    document.documentElement.classList.add('pm');
    buildFolderChips();
    buildButtons();
    buildEmptyState();
    buildLogDrawer();
    buildReaderActions();
    watchList();
    fitTop();
    window.addEventListener('resize', fitTop);
    refreshCount();
    setInterval(refreshCount, 60000);
  });

  // ---- Folder chips ---------------------------------------------------------------
  function patFolderLink(id) { return document.querySelector('a[data-folder="' + id + '"]'); }

  function buildFolderChips() {
    var nav = document.querySelector('.navbar-fixed-top');
    if (!nav) return;
    var bar = el('nav', { id: 'pm-folders', 'aria-label': 'Folders' });
    FOLDERS.forEach(function (f) {
      var link = patFolderLink(f.id);
      if (link && link.parentNode) link.parentNode.style.display = 'none'; // shown as a chip instead
      var b = el('button', { type: 'button', class: 'pm-chip' }, svg(f.icon));
      b.appendChild(text('span', '', f.name));
      if (f.id === 'in') { inboxCount = text('span', 'pm-count', ''); b.appendChild(inboxCount); }
      b.addEventListener('click', function () {
        var l = patFolderLink(f.id);
        if (l) l.click();
        select(f.id);
      });
      chips[f.id] = b;
      bar.appendChild(b);
    });
    nav.appendChild(bar);
    select('in');
  }

  function select(id) {
    current = id;
    for (var k in chips) {
      chips[k].classList.toggle('pm-on', k === id);
      chips[k].setAttribute('aria-pressed', k === id ? 'true' : 'false');
    }
  }

  // Leaves room for the fixed top bar (its height changes with the status text).
  function fitTop() {
    var nav = document.querySelector('.navbar-fixed-top');
    var page = document.querySelector('body > .container');
    if (!nav || !page) return;
    var header = nav.querySelector('.navbar-header');
    var bar = document.getElementById('pm-folders');
    var h = window.innerWidth < 768 && header
      ? header.offsetHeight + (bar ? bar.offsetHeight : 0)
      : nav.offsetHeight;
    page.style.paddingTop = (h + 12) + 'px';
  }

  // ---- Compose and connect -------------------------------------------------------------
  function patMenu(target) { return document.querySelector('.navbar a[data-target="' + target + '"]'); }

  function buildButtons() {
    var compose = el('button', { type: 'button', id: 'pm-compose', 'aria-label': 'Compose a message' }, svg(ICON.compose));
    compose.appendChild(text('span', '', 'Compose'));
    compose.addEventListener('click', function () { var m = patMenu('#composer'); if (m) m.click(); });
    document.body.appendChild(compose);

    var header = document.querySelector('.navbar-header');
    if (!header) return;
    var connect = el('button', {
      type: 'button', id: 'pm-connect', class: 'pm-iconbtn',
      'aria-label': 'Connect to Winlink', title: 'Connect to Winlink',
    }, svg(ICON.connect));
    connect.addEventListener('click', function () { var m = patMenu('#connectModal'); if (m) m.click(); });
    var theme = document.getElementById('pat-theme-toggle');
    var toggle = header.querySelector('.navbar-toggle');
    // Floats right: after the theme switch, so it sits to its left.
    header.insertBefore(connect, theme ? theme.nextSibling : (toggle ? toggle.nextSibling : header.firstChild));
  }

  // ---- Message rows ---------------------------------------------------------------------
  function buildEmptyState() {
    var e = el('div', { id: 'pm-empty' }, svg(FOLDERS[0].icon));
    e.appendChild(text('div', '', ''));
    folder.appendChild(e);
  }

  function columns() {
    var cols = {};
    var ths = table.tHead ? table.tHead.rows[0].cells : [];
    for (var i = 0; i < ths.length; i++) cols[ths[i].textContent.trim()] = i;
    return cols;
  }

  function enhance(tr, cols) {
    if (tr.querySelector('.pm-cell')) return;
    var c = tr.cells;
    function cell(name) { var i = cols[name]; return i != null && c[i] ? c[i].textContent.trim() : ''; }
    var who = cols.From != null ? cell('From') : cell('To');
    var subject = cell('Subject') || '(no subject)';
    var date = cell('Date');
    var hasFile = c[0] && c[0].querySelector('.glyphicon-paperclip');
    var p2p = cols.P2P != null && c[cols.P2P] && c[cols.P2P].querySelector('.glyphicon-ok');

    var item = el('div', { class: 'pm-item' });
    var av = text('div', 'pm-avatar', initials(who));
    av.style.background = colour(who);
    av.setAttribute('aria-hidden', 'true');
    var main = el('div', { class: 'pm-main' });
    var top = el('div', { class: 'pm-top' });
    top.appendChild(text('span', 'pm-from', bare(who) || '(nobody)'));
    var d = text('span', 'pm-date', shortDate(date));
    d.title = date;
    top.appendChild(d);
    var sub = el('div', { class: 'pm-subj' });
    if (hasFile) sub.insertAdjacentHTML('beforeend', svg(ICON.clip));
    sub.appendChild(text('span', '', subject));
    if (p2p) sub.appendChild(text('span', 'pm-tag', 'P2P'));
    main.appendChild(top);
    main.appendChild(sub);
    item.appendChild(av);
    item.appendChild(main);

    var td = el('td', { class: 'pm-cell' });
    td.appendChild(item);
    tr.insertBefore(td, tr.firstChild);
  }

  var emptyTimer, countTimer;
  function render() {
    var body = table.tBodies[0];
    if (!body) return;
    var cols = columns();
    for (var i = 0; i < body.rows.length; i++) enhance(body.rows[i], cols);
    clearTimeout(emptyTimer);
    if (body.rows.length) {
      folder.classList.remove('pm-isempty');
    } else {
      // Rows arrive a moment after the folder is cleared: only then is it really empty.
      emptyTimer = setTimeout(function () {
        if (table.tBodies[0] && !table.tBodies[0].rows.length) {
          var f = FOLDERS.filter(function (x) { return x.id === current; })[0];
          folder.querySelector('#pm-empty div').textContent = 'Nothing in ' + (f ? f.name : 'this folder');
          folder.classList.add('pm-isempty');
        }
      }, 900);
    }
    clearTimeout(countTimer);
    countTimer = setTimeout(refreshCount, 400);
  }

  function watchList() {
    var pending = false;
    new MutationObserver(function () {
      if (pending) return;
      pending = true;
      requestAnimationFrame(function () { pending = false; render(); });
    }).observe(table, { childList: true, subtree: true });
    render();
  }

  function refreshCount() {
    if (!inboxCount || !window.fetch) return;
    fetch('/api/mailbox/in', { cache: 'no-store' })
      .then(function (r) { return r.json(); })
      .then(function (list) {
        var n = (list || []).filter(function (m) { return m.Unread; }).length;
        inboxCount.textContent = n ? String(n) : '';
      })
      .catch(function () { /* offline: keep the last count */ });
  }

  // ---- Log drawer ---------------------------------------------------------------------------
  function buildLogDrawer() {
    var footer = document.querySelector('.footer');
    var pre = document.getElementById('console');
    if (!footer || !pre) return;
    var bar = el('button', { type: 'button', id: 'pm-log-bar', 'aria-expanded': 'false' });
    var last = text('span', '', 'Terminal Output');
    last.id = 'pm-log-last';
    bar.appendChild(last);
    bar.insertAdjacentHTML('beforeend', svg(ICON.chevron).replace('<svg ', '<svg class="pm-chev" '));
    bar.addEventListener('click', function () {
      var open = footer.classList.toggle('pm-open');
      bar.setAttribute('aria-expanded', open ? 'true' : 'false');
      if (open) pre.scrollTop = pre.scrollHeight;
      footerHeight();
    });
    pre.parentNode.insertBefore(bar, pre);

    function footerHeight() {
      document.documentElement.style.setProperty('--pm-footer-h', footer.offsetHeight + 'px');
    }
    footerHeight();
    window.addEventListener('resize', footerHeight);
  }

  // ---- Reading a message: Reply / Forward / Archive / Delete as buttons -------------------------
  function buildReaderActions() {
    var view = document.getElementById('message_view');
    var headers = document.getElementById('headers');
    if (!view || !headers) return;
    var bar = el('div', { class: 'pm-actions' });
    var archive;
    [
      ['reply_btn', 'Reply', ICON.reply],
      ['reply_all_btn', 'Reply all', ICON.replyAll],
      ['forward_btn', 'Forward', ICON.forward],
      ['archive_btn', 'Archive', ICON.archive],
      ['delete_btn', 'Delete', ICON.trash],
    ].forEach(function (a) {
      var b = el('button', { type: 'button', class: 'pm-act' }, svg(a[2]));
      b.appendChild(text('span', '', a[1]));
      b.addEventListener('click', function (e) {
        e.preventDefault();
        var orig = document.getElementById(a[0]);
        if (orig) orig.click();
      });
      if (a[0] === 'archive_btn') archive = b;
      bar.appendChild(b);
    });
    headers.parentNode.insertBefore(bar, headers.nextSibling);

    // Pat's jQuery is not global, so watch for Bootstrap's "in" class instead of its events.
    var open = false;
    new MutationObserver(function () {
      var now = view.classList.contains('in');
      if (now === open) return;
      open = now;
      if (!now) return;
      // Pat hides Archive for messages that are already archived.
      var a = document.getElementById('archive_btn');
      archive.hidden = !a || (a.parentNode && a.parentNode.style.display === 'none') || a.style.display === 'none';
      // Shown as read straight away; Pat marks it read on the server a moment later.
      var row = folder.querySelector('tbody tr.active');
      if (row) row.classList.remove('strong');
      setTimeout(refreshCount, 2500);
    }).observe(view, { attributes: true, attributeFilter: ['class'] });
  }
})();
