# Pat for Android (Option A: gomobile bind)

Runs [Pat](https://github.com/la5nta/pat), the Winlink client, inside an Android app.
Pat's Go code is compiled with the Android NDK into `patmobile.aar` via `gomobile bind`.
A foreground service hosts it, and Pat's own web UI is shown in a WebView on `127.0.0.1:8080`.

```
pat-android/
├── third_party/pat/        git submodule: upstream Pat (unmodified)
├── patmobile/              Go wrapper → patmobile.aar
│   ├── patmobile.go        Start / Stop / WaitReady / AbortConnection / stdio → Kotlin
│   └── config.go           first-run config helpers (callsign, password, locator)
├── scripts/build-aar.sh    gomobile bind for arm64, arm, x86_64
├── android/                Kotlin app
│   └── app/src/main/java/org/example/patandroid/
│       ├── PatService.kt   foreground service (connectedDevice) + wake lock
│       ├── MainActivity.kt WebView shell around Pat's web UI
│       ├── SetupActivity.kt callsign / password / grid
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

## Next phases (from the plan)

- **Phase 2: Bluetooth KISS TNC.** Pat's `serial-tnc` engine opens a serial device path. Plan: the Go wrapper opens a pty (`/dev/ptmx`). Kotlin pumps bytes between the Bluetooth RFCOMM socket and the pty master. Pat's `serial-tnc.path` points at the pty slave.
- **Phase 3: USB serial / PACTOR.** Same pty bridge, fed by usb-serial-for-android.
- **Phase 4: ARDOP/VARA.** These are TCP already. Point `ardop.addr` / `vara.host` at a modem on the LAN.

## Known gaps in this scaffold

- Not yet compiled: the workspace it was written in could not reach the Go module proxy or Google's Android SDK host. Expect a few small compile fixes on the first build.
- The password is stored in Pat's `config.json` (mode 0600, app-private). Move it to Android Keystore before release.
- The web UI listens on loopback only. Other apps on the same device could still reach it. Consider a random port plus a token.
