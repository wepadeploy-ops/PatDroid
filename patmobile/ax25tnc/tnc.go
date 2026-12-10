package ax25tnc

import (
	"context"
	"errors"
	"log"
	"os"
	"strconv"
	"sync"
	"time"
)

// Config holds AX.25 link parameters. Zero values get sensible defaults
// for 1200 baud VHF packet.
type Config struct {
	Paclen  int           // max I-frame info length (default 128)
	Window  int           // k, max outstanding I-frames, 1..7 (default 4)
	Retries int           // N2 (default 10)
	Frack   time.Duration // base T1 (default 3s); scaled by digis and airtime
	Baud    int           // on-air bit rate, used to scale T1 (default 1200)
	T2      time.Duration // delayed-ack timer (default 300ms)
	T3      time.Duration // idle link poll (default 3m)
}

func (c *Config) defaults() {
	if c.Paclen <= 0 || c.Paclen > 256 {
		c.Paclen = 128
	}
	if c.Window <= 0 || c.Window > 7 {
		c.Window = 4
	}
	if c.Retries <= 0 {
		c.Retries = 10
	}
	if c.Frack <= 0 {
		c.Frack = 3 * time.Second
	}
	if c.Baud <= 0 {
		c.Baud = 1200
	}
	if c.T2 <= 0 {
		c.T2 = 300 * time.Millisecond
	}
	if c.T3 <= 0 {
		c.T3 = 3 * time.Minute
	}
}

// Events receives link notifications. Implementations must not block:
// they are called with the TNC lock held.
type Events interface {
	linkConnected(l *Link, inbound bool)
	linkDisconnected(l *Link, reason string)
	linkData(l *Link, info []byte)
}

type linkKey struct{ local, remote Addr }

// TNC is the software TNC: AX.25 links over one KISS port.
type TNC struct {
	cfg  Config
	port *KissPort

	mu     sync.Mutex
	links  map[linkKey]*Link
	owners map[Addr]Events
}

var debug, _ = strconv.ParseBool(os.Getenv("AX25_DEBUG"))

func debugf(format string, v ...any) {
	if debug {
		log.Printf("ax25: "+format, v...)
	}
}

// NewTNC creates a TNC on port. Call Run to start it.
func NewTNC(port *KissPort, cfg Config) *TNC {
	cfg.defaults()
	return &TNC{cfg: cfg, port: port, links: map[linkKey]*Link{}, owners: map[Addr]Events{}}
}

// Run processes received frames until ctx is cancelled.
func (t *TNC) Run(ctx context.Context) {
	go t.port.writeLoop(ctx)
	t.port.run(ctx, t.receive)
	t.mu.Lock()
	for _, l := range t.links {
		l.remove("TNC stopped")
	}
	t.mu.Unlock()
}

// TNCConnected reports whether the KISS TNC is attached.
func (t *TNC) TNCConnected() bool { return t.port.Connected() }

// ---- API used by the AGWPE server --------------------------------------

func (t *TNC) register(call Addr, ev Events) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if cur, ok := t.owners[call]; ok && cur != ev {
		return false
	}
	t.owners[call] = ev
	return true
}

func (t *TNC) unregisterAll(ev Events) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for c, e := range t.owners {
		if e == ev {
			delete(t.owners, c)
		}
	}
	for _, l := range t.links {
		if l.ev == ev {
			if l.state == stConnected {
				l.sendU(ctlDISC, true, true)
			}
			l.remove("client gone")
		}
	}
}

func (t *TNC) unregister(call Addr, ev Events) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.owners[call] == ev {
		delete(t.owners, call)
	}
}

var errBusy = errors.New("link already exists")

func (t *TNC) connect(local, remote Addr, digis []Addr, ev Events) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	key := linkKey{local, remote}
	if _, ok := t.links[key]; ok {
		return errBusy
	}
	l := &Link{t: t, local: local, remote: remote, path: digis, ev: ev, state: stConnecting}
	t.links[key] = l
	l.reset()
	l.sendU(ctlSABM, true, true)
	l.startT1()
	return nil
}

func (t *TNC) send(local, remote Addr, data []byte) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	l := t.links[linkKey{local, remote}]
	if l == nil || l.state != stConnected {
		return errors.New("not connected")
	}
	for len(data) > 0 {
		n := min(len(data), t.cfg.Paclen)
		l.queue = append(l.queue, append([]byte(nil), data[:n]...))
		data = data[n:]
	}
	l.pump()
	return nil
}

// disconnect returns false if there was no such link.
func (t *TNC) disconnect(local, remote Addr) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	l := t.links[linkKey{local, remote}]
	if l == nil {
		return false
	}
	switch l.state {
	case stConnecting:
		l.sendU(ctlDISC, true, true)
		l.remove("aborted")
	case stConnected:
		l.state = stDisconnecting
		l.queue = nil
		l.retries = 0
		l.stopT2()
		l.stopT3()
		l.sendU(ctlDISC, true, true)
		l.startT1()
	}
	return true
}

// outstanding counts queued + unacknowledged frames for one link
// (looked up in either direction, as AGWPE clients differ).
func (t *TNC) outstanding(a, b Addr) int {
	t.mu.Lock()
	defer t.mu.Unlock()
	if l := t.links[linkKey{a, b}]; l != nil {
		return l.pending()
	}
	if l := t.links[linkKey{b, a}]; l != nil {
		return l.pending()
	}
	return 0
}

func (t *TNC) outstandingAll() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	n := 0
	for _, l := range t.links {
		n += l.pending()
	}
	return n
}

func (t *TNC) activeLinks() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.links)
}

func (t *TNC) sendUI(src, dst Addr, digis []Addr, pid byte, info []byte) {
	f := &Frame{Dst: dst, Src: src, Digis: digis, Command: true, Control: ctlUI, PID: pid, Info: info}
	t.port.Send(f.Encode())
}

// ---- receive path -------------------------------------------------------

func (t *TNC) receive(raw []byte) {
	f, err := DecodeFrame(raw)
	if err != nil {
		debugf("bad frame: %v", err)
		return
	}
	if !f.fullyRepeated() {
		return // still on its way through a digipeater
	}
	t.mu.Lock()
	defer t.mu.Unlock()

	key := linkKey{local: f.Dst, remote: f.Src}
	if l := t.links[key]; l != nil {
		debugf("<- %v", f)
		l.handle(f)
		return
	}
	ev := t.owners[f.Dst]
	if ev == nil {
		return // not for us
	}
	debugf("<- %v (no link)", f)
	// Reply path is the received digipeater path reversed.
	path := make([]Addr, len(f.Digis))
	for i, d := range f.Digis {
		path[len(path)-1-i] = d
	}
	tmp := &Link{t: t, local: f.Dst, remote: f.Src, path: path}
	switch {
	case f.isU() && f.uType() == ctlSABM:
		l := tmp
		l.ev, l.state = ev, stConnected
		l.reset()
		t.links[key] = l
		l.sendU(ctlUA, f.pf(), false)
		l.startT3()
		ev.linkConnected(l, true)
	case f.isU() && f.uType() == ctlDISC:
		tmp.sendU(ctlDM, f.pf(), false)
	case (f.isI() || f.isS()) && f.Command && f.pf():
		tmp.sendU(ctlDM, true, false)
	}
}

// ---- link state machine -------------------------------------------------

const (
	stConnecting = iota + 1
	stConnected
	stDisconnecting
	stDisconnected
)

// Link is one AX.25 connection. All fields are guarded by TNC.mu.
type Link struct {
	t             *TNC
	local, remote Addr
	path          []Addr
	ev            Events

	state               int
	vs, vr, va          int
	sent                [8][]byte
	queue               [][]byte
	retries             int
	remoteBusy          bool
	rejSent             bool
	polling             bool
	ackPending          bool
	t1Gen, t2Gen, t3Gen int
	t1Running           bool
}

// Local and Remote return the link's addresses.
func (l *Link) Local() Addr  { return l.local }
func (l *Link) Remote() Addr { return l.remote }

func (l *Link) reset() {
	l.vs, l.vr, l.va = 0, 0, 0
	l.sent = [8][]byte{}
	l.retries = 0
	l.remoteBusy, l.rejSent, l.polling = false, false, false
}

func (l *Link) outstandingI() int { return (l.vs - l.va + 8) % 8 }
func (l *Link) pending() int      { return l.outstandingI() + len(l.queue) }

func (l *Link) remove(reason string) {
	l.stopT1()
	l.stopT2()
	l.stopT3()
	l.state = stDisconnected
	if l.t.links[linkKey{l.local, l.remote}] == l {
		delete(l.t.links, linkKey{l.local, l.remote})
	}
	if l.ev != nil {
		l.ev.linkDisconnected(l, reason)
	}
}

func (l *Link) xmit(f *Frame) {
	debugf("-> %v", f)
	l.t.port.Send(f.Encode())
}

func (l *Link) newFrame(ctl byte, cmd bool) *Frame {
	return &Frame{Dst: l.remote, Src: l.local, Digis: l.path, Command: cmd, Control: ctl}
}

func pfb(pf bool) byte {
	if pf {
		return pfBit
	}
	return 0
}

func (l *Link) sendU(ctl byte, pf, cmd bool) { l.xmit(l.newFrame(ctl|pfb(pf), cmd)) }

func (l *Link) sendS(typ byte, pf, cmd bool) {
	l.stopT2() // any S frame carries our N(R)
	l.xmit(l.newFrame(typ|byte(l.vr)<<5|pfb(pf), cmd))
}

func (l *Link) sendI(ns int, pf bool) {
	l.stopT2()
	f := l.newFrame(byte(ns)<<1|byte(l.vr)<<5|pfb(pf), true)
	f.PID = pidNoL3
	f.Info = l.sent[ns]
	l.xmit(f)
}

func (l *Link) handle(f *Frame) {
	switch l.state {
	case stConnecting:
		switch {
		case f.isU() && f.uType() == ctlUA:
			l.stopT1()
			l.state = stConnected
			l.reset()
			l.startT3()
			l.ev.linkConnected(l, false)
		case f.isU() && f.uType() == ctlDM:
			l.remove("busy")
		case f.isU() && f.uType() == ctlSABM: // both sides connecting at once
			l.sendU(ctlUA, f.pf(), false)
		}

	case stDisconnecting:
		switch {
		case f.isU() && (f.uType() == ctlUA || f.uType() == ctlDM):
			l.remove("")
		case f.isU() && f.uType() == ctlDISC:
			l.sendU(ctlUA, f.pf(), false)
		case (f.isI() || f.isS()) && f.Command && f.pf():
			l.sendU(ctlDM, true, false)
		}

	case stConnected:
		switch {
		case f.isI():
			l.handleI(f)
		case f.isS():
			l.handleS(f)
		case f.uType() == ctlSABM: // remote reset the link
			unacked := [][]byte{}
			for i := l.va; i != l.vs; i = (i + 1) % 8 {
				unacked = append(unacked, l.sent[i])
			}
			l.queue = append(unacked, l.queue...)
			l.reset()
			l.stopT1()
			l.sendU(ctlUA, f.pf(), false)
			l.pump()
		case f.uType() == ctlDISC:
			l.sendU(ctlUA, f.pf(), false)
			l.remove("")
		case f.uType() == ctlDM:
			l.remove("DM received")
		case f.uType() == ctlFRMR:
			l.sendU(ctlDISC, true, true)
			l.remove("FRMR received")
		}
	}
}

func (l *Link) handleI(f *Frame) {
	if !f.Command {
		return
	}
	if !l.ackNR(f.nr()) {
		return
	}
	if f.ns() == l.vr {
		l.vr = (l.vr + 1) % 8
		l.rejSent = false
		if len(f.Info) > 0 {
			l.ev.linkData(l, f.Info)
		}
		if f.pf() {
			l.sendS(ctlRR, true, false)
		} else {
			l.startT2()
		}
	} else if !l.rejSent {
		l.rejSent = true
		l.sendS(ctlREJ, f.pf(), false)
	} else if f.pf() {
		l.sendS(ctlRR, true, false)
	}
	l.pump()
}

func (l *Link) handleS(f *Frame) {
	typ := f.sType()
	l.remoteBusy = typ == ctlRNR
	if !l.ackNR(f.nr()) {
		return
	}
	if f.Command && f.pf() {
		l.sendS(ctlRR, true, false)
	}
	switch {
	case !f.Command && f.pf() && l.polling: // answer to our T1/T3 poll
		l.polling = false
		if l.outstandingI() > 0 {
			l.retransmit()
		} else {
			l.stopT1()
			l.startT3()
		}
	case typ == ctlREJ:
		l.retransmit()
	}
	l.pump()
}

// ackNR releases frames acknowledged by nr. Returns false if nr is invalid.
func (l *Link) ackNR(nr int) bool {
	if (nr-l.va+8)%8 > l.outstandingI() {
		debugf("invalid N(R) %d (va=%d vs=%d)", nr, l.va, l.vs)
		return false
	}
	acked := false
	for l.va != nr {
		l.sent[l.va] = nil
		l.va = (l.va + 1) % 8
		acked = true
	}
	if acked {
		l.retries = 0
		if !l.polling {
			if l.outstandingI() == 0 {
				l.stopT1()
				l.startT3()
			} else {
				l.startT1()
			}
		}
	}
	return true
}

func (l *Link) retransmit() {
	for i := l.va; i != l.vs; i = (i + 1) % 8 {
		l.sendI(i, false)
	}
	if l.outstandingI() > 0 {
		l.startT1()
	}
}

func (l *Link) pump() {
	for l.state == stConnected && !l.remoteBusy && !l.polling &&
		l.outstandingI() < l.t.cfg.Window && len(l.queue) > 0 {
		l.sent[l.vs] = l.queue[0]
		l.queue = l.queue[1:]
		l.sendI(l.vs, false)
		l.vs = (l.vs + 1) % 8
		l.stopT3()
		if !l.t1Running {
			l.startT1()
		}
	}
}

// ---- timers ---------------------------------------------------------------

// t1Duration scales FRACK by the digipeater path and the airtime of what
// is outstanding, so long windows at 1200 baud don't time out early.
func (l *Link) t1Duration() time.Duration {
	hops := time.Duration(1 + 2*len(l.path))
	bytes := 0
	for i := l.va; i != l.vs; i = (i + 1) % 8 {
		bytes += len(l.sent[i]) + 20
	}
	air := time.Duration(bytes*8*1000/l.t.cfg.Baud) * time.Millisecond
	return hops * (l.t.cfg.Frack + air)
}

func (l *Link) after(d time.Duration, gen *int, fn func()) {
	*gen++
	g := *gen
	time.AfterFunc(d, func() {
		l.t.mu.Lock()
		defer l.t.mu.Unlock()
		if *gen == g && l.state != stDisconnected {
			fn()
		}
	})
}

func (l *Link) startT1() { l.t1Running = true; l.after(l.t1Duration(), &l.t1Gen, l.onT1) }
func (l *Link) stopT1()  { l.t1Running = false; l.t1Gen++ }
func (l *Link) startT2() {
	if !l.ackPending {
		l.ackPending = true
		l.after(l.t.cfg.T2, &l.t2Gen, l.onT2)
	}
}
func (l *Link) stopT2()  { l.ackPending = false; l.t2Gen++ }
func (l *Link) startT3() { l.after(l.t.cfg.T3, &l.t3Gen, l.onT3) }
func (l *Link) stopT3()  { l.t3Gen++ }

func (l *Link) onT1() {
	l.t1Running = false
	l.retries++
	if l.retries > l.t.cfg.Retries {
		if l.state == stConnected {
			l.sendU(ctlDISC, true, true)
		}
		l.remove("retry count exceeded")
		return
	}
	switch l.state {
	case stConnecting:
		l.sendU(ctlSABM, true, true)
	case stDisconnecting:
		l.sendU(ctlDISC, true, true)
	case stConnected:
		// Enquiry: poll the remote; its F=1 response tells us what to resend.
		l.polling = true
		l.sendS(ctlRR, true, true)
	}
	l.startT1()
}

func (l *Link) onT2() {
	l.ackPending = false
	if l.state == stConnected {
		l.sendS(ctlRR, false, false)
	}
}

func (l *Link) onT3() {
	if l.state == stConnected && l.outstandingI() == 0 && !l.polling {
		l.polling = true
		l.sendS(ctlRR, true, true)
		l.startT1()
	}
}
