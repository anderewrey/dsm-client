#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Makes the emulator trust the certificate authority of mock-nas as one of Android's own, until it restarts: the app is tested
# with the verification it ships with. Needs adb root.
# Usage: emulator/trust.sh ca.pem
set -euo pipefail
name="$(openssl x509 -subject_hash_old -noout -in "$1").0"
adb push "$1" "/data/local/tmp/$name" > /dev/null
adb shell "
set -e
all=/data/local/tmp/cacerts
umount /system/etc/security/cacerts 2> /dev/null || true
rm -rf \$all && mkdir \$all
# Android 14 and later keep them in the module of its TLS library.
from=/apex/com.android.conscrypt/cacerts
[ -d \$from ] || from=/system/etc/security/cacerts
cp \$from/* \$all/
mount -t tmpfs tmpfs /system/etc/security/cacerts
mv \$all/* /data/local/tmp/$name /system/etc/security/cacerts/
chown root:root /system/etc/security/cacerts/*
chmod 644 /system/etc/security/cacerts/*
chcon u:object_r:system_file:s0 /system/etc/security/cacerts/*
if [ \$from != /system/etc/security/cacerts ]; then
    # Each process sees its own mounts, inherited from the one that starts the apps.
    for process in 1 \$(pidof zygote64 zygote || true); do
        nsenter --mount=/proc/\$process/ns/mnt -- mount --bind /system/etc/security/cacerts \$from
    done
fi
"
