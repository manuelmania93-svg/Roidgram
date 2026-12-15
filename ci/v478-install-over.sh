#!/usr/bin/env bash
set -euo pipefail
exec > >(tee /tmp/v478-install.log) 2>&1
trap 'adb logcat -d -t 600 -s PackageManager PackageInstaller PackageInstallerSession AndroidRuntime || true' EXIT
pkg=app.roidgram
adb shell getprop ro.product.cpu.abilist
adb shell getprop ro.dalvik.vm.native.bridge
adb root
adb wait-for-device
adb install --no-streaming "/tmp/Roidgram-v4.77-$APK_KIND.apk"
adb shell dumpsys package "$pkg" | grep 'versionCode=1475 '
base=/data/user/0/$pkg
uid=$(adb shell stat -c %u "$base" | tr -d '\r')
marker=$base/files/roidgram-upgrade-proof
adb shell "mkdir -p $base/files && chown $uid:$uid $base/files && echo persisted > $marker && chown $uid:$uid $marker"
test "$(adb shell cat "$marker" | tr -d '\r')" = persisted
adb install --no-streaming -r "/tmp/Roidgram-v4.78-$APK_KIND.apk"
adb shell dumpsys package "$pkg" | grep 'versionCode=1476 '
test "$(adb shell cat "$marker" | tr -d '\r')" = persisted
test "$(adb shell stat -c %u "$base" | tr -d '\r')" = "$uid"
if [ "$APK_KIND" = arm64 ]; then adb shell dumpsys package "$pkg" | grep 'primaryCpuAbi=arm64-v8a'; fi
echo 'INSTALL_OVER_OK: version advanced, data marker and package UID preserved'
