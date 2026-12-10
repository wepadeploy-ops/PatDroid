package rigctl_test

// Uses Pat's own hamlib TCP client (wl2k-go) against the shim.

import (
	"context"
	"sync"
	"testing"
	"time"

	"github.com/example/pat-android/patmobile/rigctl"
	"github.com/la5nta/wl2k-go/rigcontrol/hamlib"
)

type fakeRadio struct {
	mu    sync.Mutex
	keyed bool
	log   []bool
}

func (r *fakeRadio) set(on bool) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.keyed = on
	r.log = append(r.log, on)
	return nil
}
func (r *fakeRadio) isKeyed() bool { r.mu.Lock(); defer r.mu.Unlock(); return r.keyed }

func start(t *testing.T, maxKey time.Duration) (*fakeRadio, string, context.CancelFunc) {
	radio := &fakeRadio{}
	s, err := rigctl.Listen("127.0.0.1:0", radio.set, maxKey)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go s.Serve(ctx)
	return radio, s.Addr().String(), cancel
}

func TestPatClientPTTAndFreq(t *testing.T) {
	radio, addr, cancel := start(t, 10*time.Second)
	defer cancel()

	rig, err := hamlib.OpenTCP(addr)
	if err != nil {
		t.Fatal(err)
	}
	defer rig.Close()
	if err := rig.Ping(); err != nil {
		t.Fatalf("ping: %v", err)
	}
	vfo := rig.CurrentVFO()
	if err := vfo.SetFreq(144_930_000); err != nil {
		t.Fatal(err)
	}
	if f, err := vfo.GetFreq(); err != nil || f != 144_930_000 {
		t.Fatalf("freq = %d, %v", f, err)
	}
	if err := vfo.SetPTT(true); err != nil {
		t.Fatal(err)
	}
	if on, _ := vfo.GetPTT(); !on || !radio.isKeyed() {
		t.Fatal("expected keyed")
	}
	if err := vfo.SetPTT(false); err != nil {
		t.Fatal(err)
	}
	if on, _ := vfo.GetPTT(); on || radio.isKeyed() {
		t.Fatal("expected unkeyed")
	}
	if _, err := rig.VFOA(); err != hamlib.ErrNotVFOMode {
		t.Fatalf("VFOA: want ErrNotVFOMode, got %v", err)
	}
}

func TestUnkeyWhenClientDisconnects(t *testing.T) {
	radio, addr, cancel := start(t, 10*time.Second)
	defer cancel()
	rig, _ := hamlib.OpenTCP(addr)
	if err := rig.CurrentVFO().SetPTT(true); err != nil {
		t.Fatal(err)
	}
	rig.Close()
	deadline := time.Now().Add(2 * time.Second)
	for radio.isKeyed() && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if radio.isKeyed() {
		t.Fatal("PTT still keyed after client disconnect")
	}
}

func TestWatchdog(t *testing.T) {
	radio, addr, cancel := start(t, 200*time.Millisecond)
	defer cancel()
	rig, _ := hamlib.OpenTCP(addr)
	defer rig.Close()
	rig.CurrentVFO().SetPTT(true)
	time.Sleep(400 * time.Millisecond)
	if radio.isKeyed() {
		t.Fatal("watchdog did not release PTT")
	}
}

func TestUnkeyOnShutdown(t *testing.T) {
	radio, addr, cancel := start(t, 10*time.Second)
	rig, _ := hamlib.OpenTCP(addr)
	defer rig.Close()
	rig.CurrentVFO().SetPTT(true)
	cancel()
	time.Sleep(100 * time.Millisecond)
	if radio.isKeyed() {
		t.Fatal("PTT still keyed after shutdown")
	}
}
