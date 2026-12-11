#!/usr/bin/env bash
# Builds android/app/libs/patmobile.aar from the Go wrapper + Pat submodule.
# Needs: Go >= 1.26, Android SDK (ANDROID_HOME), NDK r27+ (ANDROID_NDK_HOME).
set -euo pipefail
cd "$(dirname "$0")/.."

: "${ANDROID_HOME:?set ANDROID_HOME to your Android SDK}"
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
  export ANDROID_NDK_HOME
fi
[[ -d "${ANDROID_NDK_HOME:-}" ]] || { echo "NDK not found; install it via sdkmanager 'ndk;27.3.13750724'"; exit 1; }

git submodule update --init --recursive third_party/pat

go install golang.org/x/mobile/cmd/gomobile@latest
go install golang.org/x/mobile/cmd/gobind@latest
export PATH="$(go env GOPATH)/bin:$PATH"

cd patmobile
# A tool directive keeps x/mobile in go.mod through `go mod tidy`; current
# gomobile refuses to bind without it (https://go.dev/issue/77183).
go get -tool golang.org/x/mobile/cmd/gobind
go mod tidy
gomobile init

mkdir -p ../android/app/libs
# arm64 for phones, arm for older phones, amd64 for the emulator.
gomobile bind -v \
  -target=android/arm64,android/arm,android/amd64 \
  -androidapi 26 \
  -trimpath -ldflags="-s -w" \
  -o ../android/app/libs/patmobile.aar \
  .
echo "Built android/app/libs/patmobile.aar"
