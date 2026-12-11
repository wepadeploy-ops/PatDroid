package afsk

import (
	"bytes"
	"math"
	"math/rand"
	"testing"
)

func TestFCS(t *testing.T) {
	// Standard check value for CRC-16/X-25.
	if got := fcs([]byte("123456789")); got != 0x906E {
		t.Fatalf("fcs = %04x, want 906e", got)
	}
}

func randFrames(r *rand.Rand, n int) [][]byte {
	out := make([][]byte, n)
	for i := range out {
		f := make([]byte, 17+r.Intn(260))
		r.Read(f)
		// Bias some frames toward bit-stuffing and KISS escape patterns.
		if i%3 == 0 {
			for j := range f {
				if r.Intn(2) == 0 {
					f[j] = []byte{0xFF, 0x7E, 0xC0, 0xDB, 0x3F}[r.Intn(5)]
				}
			}
		}
		out[i] = f
	}
	return out
}

type channel struct {
	noise   float64 // gaussian sigma, fraction of full scale
	deemph  float64 // one-pole low-pass coefficient (FM de-emphasis twist), 0 = off
	preemph bool    // first difference (pre-emphasis twist)
	r       *rand.Rand
	lp, px  float64
}

func (c *channel) apply(pcm []byte) []byte {
	out := make([]byte, len(pcm))
	for i := 0; i+1 < len(pcm); i += 2 {
		x := float64(int16(uint16(pcm[i])|uint16(pcm[i+1])<<8)) / 32768
		if c.preemph {
			x, c.px = 1.5*(x-0.7*c.px), x
		}
		if c.deemph > 0 {
			c.lp += c.deemph * (x - c.lp)
			x = c.lp * 1.5
		}
		x += c.r.NormFloat64() * c.noise
		x = math.Max(-1, math.Min(1, x))
		v := int16(x * 32767)
		out[i], out[i+1] = byte(v), byte(uint16(v)>>8)
	}
	return out
}

// air renders each frame as its own transmission with gaps between, runs
// it through ch, and decodes it at rxRate in 20 ms chunks.
func air(t *testing.T, txRate, rxRate int, frames [][]byte, ch *channel) [][]byte {
	t.Helper()
	var pcm []byte
	gap := make([]byte, 2*rxRate/10) // 100 ms
	pcm = append(pcm, gap...)
	for _, f := range frames {
		pcm = append(pcm, burst(txRate, 0.5, 100, 30, [][]byte{f})...)
		pcm = append(pcm, gap...)
	}
	pcm = ch.apply(pcm)
	var got [][]byte
	d := newDemod(rxRate, func(f []byte) { got = append(got, f) })
	chunk := 2 * rxRate / 50
	for i := 0; i < len(pcm); i += chunk {
		d.feed(pcm[i:min(i+chunk, len(pcm))])
	}
	return got
}

func countMatches(want, got [][]byte) int {
	n, j := 0, 0
	for _, w := range want {
		for k := j; k < len(got); k++ {
			if bytes.Equal(w, got[k]) {
				n++
				j = k + 1
				break
			}
		}
	}
	return n
}

func TestLoopbackRates(t *testing.T) {
	for _, rate := range []int{48000, 44100, 22050, 16000, 8000} {
		r := rand.New(rand.NewSource(int64(rate)))
		frames := randFrames(r, 40)
		got := air(t, rate, rate, frames, &channel{r: r})
		if n := countMatches(frames, got); n != len(frames) || len(got) != len(frames) {
			t.Errorf("%d Hz: decoded %d/%d (%d emitted)", rate, n, len(frames), len(got))
		}
	}
}

func TestLoopbackImpaired(t *testing.T) {
	cases := []struct {
		name   string
		ch     channel
		txRate int
		minPct int
	}{
		{"noise", channel{noise: 0.15}, 48000, 95},
		{"heavy noise", channel{noise: 0.30}, 48000, 60},
		{"de-emphasis twist + noise", channel{noise: 0.10, deemph: 0.25}, 48000, 95},
		{"pre-emphasis twist + noise", channel{noise: 0.10, preemph: true}, 48000, 95},
		{"clock drift 300 ppm", channel{noise: 0.05}, 48014, 95},
	}
	for _, c := range cases {
		r := rand.New(rand.NewSource(7))
		c.ch.r = r
		frames := randFrames(r, 60)
		got := air(t, c.txRate, 48000, frames, &c.ch)
		n := countMatches(frames, got)
		pct := n * 100 / len(frames)
		t.Logf("%-28s decoded %d/%d (%d%%)", c.name, n, len(frames), pct)
		if pct < c.minPct {
			t.Errorf("%s: %d%% decoded, want >= %d%%", c.name, pct, c.minPct)
		}
		if len(got) != n {
			t.Errorf("%s: %d frames emitted that were never sent", c.name, len(got)-n)
		}
	}
}

func TestDCD(t *testing.T) {
	d := newDemod(48000, nil)
	r := rand.New(rand.NewSource(3))
	noise := (&channel{noise: 0.2, r: r}).apply(make([]byte, 2*48000))
	d.feed(noise)
	if d.hdlc.dcd {
		t.Fatal("DCD on pure noise")
	}
	pcm := burst(48000, 0.5, 300, 30, nil)
	d.feed(pcm[:len(pcm)/2]) // middle of the preamble
	if !d.hdlc.dcd {
		t.Fatal("no DCD during preamble flags")
	}
	d.feed(noise)
	if d.hdlc.dcd {
		t.Fatal("DCD stuck after carrier dropped")
	}
}
