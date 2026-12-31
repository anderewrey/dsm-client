#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Builds dsm-client for Android into library/ (git-ignored), where Gradle takes it: the native library per ABI, the
# Kotlin bindings, and Cargo.lock for the version of the certificate verifier.
#
# Usage: ./build-library.sh [abi ...]     arm64-v8a by default; x86_64 for an emulator
# Needs: rustup with the Android targets, cargo-ndk, and an Android NDK (ANDROID_NDK_HOME).
set -euo pipefail
cd "$(dirname "$0")"
out="$PWD/library"
if [ $# -eq 0 ]; then set -- arm64-v8a; fi
abis=()
for abi in "$@"; do abis+=(-t "$abi"); done
rm -rf "$out"
mkdir -p "$out/jniLibs" "$out/kotlin"

cd ../..
# Phones with 16 KB pages (Android 15 and later) refuse a library aligned on less.
RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384" \
    cargo ndk --platform 28 "${abis[@]}" -o "$out/jniLibs" build -p dsm-ffi --release

# From the library as built: UniFFI reads its symbols. Then they only take room.
cargo run -q -p uniffi-bindgen -- generate --library "$(find "$out/jniLibs" -name libdsm_ffi.so | head -n 1)" \
    --language kotlin --no-format --out-dir "$out/kotlin"
find "$out/jniLibs" -name '*.so' \
    -exec "$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-strip)" --strip-unneeded {} +
cp -r bindings/kotlin/src/main/kotlin/. "$out/kotlin/"
cp Cargo.lock "$out/"
find "$out/jniLibs" -name '*.so' -exec ls -l {} +
