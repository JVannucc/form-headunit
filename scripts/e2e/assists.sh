#!/bin/bash
# End-to-end check of the 1.0.14 ride assists on the emulator (never a phone on USB):
#   1. auto-lap every 1 km on a free ride
#   2. a workout's steps are its laps, and auto-lap stays off during it
#   3. "Forgot to start?" appears when riding without recording, and the ride keeps those minutes
#   4. the self-update job runs and records its result
# Each ride's FIT is pulled and checked; results and screenshots go to scripts/e2e/results/.
# Failure modes these answer: docs/RIDE-ASSISTS.md (A, B, C) and docs/AUTO-UPDATE.md.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
source "$HERE/../battery/ui.sh"
OUT=$HERE/results; mkdir -p "$OUT"; SHOTS=$OUT; LOG=$OUT/assists.txt; : > "$LOG"
log(){ echo "$*" | tee -a "$LOG"; }
LAT=-27.4800; LON=153.0260
ride_for(){ # ride_for <seconds>: ~7.8 m/s north
  for i in $(seq 1 "$1"); do LAT=$(python3 -c "print(round($LAT + 0.00007,7))"); fix "$LAT" "$LON" 16; sleep 0.93; done
}
stand_for(){ for i in $(seq 1 "$1"); do fix "$LAT" "$LON" 0; sleep 0.95; done; }
finish_and_save(){ # through the buttons the rider sees, never blind coordinates
  adb shell input keyevent KEYCODE_WAKEUP; sleep 1
  tap_text "Pause" >/dev/null; sleep 1; tap_text "Finish" >/dev/null; sleep 2
  for i in 1 2 3; do tap_text "Save to Form" >/dev/null && break; adb shell input swipe 540 1900 540 500 200; sleep 1; done
  sleep 3; tap_text "Overview" >/dev/null; sleep 2
}
newest_fit(){ # newest_fit <label>: pulls the newest pending ride and checks it
  local f; f=$(adb shell run-as $PKG ls -t files/pending_rides | grep '\.fit' | head -1 | tr -d '\r')
  adb exec-out run-as $PKG cat "files/pending_rides/$f" > "$OUT/$1.fit"
  python3 "$HERE/fitcheck.py" "$OUT/$1.fit" | tee -a "$LOG"
}
restart_app(){ adb shell am force-stop $PKG; sleep 1; adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 6; }

adb shell input keyevent KEYCODE_WAKEUP; adb shell svc power stayon true
fix "$LAT" "$LON" 0; sleep 2

# A short workout for today: 60 s warm-up, 45 s work, 45 s recovery, 60 s cool-down.
TODAY=$(date +%Y-%m-%d)
cat > "$OUT/workouts.json" <<EOF
[{"id":"e2e-steps","name":"E2E Step Laps","date":"$TODAY","durationMinutes":4,
  "steps":[{"phase":"warmup","durationSeconds":60,"targetType":"power","targetMin":50,"targetMax":60},
           {"phase":"work","durationSeconds":45,"targetType":"power","targetMin":90,"targetMax":100},
           {"phase":"recovery","durationSeconds":45,"targetType":"power","targetMin":50,"targetMax":55},
           {"phase":"cooldown","durationSeconds":60,"targetType":"power","targetMin":45,"targetMax":55}]}]
EOF
adb push "$OUT/workouts.json" /data/local/tmp/workouts.json >/dev/null
adb shell "run-as $PKG sh -c 'cat /data/local/tmp/workouts.json > files/workouts.json'"
restart_app

# ── 1. Auto-lap every 1 km on a free ride ──
log "== 1. auto-lap 1 km, free ride"
tap_text "Sensors" >/dev/null; sleep 1
for i in 1 2 3 4; do texts | grep -q "Every 1 km" && break; adb shell input swipe 540 1900 540 900 300; tap_text "Off" >/dev/null && break; done
texts | grep -o "Every 1 km" | head -1 | tee -a "$LOG"; shot e2e-1-autolap-setting
tap_text "Overview" >/dev/null
tap_text "Free ride" >/dev/null; sleep 2
ride_for 300            # ~2.3 km: expect distance laps at 1 and 2 km, then the rest
finish_and_save
newest_fit e2e-1-autolap

# ── 2. Workout steps are the laps; no auto-lap during it ──
log "== 2. workout step laps (auto-lap still set to 1 km)"
# The session card draws its text itself, so tap the card (top of Overview) rather than a label.
tap_text "Overview" >/dev/null; adb shell input swipe 540 700 540 1900 200; sleep 1
adb shell input tap 540 750; sleep 2; texts | grep -q RECORDING && log "workout ride started" || log "workout ride NOT started"; shot e2e-2-workout-ride
ride_for 240            # 210 s of steps (~1.6 km) and 30 s after: 4 step laps + 1, none by distance
finish_and_save
newest_fit e2e-2-workout

# ── 3. Forgot to start ──
log "== 3. forgot to start"
stand_for 5
ride_for 80
PROMPT=$(texts | grep -o "Forgot to start?" | head -1); log "prompt: ${PROMPT:-NOT SHOWN}"; shot e2e-3-prompt
tap_text "Start ride" >/dev/null; sleep 2
log "moving time right after Start ride (expect over a minute, the buffered riding): $(texts | grep -o "MOVING TIME | [0-9:]*" | head -1)"
ride_for 30
finish_and_save
newest_fit e2e-3-forgot

# ── 4. Self-update job ──
log "== 4. self-update job"
adb shell dumpsys battery set ac 1
adb shell cmd jobscheduler run -f $PKG 7301 | tee -a "$LOG"
sleep 25
adb shell dumpsys battery reset
tap_text "Sensors" >/dev/null; sleep 1
for i in 1 2 3 4; do adb shell input swipe 540 1900 540 900 300; done
texts | grep -o "Checked for updates[^|]*\|Never checked[^|]*" | head -1 | tee -a "$LOG"; shot e2e-4-update-line
adb shell run-as $PKG cat shared_prefs/form_auto_update.xml 2>/dev/null | tee -a "$LOG"
tap_text "Overview" >/dev/null
adb shell svc power stayon false
log "done"
