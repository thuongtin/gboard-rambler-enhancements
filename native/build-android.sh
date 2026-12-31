#!/usr/bin/env bash
# Builds libtinyasr_rambler.so for Android arm64-v8a with 16 KiB ELF page alignment
# and installs it into patches/src/main/resources/tinyasr/lib/arm64-v8a/.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
NATIVE_DIR="$ROOT_DIR/native"
OUT_DIR="$ROOT_DIR/patches/src/main/resources/tinyasr/lib/arm64-v8a"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  if [[ -d "$SDK/ndk" ]]; then
    ANDROID_NDK_HOME="$(ls -d "$SDK"/ndk/* | sort -V | tail -n 1)"
  fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "$ANDROID_NDK_HOME" ]]; then
  echo "ANDROID_NDK_HOME not found. Set ANDROID_NDK_HOME or ANDROID_HOME." >&2
  exit 1
fi

HOST_TAG=""
for candidate in darwin-x86_64 darwin-arm64 linux-x86_64; do
  if [[ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$candidate/bin" ]]; then
    HOST_TAG="$candidate"
    break
  fi
done
if [[ -z "$HOST_TAG" ]]; then
  echo "No NDK LLVM toolchain found under $ANDROID_NDK_HOME" >&2
  exit 1
fi

TOOLCHAIN_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN_BIN/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

cd "$NATIVE_DIR"
cargo test --release -p tinyasr_rambler
cargo build --release --lib -p tinyasr_rambler --target aarch64-linux-android

mkdir -p "$OUT_DIR"
cp "$NATIVE_DIR/target/aarch64-linux-android/release/libtinyasr_rambler.so" "$OUT_DIR/libtinyasr_rambler.so"
"$TOOLCHAIN_BIN/llvm-strip" --strip-unneeded "$OUT_DIR/libtinyasr_rambler.so"

echo "Built $OUT_DIR/libtinyasr_rambler.so"
ls -lh "$OUT_DIR/libtinyasr_rambler.so"
"$TOOLCHAIN_BIN/llvm-readelf" -l "$OUT_DIR/libtinyasr_rambler.so" | grep LOAD
"$TOOLCHAIN_BIN/llvm-nm" -D --defined-only "$OUT_DIR/libtinyasr_rambler.so" | grep Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative
