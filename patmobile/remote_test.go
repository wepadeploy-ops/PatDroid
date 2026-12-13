package patmobile

import (
	"fmt"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestRemoteHashPassword(t *testing.T) {
	if _, err := RemoteHashPassword("short"); err == nil {
		t.Fatal("short password accepted")
	}
	h, err := RemoteHashPassword("correct horse")
	if err != nil {
		t.Fatal(err)
	}
	if !checkRemotePassword(h, "correct horse") {
		t.Fatal("right password rejected")
	}
	if checkRemotePassword(h, "correct hors") || checkRemotePassword("garbage", "correct horse") {
		t.Fatal("wrong password accepted")
	}
	h2, _ := RemoteHashPassword("correct horse")
	if h == h2 {
		t.Fatal("hash is not salted")
	}
}

func TestRemoteLoginAndProxy(t *testing.T) {
	var gotHost, gotCookie string
	pat := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotHost, gotCookie = r.Host, r.Header.Get("Cookie")
		io.WriteString(w, "pat:"+r.URL.Path)
	}))
	defer pat.Close()

	hash, _ := RemoteHashPassword("correct horse")
	h := newRemoteHandler(strings.TrimPrefix(pat.URL, "http://"), hash, "")
	clock := time.Now()
	h.now = func() time.Time { return clock }
	srv := httptest.NewServer(h)
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	c := &http.Client{Jar: jar, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

	// Not logged in: pages redirect to the login, the API and websocket say 401.
	resp, _ := c.Get(srv.URL + "/ui")
	if resp.StatusCode != http.StatusSeeOther || !strings.HasPrefix(resp.Header.Get("Location"), loginPath) {
		t.Fatalf("page without login: %d %s", resp.StatusCode, resp.Header.Get("Location"))
	}
	for _, p := range []string{"/api/mailbox/in", "/ws"} {
		if resp, _ := c.Get(srv.URL + p); resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("%s without login: %d", p, resp.StatusCode)
		}
	}

	login := func(pw string) *http.Response {
		resp, err := c.PostForm(srv.URL+loginPath, url.Values{"password": {pw}, "next": {"/ui"}})
		if err != nil {
			t.Fatal(err)
		}
		return resp
	}

	// Five wrong passwords lock this address out, even for the right one.
	for i := 0; i < 5; i++ {
		if resp := login("wrong password"); resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("wrong password %d: %d", i, resp.StatusCode)
		}
	}
	if resp := login("correct horse"); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("during lockout: %d", resp.StatusCode)
	}
	clock = clock.Add(31 * time.Second)

	resp = login("correct horse")
	if resp.StatusCode != http.StatusSeeOther || resp.Header.Get("Location") != "/ui" {
		t.Fatalf("login: %d %s", resp.StatusCode, resp.Header.Get("Location"))
	}

	resp, _ = c.Get(srv.URL + "/ui")
	body, _ := io.ReadAll(resp.Body)
	if string(body) != "pat:/ui" {
		t.Fatalf("proxied body %q", body)
	}
	if gotHost != strings.TrimPrefix(srv.URL, "http://") {
		t.Fatalf("Pat saw Host %q, want the browser's", gotHost)
	}
	if strings.Contains(gotCookie, remoteCookie) {
		t.Fatal("session cookie leaked to Pat")
	}

	// Sessions expire.
	clock = clock.Add(remoteSessionTTL + time.Minute)
	if resp, _ := c.Get(srv.URL + "/api/x"); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expired session: %d", resp.StatusCode)
	}
}

func TestRemoteLoginNextIsLocal(t *testing.T) {
	hash, _ := RemoteHashPassword("correct horse")
	h := newRemoteHandler("127.0.0.1:1", hash, "")
	for _, next := range []string{"//evil.example/", "https://evil.example/", "/pat-remote/logout"} {
		r := httptest.NewRequest(http.MethodPost, loginPath,
			strings.NewReader(url.Values{"password": {"correct horse"}, "next": {next}}.Encode()))
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if loc := w.Header().Get("Location"); loc != "/" {
			t.Fatalf("next %q redirected to %q", next, loc)
		}
	}
}

// Pat's /ws uses gorilla's default same-origin check: it must pass through the proxy.
func TestRemoteWebsocket(t *testing.T) {
	pat := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := (&websocket.Upgrader{}).Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer c.Close()
		_ = c.WriteJSON(map[string]string{"MyCall": "N0CALL"})
	}))
	defer pat.Close()
	hash, _ := RemoteHashPassword("correct horse")
	srv := httptest.NewServer(newRemoteHandler(strings.TrimPrefix(pat.URL, "http://"), hash, ""))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	c := &http.Client{Jar: jar}
	if _, err := c.PostForm(srv.URL+loginPath, url.Values{"password": {"correct horse"}}); err != nil {
		t.Fatal(err)
	}
	u, _ := url.Parse(srv.URL)
	hdr := http.Header{"Origin": {srv.URL}}
	for _, ck := range jar.Cookies(u) {
		hdr.Add("Cookie", ck.String())
	}
	ws, resp, err := websocket.DefaultDialer.Dial("ws://"+u.Host+"/ws", hdr)
	if err != nil {
		t.Fatalf("websocket through proxy: %v (%v)", err, resp)
	}
	defer ws.Close()
	var m map[string]string
	if err := ws.ReadJSON(&m); err != nil || m["MyCall"] != "N0CALL" {
		t.Fatalf("read: %v %v", m, err)
	}
}

func TestRemoteInjectsScript(t *testing.T) {
	pat := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/ui":
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			io.WriteString(w, `<!DOCTYPE html><html><HEAD lang="en"><title>P</title>`)
		case "/api/form":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, `<html><head></head></html>`)
		default:
			w.Header().Set("Content-Type", "application/json")
			io.WriteString(w, `{"head":"<head>"}`)
		}
	}))
	defer pat.Close()

	hash, _ := RemoteHashPassword("correct horse")
	h := newRemoteHandler(strings.TrimPrefix(pat.URL, "http://"), hash, `var s = "</script>";`)
	srv := httptest.NewServer(h)
	defer srv.Close()
	jar, _ := cookiejar.New(nil)
	c := &http.Client{Jar: jar}
	if _, err := c.PostForm(srv.URL+loginPath, url.Values{"password": {"correct horse"}}); err != nil {
		t.Fatal(err)
	}

	get := func(p string) (string, *http.Response) {
		resp, err := c.Get(srv.URL + p)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		return string(b), resp
	}
	body, resp := get("/ui")
	want := `<!DOCTYPE html><html><HEAD lang="en"><script>var s = "<\/script>";</script><title>P</title>`
	if body != want {
		t.Fatalf("page:\n got %s\nwant %s", body, want)
	}
	if resp.ContentLength != int64(len(want)) {
		t.Fatalf("content length %d, want %d", resp.ContentLength, len(want))
	}
	if body, _ := get("/api/form"); strings.Contains(body, "<script>") {
		t.Fatalf("Winlink form changed: %s", body)
	}
	if body, _ := get("/api/mailbox/in"); body != `{"head":"<head>"}` {
		t.Fatalf("JSON changed: %s", body)
	}
}

func TestRemoteRadioState(t *testing.T) {
	hash, _ := RemoteHashPassword("correct horse")
	srv := httptest.NewServer(newRemoteHandler("127.0.0.1:1", hash, ""))
	defer srv.Close()
	jar, _ := cookiejar.New(nil)
	c := &http.Client{Jar: jar, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	if resp, _ := c.Get(srv.URL + radioPath); resp.StatusCode == http.StatusOK {
		t.Fatal("radio state without login")
	}
	if _, err := c.PostForm(srv.URL+loginPath, url.Values{"password": {"correct horse"}}); err != nil {
		t.Fatal(err)
	}
	for _, on := range []bool{true, false} {
		SetTransmitting(on)
		resp, err := c.Get(srv.URL + radioPath)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if want := fmt.Sprintf(`{"tx":%t}`, on); string(b) != want {
			t.Fatalf("got %s, want %s", b, want)
		}
	}
}
