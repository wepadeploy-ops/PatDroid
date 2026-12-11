package afsk

import "math"

const (
	baud      = 1200.0
	markHz    = 1200.0
	spaceHz   = 2200.0
	targetFs  = 11000 // decimate to roughly this rate (about 9-10 samples per bit)
	maxInRate = 192000
)

// demod is a Bell 202 demodulator: DC block, decimation, sliding-window
// I/Q correlators for mark and space, a separate AGC per tone so FM
// pre/de-emphasis "twist" does not bias decisions, and a DPLL that
// recovers the bit clock from tone transitions (the approach Direwolf
// uses). Not safe for concurrent use.
type demod struct {
	dec    int     // decimation factor
	fs     float64 // rate after decimation
	decAcc float64
	decN   int

	dcX, dcY float64 // DC blocker state

	n                  int // correlator window, samples
	ring               []complex128
	ringS              []complex128
	pos                int
	sumM, sumS         complex128
	phM, phS           float64 // oscillator phases (radians)
	stepM, stepS       float64
	pkM, vlM, pkS, vlS float64 // AGC envelopes
	attack, decay      float64
	prevD              float64
	pll, pllStep       int32
	prevTone           bool
	hdlc               hdlcRx

	// level metering: peak |sample| over the last block, 0..1
	peak float64
}

func newDemod(inRate int, emit func([]byte)) *demod {
	if inRate <= 0 || inRate > maxInRate {
		inRate = 48000
	}
	dec := inRate / targetFs
	if dec < 1 {
		dec = 1
	}
	fs := float64(inRate) / float64(dec)
	n := int(math.Round(fs / baud))
	d := &demod{
		dec: dec, fs: fs, n: n,
		ring:    make([]complex128, n),
		ringS:   make([]complex128, n),
		stepM:   2 * math.Pi * markHz / fs,
		stepS:   2 * math.Pi * spaceHz / fs,
		attack:  0.70,
		decay:   1 / (0.25 * fs), // envelopes relax over ~250 ms
		pllStep: int32(math.Round(math.Ldexp(baud/fs, 32))),
	}
	d.hdlc.emit = emit
	return d
}

// feed processes 16-bit little-endian mono PCM.
func (d *demod) feed(pcm []byte) {
	for i := 0; i+1 < len(pcm); i += 2 {
		x := float64(int16(uint16(pcm[i])|uint16(pcm[i+1])<<8)) / 32768
		if a := math.Abs(x); a > d.peak {
			d.peak = a
		}
		// Boxcar anti-alias filter + decimation.
		d.decAcc += x
		d.decN++
		if d.decN < d.dec {
			continue
		}
		s := d.decAcc / float64(d.dec)
		d.decAcc, d.decN = 0, 0
		d.sample(s)
	}
}

func (d *demod) sample(x float64) {
	// DC blocker: the space correlator window is not a whole number of
	// cycles, so a DC offset would leak into it.
	y := x - d.dcX + 0.995*d.dcY
	d.dcX, d.dcY = x, y

	m := complex(y*math.Cos(d.phM), -y*math.Sin(d.phM))
	s := complex(y*math.Cos(d.phS), -y*math.Sin(d.phS))
	d.phM = math.Mod(d.phM+d.stepM, 2*math.Pi)
	d.phS = math.Mod(d.phS+d.stepS, 2*math.Pi)

	d.sumM += m - d.ring[d.pos]
	d.sumS += s - d.ringS[d.pos]
	d.ring[d.pos], d.ringS[d.pos] = m, s
	d.pos = (d.pos + 1) % d.n

	am := agc(cabs(d.sumM), &d.pkM, &d.vlM, d.attack, d.decay)
	as := agc(cabs(d.sumS), &d.pkS, &d.vlS, d.attack, d.decay)
	v := am - as // > 0: mark

	// DPLL: sample the bit when the phase accumulator wraps; nudge the
	// phase toward zero at every tone transition. Lock harder while a
	// packet is being received.
	prev := d.pll
	d.pll += d.pllStep // wraps (two's complement) by design
	if prev > 0 && d.pll < 0 {
		tone := v > 0
		d.hdlc.bit(tone == d.prevTone) // NRZI: no change = 1
		d.prevTone = tone
	}
	if (v > 0) != (d.prevD > 0) {
		inertia := 0.50
		if d.hdlc.dcd {
			inertia = 0.74
		}
		d.pll = int32(float64(d.pll) * inertia)
	}
	d.prevD = v
}

func cabs(c complex128) float64 { return math.Hypot(real(c), imag(c)) }

// agc scales in to about -0.5..0.5 between a fast-attack/slow-decay peak
// and valley tracker.
func agc(in float64, peak, valley *float64, attack, decay float64) float64 {
	if in >= *peak {
		*peak = in*attack + *peak*(1-attack)
	} else {
		*peak = in*decay + *peak*(1-decay)
	}
	if in <= *valley {
		*valley = in*attack + *valley*(1-attack)
	} else {
		*valley = in*decay + *valley*(1-decay)
	}
	if *peak > *valley {
		return (in - 0.5*(*peak+*valley)) / (*peak - *valley)
	}
	return 0
}
