// Package rigctl is a minimal rigctld-compatible TCP server. Pat's hamlib
// "tcp" rig driver connects to it, so Pat's existing `ptt_ctrl` support
// for ARDOP/VARA can key a radio through hardware Android controls directly
// (e.g. a CM108 USB sound card GPIO).
//
// Only the commands Pat sends are implemented. Every command gets exactly
// one reply line, which is what Pat's client expects.
package rigctl

import (
	"bufio"
	"context"
	"fmt"
	"log"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Server is a rigctld stand-in that forwards PTT to a callback.
type Server struct {
	ln     net.Listener
	setPTT func(on bool) error
	maxKey time.Duration

	mu       sync.Mutex
	keyed    bool
	keyedBy  net.Conn
	keyGen   int
	freq     int
	onChange func(on bool)
}

// Listen starts a server on addr (normally 127.0.0.1:4532).
//
// setPTT drives the hardware. maxKey is a transmit watchdog: PTT is forced
// off if held longer than this (0 disables it; not recommended).
func Listen(addr string, setPTT func(on bool) error, maxKey time.Duration) (*Server, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}
	return &Server{ln: ln, setPTT: setPTT, maxKey: maxKey}, nil
}

// Addr returns the listening address.
func (s *Server) Addr() net.Addr { return s.ln.Addr() }

// OnChange registers a callback for PTT state changes (UI indicator).
func (s *Server) OnChange(fn func(on bool)) { s.mu.Lock(); s.onChange = fn; s.mu.Unlock() }

// Keyed reports the current PTT state.
func (s *Server) Keyed() bool { s.mu.Lock(); defer s.mu.Unlock(); return s.keyed }

// Serve accepts clients until ctx is cancelled, then forces PTT off.
func (s *Server) Serve(ctx context.Context) {
	stop := context.AfterFunc(ctx, func() { s.ln.Close() })
	defer stop()
	defer s.ptt(nil, false, "server stopped")
	for {
		c, err := s.ln.Accept()
		if err != nil {
			return
		}
		go s.handle(c)
	}
}

func (s *Server) handle(c net.Conn) {
	defer c.Close()
	// Never leave the transmitter keyed if the client goes away.
	defer func() {
		s.mu.Lock()
		mine := s.keyed && s.keyedBy == c
		s.mu.Unlock()
		if mine {
			s.ptt(c, false, "client disconnected while keyed")
		}
	}()
	sc := bufio.NewScanner(c)
	w := bufio.NewWriter(c)
	for sc.Scan() {
		resp, quit := s.command(c, strings.TrimSpace(sc.Text()))
		if quit {
			return
		}
		fmt.Fprintf(w, "%s\n", resp)
		if err := w.Flush(); err != nil {
			return
		}
	}
}

const (
	rprtOK       = "RPRT 0"
	rprtInvalid  = "RPRT -1"  // RIG_EINVAL
	rprtIO       = "RPRT -6"  // RIG_EIO
	rprtNotAvail = "RPRT -11" // RIG_ENAVAIL
)

func (s *Server) command(c net.Conn, line string) (resp string, quit bool) {
	f := strings.Fields(line)
	if len(f) == 0 {
		return rprtInvalid, false
	}
	cmd, args := f[0], f[1:]
	// Strip an optional VFO argument (rigctld --vfo mode): "\set_ptt VFOA 1".
	if len(args) > 0 && (strings.HasPrefix(args[0], "VFO") || args[0] == "currVFO" || args[0] == "Main" || args[0] == "Sub") {
		args = args[1:]
	}
	switch cmd {
	case "q", "Q", `\quit`:
		return "", true
	case `\dump_caps`, "dump_caps", "1":
		return rprtOK, false // Pat only uses this as a ping
	case `\chk_vfo`:
		return "0", false
	case "f", `\get_freq`:
		s.mu.Lock()
		defer s.mu.Unlock()
		return strconv.Itoa(s.freq), false
	case "F", `\set_freq`:
		if len(args) < 1 {
			return rprtInvalid, false
		}
		hz, err := strconv.ParseFloat(args[0], 64)
		if err != nil {
			return rprtInvalid, false
		}
		s.mu.Lock()
		s.freq = int(hz)
		s.mu.Unlock()
		return rprtOK, false
	case "t", `\get_ptt`:
		if s.Keyed() {
			return "1", false
		}
		return "0", false
	case "T", `\set_ptt`:
		if len(args) < 1 {
			return rprtInvalid, false
		}
		n, err := strconv.Atoi(args[0])
		if err != nil || n < 0 || n > 3 {
			return rprtInvalid, false
		}
		if err := s.ptt(c, n != 0, ""); err != nil {
			log.Printf("rigctl: PTT %v failed: %v", n != 0, err)
			return rprtIO, false
		}
		return rprtOK, false
	default:
		return rprtNotAvail, false
	}
}

func (s *Server) ptt(c net.Conn, on bool, why string) error {
	s.mu.Lock()
	if !on && !s.keyed && why != "" {
		s.mu.Unlock()
		return nil
	}
	err := s.setPTT(on)
	if err != nil && on {
		s.mu.Unlock()
		return err
	}
	changed := s.keyed != on
	s.keyed, s.keyedBy = on, c
	s.keyGen++
	gen := s.keyGen
	cb := s.onChange
	s.mu.Unlock()

	if why != "" {
		log.Printf("rigctl: PTT off (%s)", why)
	}
	if on && s.maxKey > 0 {
		time.AfterFunc(s.maxKey, func() {
			s.mu.Lock()
			stale := s.keyGen != gen || !s.keyed
			s.mu.Unlock()
			if !stale {
				s.ptt(nil, false, fmt.Sprintf("transmit watchdog: keyed > %v", s.maxKey))
			}
		})
	}
	if changed && cb != nil {
		cb(on)
	}
	return err
}
