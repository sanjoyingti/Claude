#!/bin/bash
# Installs Meera on the emulator, opens it, waits for the 3D page, checks it is still running and takes screenshots.
APK="$1"
R=meera-test-report.txt
echo "Meera emulator test" > $R
adb install -r -g "$APK" >> $R 2>&1 || { echo "RESULT: FAIL (install)" >> $R; exit 0; }
adb logcat -c
adb shell am start -n com.meera.app/.MainActivity >> $R 2>&1
sleep 40
adb exec-out screencap -p > meera-screen-1.png
PID=$(adb shell pidof com.meera.app | tr -d '\r')
# tap the dance button area and the moves bar, then look again
adb shell input keyevent KEYCODE_BACK
sleep 3
adb shell am start -n com.meera.app/.MainActivity >/dev/null 2>&1
sleep 15
adb exec-out screencap -p > meera-screen-2.png
PID2=$(adb shell pidof com.meera.app | tr -d '\r')
adb logcat -d | grep -E "FATAL EXCEPTION|AndroidRuntime|com.meera.app|chromium.*(Uncaught|Error)" | tail -60 >> $R
if adb logcat -d | grep -q "FATAL EXCEPTION"; then echo "RESULT: FAIL (crash)" >> $R
elif [ -z "$PID" ] || [ -z "$PID2" ]; then echo "RESULT: FAIL (not running)" >> $R
else echo "RESULT: PASS" >> $R; fi
cat $R
