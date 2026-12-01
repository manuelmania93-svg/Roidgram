#!/bin/bash
# Upgrade-path proof: install v3.6 universal, seed a data marker, update to v3.8 universal
# with `adb install -r`, assert the marker survived. Also records what the installer says for the
# arm64-only files (an x86_64 emulator cannot run them, but a PARSE failure would show up
# before an ABI failure). Everything is written to /tmp/upgrade-report.txt.
R=/tmp/upgrade-report.txt
: > $R
log() { echo "$@" | tee -a $R; }
PKG=app.roidgram
adb wait-for-device
adb root >/dev/null 2>&1; sleep 3; adb wait-for-device
log "== install v3.6 universal"
log "$(adb install /tmp/v36-universal.apk 2>&1)"
adb shell am start -n $PKG/org.telegram.ui.LaunchActivity >/dev/null 2>&1; sleep 8
adb shell am force-stop $PKG
UID_=$(adb shell stat -c %u /data/data/$PKG | tr -d '\r')
adb shell "mkdir -p /data/data/$PKG/files && echo upgrade-marker-123 > /data/data/$PKG/files/marker.txt && chown $UID_:$UID_ /data/data/$PKG/files/marker.txt"
log "marker before: $(adb shell cat /data/data/$PKG/files/marker.txt | tr -d '\r')"
log "versionCode before: $(adb shell dumpsys package $PKG | grep -m1 versionCode)"
log "== update to v3.8 universal (adb install -r)"
log "$(adb install -r /tmp/v38-universal.apk 2>&1)"
log "versionCode after: $(adb shell dumpsys package $PKG | grep -m1 versionCode)"
log "marker after: $(adb shell cat /data/data/$PKG/files/marker.txt 2>&1 | tr -d '\r')"
adb shell am start -n $PKG/org.telegram.ui.LaunchActivity >/dev/null 2>&1; sleep 8
log "process alive after launch: $(adb shell pidof $PKG | tr -d '\r')"
log "== arm64-only files on an x86_64 emulator (ABI error = parsed fine; PARSE error = package problem)"
for f in v38-arm64 v37-arm64 v36-arm64; do
  log "-- $f"
  log "$(adb install -r /tmp/$f.apk 2>&1)"
done
log "marker end: $(adb shell cat /data/data/$PKG/files/marker.txt 2>&1 | tr -d '\r')"
log "versionCode end: $(adb shell dumpsys package $PKG | grep -m1 versionCode)"
adb logcat -d > /tmp/upgrade-logcat.txt 2>&1
exit 0
# run 1
