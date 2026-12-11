// Package patmobile is a thin, gomobile-friendly wrapper around Pat
// (github.com/la5nta/pat). It runs Pat's web UI server ("pat http")
// inside the Android app process.
//
// Build:  gomobile bind -target=android -androidapi 26 -o patmobile.aar .
// Kotlin: patmobile.Patmobile.start(dataDir, "127.0.0.1:8080", listener)
//
// gomobile restrictions: exported API uses only string/int/bool/error and
// interfaces made of those.
package patmobile

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"
	"sync"
	"time"

	"github.com/adrg/xdg"
	"github.com/la5nta/pat/app"
	"github.com/la5nta/pat/cfg"
	"github.com/la5nta/pat/cli"
	"github.com/la5nta/wl2k-go/fbb"
	"github.com/la5nta/wl2k-go/mailbox"
)

// Listener receives callbacks from Pat. Implemented in Kotlin.
// Callbacks arrive on Go-owned threads, not the Android main thread.
type Listener interface {
	// OnLog is called for every line Pat writes to stdout/stderr.
	OnLog(line string)
	// OnStopped is called once the server has fully stopped.
	// errMsg is empty on a clean stop.
	OnStopped(errMsg string)
}

var (
	mu        sync.Mutex
	cancelFn  context.CancelFunc
	doneCh    chan struct{}
	current   *app.App
	addrInUse string
	pipesOnce sync.Once
	listener  Listener
)

// Version returns the Pat module version compiled into this library.
func Version() string {
	if bi, ok := debug.ReadBuildInfo(); ok {
		for _, m := range bi.Deps {
			if m.Path == "github.com/la5nta/pat" {
				if m.Replace != nil && m.Replace.Version != "" {
					return m.Replace.Version
				}
				return m.Version
			}
		}
	}
	return "unknown"
}

// IsRunning reports whether the Pat server goroutine is active.
func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return doneCh != nil
}

// Start launches Pat's HTTP server in the background and returns
// immediately. dataDir should be Context.getFilesDir().absolutePath.
// httpAddr should be loopback-only, e.g. "127.0.0.1:8080".
//
// Call WaitReady afterwards before loading the WebView.
func Start(dataDir, httpAddr string, l Listener) error {
	mu.Lock()
	defer mu.Unlock()
	if doneCh != nil {
		return errors.New("pat is already running")
	}
	if err := initDirs(dataDir); err != nil {
		return err
	}
	opts := optionsFor(dataDir)

	// Pat calls log.Fatal (=> os.Exit, killing the whole app) on a bad
	// config, so validate it here first and return a normal error instead.
	if _, err := app.LoadConfig(opts.ConfigPath, cfg.DefaultConfig); err != nil {
		return fmt.Errorf("invalid config: %w", err)
	}

	cmd, _, _, err := cli.FindCommand([]string{"pat", "http"})
	if err != nil {
		return fmt.Errorf("pat http command not found: %w", err)
	}
	args := []string{"--addr", httpAddr}

	listener = l
	pipesOnce.Do(captureStdio)

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	cancelFn, doneCh, addrInUse = cancel, done, httpAddr

	go func() {
		var errMsg string
		defer func() {
			if r := recover(); r != nil {
				errMsg = fmt.Sprintf("pat panicked: %v", r)
			}
			mu.Lock()
			cancelFn, doneCh, current = nil, nil, nil
			mu.Unlock()
			close(done)
			if l != nil {
				l.OnStopped(errMsg)
			}
		}()
		// Same reload loop as Pat's main.go: the web UI can ask for a
		// config reload, which restarts the app with the new config.
		for runOnce(ctx, opts, cmd, args) && ctx.Err() == nil {
			logLine("Reloading Pat...")
		}
	}()
	return nil
}

func runOnce(parent context.Context, opts app.Options, cmd app.Command, args []string) (reload bool) {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()

	a := app.New(opts)
	defer a.Close()

	a.OnReload = func() error {
		if _, err := app.LoadConfig(opts.ConfigPath, cfg.DefaultConfig); err != nil {
			return fmt.Errorf("bad config: %v", err)
		}
		reload = true
		cancel()
		return nil
	}

	mu.Lock()
	current = a
	mu.Unlock()

	a.Run(ctx, cmd, args) // blocks until ctx is cancelled
	return reload
}

// WaitReady blocks until the HTTP server accepts connections, or the
// timeout passes. Returns true if ready.
func WaitReady(timeoutMs int) bool {
	mu.Lock()
	addr := addrInUse
	mu.Unlock()
	deadline := time.Now().Add(time.Duration(timeoutMs) * time.Millisecond)
	for time.Now().Before(deadline) {
		if !IsRunning() {
			return false
		}
		if c, err := net.DialTimeout("tcp", addr, 300*time.Millisecond); err == nil {
			c.Close()
			return true
		}
		time.Sleep(200 * time.Millisecond)
	}
	return false
}

// Stop aborts any active radio/telnet session, shuts the server down and
// waits up to timeoutMs for it to finish. Returns true if it stopped.
func Stop(timeoutMs int) bool {
	mu.Lock()
	cancel, done, a := cancelFn, doneCh, current
	mu.Unlock()
	if done == nil {
		return true
	}
	if a != nil {
		a.AbortActiveConnection(false)
	}
	cancel()
	select {
	case <-done:
		return true
	case <-time.After(time.Duration(timeoutMs) * time.Millisecond):
		return false
	}
}

// AbortConnection aborts the active session without stopping the server.
// Call twice for a "dirty" (immediate) disconnect.
func AbortConnection(dirty bool) bool {
	mu.Lock()
	a := current
	mu.Unlock()
	if a == nil {
		return false
	}
	return a.AbortActiveConnection(dirty)
}

// QueueMessage puts a private Winlink message in Pat's outbox, the same as
// composing it in the web UI; it goes out on the next connect. to may hold
// several addresses separated by commas or spaces (callsigns or internet
// email addresses). Returns the message ID.
func QueueMessage(to, subject, body string) (string, error) {
	mu.Lock()
	a := current
	mu.Unlock()
	if a == nil {
		return "", errors.New("Pat is not running")
	}
	msg := fbb.NewMessage(fbb.Private, a.Options().MyCall)
	msg.AddTo(strings.FieldsFunc(to, app.SplitFunc)...)
	msg.SetSubject(subject)
	if err := msg.SetBody(body); err != nil {
		return "", err
	}
	msg.SetDate(time.Now())
	if err := msg.Validate(); err != nil {
		return "", err
	}
	if err := a.Mailbox().AddOut(msg); err != nil {
		return "", err
	}
	logLine(fmt.Sprintf("Queued message %s to %s: %s", msg.MID(), to, subject))
	return msg.MID(), nil
}

// MessageFolder reports where a message is in Pat's mailbox: "out" (waiting
// for a connection), "sent" or "archive" (delivered to Winlink), "" (not
// found, e.g. deleted) or "unknown" (Pat is not running).
func MessageFolder(mid string) string {
	mu.Lock()
	a := current
	mu.Unlock()
	if a == nil {
		return "unknown"
	}
	if mid == "" || strings.ContainsAny(mid, `/\.`) {
		return ""
	}
	for _, f := range []string{"out", "sent", "archive"} {
		if _, err := os.Stat(filepath.Join(a.Mailbox().MBoxPath, f, mid+".b2f")); err == nil {
			return f
		}
	}
	return ""
}

// InboxSince lists, as a JSON array, the messages in Pat's inbox whose file
// was written at or after sinceMs (Unix milliseconds): mid, from (the
// address without its protocol), proto ("SMTP" for internet email, "" for a
// Winlink station), subject, body, date and received (Unix ms). At most 200,
// bodies cut to 16 KB. The app uses it to find replies to emergency messages.
func InboxSince(sinceMs int64) (string, error) {
	mu.Lock()
	a := current
	mu.Unlock()
	if a == nil {
		return "", errors.New("Pat is not running")
	}
	type item struct {
		MID      string `json:"mid"`
		From     string `json:"from"`
		Proto    string `json:"proto"`
		Subject  string `json:"subject"`
		Body     string `json:"body"`
		Date     int64  `json:"date"`
		Received int64  `json:"received"`
	}
	dir := filepath.Join(a.Mailbox().MBoxPath, mailbox.DIR_INBOX)
	entries, err := os.ReadDir(dir)
	if err != nil {
		if os.IsNotExist(err) {
			return "[]", nil
		}
		return "", err
	}
	out := []item{}
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".b2f") {
			continue
		}
		fi, err := e.Info()
		if err != nil || fi.ModTime().UnixMilli() < sinceMs {
			continue
		}
		msg, err := mailbox.OpenMessage(filepath.Join(dir, e.Name()))
		if err != nil {
			continue
		}
		body, _ := msg.Body()
		if len(body) > 16<<10 {
			body = body[:16<<10]
		}
		from := msg.From()
		out = append(out, item{
			MID: msg.MID(), From: from.Addr, Proto: from.Proto, Subject: msg.Subject(), Body: body,
			Date: msg.Date().UnixMilli(), Received: fi.ModTime().UnixMilli(),
		})
		if len(out) >= 200 {
			break
		}
	}
	b, err := json.Marshal(out)
	return string(b), err
}

// UpdateForms downloads the latest Winlink standard form templates (the
// same as "pat templates update" or the web UI's Update Forms button)
// into Pat's forms directory. Blocks; call it off the main thread.
// Returns a short message for the user.
func UpdateForms(timeoutMs int) (string, error) {
	mu.Lock()
	a := current
	mu.Unlock()
	if a == nil {
		return "", errors.New("Pat is not running")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	r, err := a.FormsManager().UpdateFormTemplates(ctx)
	if err != nil {
		return "", fmt.Errorf("forms download failed: %w", err)
	}
	if r.Action == "none" {
		return "Winlink forms are already up to date (" + r.NewestVersion + ")", nil
	}
	return "Downloaded Winlink forms " + r.NewestVersion, nil
}

// ---- internals ----------------------------------------------------------

// initDirs points every XDG/HOME lookup inside Pat at app-private storage.
// Must run before Pat's directories package is first used.
func initDirs(dataDir string) error {
	env := map[string]string{
		"HOME":            dataDir,
		"XDG_CONFIG_HOME": filepath.Join(dataDir, "config"),
		"XDG_DATA_HOME":   filepath.Join(dataDir, "data"),
		"XDG_STATE_HOME":  filepath.Join(dataDir, "state"),
		"XDG_CACHE_HOME":  filepath.Join(dataDir, "cache"),
		"TMPDIR":          filepath.Join(dataDir, "cache", "tmp"),
	}
	for k, v := range env {
		if k != "HOME" {
			if err := os.MkdirAll(v, 0o700); err != nil {
				return err
			}
		}
		os.Setenv(k, v)
	}
	xdg.Reload()
	for _, d := range []string{configDir(dataDir), dataSubDir(dataDir), stateDir(dataDir)} {
		if err := os.MkdirAll(d, 0o700); err != nil {
			return err
		}
	}
	return nil
}

func configDir(dataDir string) string  { return filepath.Join(dataDir, "config", "pat") }
func dataSubDir(dataDir string) string { return filepath.Join(dataDir, "data", "pat") }
func stateDir(dataDir string) string   { return filepath.Join(dataDir, "state", "pat") }

func optionsFor(dataDir string) app.Options {
	return app.Options{
		MailboxPath:  filepath.Join(dataSubDir(dataDir), "mailbox"),
		FormsPath:    filepath.Join(dataSubDir(dataDir), "Standard_Forms"),
		ConfigPath:   ConfigPath(dataDir),
		PrehooksPath: filepath.Join(configDir(dataDir), "prehooks"),
		LogPath:      LogPath(dataDir),
		EventLogPath: filepath.Join(stateDir(dataDir), "eventlog.json"),
	}
}

// LogPath returns Pat's log file (truncated on each start).
func LogPath(dataDir string) string { return filepath.Join(stateDir(dataDir), "pat.log") }

// captureStdio routes Go's os.Stdout/os.Stderr (which go nowhere on
// Android) to the Listener. Pat re-reads os.Stderr when it sets up its
// logger, so this also captures log.Printf output.
func captureStdio() {
	r, w, err := os.Pipe()
	if err != nil {
		return
	}
	os.Stdout, os.Stderr = w, w
	go func() {
		sc := bufio.NewScanner(r)
		sc.Buffer(make([]byte, 64*1024), 1024*1024)
		for sc.Scan() {
			logLine(sc.Text())
		}
		io.Copy(io.Discard, r)
	}()
}

func logLine(s string) {
	if l := listener; l != nil {
		l.OnLog(s)
	}
}
