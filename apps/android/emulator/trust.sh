#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Makes the emulator trust the certificate authority of mock-nas, until it restarts: the app is tested with the verification it
# ships with. Needs adb root and Android 14 or later.
# Usage: emulator/trust.sh ca.pem
#
# Android 14 keeps its authorities in the module of its TLS library, and leaves the old folder in /system. Only the first one gets
# ours: rustls-platform-verifier takes what is in the second for a public authority, and asks for a proof that it was not revoked.
set -euo pipefail
name="$(openssl x509 -subject_hash_old -noout -in "$1").0"
adb push "$1" "/data/local/tmp/$name" > /dev/null
adb shell "
set -e
all=/data/local/tmp/cacerts
real=/apex/com.android.conscrypt/cacerts
[ -d \$real ]
# The first time only: the folder then holds what it had, and every authority given since.
if ! mountpoint -q \$all; then
    mkdir -p \$all
    mount -t tmpfs tmpfs \$all
    cp \$real/* \$all/
    # Each process sees its own mounts, inherited from the one that starts the apps.
    for process in 1 \$(pidof zygote64 zygote || true); do
        nsenter --mount=/proc/\$process/ns/mnt -- mount --bind \$all \$real
    done
fi
mv /data/local/tmp/$name \$all/
chown root:root \$all \$all/*
chmod 755 \$all
chmod 644 \$all/*
chcon u:object_r:system_file:s0 \$all \$all/*
"
