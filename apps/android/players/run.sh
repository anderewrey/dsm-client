#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Plays the scenario of play.py with one real player, installed in the emulator that runs.
# Usage: players/run.sh <package>
# Needs: what emulator/test.sh needs and builds, the player installed, python3 and ffmpeg.
set -euo pipefail
cd "$(dirname "$0")/.."
app=io.github.anderewrey.dsmclient
out=build/players
mkdir -p "$out"

../../target/debug/mock-nas music > "$out/nas.txt" 2> "$out/nas-requests.txt" &
trap 'kill $!' EXIT
for _ in $(seq 50); do [ "$(wc -l < "$out/nas.txt")" -ge 2 ] && break; sleep 0.1; done
nas="$(sed -n 1p "$out/nas.txt")"
adb root; adb wait-for-device
adb reverse "tcp:${nas##*:}" "tcp:${nas##*:}"
emulator/trust.sh "$(sed -n 2p "$out/nas.txt")"
for apk in build/outputs/apk/debug testplayer/build/outputs/apk/debug build/outputs/apk/androidTest/debug; do
    adb install -r -t -g "$(ls "$apk"/*.apk)"
done
# Each test of the emulator begins with a login, and leaves it. play.py checks it: the rest of the test does not matter here.
adb shell am instrument -w -e nas "$nas" -e test a_player_sees "$app.test/$app.app.TestRunner" > "$out/login.txt"
adb logcat -c
python3 players/play.py "$1" "$nas"
