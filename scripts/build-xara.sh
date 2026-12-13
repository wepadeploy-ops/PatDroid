#!/usr/bin/env bash
# Builds the xara VARA-compatible modem (third_party/xara, Rust) as libxara_ffi.so
# for Android and puts it in android/app/src/main/jniLibs/<abi>/.
#   scripts/build-xara.sh [ABI...]   (default: arm64-v8a armeabi-v7a x86_64)
# Needs: rustup with the Android targets
#   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
# and the Android NDK (ANDROID_NDK_HOME, else the newest one in $ANDROID_HOME/ndk).
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(pwd)
export PATH="$HOME/.cargo/bin:$PATH"

: "${ANDROID_HOME:?set ANDROID_HOME to your Android SDK}"
ndk=${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1 || true)}
[[ -d "$ndk" ]] || { echo "Android NDK not found" >&2; exit 1; }

git submodule update --init third_party/xara

# PatDroid's changes to xara (patches/xara/*.patch), applied for the build and
# taken out again afterwards, so the submodule stays as NR5P published it.
patches=($(ls patches/xara/*.patch 2>/dev/null || true))
unpatch() {
  for ((i=${#patches[@]}-1; i>=0; i--)); do
    git -C third_party/xara apply -R "$root/${patches[i]}" 2>/dev/null || true
  done
}
for p in "${patches[@]}"; do
  # Left applied by an interrupted build: fine as it is.
  git -C third_party/xara apply -R --check "$root/$p" 2>/dev/null && continue
  git -C third_party/xara apply "$root/$p" || { echo "patch $p does not apply" >&2; unpatch; exit 1; }
done
trap unpatch EXIT

case "$(uname -s)" in
  Darwin) host=darwin-x86_64; ext="" ;;
  MINGW*|MSYS*|CYGWIN*) host=windows-x86_64; ext=".cmd" ;;
  *) host=linux-x86_64; ext="" ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
api=26 # the app's minSdk

[[ $# -gt 0 ]] || set -- arm64-v8a armeabi-v7a x86_64
for abi in "$@"; do
  case $abi in
    arm64-v8a)   target=aarch64-linux-android;   clang=aarch64-linux-android ;;
    armeabi-v7a) target=armv7-linux-androideabi; clang=armv7a-linux-androideabi ;;
    x86_64)      target=x86_64-linux-android;    clang=x86_64-linux-android ;;
    *) echo "unknown ABI $abi" >&2; exit 2 ;;
  esac
  var=$(echo "$target" | tr 'a-z-' 'A-Z_')
  export "CARGO_TARGET_${var}_LINKER=$bin/$clang$api-clang$ext"
  # "registered" only builds in the High Speed levels; the app turns them on
  # (--registered) only when the user says they hold a VARA licence.
  cargo build --manifest-path third_party/xara/Cargo.toml --locked --release \
    -p xara-ffi --features registered --target "$target"
  out="android/app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  cp "third_party/xara/target/$target/release/libxara_ffi.so" "$out/"
  echo "Built $out/libxara_ffi.so"
done
