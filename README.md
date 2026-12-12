# Pat for Android (Option A: gomobile bind)

Runs [Pat](https://github.com/la5nta/pat), the Winlink client, inside an Android app.
Pat's Go code is compiled with the Android NDK into `patmobile.aar` via `gomobile bind`.
A foreground service hosts it, and Pat's own web UI is shown in a WebView on `127.0.0.1:28080` (not 8080: other apps, e.g. EasyAPRS, listen there).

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
├── scripts/build-aar.sh    gomobile bind for arm64, arm, x86_64
├── android/                Kotlin app
│   └── app/src/main/java/org/example/patandroid/
│       ├── PatService.kt   foreground service (connectedDevice) + wake lock
│       ├── MainActivity.kt WebView shell around Pat's web UI
│       ├── SetupActivity.kt callsign / password / grid
│       ├── RadioSettingsActivity.kt  packet TNC + PTT settings, PTT test button
│       ├── BluetoothKissBridge.kt    RFCOMM (SPP) ⇄ local KISS socket relay
│       ├── Cm108Ptt.kt     CM108/CM119/SSS162x/AIOC GPIO PTT over USB HID
│       ├── RadioSettings.kt
│       └── PatState.kt     shared status + log ring buffer
└── .github/workflows/build.yml  CI: AAR + debug APK
```

## Build

Requirements: Go ≥ 1.26 (Pat's go.mod requires it), JDK 17, Android SDK, NDK r27 LTS.

```bash
sdkmanager "ndk;27.3.13750724" "platforms;android-35" "build-tools;35.0.0"
export ANDROID_HOME=~/Android/Sdk
./scripts/build-aar.sh                 # → android/app/libs/patmobile.aar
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
- **Setup:** pair the TNC in Android Bluetooth settings, then go to *Menu → Radio: packet TNC & PTT → Bluetooth KISS TNC*. In Pat, connect with `ax25:///RMSCALL-10` (or `ax25:///DIGI/RMSCALL-10`).
- **Not yet supported:** Bluetooth **LE** KISS (for example a TNC4 in BLE-only mode). Use Classic/SPP for now.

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

**Important:** PTT matters only when the *audio* modem also runs on the phone, using the same USB sound card. The built-in packet modem below works this way. ARDOP/VARA on the phone is still to come (Phase 4). KISS TNCs key the radio themselves and do not need it.

## Packet over the CM108 sound card (no TNC)

```
Pat ──AGWPE──▶ ax25tnc ──KISS──▶ afsk modem ──PCM──▶ UsbAudioModem ⇄ USB sound card ⇄ radio
                                                    └─ Cm108Ptt keys PTT around each burst
```

- **Modem:** `patmobile/afsk` is a 1200 baud Bell 202 modem using only the standard library. It has I/Q tone correlators with a separate AGC per tone, so FM twist does not bias it, and a DPLL for bit timing, like Direwolf. It also does HDLC, FCS, carrier detect and p-persistent CSMA. To `ax25tnc` it looks like a KISS TNC.
- **Audio:** `UsbAudioModem.kt` records from the USB sound card with `AudioRecord` (UNPROCESSED or VOICE_RECOGNITION, so no AGC) and plays bursts with `AudioTrack`. It keys the CM108 GPIO for each burst and unkeys only after playback finishes.
- **Permissions:** recording needs the microphone permission. The foreground service adds the `microphone` type, which Android only grants while the app is visible.
- **Setup:** *Menu → Radio → USB sound card*. Grant USB access, set TX level, and save. The status line shows the RX level, frames heard and frames sent. Aim for an RX level of about 30-70% on a packet.
- **Tested:** `afsk/modem_test.go` decodes 100% of frames at 8-48 kHz, and also with noise, pre- and de-emphasis twist, and 300 ppm clock drift. `afsk/e2e_test.go` runs Pat's own AGWPE client over two modems, in real time on a noisy audio channel. Skip it with `go test -short`.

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

## Emergency messages (EMS)

This is EasyAPRS's Emergency Messaging Service, using Winlink instead of APRS.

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

## Next phases

- **Phase 3: USB serial / PACTOR.** usb-serial-for-android, bridged like the Bluetooth TNC.
- **Phase 4: ARDOP/VARA.**
  - (a) Remote modems over TCP on the LAN.
  - (b) ardopcf built with the NDK and Oboe/AAudio on the CM108 sound card. Its host-PTT requests go to Pat, and Pat keys the radio through the `android-ptt` rig above.

## Known gaps in this scaffold

- **Not yet built as an APK:** the workspace it was written in couldn't reach the Go module proxy or Google's Android SDK host.
  - `ax25tnc` and `rigctl` (standard library only) **were** compiled and tested there.
  - The wrapper was type-checked and cross-compiled for android/arm64 against stubs of Pat's API.
  - The Kotlin hasn't been compiled. Expect a few small fixes on the first build.
- The password is stored in Pat's `config.json` (mode 0600, app-private). Move it to Android Keystore before release.
- The web UI listens on loopback only. Other apps on the same device could still reach it. Consider a random port plus a token.
