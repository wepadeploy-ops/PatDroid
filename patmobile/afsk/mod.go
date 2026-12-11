package afsk

import "math"

// modulator renders bits as phase-continuous AFSK, 16-bit LE mono PCM.
type modulator struct {
	rate  float64
	amp   float64 // 0..1 of full scale
	phase float64 // cycles, 0..1
	acc   float64 // fractional samples carried between bits
	mark  bool    // current tone (NRZI state)
	out   []byte
}

func newModulator(rate int, level float64) *modulator {
	return &modulator{rate: float64(rate), amp: level, mark: true}
}

func (m *modulator) tone(hz float64) {
	m.acc += m.rate / baud
	n := int(m.acc)
	m.acc -= float64(n)
	step := hz / m.rate
	for i := 0; i < n; i++ {
		v := int16(math.Round(32767 * m.amp * math.Sin(2*math.Pi*m.phase)))
		m.out = append(m.out, byte(v), byte(uint16(v)>>8))
		m.phase += step
		if m.phase >= 1 {
			m.phase--
		}
	}
}

// bit sends one data bit with NRZI coding: a 0 changes the tone.
func (m *modulator) bit(b bool) {
	if !b {
		m.mark = !m.mark
	}
	if m.mark {
		m.tone(markHz)
	} else {
		m.tone(spaceHz)
	}
}

// silence appends d samples of silence (lets the final tone end cleanly).
func (m *modulator) silence(samples int) {
	m.out = append(m.out, make([]byte, 2*samples)...)
}

// burst renders one transmission: txDelay worth of flags, the frames
// separated by flags, and a short tail of flags.
func burst(rate int, level float64, txDelayMs, tailMs int, frames [][]byte) []byte {
	m := newModulator(rate, level)
	h := hdlcTx{out: m.bit}
	flags := func(ms int) {
		n := int(math.Ceil(float64(ms) * baud / 8 / 1000))
		for i := 0; i < max(n, 1); i++ {
			h.flag()
		}
	}
	flags(txDelayMs)
	for _, f := range frames {
		h.frame(f)
		h.flag()
	}
	flags(tailMs)
	m.silence(rate / 100) // 10 ms
	return m.out
}

// airtimeMs is how long a burst of these frames lasts.
func airtimeMs(txDelayMs, tailMs int, frames [][]byte) int {
	bits := 0
	for _, f := range frames {
		bits += (len(f)+2)*8*6/5 + 8 // worst-case stuffing + separating flag
	}
	return txDelayMs + tailMs + bits*1000/int(baud) + 10
}
