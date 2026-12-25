#!/bin/bash
# Installs the app, gives it an offline model, plays the test video, mutes, minimises the app while subtitles are
# being made, comes back, makes one part again and undoes it. Everything is written to report/.
APK="$1"; VIDEO="$2"; MODEL="$3"
P=com.arin.player2
mkdir -p report
R=report/report.txt
: > $R
say() { echo "$*" | tee -a $R; }
shot() { adb exec-out screencap -p > "report/$1.png"; }
subs() { adb shell "cat /data/data/$P/files/subs/*.json 2>/dev/null"; }
where() { # where something with this description or text is on the screen
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  adb shell cat /sdcard/ui.xml | python3 tools/find-node.py "$1"
}
tap() {
  local xy
  xy=$(where "$1") || { say "not found on screen: $1"; return 1; }
  adb shell input tap $xy
}
control() { # a button of the player, whose controls hide by themselves
  local xy
  for i in 1 2 3 4 5; do
    xy=$(where "$1") && { adb shell input tap $xy; return 0; }
    adb shell input tap 160 430
  done
  say "not found on screen: $1"; return 1
}

adb root > /dev/null; sleep 3; adb wait-for-device
adb install -r -g "$APK" >> $R 2>&1 || { say "RESULT: FAIL install"; exit 0; }
adb shell am start -W -n $P/com.arin.player.MainActivity > /dev/null; sleep 6
shot 1-home
tap "Settings"; sleep 2; shot 2-settings
adb shell am force-stop $P
OWNER=$(adb shell stat -c %U /data/data/$P)
adb shell mkdir -p /data/data/$P/files/models /data/data/$P/shared_prefs
adb push "$MODEL" /data/data/$P/files/models/ggml-base.bin > /dev/null
printf '<?xml version="1.0" encoding="utf-8"?>\n<map><string name="mode">OFFLINE</string><string name="local_model">BASE</string></map>\n' > prefs.xml
adb push prefs.xml /data/data/$P/shared_prefs/arin_player.xml > /dev/null
adb shell chown -R $OWNER:$OWNER /data/data/$P/files /data/data/$P/shared_prefs
adb shell restorecon -R /data/data/$P
adb push "$VIDEO" /data/data/$P/files/test.mp4 > /dev/null
adb shell chown $OWNER:$OWNER /data/data/$P/files/test.mp4
adb logcat -c

adb shell am start -W -n $P/com.arin.player.MainActivity -a android.intent.action.VIEW -d "file:///data/data/$P/files/test.mp4" > /dev/null
sleep 12; shot 3-playing
control "Mute" && say "mute: tapped"; sleep 0.5; shot 4-muted

PLAYED=$(where "0:00" > /dev/null && echo no || echo yes)
say "starts by itself: $PLAYED"
BEFORE=$(subs | python3 tools/count.py done)
adb shell input keyevent KEYCODE_HOME
sleep 3
adb shell dumpsys activity services $P | grep -E "isForeground|foregroundId" | head -2 | tee -a $R
adb shell cmd statusbar expand-notifications; sleep 2; shot 5-background; adb shell cmd statusbar collapse
adb shell input keyevent KEYCODE_SLEEP
T0=$SECONDS
# Android ends the app in the middle of the work: it must go on by itself
for i in $(seq 1 60); do [ "$(subs | python3 tools/count.py done)" -ge 1 ] && break; sleep 5; done
PID=$(adb shell pidof $P); adb shell kill -9 $PID; sleep 15
PID2=$(adb shell pidof $P)
say "app ended (process $PID) after $(subs | python3 tools/count.py done) piece(s); running again as: ${PID2:-not running}"
adb shell dumpsys activity services $P | grep -E "isForeground" | head -1 | tee -a $R
for i in $(seq 1 80); do
  AFTER=$(subs | python3 tools/count.py done)
  [ "$AFTER" = 3 ] && break
  sleep 5
done
say "pieces finished: $BEFORE before minimising, $AFTER with the app in the background and the screen off (of 3)"
say "time in the background: $((SECONDS - T0)) s"
subs > report/subtitles.json
subs | python3 tools/count.py check | tee -a $R

adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 1
adb shell am start -W -n $P/com.arin.player.MainActivity > /dev/null; sleep 3
sleep 4; shot 6-back-in-app
# dark mode, text size and screen density change while it is open
adb shell cmd uimode night yes; adb shell settings put system font_scale 1.15; sleep 3
adb shell cmd uimode night no; adb shell settings put system font_scale 1.0; sleep 3
where "Open video" > /dev/null && KEPT=no || KEPT=yes
say "video still open after ending the app and changing the display: $KEPT"
control "Fix subtitles"; sleep 2; shot 7-fix
tap "2 min"; sleep 1
LINES=$(subs | python3 tools/count.py lines)
tap "Delete and make again"; sleep 3
MID=$(subs | python3 tools/count.py lines)
for i in $(seq 1 90); do NOW=$(subs | python3 tools/count.py lines); [ "$NOW" -gt "$MID" ] && break; sleep 4; done
shot 8-remade
say "lines: $LINES at first, $MID after deleting, $NOW after making again"
control "More"; sleep 1; shot 9-menu; tap "Undo subtitle change"; sleep 2
UNDONE=$(subs | python3 tools/count.py lines)
say "lines after undo: $UNDONE"

# type a part in by hand: 1:38 to 1:53
type_in() { tap "$1"; sleep 1; adb shell input text "$2"; sleep 0.5; }
control "Fix subtitles"; sleep 2
type_in "Start minutes" 1; type_in "Start seconds" 38
type_in "End minutes" 0; shot 11-typed-wrong
PROBLEM=$(where "The end must be later than the start" > /dev/null && echo shown || echo missing)
type_in "End minutes" 1; type_in "End seconds" 53
adb shell input keyevent KEYCODE_ENTER; sleep 1; shot 12-typed
IN0=$(subs | python3 tools/count.py between 98 113)
tap "Delete and make again"; sleep 2
IN1=$(subs | python3 tools/count.py between 98 113)
for i in $(seq 1 60); do IN2=$(subs | python3 tools/count.py between 98 113); [ "${IN2% *}" -gt "${IN1% *}" ] && break; sleep 3; done
say "typed 1:38-1:53 (lines inside, outside): $IN0 at first, $IN1 after deleting, $IN2 after making again; wrong order warning $PROBLEM"

control "Play/Pause"; sleep 3; shot 10-playing-again

for s in 4-muted 6-back-in-app 10-playing-again; do say "picture in $s: $(python3 tools/picture.py report/$s.png)%"; done

# the fast engine, the sounds and the translation, offline, on the second video
adb shell am force-stop $P
adb shell mkdir -p /data/data/$P/files/models/fast
adb push fast-model.int8.onnx /data/data/$P/files/models/fast/model.int8.onnx > /dev/null
adb push fast-tokens.txt /data/data/$P/files/models/fast/tokens.txt > /dev/null
adb shell mkdir -p /data/data/$P/files/models/japanese
for f in japanese/*; do adb push $f /data/data/$P/files/models/japanese/ > /dev/null; done
adb push scene.mp4 /data/data/$P/files/scene.mp4 > /dev/null
adb shell "rm -f /data/data/$P/files/subs/*; chown -R $OWNER:$OWNER /data/data/$P/files; restorecon -R /data/data/$P/files"
adb shell am start -W -n $P/com.arin.player.MainActivity -a android.intent.action.VIEW -d "file:///data/data/$P/files/scene.mp4" > /dev/null
T1=$SECONDS
LAST=
seen() { local s; s=$(adb shell uiautomator dump /sdcard/u2.xml > /dev/null 2>&1; adb shell cat /sdcard/u2.xml | grep -oE "(Listening|Translating|Re-checking|Words ready|Subtitles ready)[^\"]*" | tail -1); [ "$s" != "$LAST" ] && say "    $((SECONDS - T1)) s: $s"; LAST="$s"; }
adb shell input tap 160 430
# the speech engine breaks down twice in the middle of the work: the player must not notice
MAIN=$(adb shell pidof $P); KILLED=0
for i in $(seq 1 40); do
  E=$(adb shell pidof $P:speech) && [ -n "$E" ] && { sleep 2; adb shell kill -9 $E && KILLED=$((KILLED + 1)); sleep 3; }
  [ $KILLED = 2 ] && break; sleep 0.5
done
STILL=$(adb shell pidof $P)
say "speech engine ended $KILLED times; player process $MAIN is now $STILL"
for i in $(seq 1 100); do [ "$(subs | python3 tools/count.py done)" = 1 ] && break; seen; sleep 0.5; done
FAST=$((SECONDS - T1)); say "fast engine: words of the 55 s scene ready after $FAST s"
for i in $(seq 1 60); do subs | grep -q '"l":"?' || break; sleep 1; done
sleep 12; shot 13-scene
subs > report/scene.json
subs | python3 tools/count.py scene | tee -a $R

adb logcat -d > report/logcat.txt
grep -E "FATAL EXCEPTION|signal 11|Fatal signal|ANR in $P" -A15 report/logcat.txt | head -60 >> $R
if grep -qE "FATAL EXCEPTION|Fatal signal|ANR in $P" report/logcat.txt; then say "RESULT: FAIL crash"
elif [ "$AFTER" != 3 ]; then say "RESULT: FAIL background generation did not finish"
elif ! grep -q "speech covered: OK" $R; then say "RESULT: FAIL speech without subtitles"
elif [ "$MID" -ge "$LINES" ] || [ "$NOW" -le "$MID" ] || [ "$UNDONE" != "$LINES" ]; then say "RESULT: FAIL delete / make again / undo"
elif [ "$PROBLEM" != shown ] || [ "${IN0% *}" = 0 ] || [ "${IN1% *}" != 0 ] || [ "${IN2% *}" = 0 ] || [ "${IN0#* }" != "${IN1#* }" ] || [ "${IN0#* }" != "${IN2#* }" ]; then say "RESULT: FAIL typed times"
elif ! grep -q "mute: tapped" $R; then say "RESULT: FAIL mute"
elif [ -z "$PID2" ] || [ "$KEPT" != yes ]; then say "RESULT: FAIL background end"
elif [ "${FAST:-999}" -gt 130 ]; then say "RESULT: FAIL fast engine is slow"
elif [ "$KILLED" != 2 ] || [ "$MAIN" != "$STILL" ]; then say "RESULT: FAIL the player closed with the speech engine"
elif ! grep -q "scene: OK" $R; then say "RESULT: FAIL second video"
elif [ "$PLAYED" != yes ]; then say "RESULT: FAIL the video didn't start"
elif grep -qE "picture in .*: [0-9]?%" $R; then say "RESULT: FAIL black picture"
else say "RESULT: PASS"; fi
exit 0
