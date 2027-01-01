#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Tests DSM Audio in the emulator that runs, as the players see it: a test player in another app, mock-nas for the music.
#
# Usage: emulator/test.sh [part of the name of a test]
# Needs: adb, and one emulator with Android 14 or later, without Google Play (adb root). Build first, for its processor:
#   ./build-library.sh x86_64 && ./gradlew :assembleDebug :assembleDebugAndroidTest :testplayer:assembleDebug
#   cargo build -p mock-nas
# The log of the app goes to build/emulator/.
set -euo pipefail
cd "$(dirname "$0")/.."
out=build/emulator
app=io.github.anderewrey.dsmclient
mkdir -p "$out"

../../target/debug/mock-nas music > "$out/nas.txt" 2> "$out/nas-requests.txt" &
trap 'kill $!' EXIT
for _ in $(seq 50); do [ "$(wc -l < "$out/nas.txt")" -ge 2 ] && break; sleep 0.1; done
nas="$(sed -n 1p "$out/nas.txt")"
adb root > "$out/adb.txt"
adb wait-for-device
adb reverse "tcp:${nas##*:}" "tcp:${nas##*:}" >> "$out/adb.txt"
emulator/trust.sh "$(sed -n 2p "$out/nas.txt")"

for apk in build/outputs/apk/debug testplayer/build/outputs/apk/debug build/outputs/apk/androidTest/debug; do
    # Otherwise Android hides the test player from the app.
    adb install -r -t --force-queryable "$(ls "$apk"/*.apk)" >> "$out/adb.txt"
done
adb logcat -c
adb shell am instrument -w -e nas "$nas" ${1:+-e test "'$1'"} "$app.test/$app.app.TestRunner" | tee "$out/report.txt"
adb exec-out "cat /data/data/$app/files/logs/*.txt" > "$out/app.txt" || true
adb logcat -d > "$out/logcat.txt"
# What a player is told when a song cannot be read: to look at, not a test.
grep RESULT "$out/app.txt" || true
grep -q '^OK (' "$out/report.txt"
