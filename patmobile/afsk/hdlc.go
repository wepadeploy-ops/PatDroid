// Package afsk is a 1200 baud Bell 202 AFSK packet modem in software, for
// running AX.25 over a plain USB sound card (CM108/CM119/AIOC) without a
// hardware TNC.
//
//	PCM in  ─▶ demod (tone correlators, per-tone AGC, DPLL) ─▶ NRZI ─▶ HDLC ─▶ FCS ─▶ frames
//	frames ─▶ FCS ─▶ HDLC (bit stuffing, flags) ─▶ NRZI ─▶ phase-continuous AFSK ─▶ PCM out
//
// Towards the AX.25 stack it looks like a KISS TNC (see KissStream), so
// ax25tnc can use it unchanged. Only the standard library is used.
package afsk

// fcs computes the AX.25 / X.25 frame check sequence (CRC-16-CCITT,
// reflected, init 0xFFFF, inverted). It is sent low byte first.
func fcs(b []byte) uint16 {
	crc := uint16(0xFFFF)
	for _, v := range b {
		crc ^= uint16(v)
		for i := 0; i < 8; i++ {
			if crc&1 != 0 {
				crc = crc>>1 ^ 0x8408
			} else {
				crc >>= 1
			}
		}
	}
	return ^crc
}

const (
	minFrame = 15 + 2 // 2 addresses + control, plus FCS
	maxFrame = 400    // longest plausible AX.25 frame with FCS
)

// hdlcRx turns a stream of NRZI-decoded bits into frames.
type hdlcRx struct {
	ones   int  // consecutive 1 bits
	acc    byte // byte being assembled, LSB first
	nbits  int
	buf    []byte
	synced bool // a flag has been seen since the last abort

	sinceFlag   int  // bits since the last flag
	flagRun     int  // flags seen back to back
	dcd         bool // carrier (packet) detect
	emit        func(frame []byte)
	fcsFailures int
}

func (h *hdlcRx) bit(b bool) {
	h.sinceFlag++
	if h.sinceFlag > maxFrame*10 { // far longer than any frame without a flag
		h.dcd = false
	}
	if b {
		h.ones++
		if h.ones > 6 { // seven 1s in a row: abort / idle channel
			h.reset()
			h.synced = false
			h.dcd = false
			h.flagRun = 0
			return
		}
		h.push(1)
		return
	}
	switch h.ones {
	case 6: // 01111110: flag
		h.ones = 0
		h.flag()
		return
	case 5: // stuffed zero
		h.ones = 0
		return
	}
	h.ones = 0
	h.push(0)
}

func (h *hdlcRx) push(v byte) {
	if !h.synced {
		return
	}
	h.acc = h.acc>>1 | v<<7
	h.nbits++
	if h.nbits == 8 {
		if len(h.buf) >= maxFrame {
			h.reset()
			h.synced = false
			return
		}
		h.buf = append(h.buf, h.acc)
		h.nbits = 0
	}
}

func (h *hdlcRx) flag() {
	// The flag's leading 0 and six 1s were pushed as data: 7 stray bits.
	if h.synced && h.nbits == 7 && len(h.buf) >= minFrame {
		n := len(h.buf)
		got := uint16(h.buf[n-2]) | uint16(h.buf[n-1])<<8
		if fcs(h.buf[:n-2]) == got {
			h.dcd = true
			if h.emit != nil {
				h.emit(append([]byte(nil), h.buf[:n-2]...))
			}
		} else {
			h.fcsFailures++
		}
	}
	if h.sinceFlag == 8 {
		h.flagRun++
		if h.flagRun >= 2 {
			h.dcd = true // preamble: several flags back to back
		}
	} else {
		h.flagRun = 0
	}
	h.sinceFlag = 0
	h.synced = true
	h.reset()
}

func (h *hdlcRx) reset() {
	h.buf = h.buf[:0]
	h.acc, h.nbits = 0, 0
}

// hdlcTx serializes frames to bits, with flags and bit stuffing.
type hdlcTx struct {
	ones int
	out  func(bit bool)
}

func (h *hdlcTx) flag() {
	for i := 0; i < 8; i++ {
		h.out(0x7E>>i&1 == 1)
	}
	h.ones = 0
}

func (h *hdlcTx) byte(v byte) {
	for i := 0; i < 8; i++ {
		b := v>>i&1 == 1
		h.out(b)
		if !b {
			h.ones = 0
			continue
		}
		h.ones++
		if h.ones == 5 {
			h.out(false)
			h.ones = 0
		}
	}
}

// frame sends one frame plus its FCS (no surrounding flags).
func (h *hdlcTx) frame(f []byte) {
	for _, v := range f {
		h.byte(v)
	}
	c := fcs(f)
	h.byte(byte(c))
	h.byte(byte(c >> 8))
}
