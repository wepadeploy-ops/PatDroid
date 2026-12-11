package afsk

import (
	"context"
	"fmt"
	"math/rand"
	"sync"
	"sync/atomic"
	"time"
)

// Config sets up a Modem. Zero values get defaults.
type Config struct {
	InRate, OutRate int     // PCM sample rates (default 48000)
	Level           float64 // TX amplitude, 0..1 of full scale (default 0.5)
	TxDelayMs       int     // flags sent before data while the radio keys up (default 300)
	TxTailMs        int     // flags after the data (default 60)
	Persist         int     // p-persistence, 0..255 (default 63)
	SlotTimeMs      int     // CSMA slot time (default 100)
	MaxBurstMs      int     // longest single transmission (default 8000)

	// Transmit plays one burst of PCM (16-bit LE mono at OutRate) with the
	// transmitter keyed, and returns once it has been played. Called from
	// the modem's own goroutine, one burst at a time.
	Transmit func(pcm []byte) error

	// Monitor, if set, sees every frame heard (tx=false) or about to be
	// sent (tx=true). Must not block.
	Monitor func(tx bool, frame []byte)
}

func (c *Config) defaults() {
	if c.InRate <= 0 {
		c.InRate = 48000
	}
	if c.OutRate <= 0 {
		c.OutRate = 48000
	}
	if c.Level <= 0 || c.Level > 1 {
		c.Level = 0.5
	}
	if c.TxDelayMs <= 0 {
		c.TxDelayMs = 300
	}
	if c.TxTailMs <= 0 {
		c.TxTailMs = 60
	}
	if c.Persist <= 0 || c.Persist > 255 {
		c.Persist = 63
	}
	if c.SlotTimeMs <= 0 {
		c.SlotTimeMs = 100
	}
	if c.MaxBurstMs <= 0 {
		c.MaxBurstMs = 8000
	}
}

// rxMuteAfterTx ignores received audio briefly after transmitting, while
// the radio switches back to receive and buffered audio drains.
const rxMuteAfterTx = 150 * time.Millisecond

// Modem is a half-duplex AFSK1200 packet modem.
type Modem struct {
	cfg Config

	rxMu  sync.Mutex
	dem   *demod
	rx    chan []byte
	level atomic.Uint32 // peak RX level, percent, of the last fed block

	txq       chan []byte
	muteUntil atomic.Int64 // unix nanos; RX is ignored until then
	txDelayMs atomic.Int32
	dcd       atomic.Bool

	heard, sent, txErrs atomic.Int64
}

// New creates a modem. Call Run to start transmitting and Feed with
// received audio.
func New(cfg Config) *Modem {
	cfg.defaults()
	m := &Modem{
		cfg: cfg,
		rx:  make(chan []byte, 64),
		txq: make(chan []byte, 64),
	}
	m.txDelayMs.Store(int32(cfg.TxDelayMs))
	m.dem = newDemod(cfg.InRate, func(f []byte) {
		m.heard.Add(1)
		if cfg.Monitor != nil {
			cfg.Monitor(false, f)
		}
		select {
		case m.rx <- f:
		default: // stack not keeping up: drop, AX.25 will retry
		}
	})
	return m
}

// Frames delivers received AX.25 frames (without FCS).
func (m *Modem) Frames() <-chan []byte { return m.rx }

// Feed hands received 16-bit LE mono PCM at InRate to the demodulator.
// The slice is not retained.
func (m *Modem) Feed(pcm []byte) {
	m.rxMu.Lock()
	defer m.rxMu.Unlock()
	m.dem.peak = 0
	if time.Now().UnixNano() < m.muteUntil.Load() {
		m.dem.hdlc.dcd = false
		m.dcd.Store(false)
		return
	}
	m.dem.feed(pcm)
	m.level.Store(uint32(min(m.dem.peak*100, 100)))
	m.dcd.Store(m.dem.hdlc.dcd)
}

// Send queues an AX.25 frame (without FCS) for transmission.
func (m *Modem) Send(frame []byte) bool {
	select {
	case m.txq <- append([]byte(nil), frame...):
		return true
	default:
		return false
	}
}

// SetTxDelay changes the key-up delay (e.g. from a KISS TXDELAY command).
func (m *Modem) SetTxDelay(ms int) {
	if ms > 0 {
		m.txDelayMs.Store(int32(ms))
	}
}

// Busy reports whether a packet signal is being received (carrier detect).
func (m *Modem) Busy() bool { return m.dcd.Load() }

// Status is a short human-readable summary for the UI.
func (m *Modem) Status() string {
	s := fmt.Sprintf("RX level %d%% · heard %d · sent %d", m.level.Load(), m.heard.Load(), m.sent.Load())
	if m.dcd.Load() {
		s += " · receiving"
	}
	if n := m.txErrs.Load(); n > 0 {
		s += fmt.Sprintf(" · TX errors %d", n)
	}
	return s
}

// Run transmits queued frames until ctx ends, using p-persistent CSMA so
// it does not key up over another station.
func (m *Modem) Run(ctx context.Context) {
	rnd := rand.New(rand.NewSource(time.Now().UnixNano()))
	slot := time.Duration(m.cfg.SlotTimeMs) * time.Millisecond
	var carry []byte // frame that did not fit in the previous burst
	for {
		first := carry
		carry = nil
		if first == nil {
			select {
			case <-ctx.Done():
				return
			case first = <-m.txq:
			}
		}
		// Wait for a clear channel, then transmit with probability p per slot.
		for {
			if ctx.Err() != nil {
				return
			}
			if !m.Busy() && rnd.Intn(256) <= m.cfg.Persist {
				break
			}
			sleep(ctx, slot)
		}
		// Send everything queued (up to the burst limit) in one key-up.
		txd, tail := int(m.txDelayMs.Load()), m.cfg.TxTailMs
		frames := [][]byte{first}
	more:
		for {
			select {
			case f := <-m.txq:
				if airtimeMs(txd, tail, append(frames, f)) > m.cfg.MaxBurstMs {
					carry = f
					break more
				}
				frames = append(frames, f)
			default:
				break more
			}
		}
		if m.cfg.Monitor != nil {
			for _, f := range frames {
				m.cfg.Monitor(true, f)
			}
		}
		pcm := burst(m.cfg.OutRate, m.cfg.Level, txd, tail, frames)
		m.muteUntil.Store(time.Now().Add(time.Hour).UnixNano())
		err := m.cfg.Transmit(pcm)
		m.muteUntil.Store(time.Now().Add(rxMuteAfterTx).UnixNano())
		if err != nil {
			m.txErrs.Add(1)
		} else {
			m.sent.Add(int64(len(frames)))
		}
	}
}

func sleep(ctx context.Context, d time.Duration) {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}
