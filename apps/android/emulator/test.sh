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
for _ in $(seq 50); do [ "$(wc -l < "$out/nas.txt")" -ge 3 ] && break; sleep 0.1; done
nas="$(sed -n 1p "$out/nas.txt")"
adb root > "$out/adb.txt"
adb wait-for-device
adb reverse "tcp:${nas##*:}" "tcp:${nas##*:}" >> "$out/adb.txt"
emulator/trust.sh "$(sed -n 2p "$out/nas.txt")"

# The first address of the mock answers on Wi-Fi only, as a NAS at home: elsewhere it says nothing. Nobody asks Synology's
# directory for the addresses of a NAS that does not exist.
home="$(adb shell ip -o link | tr -d '\r' | grep -oE 'wlan[0-9]+' | head -1)"
port="${nas##*:}"
adb shell "
iptables -D OUTPUT -j tests 2> /dev/null; iptables -N tests 2> /dev/null; iptables -F tests
iptables -A tests ! -o $home -d 10.0.2.2 -p tcp --dport $port -j DROP
iptables -I OUTPUT -j tests
printf '127.0.0.1 localhost global.quickconnect.to\n::1 ip6-localhost\n' > /data/local/tmp/hosts
chmod 644 /data/local/tmp/hosts; chcon u:object_r:system_file:s0 /data/local/tmp/hosts
for process in 1 \$(pidof netd); do nsenter --mount=/proc/\$process/ns/mnt -- mount --bind /data/local/tmp/hosts /system/etc/hosts; done
iptables -L tests -v -n; ping -c 1 -W 1 global.quickconnect.to | head -1" >> "$out/adb.txt" 2>&1

for apk in build/outputs/apk/debug testplayer/build/outputs/apk/debug build/outputs/apk/androidTest/debug; do
    # Otherwise Android hides the test player from the app.
    adb install -r -t --force-queryable "$(ls "$apk"/*.apk)" >> "$out/adb.txt"
done
# Otherwise Android asks for it over the screen after a login.
adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
adb logcat -c
adb shell am instrument -w -e nas "$nas" -e away "$(sed -n 3p "$out/nas.txt")" ${1:+-e test "'$1'"} "$app.test/$app.app.TestRunner" | tee "$out/report.txt"
adb exec-out "cat /data/data/$app/files/logs/*.txt" > "$out/app.txt" || true
adb logcat -d > "$out/logcat.txt"
# What a player is told when a song cannot be read: to look at, not a test.
grep RESULT "$out/app.txt" || true
grep -q '^OK (' "$out/report.txt"
