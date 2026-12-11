package patmobile

// Radio-side services that run next to Pat inside the app:
//
//   - a software packet TNC (AX.25 over KISS) exposed to Pat as AGWPE,
//     fed by a Bluetooth KISS TNC through the Kotlin bridge or by a
//     network KISS TNC;
//   - a rigctld stand-in that hands Pat's PTT requests to Kotlin, which
//     keys the radio through a CM108 USB sound card GPIO.
//
// Start these BEFORE Start(): Pat loads hamlib rigs at startup.

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/example/pat-android/patmobile/afsk"
	"github.com/example/pat-android/patmobile/ax25tnc"
	"github.com/example/pat-android/patmobile/rigctl"
	"github.com/la5nta/pat/app"
	"github.com/la5nta/pat/cfg"
)

// Default loopback addresses used by the app.
const (
	DefaultAGWPEAddr  = "127.0.0.1:8000"
	DefaultKissAddr   = "127.0.0.1:8001" // Kotlin Bluetooth bridge connects here
	DefaultRigctlAddr = "127.0.0.1:4532"

	// PttRigName is the hamlib rig name written into Pat's config.
	PttRigName = "android-ptt"
)

var (
	radioMu   sync.Mutex
	pktCancel context.CancelFunc
	pktTNC    *ax25tnc.TNC
	pktLn     net.Listener
	rigCancel context.CancelFunc
	rigServer *rigctl.Server
)

// ---- packet TNC -----------------------------------------------------------

// StartPacketTNC starts the AGWPE server and AX.25 stack.
//
// kissMode "listen": wait on kissAddr for the Kotlin Bluetooth bridge.
// kissMode "dial":   connect to a network KISS TNC at kissAddr (host:port).
//
// paclen/window/baud: AX.25 parameters (0 = defaults 128 / 4 / 1200).
// txDelayMs: KISS TXDELAY sent to the TNC on connect (0 = leave TNC setting).
func StartPacketTNC(agwpeAddr, kissMode, kissAddr string, paclen, window, baud, txDelayMs int) error {
	radioMu.Lock()
	defer radioMu.Unlock()
	if pktCancel != nil {
		return errors.New("packet TNC already running")
	}
	var port *ax25tnc.KissPort
	var ln net.Listener
	switch kissMode {
	case "listen":
		var err error
		if port, ln, err = ax25tnc.NewKissListener(kissAddr); err != nil {
			return fmt.Errorf("KISS listen %s: %w", kissAddr, err)
		}
	case "dial":
		port = ax25tnc.NewKissDialer(kissAddr)
	default:
		return fmt.Errorf("unknown KISS mode %q", kissMode)
	}
	if txDelayMs > 0 {
		port.TxDelay10ms = byte(min(txDelayMs/10, 255))
	}
	tnc := ax25tnc.NewTNC(port, ax25tnc.Config{Paclen: paclen, Window: window, Baud: baud})
	srv, err := ax25tnc.ListenAGWPE(agwpeAddr, tnc)
	if err != nil {
		if ln != nil {
			ln.Close()
		}
		return fmt.Errorf("AGWPE listen %s: %w", agwpeAddr, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go tnc.Run(ctx)
	go srv.Serve(ctx)
	if ln != nil {
		context.AfterFunc(ctx, func() { ln.Close() })
	}
	pktCancel, pktTNC, pktLn = cancel, tnc, ln
	logLine(fmt.Sprintf("Packet TNC: AGWPE on %s, KISS %s %s", agwpeAddr, kissMode, kissAddr))
	return nil
}

// AudioOut plays modem audio on the USB sound card. Implemented in Kotlin.
type AudioOut interface {
	// Transmit keys PTT, plays pcm (16-bit LE mono at the output rate
	// given to StartSoundcardTNC), waits until it has been played, and
	// unkeys. It must always unkey, also on error.
	Transmit(pcm []byte) error
}

// StartSoundcardTNC starts the packet TNC on the built-in 1200 baud AFSK
// modem, for a plain USB sound card (CM108/AIOC) instead of a KISS TNC.
// Received audio is passed in with FeedAudio.
//
// txDelayMs: flags sent while the radio keys up (0 = 300 ms).
// txLevelPct: transmit audio amplitude, 1-100 % of full scale (0 = 50).
func StartSoundcardTNC(agwpeAddr string, inRate, outRate int, out AudioOut, paclen, window, txDelayMs, txLevelPct int) error {
	radioMu.Lock()
	defer radioMu.Unlock()
	if pktCancel != nil {
		return errors.New("packet TNC already running")
	}
	if out == nil {
		return errors.New("nil audio output")
	}
	m := afsk.New(afsk.Config{
		InRate: inRate, OutRate: outRate,
		Level:     float64(txLevelPct) / 100,
		TxDelayMs: txDelayMs,
		Transmit:  out.Transmit,
		// Packet monitor in Pat's log: what went out and what was heard.
		Monitor: func(tx bool, f []byte) {
			dir := "RX"
			if tx {
				dir = "TX"
			}
			if fr, err := ax25tnc.DecodeFrame(f); err == nil {
				logLine(fmt.Sprintf("[%s] %s", dir, fr))
			} else {
				logLine(fmt.Sprintf("[%s] %d bytes (not AX.25: %v)", dir, len(f), err))
			}
		},
	})
	ctx, cancel := context.WithCancel(context.Background())
	tnc := ax25tnc.NewTNC(ax25tnc.NewKissStream(m.KissStream(ctx)),
		ax25tnc.Config{Paclen: paclen, Window: window, Baud: 1200})
	srv, err := ax25tnc.ListenAGWPE(agwpeAddr, tnc)
	if err != nil {
		cancel()
		return fmt.Errorf("AGWPE listen %s: %w", agwpeAddr, err)
	}
	go m.Run(ctx)
	go tnc.Run(ctx)
	go srv.Serve(ctx)
	pktCancel, pktTNC, pktLn = cancel, tnc, nil
	modem.Store(m)
	logLine(fmt.Sprintf("Packet TNC: AGWPE on %s, AFSK1200 sound card modem (rx %d Hz, tx %d Hz)", agwpeAddr, inRate, outRate))
	return nil
}

// modem is the running sound card modem, if any (read on the audio thread).
var modem atomic.Pointer[afsk.Modem]

// FeedAudio passes received 16-bit LE mono PCM to the sound card modem.
// Cheap no-op when the modem is not running.
func FeedAudio(pcm []byte) {
	if m := modem.Load(); m != nil {
		m.Feed(pcm)
	}
}

// ModemStatus summarizes the sound card modem for the UI ("" if not running).
func ModemStatus() string {
	if m := modem.Load(); m != nil {
		return m.Status()
	}
	return ""
}

// StopPacketTNC stops the packet TNC (open links are dropped).
func StopPacketTNC() {
	radioMu.Lock()
	defer radioMu.Unlock()
	modem.Store(nil)
	if pktCancel != nil {
		pktCancel()
		time.Sleep(100 * time.Millisecond) // let listeners close
	}
	pktCancel, pktTNC, pktLn = nil, nil, nil
}

// PacketTNCAttached reports whether a KISS TNC is currently connected.
func PacketTNCAttached() bool {
	radioMu.Lock()
	defer radioMu.Unlock()
	return pktTNC != nil && pktTNC.TNCConnected()
}

// ---- PTT --------------------------------------------------------------------

// PttDriver keys the transmitter. Implemented in Kotlin (CM108 HID GPIO).
// SetPtt must be fast and must not call back into patmobile.
type PttDriver interface {
	SetPtt(on bool) error
}

// PttListener is told about PTT changes (for a TX indicator). May be nil.
type PttListener interface {
	OnPtt(on bool)
}

// StartRigctl starts the rigctld stand-in on addr. maxKeySeconds is the
// transmit watchdog (PTT is forced off after this long; 0 means 120 s).
func StartRigctl(addr string, driver PttDriver, maxKeySeconds int, l PttListener) error {
	radioMu.Lock()
	defer radioMu.Unlock()
	if rigCancel != nil {
		return errors.New("rigctl already running")
	}
	if driver == nil {
		return errors.New("nil PTT driver")
	}
	if maxKeySeconds <= 0 {
		maxKeySeconds = 120
	}
	s, err := rigctl.Listen(addr, driver.SetPtt, time.Duration(maxKeySeconds)*time.Second)
	if err != nil {
		return fmt.Errorf("rigctl listen %s: %w", addr, err)
	}
	if l != nil {
		s.OnChange(l.OnPtt)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go s.Serve(ctx)
	rigCancel, rigServer = cancel, s
	logLine(fmt.Sprintf("PTT: rigctld stand-in on %s (watchdog %ds)", addr, maxKeySeconds))
	return nil
}

// StopRigctl stops the PTT server and forces PTT off.
func StopRigctl() {
	radioMu.Lock()
	defer radioMu.Unlock()
	if rigCancel != nil {
		rigCancel()
		time.Sleep(50 * time.Millisecond)
	}
	rigCancel, rigServer = nil, nil
}

// ---- Pat config wiring --------------------------------------------------------

func editConfig(dataDir string, fn func(c *cfg.Config)) error {
	if err := initDirs(dataDir); err != nil {
		return err
	}
	path := ConfigPath(dataDir)
	c, err := app.ReadConfig(path)
	if err != nil {
		c = defaultConfig()
	}
	fn(&c)
	return app.WriteConfig(c, path)
}

// ConfigurePacket points Pat's AX.25 engine at our AGWPE server.
func ConfigurePacket(dataDir, agwpeAddr string) error {
	return editConfig(dataDir, func(c *cfg.Config) {
		c.AX25.Engine = cfg.AX25EngineAGWPE
		c.AGWPE.Addr = agwpeAddr
		c.AGWPE.RadioPort = 0
	})
}

// ConfigurePtt adds (enable=true) or removes our rig, and turns Pat's
// ptt_ctrl on/off for ARDOP, VARA HF and VARA FM accordingly.
func ConfigurePtt(dataDir, rigctlAddr string, enable bool) error {
	return editConfig(dataDir, func(c *cfg.Config) {
		if c.HamlibRigs == nil {
			c.HamlibRigs = map[string]cfg.HamlibConfig{}
		}
		if enable {
			c.HamlibRigs[PttRigName] = cfg.HamlibConfig{Network: "tcp", Address: rigctlAddr}
		} else {
			delete(c.HamlibRigs, PttRigName)
		}
		apply := func(rig *string, ptt *bool) {
			switch {
			case enable:
				*rig, *ptt = PttRigName, true
			case *rig == PttRigName:
				*rig, *ptt = "", false
			}
		}
		apply(&c.Ardop.Rig, &c.Ardop.PTTControl)
		apply(&c.VaraHF.Rig, &c.VaraHF.PTTControl)
		apply(&c.VaraFM.Rig, &c.VaraFM.PTTControl)
	})
}
