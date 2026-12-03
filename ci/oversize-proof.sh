#!/usr/bin/env bash
set -x
EV=/tmp/oversize-evidence; mkdir -p $EV
adb wait-for-device
adb install -r -g /tmp/roidgram.apk
adb install -r /tmp/roidgram-test.apk
PKG=$(adb shell pm list packages | grep -o 'app\.roidgram[a-z.]*' | grep -v test | head -1)
D=/sdcard/Android/data/$PKG/files
adb shell mkdir -p $D
adb push /tmp/sample.mp4 $D/sample.mp4
adb push /tmp/sample2.mp4 $D/sample2.mp4
adb shell am instrument -w -r -e class org.telegram.messenger.video.OversizeCompressorTest -e cap 20000000 ${PKG}.test/androidx.test.runner.AndroidJUnitRunner | tee $EV/instrument.log
adb pull $D/oversize-report.txt $EV/report.txt
adb pull $D/oversize-out.mp4 $EV/oversize-out.mp4
adb pull $D/oversize-report-fallback.txt $EV/report-fallback.txt
adb pull $D/oversize-out-fallback.mp4 $EV/oversize-out-fallback.mp4
adb pull $D/oversize-report-downscale.txt $EV/report-downscale.txt
adb pull $D/oversize-report-ffmpeg.txt $EV/report-ffmpeg.txt
adb pull $D/oversize-report-split.txt $EV/report-split.txt
adb logcat -d > $EV/logcat.txt
exit 0
