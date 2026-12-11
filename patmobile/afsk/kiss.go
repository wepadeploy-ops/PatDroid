package afsk

import (
	"context"
	"io"
)

// KISS framing constants (port 0 only).
const (
	fend, fesc, tfend, tfesc = 0xC0, 0xDB, 0xDC, 0xDD
	kissData, kissTxDelay    = 0x00, 0x01
	kissPersist, kissSlot    = 0x02, 0x03
)

// KissStream presents the modem as a KISS TNC byte stream, so a KISS
// client (ax25tnc.NewKissStream) can drive it. Close stops the stream.
func (m *Modem) KissStream(ctx context.Context) io.ReadWriteCloser {
	ctx, cancel := context.WithCancel(ctx)
	pr, pw := io.Pipe()
	go func() {
		defer pw.Close()
		for {
			select {
			case <-ctx.Done():
				return
			case f := <-m.rx:
				if _, err := pw.Write(kissEncode(f)); err != nil {
					return
				}
			}
		}
	}()
	return &kissStream{m: m, r: pr, cancel: cancel}
}

type kissStream struct {
	m      *Modem
	r      *io.PipeReader
	cancel context.CancelFunc

	buf          []byte
	inFrame, esc bool
}

func (k *kissStream) Read(p []byte) (int, error) { return k.r.Read(p) }

func (k *kissStream) Close() error {
	k.cancel()
	return k.r.Close()
}

// Write decodes KISS frames from the client.
func (k *kissStream) Write(p []byte) (int, error) {
	for _, b := range p {
		switch {
		case b == fend:
			if k.inFrame && len(k.buf) > 0 {
				k.command(k.buf[0], k.buf[1:])
			}
			k.buf = k.buf[:0]
			k.inFrame, k.esc = true, false
		case !k.inFrame:
		case k.esc:
			switch b {
			case tfend:
				k.buf = append(k.buf, fend)
			case tfesc:
				k.buf = append(k.buf, fesc)
			}
			k.esc = false
		case b == fesc:
			k.esc = true
		default:
			if len(k.buf) < maxFrame+1 {
				k.buf = append(k.buf, b)
			}
		}
	}
	return len(p), nil
}

func (k *kissStream) command(cmd byte, payload []byte) {
	if cmd>>4 != 0 { // other KISS ports
		return
	}
	switch cmd & 0x0F {
	case kissData:
		k.m.Send(payload)
	case kissTxDelay:
		if len(payload) == 1 {
			k.m.SetTxDelay(int(payload[0]) * 10)
		}
	}
	// Persist / slot time: the modem's own CSMA settings are used.
}

func kissEncode(frame []byte) []byte {
	out := make([]byte, 0, len(frame)+8)
	out = append(out, fend, kissData)
	for _, b := range frame {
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
