#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Generates the bindings of one language, compiles them, and runs them against mock-nas over HTTPS.
# Usage: bindings/smoke.sh kotlin|swift
#   kotlin: Linux, needs a JDK and Gradle.
#   swift:  macOS. The test CA is added to the system keychain (sudo): meant for CI runners.
set -euo pipefail
cd "$(dirname "$0")/.."
language="${1:?kotlin or swift}"
work="$(mktemp -d)"
mock=""
trap '[ -z "$mock" ] || kill "$mock"; rm -rf "$work"' EXIT

cargo build -q -p dsm-ffi -p mock-nas -p uniffi-bindgen
case "$(uname)" in Darwin) library=libdsm_ffi.dylib ;; *) library=libdsm_ffi.so ;; esac
target/debug/uniffi-bindgen generate --library "target/debug/$library" \
    --language "$language" --no-format --out-dir "$work/bindings"

target/debug/mock-nas > "$work/mock" &
mock=$!
for _ in $(seq 50); do [ "$(wc -l < "$work/mock")" -ge 2 ] && break; sleep 0.1; done
MOCK_URL="$(sed -n 1p "$work/mock")"
SSL_CERT_FILE="$(sed -n 2p "$work/mock")"
export MOCK_URL SSL_CERT_FILE

case "$language" in
kotlin)
    BINDINGS_DIR="$work/bindings" LIBRARY_DIR="$PWD/target/debug" \
        gradle -p bindings/kotlin/smoke --console=plain -q run
    ;;
swift)
    # Apple's verifier only knows the keychain.
    sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain "$SSL_CERT_FILE"
    swiftc -swift-version 5 -o "$work/smoke" \
        -I "$work/bindings" -Xcc -fmodule-map-file="$work/bindings/dsm_ffiFFI.modulemap" \
        -L target/debug -ldsm_ffi -Xlinker -rpath -Xlinker "$PWD/target/debug" \
        "$work"/bindings/*.swift bindings/swift/smoke/main.swift
    "$work/smoke"
    ;;
esac
