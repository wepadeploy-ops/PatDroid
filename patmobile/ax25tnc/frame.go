package ax25tnc

import (
	"errors"
	"fmt"
	"strconv"
	"strings"
)

// Addr is an AX.25 address (callsign + SSID).
type Addr struct {
	Call string
	SSID uint8
}

// ParseAddr parses "N0CALL" or "N0CALL-10".
func ParseAddr(s string) (Addr, error) {
	s = strings.ToUpper(strings.TrimSpace(s))
	call, ssidStr, hasSSID := strings.Cut(s, "-")
	if call == "" || len(call) > 6 {
		return Addr{}, fmt.Errorf("invalid callsign %q", s)
	}
	for _, r := range call {
		if !(r >= 'A' && r <= 'Z' || r >= '0' && r <= '9') {
			return Addr{}, fmt.Errorf("invalid callsign %q", s)
		}
	}
	var ssid uint8
	if hasSSID {
		n, err := strconv.Atoi(ssidStr)
		if err != nil || n < 0 || n > 15 {
			return Addr{}, fmt.Errorf("invalid SSID in %q", s)
		}
		ssid = uint8(n)
	}
	return Addr{call, ssid}, nil
}

func (a Addr) String() string {
	if a.SSID == 0 {
		return a.Call
	}
	return fmt.Sprintf("%s-%d", a.Call, a.SSID)
}

// Frame types (control field with the P/F bit cleared).
const (
	ctlSABM = 0x2F
	ctlUA   = 0x63
	ctlDISC = 0x43
	ctlDM   = 0x0F
	ctlFRMR = 0x87
	ctlUI   = 0x03

	ctlRR  = 0x01
	ctlRNR = 0x05
	ctlREJ = 0x09

	pfBit   = 0x10
	pidNoL3 = 0xF0
)

// Frame is a decoded AX.25 frame.
type Frame struct {
	Dst, Src Addr
	Digis    []Addr
	Repeated []bool // H bit per digipeater
	Command  bool   // true = command, false = response (v2 C bits)
	Control  byte
	PID      byte
	Info     []byte
}

func (f *Frame) isI() bool     { return f.Control&0x01 == 0 }
func (f *Frame) isS() bool     { return f.Control&0x03 == 0x01 }
func (f *Frame) isU() bool     { return f.Control&0x03 == 0x03 }
func (f *Frame) pf() bool      { return f.Control&pfBit != 0 }
func (f *Frame) ns() int       { return int(f.Control>>1) & 7 }
func (f *Frame) nr() int       { return int(f.Control>>5) & 7 }
func (f *Frame) sType() byte   { return f.Control & 0x0F }
func (f *Frame) uType() byte   { return f.Control &^ pfBit }
func (f *Frame) hasInfo() bool { return f.isI() || f.uType() == ctlUI }

// fullyRepeated is true when the frame has passed all its digipeaters.
func (f *Frame) fullyRepeated() bool {
	for _, h := range f.Repeated {
		if !h {
			return false
		}
	}
	return true
}

func encodeAddr(out []byte, a Addr, bit7 bool, last bool) []byte {
	call := fmt.Sprintf("%-6s", a.Call)
	for i := 0; i < 6; i++ {
		out = append(out, call[i]<<1)
	}
	b := byte(0x60) | (a.SSID&0x0F)<<1
	if bit7 {
		b |= 0x80
	}
	if last {
		b |= 0x01
	}
	return append(out, b)
}

// Encode serializes the frame (no flags, no FCS: KISS TNCs add those).
func (f *Frame) Encode() []byte {
	out := make([]byte, 0, 16+7*len(f.Digis)+len(f.Info))
	out = encodeAddr(out, f.Dst, f.Command, false)
	out = encodeAddr(out, f.Src, !f.Command, len(f.Digis) == 0)
	for i, d := range f.Digis {
		h := i < len(f.Repeated) && f.Repeated[i]
		out = encodeAddr(out, d, h, i == len(f.Digis)-1)
	}
	out = append(out, f.Control)
	if f.hasInfo() {
		pid := f.PID
		if pid == 0 {
			pid = pidNoL3
		}
		out = append(out, pid)
		out = append(out, f.Info...)
	}
	return out
}

var errShort = errors.New("ax25: frame too short")

func decodeAddr(b []byte) (Addr, bool, bool) {
	var sb strings.Builder
	for i := 0; i < 6; i++ {
		c := b[i] >> 1
		if c != ' ' {
			sb.WriteByte(c)
		}
	}
	return Addr{sb.String(), (b[6] >> 1) & 0x0F}, b[6]&0x80 != 0, b[6]&0x01 != 0
}

// DecodeFrame parses a raw AX.25 frame as delivered by a KISS TNC.
func DecodeFrame(b []byte) (*Frame, error) {
	if len(b) < 15 {
		return nil, errShort
	}
	f := &Frame{}
	var dstC, srcC, last bool
	f.Dst, dstC, last = decodeAddr(b[0:7])
	if last {
		return nil, errors.New("ax25: address field ends early")
	}
	f.Src, srcC, last = decodeAddr(b[7:14])
	f.Command = dstC && !srcC
	i := 14
	for !last {
		if len(b) < i+7 || len(f.Digis) >= 8 {
			return nil, errShort
		}
		var a Addr
		var h bool
		a, h, last = decodeAddr(b[i : i+7])
		f.Digis = append(f.Digis, a)
		f.Repeated = append(f.Repeated, h)
		i += 7
	}
	if len(b) < i+1 {
		return nil, errShort
	}
	f.Control = b[i]
	i++
	if f.hasInfo() {
		if len(b) < i+1 {
			return nil, errShort
		}
		f.PID = b[i]
		f.Info = append([]byte(nil), b[i+1:]...)
	}
	return f, nil
}

func (f *Frame) String() string {
	var kind string
	switch {
	case f.isI():
		kind = fmt.Sprintf("I ns=%d nr=%d", f.ns(), f.nr())
	case f.isS():
		kind = map[byte]string{ctlRR: "RR", ctlRNR: "RNR", ctlREJ: "REJ"}[f.sType()]
		kind += fmt.Sprintf(" nr=%d", f.nr())
	default:
		kind = map[byte]string{ctlSABM: "SABM", ctlUA: "UA", ctlDISC: "DISC", ctlDM: "DM", ctlFRMR: "FRMR", ctlUI: "UI"}[f.uType()]
	}
	cr := "R"
	if f.Command {
		cr = "C"
	}
	pf := ""
	if f.pf() {
		pf = " P/F"
	}
	return fmt.Sprintf("%s>%s %s(%s%s) len=%d", f.Src, f.Dst, kind, cr, pf, len(f.Info))
}
