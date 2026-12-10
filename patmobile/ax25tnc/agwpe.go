package ax25tnc

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"strings"
	"sync"
)

// AGWPE frame header (36 bytes, little endian).
type agwHeader struct {
	Port    uint8
	_       [3]byte
	Kind    byte
	_       byte
	PID     uint8
	_       byte
	From    [10]byte
	To      [10]byte
	DataLen uint32
	_       uint32
}

type agwFrame struct {
	agwHeader
	Data []byte
}

func callBytes(s string) (b [10]byte) { copy(b[:], s); return }
func callString(b [10]byte) string {
	if i := bytes.IndexByte(b[:], 0); i >= 0 {
		return strings.TrimSpace(string(b[:i]))
	}
	return strings.TrimSpace(string(b[:]))
}

// Server speaks the AGWPE TCP protocol to Pat on top of a TNC.
type Server struct {
	tnc *TNC
	ln  net.Listener

	mu      sync.Mutex
	clients map[*client]struct{}
}

// ListenAGWPE starts an AGWPE server (normally on 127.0.0.1:8000).
func ListenAGWPE(addr string, tnc *TNC) (*Server, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}
	return &Server{tnc: tnc, ln: ln, clients: map[*client]struct{}{}}, nil
}

// Addr returns the listening address.
func (s *Server) Addr() net.Addr { return s.ln.Addr() }

// Serve accepts clients until ctx is cancelled.
func (s *Server) Serve(ctx context.Context) {
	stop := context.AfterFunc(ctx, func() { s.ln.Close() })
	defer stop()
	for {
		c, err := s.ln.Accept()
		if err != nil {
			s.mu.Lock()
			for cl := range s.clients {
				cl.conn.Close()
			}
			s.mu.Unlock()
			return
		}
		cl := &client{s: s, conn: c}
		cl.cond = sync.NewCond(&cl.mu)
		s.mu.Lock()
		s.clients[cl] = struct{}{}
		s.mu.Unlock()
		go cl.serve()
	}
}

// client is one AGWPE TCP connection (Pat). It implements Events.
type client struct {
	s    *Server
	conn net.Conn

	mu     sync.Mutex
	cond   *sync.Cond
	q      []agwFrame
	closed bool
}

func (c *client) serve() {
	defer func() {
		c.mu.Lock()
		c.closed = true
		c.cond.Broadcast()
		c.mu.Unlock()
		c.conn.Close()
		c.s.tnc.unregisterAll(c)
		c.s.mu.Lock()
		delete(c.s.clients, c)
		c.s.mu.Unlock()
	}()
	go c.writer()
	for {
		var f agwFrame
		if err := binary.Read(c.conn, binary.LittleEndian, &f.agwHeader); err != nil {
			return
		}
		if f.DataLen > 1<<16 {
			log.Printf("agwpe: oversized frame (%d bytes), closing client", f.DataLen)
			return
		}
		f.Data = make([]byte, f.DataLen)
		if _, err := io.ReadFull(c.conn, f.Data); err != nil {
			return
		}
		c.handle(f)
	}
}

// enqueue never blocks (called with the TNC lock held).
func (c *client) enqueue(f agwFrame) {
	f.DataLen = uint32(len(f.Data))
	c.mu.Lock()
	if !c.closed {
		c.q = append(c.q, f)
		c.cond.Signal()
	}
	c.mu.Unlock()
}

func (c *client) writer() {
	var buf bytes.Buffer
	for {
		c.mu.Lock()
		for len(c.q) == 0 && !c.closed {
			c.cond.Wait()
		}
		if c.closed {
			c.mu.Unlock()
			return
		}
		batch := c.q
		c.q = nil
		c.mu.Unlock()

		buf.Reset()
		for _, f := range batch {
			binary.Write(&buf, binary.LittleEndian, f.agwHeader)
			buf.Write(f.Data)
		}
		if _, err := c.conn.Write(buf.Bytes()); err != nil {
			c.conn.Close()
			return
		}
	}
}

func reply(req agwFrame, kind byte, data []byte) agwFrame {
	f := agwFrame{agwHeader: req.agwHeader, Data: data}
	f.Kind = kind
	return f
}

func u32(n int) []byte { b := make([]byte, 4); binary.LittleEndian.PutUint32(b, uint32(n)); return b }

func (c *client) handle(f agwFrame) {
	t := c.s.tnc
	from, to := callString(f.From), callString(f.To)
	switch f.Kind {
	case 'R': // version
		v := make([]byte, 8)
		binary.LittleEndian.PutUint16(v[0:], 2005)
		binary.LittleEndian.PutUint16(v[4:], 127)
		c.enqueue(reply(f, 'R', v))

	case 'G': // port information
		c.enqueue(reply(f, 'G', []byte("1;Port1 Pat Android KISS TNC;\x00")))

	case 'g': // port capabilities
		caps := make([]byte, 12)
		caps[1] = 0xFF
		caps[6] = byte(t.cfg.Window)
		caps[7] = byte(t.activeLinks())
		c.enqueue(reply(f, 'g', caps))

	case 'X': // register callsign
		ok := byte(0)
		if a, err := ParseAddr(from); err == nil && t.register(a, c) {
			ok = 1
		}
		c.enqueue(reply(f, 'X', []byte{ok}))

	case 'x':
		if a, err := ParseAddr(from); err == nil {
			t.unregister(a, c)
		}

	case 'y': // outstanding frames on port
		c.enqueue(reply(f, 'y', u32(t.outstandingAll())))

	case 'Y': // outstanding frames on one connection
		a, _ := ParseAddr(from)
		b, _ := ParseAddr(to)
		c.enqueue(reply(f, 'Y', u32(t.outstanding(a, b))))

	case 'C', 'c', 'v':
		local, err1 := ParseAddr(from)
		remote, err2 := ParseAddr(to)
		var digis []Addr
		var err3 error
		if f.Kind == 'v' {
			digis, err3 = parseDigis(f.Data)
		}
		if err := firstErr(err1, err2, err3); err != nil {
			c.enqueue(c.discFrame(from, to, fmt.Sprintf("*** DISCONNECTED: %v\r", err)))
			return
		}
		if err := t.connect(local, remote, digis, c); err != nil {
			c.enqueue(c.discFrame(from, to, fmt.Sprintf("*** DISCONNECTED: %v\r", err)))
		}

	case 'D':
		local, _ := ParseAddr(from)
		remote, _ := ParseAddr(to)
		if err := t.send(local, remote, f.Data); err != nil {
			log.Printf("agwpe: data for %s>%s dropped: %v", from, to, err)
		}

	case 'd':
		local, _ := ParseAddr(from)
		remote, _ := ParseAddr(to)
		if !t.disconnect(local, remote) {
			// No link: ack right away so the client doesn't wait.
			c.enqueue(c.discFrame(from, to, fmt.Sprintf("*** DISCONNECTED From Station %s\r", to)))
		}

	case 'M', 'V': // unproto (UI)
		src, err1 := ParseAddr(from)
		dst, err2 := ParseAddr(to)
		data := f.Data
		var digis []Addr
		var err3 error
		if f.Kind == 'V' {
			digis, err3 = parseDigis(data)
			if err3 == nil {
				data = data[1+10*len(digis):]
			}
		}
		if firstErr(err1, err2, err3) == nil {
			pid := f.PID
			if pid == 0 {
				pid = pidNoL3
			}
			t.sendUI(src, dst, digis, pid, data)
		}

	case 'P', 'm', 'k', 'K', 'H':
		// login / monitor / raw / heard: not needed by Pat
	default:
		log.Printf("agwpe: unsupported frame kind %q", f.Kind)
	}
}

func (c *client) discFrame(local, remote, msg string) agwFrame {
	var f agwFrame
	f.Kind = 'd'
	f.From = callBytes(remote)
	f.To = callBytes(local)
	f.Data = []byte(msg)
	return f
}

func parseDigis(data []byte) ([]Addr, error) {
	if len(data) < 1 || len(data) < 1+10*int(data[0]) || data[0] > 8 {
		return nil, fmt.Errorf("bad digipeater list")
	}
	digis := make([]Addr, data[0])
	for i := range digis {
		var b [10]byte
		copy(b[:], data[1+10*i:])
		a, err := ParseAddr(callString(b))
		if err != nil {
			return nil, err
		}
		digis[i] = a
	}
	return digis, nil
}

func firstErr(errs ...error) error {
	for _, e := range errs {
		if e != nil {
			return e
		}
	}
	return nil
}

// ---- Events (called with the TNC lock held; must not block) -------------

func (c *client) linkConnected(l *Link, inbound bool) {
	var f agwFrame
	f.Kind = 'C'
	f.From = callBytes(l.remote.String())
	f.To = callBytes(l.local.String())
	if inbound {
		f.Data = []byte(fmt.Sprintf("*** CONNECTED To Station %s\r", l.remote))
	} else {
		f.Data = []byte(fmt.Sprintf("*** CONNECTED With Station %s\r", l.remote))
	}
	c.enqueue(f)
}

func (c *client) linkDisconnected(l *Link, reason string) {
	msg := fmt.Sprintf("*** DISCONNECTED From Station %s\r", l.remote)
	if reason != "" {
		msg = fmt.Sprintf("*** DISCONNECTED (%s) From Station %s\r", reason, l.remote)
	}
	c.enqueue(c.discFrame(l.local.String(), l.remote.String(), msg))
}

func (c *client) linkData(l *Link, info []byte) {
	var f agwFrame
	f.Kind = 'D'
	f.PID = pidNoL3
	f.From = callBytes(l.remote.String())
	f.To = callBytes(l.local.String())
	f.Data = append([]byte(nil), info...)
	c.enqueue(f)
}
