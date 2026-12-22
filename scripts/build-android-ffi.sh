#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles crates/core-ffi (onritsu-core lofty tagger) into Android jniLibs.
# Requires: cargo-ndk + Android NDK + rustup Android targets:
#   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$ROOT_DIR/android/app/src/main/jniLibs"

mkdir -p "$OUT_DIR"
cd "$ROOT_DIR"

cargo ndk \
  -t arm64-v8a \
  -t armeabi-v7a \
  -t x86_64 \
  -o "$OUT_DIR" \
  build --release -p onritsu-core-ffi

echo "Built libonritsu_core_ffi.so into $OUT_DIR"
