package ax25tnc_test

// End-to-end test: Pat's own AGWPE client (wl2k-go) on both ends, two
// software TNCs, and a simulated radio channel with delay and frame loss.

import (
	"bytes"
	"context"
	"crypto/rand"
	"io"
	mrand "math/rand"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/example/pat-android/patmobile/ax25tnc"
	"github.com/la5nta/wl2k-go/transport/ax25/agwpe"
)

// airEnd is one station's KISS stream onto a shared simulated channel.
type airEnd struct {
	r    *io.PipeReader
	w    *io.PipeWriter // other end reads from here
	peer *airEnd
	ch   *channel
	dec  []byte
	tx   chan []byte // FIFO: a radio channel never reorders frames
}

type channel struct {
	mu            sync.Mutex
	loss          float64
	rnd           *mrand.Rand
	sent, dropped int
}

func newAir(loss float64) (*airEnd, *airEnd) {
	ch := &channel{loss: loss, rnd: mrand.New(mrand.NewSource(1))}
	ar, aw := io.Pipe()
	br, bw := io.Pipe()
	a := &airEnd{r: ar, w: aw, ch: ch, tx: make(chan []byte, 1024)}
	b := &airEnd{r: br, w: bw, ch: ch, tx: make(chan []byte, 1024)}
	a.peer, b.peer = b, a
	for _, e := range []*airEnd{a, b} {
		go func(e *airEnd) {
			for f := range e.tx {
				time.Sleep(time.Duration(20+mrand.Intn(40)) * time.Millisecond)
				e.peer.w.Write(f)
			}
		}(e)
	}
	return a, b
}

func (e *airEnd) Read(p []byte) (int, error) { return e.r.Read(p) }
func (e *airEnd) Close() error               { e.r.Close(); return nil }

// Write receives KISS bytes from the TNC and "transmits" each frame to the
// peer after a delay, dropping some at random.
func (e *airEnd) Write(p []byte) (int, error) {
	for _, b := range p {
		e.dec = append(e.dec, b)
		if b == 0xC0 && len(e.dec) > 2 {
			frame := append([]byte(nil), e.dec...)
			e.dec = e.dec[:0]
			e.ch.mu.Lock()
			e.ch.sent++
			drop := e.ch.rnd.Float64() < e.ch.loss
			if drop {
				e.ch.dropped++
			}
			e.ch.mu.Unlock()
			if !drop {
				e.tx <- frame
			}
		} else if b == 0xC0 {
			e.dec = e.dec[:1]
		}
	}
	return len(p), nil
}

func station(t *testing.T, ctx context.Context, air io.ReadWriteCloser) string {
	t.Helper()
	tnc := ax25tnc.NewTNC(ax25tnc.NewKissStream(air), ax25tnc.Config{
		Paclen: 128, Window: 4, Frack: 250 * time.Millisecond, Baud: 1 << 20,
		T2: 30 * time.Millisecond, Retries: 20,
	})
	go tnc.Run(ctx)
	srv, err := ax25tnc.ListenAGWPE("127.0.0.1:0", tnc)
	if err != nil {
		t.Fatal(err)
	}
	go srv.Serve(ctx)
	// Give the KISS port a moment to attach.
	for i := 0; i < 50 && !tnc.TNCConnected(); i++ {
		time.Sleep(10 * time.Millisecond)
	}
	return srv.Addr().String()
}

func runTransfer(t *testing.T, loss float64, size int) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a, b := newAir(loss)
	addrA, addrB := station(t, ctx, a), station(t, ctx, b)

	// Station B: an "RMS" listening as N0BBB-10.
	tncB, err := agwpe.OpenTCP(addrB)
	if err != nil {
		t.Fatal(err)
	}
	defer tncB.Close()
	if v, err := tncB.Version(); err != nil || v == "" {
		t.Fatalf("version: %q %v", v, err)
	}
	portB, err := tncB.RegisterPort(0, "N0BBB-10")
	if err != nil {
		t.Fatal(err)
	}
	ln, err := portB.Listen()
	if err != nil {
		t.Fatal(err)
	}

	up := make([]byte, size)   // A -> B
	down := make([]byte, size) // B -> A
	rand.Read(up)
	rand.Read(down)

	serverErr := make(chan error, 1)
	go func() {
		c, err := ln.Accept()
		if err != nil {
			serverErr <- err
			return
		}
		got := make([]byte, 0, size)
		buf := make([]byte, 1024)
		for len(got) < size {
			n, err := c.Read(buf)
			if err != nil {
				serverErr <- err
				return
			}
			got = append(got, buf[:n]...)
		}
		if !bytes.Equal(got, up) {
			serverErr <- io.ErrUnexpectedEOF
			return
		}
		if _, err := c.Write(down); err != nil {
			serverErr <- err
			return
		}
		serverErr <- nil
		// Wait for the client to hang up.
		for {
			if _, err := c.Read(buf); err != nil {
				return
			}
		}
	}()

	// Station A: Pat dialing N0BBB-10 as N0AAA.
	tncA, err := agwpe.OpenTCP(addrA)
	if err != nil {
		t.Fatal(err)
	}
	defer tncA.Close()
	portA, err := tncA.RegisterPort(0, "N0AAA")
	if err != nil {
		t.Fatal(err)
	}
	dctx, dcancel := context.WithTimeout(ctx, 30*time.Second)
	defer dcancel()
	conn, err := portA.DialContext(dctx, "N0BBB-10")
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	start := time.Now()
	if _, err := conn.Write(up); err != nil {
		t.Fatalf("write: %v", err)
	}
	got := make([]byte, 0, size)
	buf := make([]byte, 1024)
	conn.SetReadDeadline(time.Now().Add(120 * time.Second))
	for len(got) < size {
		n, err := conn.Read(buf)
		if err != nil {
			t.Fatalf("read after %d bytes: %v", len(got), err)
		}
		got = append(got, buf[:n]...)
	}
	if !bytes.Equal(got, down) {
		t.Fatal("downlink data mismatch")
	}
	if err := <-serverErr; err != nil {
		t.Fatalf("server side: %v", err)
	}
	if err := conn.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}
	ch := a.ch
	ch.mu.Lock()
	t.Logf("loss=%.0f%%: %d bytes each way in %v; %d frames on air, %d dropped",
		loss*100, size, time.Since(start).Round(time.Millisecond), ch.sent, ch.dropped)
	ch.mu.Unlock()
}

func TestE2ECleanChannel(t *testing.T) { runTransfer(t, 0, 8000) }
func TestE2ELossyChannel(t *testing.T) { runTransfer(t, 0.15, 8000) }

func TestConnectRefusedWhenNobodyListens(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a, b := newAir(0)
	addrA := station(t, ctx, a)
	_ = station(t, ctx, b) // B has no registered callsigns: SABMs are ignored

	tncA, err := agwpe.OpenTCP(addrA)
	if err != nil {
		t.Fatal(err)
	}
	defer tncA.Close()
	portA, err := tncA.RegisterPort(0, "N0AAA")
	if err != nil {
		t.Fatal(err)
	}
	dctx, dcancel := context.WithTimeout(ctx, 20*time.Second)
	defer dcancel()
	if _, err := portA.DialContext(dctx, "N0ZZZ"); err == nil {
		t.Fatal("expected dial failure")
	} else {
		t.Logf("dial failed as expected: %v", err)
	}
}

func TestKissFrameRoundTrip(t *testing.T) {
	f := &ax25tnc.Frame{Dst: ax25tnc.Addr{Call: "N0BBB", SSID: 10}, Src: ax25tnc.Addr{Call: "N0AAA"},
		Digis: []ax25tnc.Addr{{Call: "WIDE1", SSID: 1}}, Repeated: []bool{true}, Command: true,
		Control: 0x00, PID: 0xF0, Info: []byte{0xC0, 0xDB, 'h', 'i'}}
	g, err := ax25tnc.DecodeFrame(f.Encode())
	if err != nil {
		t.Fatal(err)
	}
	if g.Dst != f.Dst || g.Src != f.Src || !g.Command || len(g.Digis) != 1 || !g.Repeated[0] || !bytes.Equal(g.Info, f.Info) {
		t.Fatalf("round trip mismatch: %v", g)
	}
}

var _ net.Conn // keep net imported for readers extending the test
