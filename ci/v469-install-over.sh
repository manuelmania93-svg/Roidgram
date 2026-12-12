#!/usr/bin/env bash
set -euo pipefail
exec > >(tee /tmp/v469-install.log) 2>&1
trap 'adb logcat -d -t 600 -s PackageManager PackageInstaller PackageInstallerSession AndroidRuntime || true' EXIT
pkg=app.roidgram
adb shell getprop ro.product.cpu.abilist
adb shell getprop ro.dalvik.vm.native.bridge
update=arm64
if [ "$APK_KIND" = arm64-to-universal ]; then update=universal; fi
adb root
adb wait-for-device
adb install --no-streaming /tmp/Roidgram-v4.68-arm64.apk
adb shell dumpsys package "$pkg" | grep 'versionCode=1466 '
base=/data/user/0/$pkg
uid=$(adb shell stat -c %u "$base" | tr -d '\r')
marker=$base/files/roidgram-upgrade-proof
adb shell "mkdir -p $base/files && chown $uid:$uid $base/files && echo persisted > $marker && chown $uid:$uid $marker"
test "$(adb shell cat "$marker" | tr -d '\r')" = persisted
adb install --no-streaming -r "/tmp/Roidgram-v4.69-$update.apk"
adb shell dumpsys package "$pkg" | grep 'versionCode=1467 '
test "$(adb shell cat "$marker" | tr -d '\r')" = persisted
test "$(adb shell stat -c %u "$base" | tr -d '\r')" = "$uid"
adb shell dumpsys package "$pkg" | grep 'primaryCpuAbi=arm64-v8a'
echo 'INSTALL_OVER_OK: version advanced, data marker and package UID preserved'
