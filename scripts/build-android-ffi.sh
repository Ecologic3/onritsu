#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles crates/core-ffi (onritsu-core lofty tagger) into Android jniLibs.
# Requires: cargo-ndk + Android NDK r28 or newer (ANDROID_NDK_HOME) + rustup Android targets:
#   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$ROOT_DIR/android/app/src/main/jniLibs"
MIN_SDK=26
# Google Play requires 64-bit libraries to support 16 KB memory pages.
PAGE_SIZE=16384

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -n "$SDK_DIR" && -d "$SDK_DIR/ndk" ]]; then
    ANDROID_NDK_HOME="$(find "$SDK_DIR/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
  fi
fi
if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "$ANDROID_NDK_HOME" ]]; then
  echo "Android NDK not found. Set ANDROID_NDK_HOME or ANDROID_HOME." >&2
  exit 1
fi
export ANDROID_NDK_HOME

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"
cd "$ROOT_DIR"

export RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=$PAGE_SIZE"
export CARGO_PROFILE_RELEASE_LTO=true
export CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1
export CARGO_PROFILE_RELEASE_STRIP=symbols
# A separate target dir keeps these flags from invalidating the server's release build.
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$ROOT_DIR/target}/android-ffi"

cargo ndk \
  -t arm64-v8a \
  -t armeabi-v7a \
  -t x86_64 \
  --platform "$MIN_SDK" \
  -o "$OUT_DIR" \
  build --release --locked -p onritsu-core-ffi

READELF="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-readelf | head -n 1)"
JNI_SYMBOL=Java_app_onritsu_android_data_local_CoreTagBridge_nativeWriteTags
for abi in arm64-v8a armeabi-v7a x86_64; do
  so="$OUT_DIR/$abi/libonritsu_core_ffi.so"
  if [[ ! -f "$so" ]]; then
    echo "Missing $so" >&2
    exit 1
  fi
  if ! "$READELF" --dyn-syms --wide "$so" | grep -q "$JNI_SYMBOL"; then
    echo "$so does not export $JNI_SYMBOL" >&2
    exit 1
  fi
  while read -r align; do
    if (( align < PAGE_SIZE )); then
      echo "$so has a LOAD segment aligned to $align, expected at least $PAGE_SIZE" >&2
      exit 1
    fi
  done < <("$READELF" --program-headers --wide "$so" | awk '$1 == "LOAD" { print $NF }')
  echo "$abi: $(du -h "$so" | cut -f1), 16 KB aligned"
done

echo "Built libonritsu_core_ffi.so into $OUT_DIR"
