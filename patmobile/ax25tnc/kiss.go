// Package ax25tnc is a small software TNC: an AX.25 v2.0 connected-mode
// data link running over a KISS TNC, exposed to Pat through the AGWPE TCP
// protocol (the subset Pat's "agwpe" AX.25 engine uses).
//
// It exists because Android has no kernel AX.25 stack and Pat's serial-tnc
// engine only speaks Kenwood command mode, not KISS.
//
// Only the standard library is used.
package ax25tnc

import (
	"bufio"
	"context"
	"io"
	"log"
	"net"
	"sync"
	"time"
)

const (
	fend  = 0xC0
	fesc  = 0xDB
	tfend = 0xDC
	tfesc = 0xDD

	kissData     = 0x00
	kissTxDelay  = 0x01
	kissPersist  = 0x02
	kissSlotTime = 0x03
)

// kissEncode wraps an AX.25 frame (without FCS) in a KISS data frame for port 0.
func kissEncode(cmd byte, payload []byte) []byte {
	out := make([]byte, 0, len(payload)+8)
	out = append(out, fend, cmd)
	for _, b := range payload {
		switch b {
		case fend:
			out = append(out, fesc, tfend)
		case fesc:
			out = append(out, fesc, tfesc)
		default:
			out = append(out, b)
		}
	}
	return append(out, fend)
}

// kissDecoder splits a byte stream into KISS frames.
type kissDecoder struct {
	buf    []byte
	inFrm  bool
	escape bool
}

// feed processes bytes and calls emit(cmd, payload) for each complete frame.
func (d *kissDecoder) feed(p []byte, emit func(cmd byte, payload []byte)) {
	for _, b := range p {
		switch {
		case b == fend:
			if d.inFrm && len(d.buf) > 0 {
				frame := append([]byte(nil), d.buf[1:]...)
				emit(d.buf[0], frame)
			}
			d.buf = d.buf[:0]
			d.inFrm, d.escape = true, false
		case !d.inFrm:
			// Noise between frames.
		case d.escape:
			switch b {
			case tfend:
				d.buf = append(d.buf, fend)
			case tfesc:
				d.buf = append(d.buf, fesc)
			}
			d.escape = false
		case b == fesc:
			d.escape = true
		default:
			if len(d.buf) < 4096 {
				d.buf = append(d.buf, b)
			}
		}
	}
}

// KissPort carries KISS frames to/from a TNC over a byte stream that may
// come and go (a Bluetooth bridge, a network TNC).
type KissPort struct {
	// Connect returns the next stream to use. In "listen" mode it blocks
	// until the Android Bluetooth bridge connects; in "dial" mode it dials a
	// network KISS TNC.
	connect func(ctx context.Context) (io.ReadWriteCloser, error)

	// Optional KISS parameters sent on each (re)connect; 0 = don't send.
	TxDelay10ms, Persist, SlotTime10ms byte

	mu      sync.Mutex
	cur     io.ReadWriteCloser
	writeMu sync.Mutex
	onState func(connected bool)

	outOnce sync.Once
	out     chan []byte // encoded KISS frames waiting for the writer
}

func (p *KissPort) queue() chan []byte {
	p.outOnce.Do(func() { p.out = make(chan []byte, 256) })
	return p.out
}

// writeLoop drains the transmit queue so a slow Bluetooth link never
// blocks the AX.25 state machine.
func (p *KissPort) writeLoop(ctx context.Context) {
	q := p.queue()
	for {
		select {
		case <-ctx.Done():
			return
		case b := <-q:
			p.mu.Lock()
			c := p.cur
			p.mu.Unlock()
			if c == nil {
				continue
			}
			p.writeMu.Lock()
			_, err := c.Write(b)
			p.writeMu.Unlock()
			if err != nil {
				c.Close()
			}
		}
	}
}

// NewKissListener accepts one stream at a time on addr (e.g. 127.0.0.1:8001).
// A new connection replaces the previous one.
func NewKissListener(addr string) (*KissPort, net.Listener, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, nil, err
	}
	conns := make(chan net.Conn)
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				close(conns)
				return
			}
			conns <- c
		}
	}()
	p := &KissPort{}
	p.connect = func(ctx context.Context) (io.ReadWriteCloser, error) {
		select {
		case c, ok := <-conns:
			if !ok {
				return nil, net.ErrClosed
			}
			return c, nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	// A new bridge connection is picked up once the current one closes
	// (the Kotlin bridge closes its socket whenever Bluetooth drops).
	return p, ln, nil
}

// NewKissDialer connects to a network KISS TNC (e.g. Direwolf's KISS port).
func NewKissDialer(addr string) *KissPort {
	p := &KissPort{}
	p.connect = func(ctx context.Context) (io.ReadWriteCloser, error) {
		var d net.Dialer
		for {
			c, err := d.DialContext(ctx, "tcp", addr)
			if err == nil {
				return c, nil
			}
			log.Printf("kiss: dial %s: %v (retrying)", addr, err)
			select {
			case <-time.After(3 * time.Second):
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
	}
	return p
}

// NewKissStream uses a fixed stream (tests, or a pre-opened device).
func NewKissStream(rw io.ReadWriteCloser) *KissPort {
	used := false
	var mu sync.Mutex
	p := &KissPort{}
	p.connect = func(ctx context.Context) (io.ReadWriteCloser, error) {
		mu.Lock()
		defer mu.Unlock()
		if used {
			<-ctx.Done()
			return nil, ctx.Err()
		}
		used = true
		return rw, nil
	}
	return p
}

// Connected reports whether a TNC stream is currently attached.
func (p *KissPort) Connected() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.cur != nil
}

// Send transmits an AX.25 frame. Frames are dropped while no TNC is
// attached; the AX.25 retry timers take care of recovery.
func (p *KissPort) Send(ax25 []byte) {
	if !p.Connected() {
		return
	}
	select {
	case p.queue() <- kissEncode(kissData, ax25):
	default:
		log.Printf("kiss: transmit queue full, frame dropped")
	}
}

// run reads frames until ctx is cancelled, reconnecting as needed.
func (p *KissPort) run(ctx context.Context, rx func([]byte)) {
	for ctx.Err() == nil {
		c, err := p.connect(ctx)
		if err != nil {
			return
		}
		p.attach(c)
		p.readLoop(ctx, c, rx)
		p.detach(c)
	}
}

func (p *KissPort) attach(c io.ReadWriteCloser) {
	p.mu.Lock()
	p.cur = c
	cb := p.onState
	p.mu.Unlock()
	log.Printf("kiss: TNC attached")
	p.writeMu.Lock()
	for _, kv := range []struct{ cmd, v byte }{
		{kissTxDelay, p.TxDelay10ms}, {kissPersist, p.Persist}, {kissSlotTime, p.SlotTime10ms},
	} {
		if kv.v != 0 {
			c.Write(kissEncode(kv.cmd, []byte{kv.v}))
		}
	}
	p.writeMu.Unlock()
	if cb != nil {
		cb(true)
	}
}

func (p *KissPort) detach(c io.ReadWriteCloser) {
	c.Close()
	p.mu.Lock()
	if p.cur == c {
		p.cur = nil
	}
	cb := p.onState
	p.mu.Unlock()
	log.Printf("kiss: TNC detached")
	if cb != nil {
		cb(false)
	}
}

func (p *KissPort) readLoop(ctx context.Context, c io.ReadWriteCloser, rx func([]byte)) {
	stop := context.AfterFunc(ctx, func() { c.Close() })
	defer stop()
	var dec kissDecoder
	r := bufio.NewReader(c)
	buf := make([]byte, 1024)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			dec.feed(buf[:n], func(cmd byte, payload []byte) {
				if cmd&0x0F == kissData && cmd>>4 == 0 {
					rx(payload)
				}
			})
		}
		if err != nil {
			return
		}
	}
}
