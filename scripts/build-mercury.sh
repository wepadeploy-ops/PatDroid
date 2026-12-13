#!/usr/bin/env bash
# Builds the Mercury HF modem (third_party/mercury, C, GPL-3.0) for Android and puts
# it in android/app/src/main/jniLibs/<abi>/libmercury.so. It is a program, not a
# library: the app runs it as its own process and Pat talks to it over TCP. The
# name is what makes Android install it where it may be run.
#   scripts/build-mercury.sh [ABI...]   (default: arm64-v8a armeabi-v7a x86_64)
# Needs the Android NDK (ANDROID_NDK_HOME, else the newest one in $ANDROID_HOME/ndk).
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(pwd)

: "${ANDROID_HOME:?set ANDROID_HOME to your Android SDK}"
ndk=${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1 || true)}
[[ -d "$ndk" ]] || { echo "Android NDK not found" >&2; exit 1; }

[[ -e third_party/mercury/.git ]] || git submodule update --init third_party/mercury

case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  MINGW*|MSYS*|CYGWIN*) host=windows-x86_64; ndk=$(cygpath -m "$ndk") ;;
  *) host=linux-x86_64 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
make=$(command -v make || echo "$ndk/prebuilt/$host/bin/make")
api=26 # the app's minSdk
hash=$(git -C third_party/mercury rev-parse --short=8 HEAD)

[[ $# -gt 0 ]] || set -- arm64-v8a armeabi-v7a x86_64
for abi in "$@"; do
  case $abi in
    arm64-v8a)   target=aarch64-linux-android ;;
    armeabi-v7a) target=armv7a-linux-androideabi ;;
    x86_64)      target=x86_64-linux-android ;;
    *) echo "unknown ABI $abi" >&2; exit 2 ;;
  esac
  # A fresh copy with PatDroid's changes (patches/mercury/*.patch): the
  # submodule stays as Rhizomatica published it.
  src="android/app/build/mercury/$abi"
  rm -rf "$src" && mkdir -p "$src"
  git -C third_party/mercury -c core.autocrlf=false archive HEAD \
    Makefile config.mk main.c audioio common data_interfaces datalink_arq datalink_broadcast \
    gui_interface/*.c gui_interface/*.h gui_interface/Makefile gui_interface/websocket \
    host modem radio_io ':!radio_io/hamlib-*' ':!radio_io/hidapi-*' | tar -x -C "$src"
  for p in patches/mercury/*.patch; do
    (cd "$src" && patch -p1 --quiet < "$root/$p")
  done
  # In this order: the program links what internal_deps compiles.
  for goal in internal_deps mercury; do
    (cd "$src" && "$make" -s -j"$(nproc 2>/dev/null || sysctl -n hw.ncpu)" $goal \
      OS=Linux BINARY=mercury GIT_HASH="$hash" \
      CC="$bin/clang --target=$target$api" AR="$bin/llvm-ar" \
      EXTRA_LDFLAGS="-Wl,-z,max-page-size=16384 -s")
  done
  out="android/app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  cp "$src/mercury" "$out/libmercury.so"
  echo "Built $out/libmercury.so"
done
