# Pat for Android (Option A: gomobile bind)

Runs [Pat](https://github.com/la5nta/pat), the Winlink client, inside an Android app.
Pat's Go code is compiled with the Android NDK into `patmobile.aar` via `gomobile bind`.
A foreground service hosts it, and Pat's own web UI is shown in a WebView on `127.0.0.1:8080`.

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

**Important:** PTT only matters when the *audio* modem runs on the phone as well, using the same USB sound card. That is the on-device ARDOP work below. Until then, the PTT path is complete and testable with *Test PTT*, but nothing in the app sends audio yet. KISS TNCs key the radio themselves and don't need it.

## Next phases

- **Phase 3: USB serial / PACTOR.** usb-serial-for-android, bridged like the Bluetooth TNC.
- **Phase 4: ARDOP/VARA.**
  - (a) Remote modems over TCP on the LAN.
  - (b) ardopcf built with the NDK and Oboe/AAudio on the CM108 sound card. Its host-PTT requests go to Pat, and Pat keys the radio through the `android-ptt` rig above.
- **Packet without a hardware TNC (optional).** A 1200-baud AFSK modem on the CM108 sound card, plugged into `ax25tnc` in place of KISS, with PTT from `Cm108Ptt`.

## Known gaps in this scaffold

- **Not yet built as an APK:** the workspace it was written in couldn't reach the Go module proxy or Google's Android SDK host.
  - `ax25tnc` and `rigctl` (standard library only) **were** compiled and tested there.
  - The wrapper was type-checked and cross-compiled for android/arm64 against stubs of Pat's API.
  - The Kotlin hasn't been compiled. Expect a few small fixes on the first build.
- The password is stored in Pat's `config.json` (mode 0600, app-private). Move it to Android Keystore before release.
- The web UI listens on loopback only. Other apps on the same device could still reach it. Consider a random port plus a token.
