# Pat for Android

Runs [Pat](https://github.com/la5nta/pat), the Winlink client, inside an Android app.
Pat's Go code is compiled with the Android NDK into `patmobile.aar` via `gomobile bind`.
A foreground service hosts it, and Pat's own web UI is shown in a WebView on `127.0.0.1:28080` 

| Inbox | Reading a message | Menu | Light theme |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/inbox-dark.png" width="200" alt="Inbox with folder buttons, sender avatars and a Compose button"> | <img src="docs/screenshots/message.png" width="200" alt="A message opened full screen with Reply, Reply all, Forward, Archive and Delete buttons"> | <img src="docs/screenshots/menu.png" width="200" alt="The app menu"> | <img src="docs/screenshots/inbox-light.png" width="200" alt="Inbox in the light theme"> |

*Screenshots use made-up messages and the placeholder callsign N0CALL.*

```
pat-android/
├── third_party/pat/        git submodule: upstream Pat (unmodified)
├── patmobile/              Go wrapper → patmobile.aar
│   ├── patmobile.go        Start / Stop / WaitReady / AbortConnection / stdio → Kotlin
│   ├── config.go           first-run config helpers (callsign, password, locator)
│   ├── radio.go            packet TNC + PTT services, Pat config wiring
│   ├── ax25tnc/            software TNC: AX.25 v2.0 connected mode over KISS, AGWPE server
│   └── rigctl/             rigctld stand-in that forwards Pat's PTT to Kotlin
├── third_party/xara/       git submodule: xara, the VARA-compatible modem (Rust)
├── scripts/build-aar.sh    gomobile bind for arm64, arm, x86_64
├── third_party/mercury/    git submodule: Mercury, Rhizomatica's HF modem (C, GPL-3.0)
├── scripts/build-mercury.sh  builds Mercury (with patches/mercury/) → jniLibs/<abi>/libmercury.so
├── scripts/build-xara.sh   cargo build of xara → jniLibs/<abi>/libxara_ffi.so
├── patches/xara/           PatDroid's changes to xara (audio tap), applied only while build-xara.sh runs
├── android/                Kotlin app
│   └── app/src/main/java/org/example/patandroid/
│       ├── PatService.kt   foreground service (connectedDevice) + wake lock
│       ├── MainActivity.kt WebView shell around Pat's web UI
│       ├── SetupActivity.kt callsign / password / grid
│       ├── RadioSettingsActivity.kt  modem choice, sound card, packet and VARA settings
│       ├── SettingsUi.kt   Material 3 building blocks for the settings screens
│       ├── XaraModem.kt    runs xara on the USB sound card for Pat's varafm and varahf transports
│       ├── MercuryModem.kt runs Mercury as its own process for Pat's varahf transport
│       ├── AudioMonitor.kt "Hear the radio": the modem's RX and TX audio on the phone speaker
│       ├── RemoteAccess.kt Pat on Wi-Fi: settings and lifecycle (proxy in patmobile/remote.go)
│       ├── BluetoothKissBridge.kt    RFCOMM (SPP) ⇄ local KISS socket relay
│       ├── Cm108Ptt.kt     CM108/CM119/SSS162x/AIOC GPIO PTT over USB HID
│       ├── RadioSettings.kt
│       └── PatState.kt     shared status + log ring buffer
└── .github/workflows/build.yml  CI: AAR + debug APK
```

## Build

Requirements: Go ≥ 1.26 (Pat's go.mod requires it), JDK 17, Android SDK, NDK r27 LTS, and Rust (rustup) for the VARA modem.

```bash
sdkmanager "ndk;27.3.13750724" "platforms;android-35" "build-tools;35.0.0"
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
export ANDROID_HOME=~/Android/Sdk
./scripts/build-aar.sh                 # → android/app/libs/patmobile.aar
./scripts/build-xara.sh                # → android/app/src/main/jniLibs/ (optional: without it, no VARA)
./scripts/build-mercury.sh             # → the same folder (optional: without it, no Mercury)
cd android && gradle assembleDebug     # or open android/ in Android Studio
adb install app/build/outputs/apk/debug/app-debug.apk
```

The first `build-aar.sh` run also creates `patmobile/go.sum` and adds `golang.org/x/mobile` to go.mod. Commit both.
Run `gradle wrapper` once inside `android/` if you want a checked-in `./gradlew`.

## Phase 0 acceptance test

1. Install the app and enter your callsign, Winlink password and grid.
2. The WebView shows Pat's mailbox.
3. Compose a message to yourself and use **Connect → telnet** (CMS over internet).
4. The message arrives. Lock the screen during a session to confirm it survives.

## How it works

- `initDirs` points `HOME` and the `XDG_*` variables at the app's private `filesDir`. Pat's config, mailbox, forms and logs all stay sandboxed.
- `Start` checks the config *before* running Pat. Pat calls `log.Fatal` on a bad config, which would otherwise kill the app process.
- Go's stdout/stderr are piped to `Listener.onLog`, which feeds logcat and `PatState`.
- The reload loop matches Pat's `main.go`, so "reload config" in the web UI works.
- `AppName` is unchanged ("Pat"). Pat's buildinfo asks forks not to bump the version unless they use a unique AppName, because Winlink identifies client software by it.

## Phase 2: Packet over a KISS TNC

Pat's `serial-tnc` engine is the Kenwood command-mode driver, not KISS, and Android has no kernel AX.25. So the app has its own small software TNC, and Pat uses its standard **AGWPE** engine:

```
Pat ──AGWPE──▶ 127.0.0.1:8000 ─▶ ax25tnc (AX.25 links) ─▶ KISS ─▶ 127.0.0.1:8001 ⇄ BluetoothKissBridge ⇄ RFCOMM ⇄ TNC ⇄ radio
                                                          └──── or dial a network KISS TNC (Direwolf etc.)
```

- **Supports:** connect (direct or via digipeaters), data, disconnect, inbound P2P connects to your callsign, UI frames, and the outstanding-frame queries Pat uses for flow control.
- **Link behaviour:** modulo-8 window (k=4 by default), REJ and poll recovery, and N2 retries. T1 scales with the digipeater count and with the airtime of outstanding frames at the configured baud.
- **Tested:** `ax25tnc/e2e_test.go` runs **Pat's own AGWPE client** (wl2k-go) on both ends over a simulated radio channel. It moves 8 KB each way on a clean channel and with 15% frame loss. It also passes at 25% loss and under the race detector.
- **Setup:** pair the TNC in Android Bluetooth settings, then go to *Menu → Radio*, choose **Packet via a Bluetooth TNC**, pick it from the list and tap **Save & restart Pat**. In Pat, connect with `ax25:///RMSCALL-10` (or `ax25:///DIGI/RMSCALL-10`).
- **Not yet supported:** Bluetooth **LE** KISS (for example a TNC4 in BLE-only mode). Use Classic/SPP for now.

## Radio screen

*Menu → Radio* starts with one choice, **Modem**, and shows only the settings that modem uses. Each section folds up when you tap its title, and the app remembers which ones you left folded.

| Modem choice | Packet on the sound card | VARA FM | Sections folded |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/radio-modem.png" width="200" alt="Radio screen: the Modem card with Off, Packet on the USB sound card, VARA FM on the USB sound card, Bluetooth TNC and network TNC"> | <img src="docs/screenshots/radio-packet.png" width="200" alt="The Packet card with TX audio level, TXDELAY and paclen"> | <img src="docs/screenshots/radio-vara.png" width="200" alt="The VARA FM card with FM narrow or wide, TX drive, PTT lead and audio latency"> | <img src="docs/screenshots/radio-collapsed.png" width="200" alt="All sections folded: Modem, USB sound card, Packet and Status"> |

## CM108 USB sound card PTT

```
Pat (ardop/varahf/varafm ptt_ctrl) ──hamlib tcp──▶ 127.0.0.1:4532 rigctl stand-in ─▶ Cm108Ptt.setPtt() ─▶ USB HID SET_REPORT ─▶ GPIO ─▶ radio PTT
```

- **How it keys:** `Cm108Ptt` sends the 4-byte CM108 HID output report `[0, mask, state, 0]`, the same report Direwolf writes through hidraw, as a control transfer. No root is needed.
- **Supported hardware:** C-Media CM108/CM108AH/CM119/CM119A/B, SSS1621/1623 and the AIOC. GPIO3 is the default and can be changed.
- **Safety:** PTT is forced off by a transmit watchdog (default 120 s), when Pat's rig connection drops, and on stop or restart. *Test PTT* keys for 1 second.
- **Config:** when PTT is enabled and the device opens, the app adds an `android-ptt` hamlib rig to Pat's config and sets `rig` and `ptt_ctrl` for ARDOP, VARA HF and VARA FM. If it can't open the device, it leaves Pat's config without the rig.
- **Permission:** plugging the interface in offers to open Pat. Choosing "always" grants USB access permanently.
- **Rigctl tests:** `rigctl/rigctl_test.go` runs Pat's own hamlib TCP client against the stand-in. It checks PTT, frequency, unkey when the client disconnects, the watchdog, and unkey on shutdown.

**Important:** PTT matters only when the *audio* modem also runs on the phone, using the same USB sound card. The built-in packet modem and VARA FM below work this way, and on the Radio screen both sound card modems always key through the CM108. KISS TNCs key the radio themselves and do not need it.

## Packet over the CM108 sound card (no TNC)

```
Pat ──AGWPE──▶ ax25tnc ──KISS──▶ afsk modem ──PCM──▶ UsbAudioModem ⇄ USB sound card ⇄ radio
                                                    └─ Cm108Ptt keys PTT around each burst
```

- **Modem:** `patmobile/afsk` is a 1200 baud Bell 202 modem using only the standard library. It has I/Q tone correlators with a separate AGC per tone, so FM twist does not bias it, and a DPLL for bit timing, like Direwolf. It also does HDLC, FCS, carrier detect and p-persistent CSMA. To `ax25tnc` it looks like a KISS TNC.
- **Audio:** `UsbAudioModem.kt` records from the USB sound card with `AudioRecord` (UNPROCESSED or VOICE_RECOGNITION, so no AGC) and plays bursts with `AudioTrack`. It keys the CM108 GPIO for each burst and unkeys only after playback finishes.
- **Permissions:** recording needs the microphone permission. The foreground service adds the `microphone` type, which Android only grants while the app is visible.
- **Setup:** *Menu → Radio*, choose **Packet on the USB sound card**. Tap **Allow USB**, set the TX audio level, and tap **Save & restart Pat**. The Status card shows the RX level, frames heard and frames sent. Aim for an RX level of about 30-70% on a packet.
- **Tested:** `afsk/modem_test.go` decodes 100% of frames at 8-48 kHz, and also with noise, pre- and de-emphasis twist, and 300 ppm clock drift. `afsk/e2e_test.go` runs Pat's own AGWPE client over two modems, in real time on a noisy audio channel. Skip it with `go test -short`.

## VARA FM and VARA HF (xara)

```
Pat (varafm/varahf) ──VARA TCP 127.0.0.1:8300/8301──▶ xara (Rust, JNI) ──AAudio──▶ USB sound card ⇄ radio
                                                 └─ PTT: rigctld 127.0.0.1:4532 ─▶ Cm108Ptt ─▶ GPIO
```

- **Modem:** [xara](https://github.com/NR5P/xara) is an open-source, VARA-compatible modem written in Rust. It is built for Android with `scripts/build-xara.sh` and loaded as `libxara_ffi.so`. Pat talks to it with its normal `varafm` or `varahf` transport, as if it were VARA on a PC.
- **Setup, FM:** *Menu → Radio*, choose **VARA FM on the USB sound card**. Pick FM narrow (most radios) or FM wide (a flat 9600-baud data port, and the gateway must be wide too). Tap **Save & restart Pat**, then use **Tune** to set the radio's deviation with TX drive. In Pat's Connect dialog choose the `varafm` transport and a gateway, for example `varafm:///GATEWAY-10`.
- **Setup, HF:** choose **VARA HF on the USB sound card**, with an SSB radio wired to the same kind of USB sound card. Pick the bandwidth Pat listens on (500, 2300 or 2750 Hz; Pat sets it per call from the RMS list, for example `varahf:///GATEWAY?bw=2300`). Set the radio to USB (upper sideband) data and the gateway's dial frequency yourself: the app does not control the radio. Use **Tune** and TX drive so the radio's ALC stays near zero. HF data needs a General class licence or your country's equivalent.
- **Volume:** Android's media volume also applies to the audio sent to the radio. While VARA or Mercury runs, the app holds the sound card's volume at full, so TX drive alone sets the level, and puts it back afterwards.
- **PTT:** xara keys the radio through the rigctld stand-in and the CM108 GPIO. Pat's own `varafm`/`varahf` rig and `ptt_ctrl` are cleared while xara runs, so the radio is never keyed twice. If the CM108 can't be opened, VARA does not start: it never falls back to VOX with the radio unkeyed.
- **High Speed:** off by default. These are the faster levels that VARA sells as a licence, so turn it on only if you hold one.
- **One sound card, one modem:** VARA (FM or HF) and the packet sound card modem need the same sound card, so the Radio screen lets you pick one.
- **Hear the radio:** *Menu → Radio → USB sound card → Hear the radio* plays what the modem hears, and what it sends while keyed, on the phone's speaker. It has its own volume, because media volume also sets the packet TX level on the sound card. For VARA it reads an audio tap that `patches/xara/0001-listen-tap.patch` adds to xara; `build-xara.sh` applies it for the build and takes it out again. The packet sound card modem feeds it directly. Keep the phone away from the radio's microphone.
- **If Android loses the sound card:** some phones stop listing the USB microphone after the card drops off USB. Pat still starts, the Status card says what failed, and a phone restart brings the input back.

## Mercury HF

```
Pat (varahf) ──VARA TCP 127.0.0.1:8300/8301──▶ Mercury (C, its own process) ──AAudio──▶ USB sound card ⇄ radio
                                                └─ T 1 / T 0 ─▶ 127.0.0.1:4532 rigctl stand-in ─▶ CM108 PTT
```

- **Modem:** [Mercury](https://github.com/Rhizomatica/mercury) is Rhizomatica's open-source HF modem. It speaks VARA's TCP protocol to Pat, but its own signal on the air: it reaches other Mercury stations, not VARA ones. **Not tested on the air with this app yet.**
- **Version:** 1.9.28, the submodule's tag. Mercury is still changing what it sends, and 1.9.28 connects only to 1.9.28, so the gateway must run a matching version.
- **Setup:** *Menu → Radio → Mercury HF on the USB sound card*, with an SSB radio. Set upper sideband data and the gateway's dial frequency on the radio yourself. In Pat's gateway list pick a channel marked **Mercury**; it uses the `varahf` transport. **Tune** sends a tone at the peak level of the TX drive setting.
- **Build:** `scripts/build-mercury.sh` builds a copy of the submodule with `patches/mercury/*.patch` as a program named `libmercury.so`; Android only lets an app run programs from its native library folder. The patch makes the TCP ports reachable from the phone only, keys PTT through the rigctl stand-in, and shuts Mercury down when the app stops or dies.
- **Licence:** Mercury and the patch are GPL-3.0-or-later. It runs as a separate program and is not linked into the app. The APK carries the licence text (`assets/licenses/`), and the source is the submodule plus the patch in this repository.
- **Not yet:** Hear the radio does not work with Mercury.

## Winlink forms

*Menu → Download Winlink forms* fetches the latest standard templates into Pat's forms folder. It is the same as `pat templates update`, or the Update button in Pat's form catalog.

## Light / dark theme

Pat's web UI is restyled without changing Pat. The app injects `assets/pat-theme.css` and `pat-theme.js` into the WebView as a document-start script, so the page never flashes the old style.

- Switch themes with the sun/moon button in Pat's navbar, or with *Menu → Theme* (Follow system, Light or Dark). The native screens use the same theme.
- Winlink forms (`/api/…`) keep their own styling.

## Mail-app layout

`assets/pat-mail.css` and `pat-mail.js` are injected with the theme and make Pat's mailbox page work like a phone mail app. Pat's own buttons still do the work underneath.

- Folder buttons (Inbox, Outbox, Sent, Archive) with an unread count on Inbox.
- Message rows with the sender's initials, sender, date and subject.
- A **Compose** button, and a radio-mast button that opens Connect.
- Messages open full screen, with Reply, Reply all, Forward, Archive and Delete buttons. "Edit as new" is in the ⋮ menu.
- Pat's log is the **Terminal Output** bar at the bottom. Tap it to open or close it.
- Pat's own menu is hidden. Its Connect, Position report, settings and About items are in the app's ☰ menu.

## Session map

While Pat calls a station and exchanges mail, a panel slides up over the mailbox, in the app and on the remote page. `assets/pat-session.js` builds it from what Pat already sends its web page, so Pat is unchanged.

| Sending | Receiving | Done |
|---|---|---|
| <img src="docs/screenshots/session-sending.png" width="200" alt="Session panel: map with a blue dashed line from You to N0GW-10, Sending Welfare check, 1.8 of 3.2 kB, progress bar"> | <img src="docs/screenshots/session-receiving.png" width="200" alt="Session panel: orange dashed line flowing toward You, Receiving Re: Supplies list"> | <img src="docs/screenshots/session-done.png" width="200" alt="Session panel: solid green line, Session finished, 1 sent, 1 received"> |

*Made-up stations and messages.*

- **Map:** your grid square (Pat's settings) and the gateway's grid square from Pat's RMS list, on OpenStreetMap tiles when there is internet; offline, a plain grid. The WebView names the app to the tile server (`PatDroid/<version>` in its User-Agent), as OpenStreetMap asks. A station not on the RMS list, and telnet sessions, get the text without a map.
- **Time left:** once messages are offered, the panel shows how long the rest should take, roughly when it will be done, and the speed. It adds up the compressed sizes in the session log, for both directions, and divides by the speed of the last 90 seconds, turnarounds included, so it works the same for every mode. Until there is a measured speed it uses the last one with that station, or in that mode (kept in the browser). "At least" means the gateway may have more messages to offer. After 90 seconds without data it says so instead of guessing.
- **Who is on the air:** during the session the line follows the radio's PTT, since data goes both ways (VARA and packet take turns): keyed, a blue line toward the gateway; not keyed, an orange line toward you. In the app the page asks the app; on the remote page it reads `/pat-remote/radio`.
- **Line:** it always runs from the station sending to the one receiving, with an arrowhead at the receiving end and dashes flowing that way. Grey toward the gateway while calling; blue, arcing above, toward the gateway while sending; orange, arcing below, toward you while receiving; solid green when done; red dots when it failed.
- **Text:** from Pat's live websocket: its status (dialing, connected), its progress reports (subject, bytes) and its log lines (connecting, failed, disconnected). Pat replays its log when the page connects; that first burst is ignored.
- **Controls:** **Abort**, **Show log**, **Hide map** (remembered). Tap outside, or the handle, to fold the panel to a one-line bar. It closes by itself 10 s after a session ends, unless you touched it.

## Emergency messages (EMS)

This is EasyAPRS's Emergency Messaging Service, using Winlink instead of APRS.

| 1. Open the page | 2. Write the message | 3. Get a code | 4. Follow it and read the reply |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/ems-1-page.png" width="200" alt="The public page: call 911 notice, how it works, and the new message form"> | <img src="docs/screenshots/ems-2-form.png" width="200" alt="The form filled in: name, email address and a short welfare message, with quick phrases"> | <img src="docs/screenshots/ems-3-code.png" width="200" alt="Received, with the code K7Q2XM and the full code for other devices; status: waiting for the operator's approval"> | <img src="docs/screenshots/ems-4-reply.png" width="200" alt="Status: sent through Winlink to the email address, with the recipient's reply shown below"> |

A person on the phone's Wi-Fi or hotspot opens the page (1) and writes to an email address or a Winlink station (2). The operator approves it in the app, and it goes out on the next Winlink connect. The page shows a code to follow it (3), then the status and the recipient's reply (4). *Screenshots use a made-up request, the placeholder callsign N0CALL and example.com addresses.*

- **Public page:** while Pat runs and *Menu → Emergency messages → Public message page* is on, the phone serves `http://<phone>:8090/ems` on Wi-Fi and the hotspot. It is in English and Spanish. People without a licence can write an emergency or welfare message to an email address or a Winlink station.
- **Approval:** each request waits for the operator, who gets a high-priority notification. When approved, it goes into Pat's outbox as a Winlink message from the operator's callsign, and it is sent on the next connect.
- **Tracking:** the sender gets a 6-character code. The page shows the status: waiting, declined, approved (in the outbox), or sent to Winlink.
- **Replies:** EasyAPRS doesn't have this. The subject of each approved message carries `[EMS <code>]`, and its footer asks the recipient to keep that tag when replying.
  - While Pat runs, the app checks Pat's inbox every 20 s (`Patmobile.inboxSince`).
  - A message counts as a reply when it names an approved request, in the subject tag or in the quoted footer, and comes from that request's recipient. The recipient is the same email address, or the same callsign with any SSID.
  - The reply is shown on the public page under the request, with the quoted original trimmed off, and the operator gets a notification. The operator sees the whole message and can hide it from the page.
  - Replies are shown only to someone with the request's secret 10-character key. The browser that submitted the request keeps it, and the "full code" `CODE-KEY` gives access on another device. The short code alone shows only the status.
  - Winlink adds the addresses you send to into your whitelist, so internet email replies get through.
- **Limits:** 3 requests per device per 10 minutes and 50 pending at most. Requests are kept for 7 days after the last activity (submission or last reply).
- **Isolation:** the page's server (`EmsServer.kt`, NanoHTTPD) serves only `/ems`. Pat's own web UI stays on loopback.
- **Code:** `Ems.kt` holds the queue and message format, with unit tests in `EmsTest.kt`. `Patmobile.queueMessage`, `messageFolder` and `inboxSince` connect it to Pat's mailbox.

## Remote access (Pat on Wi-Fi)

Manage Pat from a laptop or tablet: *Menu → Remote access (Wi-Fi)*, set a password, switch on **Pat on Wi-Fi** and tap **Save**. While Pat runs, the phone serves Pat's full web UI at `http://<phone>:8091` on its Wi-Fi and hotspot addresses, and the screen lists them.

- **Login:** a sign-in page asks for the password, then a session cookie (7 days, `HttpOnly`, `SameSite=Strict`) lets the browser in. Sign out at `/pat-remote/logout`. Saving a new password signs everyone out.
- **Password:** only a salted PBKDF2-SHA256 hash is stored. After 5 wrong passwords, that address waits 30 s, doubling up to 15 minutes.
- **How:** `patmobile/remote.go` is a reverse proxy in front of Pat's loopback UI (`127.0.0.1:28080`), so Pat itself is unchanged and still not on the network. It keeps the browser's Host header, so Pat's live updates (WebSocket) pass Pat's same-origin check. `remote_test.go` covers login, lockout, session expiry, redirects and the WebSocket.
- **Off by default.** Whoever signs in can read and send mail, change settings and key the radio, and the page is plain http. Use it only on networks you trust, such as your home Wi-Fi or the phone's hotspot.
- **Same look as the app:** the proxy adds the app's theme and mail layout (`pat-theme.js`, `pat-mail.js`) to Pat's pages, plus `pat-remote.js`. That script gives the browser a ☰ menu with the app menu's items (Connect, Position report, Advanced Pat settings, Theme, Reload, Abort connection, About Pat) and **Sign out**. The browser remembers its own light/dark choice. Winlink forms under `/api/` are left as Pat serves them.

## Next phases

- **Phase 3: USB serial / PACTOR.** usb-serial-for-android, bridged like the Bluetooth TNC.
- **Phase 4: ARDOP/VARA.** VARA FM and VARA HF on the phone are done (xara, above); VARA HF has not been tested on air yet. Mercury HF is built in, also untested on air.
  - VARA HF through xara on the same sound card.
  - ardopcf built with the NDK and Oboe/AAudio on the CM108 sound card. Its host-PTT requests go to Pat, and Pat keys the radio through the `android-ptt` rig above.

## Known gaps in this scaffold

- **Not yet built as an APK:** the workspace it was written in couldn't reach the Go module proxy or Google's Android SDK host.
  - `ax25tnc` and `rigctl` (standard library only) **were** compiled and tested there.
  - The wrapper was type-checked and cross-compiled for android/arm64 against stubs of Pat's API.
  - The Kotlin hasn't been compiled. Expect a few small fixes on the first build.
- The password is stored in Pat's `config.json` (mode 0600, app-private). Move it to Android Keystore before release.
- The web UI listens on loopback only. Other apps on the same device could still reach it. Consider a random port plus a token.
