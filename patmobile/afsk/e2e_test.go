package afsk_test

// End-to-end: Pat's own AGWPE client (wl2k-go) on two stations, each with
// the ax25tnc stack driving an AFSK modem, connected by an audio channel
// (PCM from one station's Transmit is fed to the other's Feed).

import (
	"bytes"
	"context"
	"crypto/rand"
	"io"
	"math"
	mrand "math/rand"
	"sync"
	"testing"
	"time"

	"github.com/example/pat-android/patmobile/afsk"
	"github.com/example/pat-android/patmobile/ax25tnc"
	"github.com/la5nta/wl2k-go/transport/ax25/agwpe"
)

const (
	rate  = 48000
	block = 2 * rate / 50 // 20 ms of 16-bit mono
)

// receiver is one station's radio receiver: it delivers audio to the
// modem in real time, 20 ms at a time, like AudioRecord does. Whatever
// the other station transmits is queued "on air"; otherwise it is noise.
type receiver struct {
	mu    sync.Mutex
	air   []byte
	r     *mrand.Rand
	noise float64
	m     *afsk.Modem
}

func (rx *receiver) run(ctx context.Context) {
	tick := time.NewTicker(20 * time.Millisecond)
	defer tick.Stop()
	buf := make([]byte, block)
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
		rx.mu.Lock()
		n := copy(buf, rx.air)
		rx.air = rx.air[n:]
		rx.mu.Unlock()
		clear(buf[n:])
		for i := 0; i+1 < len(buf); i += 2 {
			x := float64(int16(uint16(buf[i])|uint16(buf[i+1])<<8))/32768 + rx.r.NormFloat64()*rx.noise
			v := int16(math.Max(-1, math.Min(1, x)) * 32767)
			buf[i], buf[i+1] = byte(v), byte(uint16(v)>>8)
		}
		rx.m.Feed(buf)
	}
}

// transmitTo returns a Transmit func that puts audio on the air for peer
// and, like the Android side, returns once the burst has been played.
func transmitTo(peer **receiver) func([]byte) error {
	return func(pcm []byte) error {
		p := *peer
		p.mu.Lock()
		p.air = append(p.air, pcm...)
		p.mu.Unlock()
		time.Sleep(time.Duration(len(pcm)/2) * time.Second / rate)
		return nil
	}
}

func station(t *testing.T, ctx context.Context, m *afsk.Modem) string {
	t.Helper()
	go m.Run(ctx)
	// Real 1200 baud timing: T1 scales with the airtime of outstanding frames.
	tnc := ax25tnc.NewTNC(ax25tnc.NewKissStream(m.KissStream(ctx)), ax25tnc.Config{
		Paclen: 128, Window: 4, Frack: time.Second, Baud: 1200, Retries: 10,
	})
	go tnc.Run(ctx)
	srv, err := ax25tnc.ListenAGWPE("127.0.0.1:0", tnc)
	if err != nil {
		t.Fatal(err)
	}
	go srv.Serve(ctx)
	for i := 0; i < 50 && !tnc.TNCConnected(); i++ {
		time.Sleep(10 * time.Millisecond)
	}
	return srv.Addr().String()
}

func TestE2EOverAudio(t *testing.T) {
	if testing.Short() {
		t.Skip("runs in real time at 1200 baud (~45 s)")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var rxA, rxB *receiver
	cfg := afsk.Config{TxDelayMs: 150}
	ca, cb := cfg, cfg
	ca.Transmit, cb.Transmit = transmitTo(&rxB), transmitTo(&rxA)
	ma, mb := afsk.New(ca), afsk.New(cb)
	rxA = &receiver{r: mrand.New(mrand.NewSource(1)), noise: 0.08, m: ma}
	rxB = &receiver{r: mrand.New(mrand.NewSource(2)), noise: 0.08, m: mb}
	go rxA.run(ctx)
	go rxB.run(ctx)
	addrA, addrB := station(t, ctx, ma), station(t, ctx, mb)

	// About 10 s of airtime each way at 1200 baud.
	const size = 1200
	up, down := make([]byte, size), make([]byte, size)
	rand.Read(up)
	rand.Read(down)

	tncB, err := agwpe.OpenTCP(addrB)
	if err != nil {
		t.Fatal(err)
	}
	defer tncB.Close()
	portB, err := tncB.RegisterPort(0, "N0BBB-10")
	if err != nil {
		t.Fatal(err)
	}
	ln, err := portB.Listen()
	if err != nil {
		t.Fatal(err)
	}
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
		_, err = c.Write(down)
		serverErr <- err
		for {
			if _, err := c.Read(buf); err != nil {
				return
			}
		}
	}()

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
		t.Fatalf("dial over audio: %v (A: %s; B: %s)", err, ma.Status(), mb.Status())
	}
	start := time.Now()
	if _, err := conn.Write(up); err != nil {
		t.Fatal(err)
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
		t.Fatal("downlink mismatch")
	}
	if err := <-serverErr; err != nil {
		t.Fatalf("server: %v", err)
	}
	conn.Close()
	t.Logf("%d bytes each way in %v; A: %s; B: %s", size, time.Since(start).Round(time.Millisecond), ma.Status(), mb.Status())
}
