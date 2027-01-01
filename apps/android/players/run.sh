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
# Each test of the emulator begins with a login, and leaves it. The rest of the test does not matter here. Android may stop the
# app before it has written what was typed: then again.
for _ in 1 2 3; do
    adb shell am instrument -w -e nas "$nas" -e test a_player_sees "$app.test/$app.app.TestRunner" > "$out/login.txt"
    adb shell grep -q localhost "/data/data/$app/shared_prefs/login.xml" && break
done
adb logcat -c
# What the test player hears goes there; Android lets no app listen from the background without this.
adb logcat -G 8M
adb shell appops set --uid "$app.testplayer" RECORD_AUDIO allow
# Loud enough to be heard well.
adb shell cmd media_session volume --stream 3 --set 15
python3 players/play.py "$1" "$nas"
