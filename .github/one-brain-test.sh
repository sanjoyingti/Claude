#!/usr/bin/env bash
# The new pages on GitHub's Android emulator. Arguments: the APK, the test APK, the parts to run.
PKG=com.arin.app
python3 .github/one-brain-api.py 9101 api.log > api-out.txt 2>&1 &
mkdir -p result
adb wait-for-device
# Android's filter for apps on x86 emulators also refuses calls that only x86 programs make (dup2 and others), so no Linux program runs
# there. Phones (arm64) don't have those calls. On this emulator alone the filter is left out, so Arin's Linux can be tried.
adb root > /dev/null; sleep 3; adb wait-for-device
adb shell "setenforce 0; setprop sys.boot_completed 0; stop; sleep 2; start"
for i in $(seq 1 90); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done; sleep 8
adb install -r -g "$1" > result/install.txt 2>&1 || { cat result/install.txt; exit 1; }
adb install -r -t "$2" >> result/install.txt 2>&1 || { cat result/install.txt; exit 1; }
adb reverse tcp:9101 tcp:9101
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
adb shell appops set $PKG MANAGE_EXTERNAL_STORAGE allow 2>/dev/null
adb shell cmd deviceidle whitelist +$PKG > /dev/null
adb shell settings put global settings_enable_monitor_phantom_procs false
adb logcat -c
timeout ${LIMIT:-5400} adb shell am instrument -w -e class com.arin.brain.BrainTest -e part "$3" -e way "${4:-}" $PKG.test/androidx.test.runner.AndroidJUnitRunner > result/instrument.txt 2>&1
adb exec-out run-as $PKG cat files/brain-check.txt > result/check.txt 2>/dev/null
adb exec-out run-as $PKG tar cf - -C files shots > result/shots.tar 2>/dev/null && tar xf result/shots.tar -C result; rm -f result/shots.tar
adb exec-out run-as $PKG cat files/linux/rootfs/root/.arin/brain/engine.log > result/engine.log 2>/dev/null
adb exec-out run-as $PKG tar cf - -C files/linux/rootfs/root/.npm _logs 2>/dev/null | tar xf - -C result 2>/dev/null
adb logcat -d -b crash > result/crash.txt 2>/dev/null
adb logcat -d | grep -E "BrainTest|AndroidRuntime|ANR in|lowmemorykiller|Killing.*arin" | tail -400 > result/log.txt
cp api.log result/api.txt 2>/dev/null
command -v montage > /dev/null && (cd result/shots && ls *.jpg | split -l 10 - ../set- && for s in ../set-*; do montage $(cat $s) -tile 5x2 -geometry +6+6 -background '#444' ../$(basename $s).jpg; rm $s; done)
echo "=== result"; cat result/check.txt; tail -12 result/instrument.txt | cut -c1-600; head -60 result/crash.txt | cut -c1-300
exit 0
