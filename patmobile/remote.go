package patmobile

// Remote access: Pat's web UI on the phone's Wi-Fi / hotspot address, behind
// a password. Pat itself keeps listening on loopback only; this is a reverse
// proxy in front of it that lets a browser in after a login.

import (
	"bytes"
	"context"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"fmt"
	"html"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	remoteCookie     = "pat_remote"
	radioPath        = "/pat-remote/radio"
	remoteSessionTTL = 7 * 24 * time.Hour
	remoteIter       = 200_000
	loginPath        = "/pat-remote/login"
	logoutPath       = "/pat-remote/logout"
)

var remote struct {
	mu  sync.Mutex
	srv *http.Server
}

var radioTX atomic.Bool

// SetTransmitting records whether the radio is keyed (any modem), for the remote
// page's session map (GET /pat-remote/radio). The app's own page asks the app.
func SetTransmitting(on bool) { radioTX.Store(on) }

// RemoteHashPassword returns a salted PBKDF2-SHA256 hash of pw, to store and
// pass to StartRemote. The password itself is never stored.
func RemoteHashPassword(pw string) (string, error) {
	if len(pw) < 8 {
		return "", errors.New("use at least 8 characters")
	}
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	key, err := pbkdf2.Key(sha256.New, pw, salt, remoteIter, 32)
	if err != nil {
		return "", err
	}
	enc := base64.RawStdEncoding.EncodeToString
	return fmt.Sprintf("pbkdf2-sha256$%d$%s$%s", remoteIter, enc(salt), enc(key)), nil
}

func checkRemotePassword(hash, pw string) bool {
	f := strings.Split(hash, "$")
	if len(f) != 4 || f[0] != "pbkdf2-sha256" {
		return false
	}
	iter, err := strconv.Atoi(f[1])
	if err != nil || iter < 1 {
		return false
	}
	salt, err1 := base64.RawStdEncoding.DecodeString(f[2])
	want, err2 := base64.RawStdEncoding.DecodeString(f[3])
	if err1 != nil || err2 != nil {
		return false
	}
	got, err := pbkdf2.Key(sha256.New, pw, salt, iter, len(want))
	return err == nil && subtle.ConstantTimeCompare(got, want) == 1
}

// StartRemote serves Pat's web UI (at target, e.g. 127.0.0.1:28080) on addr
// (e.g. 0.0.0.0:8091) to browsers that log in with the password behind
// passwordHash. inject, if not empty, is JavaScript added to the head of
// Pat's HTML pages (the app's theme and layout). It replaces a running
// remote server.
func StartRemote(addr, target, passwordHash, inject string) error {
	if !strings.HasPrefix(passwordHash, "pbkdf2-sha256$") {
		return errors.New("no password set")
	}
	StopRemote()
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}
	h := newRemoteHandler(target, passwordHash, inject)
	srv := &http.Server{Handler: h, ReadHeaderTimeout: 10 * time.Second}
	remote.mu.Lock()
	remote.srv = srv
	remote.mu.Unlock()
	go func() { _ = srv.Serve(ln) }()
	return nil
}

// StopRemote stops the remote server, if running, and ends all sessions.
func StopRemote() {
	remote.mu.Lock()
	srv := remote.srv
	remote.srv = nil
	remote.mu.Unlock()
	if srv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if srv.Shutdown(ctx) != nil {
			_ = srv.Close() // websockets don't end on Shutdown
		}
	}
}

// RemoteRunning reports whether the remote server is up.
func RemoteRunning() bool {
	remote.mu.Lock()
	defer remote.mu.Unlock()
	return remote.srv != nil
}

type remoteHandler struct {
	hash  string
	proxy *httputil.ReverseProxy

	mu       sync.Mutex
	sessions map[string]time.Time // token -> expiry
	fails    map[string]*failState
	now      func() time.Time
}

type failState struct {
	count int
	until time.Time
}

func newRemoteHandler(target, hash, inject string) *remoteHandler {
	u := &url.URL{Scheme: "http", Host: target}
	p := &httputil.ReverseProxy{Rewrite: func(r *httputil.ProxyRequest) {
		r.SetURL(u)
		// Keep the browser's Host: Pat's websocket accepts only same-origin
		// requests, and the browser's Origin names this address.
		r.Out.Host = r.In.Host
		r.SetXForwarded()
		dropCookie(r.Out, remoteCookie)
		if inject != "" {
			// Plain bodies, so the script can be added to HTML pages (the
			// transport then asks for gzip itself and unpacks it).
			r.Out.Header.Del("Accept-Encoding")
		}
	}}
	if inject != "" {
		tag := []byte("<script>" + strings.ReplaceAll(inject, "</", "<\\/") + "</script>")
		p.ModifyResponse = func(resp *http.Response) error { return injectHTML(resp, tag) }
	}
	return &remoteHandler{
		hash: hash, proxy: p,
		sessions: map[string]time.Time{}, fails: map[string]*failState{},
		now: time.Now,
	}
}

func dropCookie(r *http.Request, name string) {
	cs := r.Cookies()
	r.Header.Del("Cookie")
	for _, c := range cs {
		if c.Name != name {
			r.AddCookie(c)
		}
	}
}

func (h *remoteHandler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	switch r.URL.Path {
	case loginPath:
		h.login(w, r)
		return
	case logoutPath:
		if c, err := r.Cookie(remoteCookie); err == nil {
			h.mu.Lock()
			delete(h.sessions, c.Value)
			h.mu.Unlock()
		}
		http.SetCookie(w, &http.Cookie{Name: remoteCookie, Value: "", Path: "/", MaxAge: -1, HttpOnly: true})
		http.Redirect(w, r, loginPath, http.StatusSeeOther)
		return
	}
	if !h.authorized(r) {
		if r.Method == http.MethodGet && !strings.HasPrefix(r.URL.Path, "/api/") && r.URL.Path != "/ws" {
			http.Redirect(w, r, loginPath+"?next="+url.QueryEscape(r.URL.RequestURI()), http.StatusSeeOther)
			return
		}
		http.Error(w, "login required", http.StatusUnauthorized)
		return
	}
	if r.URL.Path == radioPath {
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		fmt.Fprintf(w, `{"tx":%t}`, radioTX.Load())
		return
	}
	h.proxy.ServeHTTP(w, r)
}

func (h *remoteHandler) authorized(r *http.Request) bool {
	c, err := r.Cookie(remoteCookie)
	if err != nil {
		return false
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	exp, ok := h.sessions[c.Value]
	if !ok {
		return false
	}
	if h.now().After(exp) {
		delete(h.sessions, c.Value)
		return false
	}
	return true
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func (h *remoteHandler) login(w http.ResponseWriter, r *http.Request) {
	next := r.FormValue("next")
	if !strings.HasPrefix(next, "/") || strings.HasPrefix(next, "//") || strings.HasPrefix(next, "/pat-remote/") {
		next = "/"
	}
	if r.Method != http.MethodPost {
		writeLogin(w, next, "")
		return
	}
	ip := clientIP(r)
	h.mu.Lock()
	f := h.fails[ip]
	if f != nil && h.now().Before(f.until) {
		wait := f.until.Sub(h.now()).Round(time.Second)
		h.mu.Unlock()
		w.WriteHeader(http.StatusTooManyRequests)
		writeLogin(w, next, fmt.Sprintf("Too many wrong passwords. Try again in %v.", wait))
		return
	}
	h.mu.Unlock()

	if !checkRemotePassword(h.hash, r.FormValue("password")) {
		h.mu.Lock()
		if f == nil {
			f = &failState{}
			h.fails[ip] = f
		}
		f.count++
		if f.count >= 5 {
			// 30 s after the 5th wrong password, doubling each time, up to 15 min.
			d := 30 * time.Second << min(f.count-5, 5)
			f.until = h.now().Add(min(d, 15*time.Minute))
		}
		h.mu.Unlock()
		w.WriteHeader(http.StatusUnauthorized)
		writeLogin(w, next, "Wrong password.")
		return
	}

	tok := make([]byte, 32)
	if _, err := rand.Read(tok); err != nil {
		http.Error(w, "could not start a session", http.StatusInternalServerError)
		return
	}
	token := base64.RawURLEncoding.EncodeToString(tok)
	h.mu.Lock()
	delete(h.fails, ip)
	for t, exp := range h.sessions { // drop expired sessions
		if h.now().After(exp) {
			delete(h.sessions, t)
		}
	}
	h.sessions[token] = h.now().Add(remoteSessionTTL)
	h.mu.Unlock()
	http.SetCookie(w, &http.Cookie{
		Name: remoteCookie, Value: token, Path: "/",
		MaxAge: int(remoteSessionTTL / time.Second), HttpOnly: true, SameSite: http.SameSiteStrictMode,
	})
	http.Redirect(w, r, next, http.StatusSeeOther)
}

func writeLogin(w http.ResponseWriter, next, msg string) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Cache-Control", "no-store")
	errHTML := ""
	if msg != "" {
		errHTML = `<p class="err">` + html.EscapeString(msg) + `</p>`
	}
	fmt.Fprintf(w, loginHTML, errHTML, html.EscapeString(next))
}

const loginHTML = `<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Pat – sign in</title>
<style>
:root{color-scheme:light;--bg:#f4f6fa;--card:#fff;--fg:#111827;--mut:#6b7280;--acc:#2563eb;--accfg:#fff;--line:#e3e7ee;--err:#dc2626}
:root.dark{color-scheme:dark;--bg:#0f1115;--card:#171a21;--fg:#e6e8ec;--mut:#9aa3b2;--acc:#5b9dff;--accfg:#0b1220;--line:#2a2f3a;--err:#f87171}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;background:var(--bg);color:var(--fg);font:16px/1.4 system-ui,sans-serif}
form{width:min(360px,92vw);background:var(--card);border-radius:16px;padding:28px;box-shadow:0 2px 12px #0002}
h1{margin:0 0 4px;font-size:22px}p{margin:0 0 20px;color:var(--mut)}
label{display:block;font-size:14px;color:var(--mut);margin-bottom:6px}
input{width:100%%;padding:12px 14px;border-radius:10px;border:1px solid var(--line);background:transparent;outline-color:var(--acc);color:var(--fg);font-size:16px}
button{margin-top:18px;width:100%%;padding:12px;border:0;border-radius:999px;background:var(--acc);color:var(--accfg);font-size:16px;font-weight:600;cursor:pointer}
.err{color:var(--err);margin:12px 0 0}
</style>
<script>// the light/dark choice of Pat's pages (pat-theme.js), else the system's
try{var t=localStorage.getItem("pat-theme")||(matchMedia("(prefers-color-scheme: dark)").matches?"dark":"light");if(t==="dark")document.documentElement.classList.add("dark")}catch(e){}</script>
</head><body>
<form method="post" action="/pat-remote/login">
<h1>Pat</h1><p>Winlink on this phone. Sign in to manage it.</p>
<label for="pw">Password</label>
<input id="pw" name="password" type="password" autocomplete="current-password" autofocus required>
%s
<input type="hidden" name="next" value="%s">
<button type="submit">Sign in</button>
</form></body></html>`

// injectHTML puts tag right after <head ...> in an HTML page from Pat, so the
// script runs before the page draws. Other responses pass through as they are.
func injectHTML(resp *http.Response, tag []byte) error {
	ct := resp.Header.Get("Content-Type")
	if resp.StatusCode != http.StatusOK || !strings.HasPrefix(ct, "text/html") ||
		resp.Header.Get("Content-Encoding") != "" ||
		strings.HasPrefix(resp.Request.URL.Path, "/api/") {
		return nil
	}
	const maxPage = 8 << 20
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxPage+1))
	resp.Body.Close()
	if err != nil {
		return err
	}
	if len(body) <= maxPage {
		if i := headEnd(body); i >= 0 {
			body = append(body[:i:i], append(tag, body[i:]...)...)
		}
	}
	resp.Body = io.NopCloser(bytes.NewReader(body))
	resp.ContentLength = int64(len(body))
	resp.Header.Set("Content-Length", strconv.Itoa(len(body)))
	resp.Header.Del("ETag") // the page differs from Pat's
	return nil
}

// headEnd returns the index just past the <head> start tag, or -1.
func headEnd(b []byte) int {
	lower := bytes.ToLower(b)
	for off := 0; ; {
		i := bytes.Index(lower[off:], []byte("<head"))
		if i < 0 {
			return -1
		}
		i += off + len("<head")
		if i < len(lower) && (lower[i] == '>' || lower[i] == ' ' || lower[i] == '\t' || lower[i] == '\n' || lower[i] == '\r') {
			if j := bytes.IndexByte(lower[i:], '>'); j >= 0 {
				return i + j + 1
			}
			return -1
		}
		off = i // <header> and the like
	}
}
