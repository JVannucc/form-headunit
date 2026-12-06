#!/bin/bash
# Repeatable battery-cost measurement for the Form head unit on the emulator (never the USB phone).
# Usage: measure.sh <label> <ride_seconds> <idle_seconds> <standby_seconds>
# Writes $OUT/<label>.txt. Assumes the app is installed and on Overview, courses loaded.
set -u
SP=$(cd "$(dirname "$0")" && pwd); OUT=${BATTERY_OUT:-$SP/results}; mkdir -p "$OUT"
source $SP/ui.sh
L=$1; RIDE=${2:-300}; IDLE=${3:-120}; STBY=${4:-300}
R=$OUT/$L.txt; : > $R
pid(){ adb shell pidof $PKG | tr -d '\r'; }
cpu(){ adb shell cat /proc/$(pid)/stat | awk '{print $14+$15}'; }   # utime+stime, clock ticks (1/100 s)
frames(){ adb shell dumpsys gfxinfo $PKG | awk '/Total frames rendered/{print $4; exit}'; }
gps(){ adb shell dumpsys location | grep -A3 "gps provider" | grep -c "ProviderRequest\[@" ; }
wakelocks(){ adb shell dumpsys power | sed -n '/Wake Locks: size/,/^$/p' | grep -i "$PKG\|formendurance" | sed 's/^ *//' | head -5; }
snap(){ echo "$1 cpu=$(cpu) frames=$(frames)"; }
log(){ echo "$*" | tee -a $R; }

adb shell dumpsys batterystats --reset >/dev/null
adb shell dumpsys gfxinfo $PKG reset >/dev/null
adb shell svc power stayon false
adb shell settings put system screen_off_timeout 60000
adb shell input keyevent KEYCODE_WAKEUP; sleep 1
fix -27.4800 153.0260 0; sleep 2

# --- RIDE: screen on, GPS 1 Hz moving at ~29 km/h ---
tap_text "Start" >/dev/null || { log "could not start ride"; exit 1; }
sleep 2; adb shell dumpsys gfxinfo $PKG reset >/dev/null
c0=$(cpu); f0=$(frames); t0=$(date +%s); LAT=-27.4800
for i in $(seq 1 $RIDE); do LAT=$(python3 -c "print(round($LAT + 0.00007,7))"); fix $LAT 153.0260 16; sleep 0.93; done
c1=$(cpu); f1=$(frames); t1=$(date +%s)
log "RIDE   ${RIDE}s  cpu_ticks=$((c1-c0))  cpu_pct=$(python3 -c "print(round(($c1-$c0)/($t1-$t0),2))")  frames=$((f1-f0))  fps=$(python3 -c "print(round(($f1-$f0)/($t1-$t0),2))")"
log "RIDE   wakelocks: $(wakelocks | tr '\n' ';')"
# --- RIDE with screen off (unit in pocket / auto screen-off) ---
adb shell input keyevent KEYCODE_SLEEP; sleep 2
c0=$(cpu); f0=$(frames); t0=$(date +%s)
for i in $(seq 1 60); do LAT=$(python3 -c "print(round($LAT + 0.00007,7))"); fix $LAT 153.0260 16; sleep 0.93; done
c1=$(cpu); f1=$(frames); t1=$(date +%s)
log "RIDE_SCREEN_OFF 60s  cpu_ticks=$((c1-c0))  cpu_pct=$(python3 -c "print(round(($c1-$c0)/($t1-$t0),2))")  frames=$((f1-f0))"
adb shell input keyevent KEYCODE_WAKEUP; sleep 2
# finish + save
adb shell input tap 845 2305; sleep 1; adb shell input tap 170 2305; sleep 2
adb shell input swipe 540 1900 540 500 200; sleep 1; tap_text "Save to Form" >/dev/null; sleep 3
tap_text "Overview" >/dev/null; sleep 2

# --- IDLE: screen on at Overview, not riding, not moving ---
c0=$(cpu); f0=$(frames); t0=$(date +%s)
for i in $(seq 1 $IDLE); do fix -27.4800 153.0260 0; sleep 0.95; done
c1=$(cpu); f1=$(frames); t1=$(date +%s)
log "IDLE   ${IDLE}s  cpu_ticks=$((c1-c0))  cpu_pct=$(python3 -c "print(round(($c1-$c0)/($t1-$t0),2))")  frames=$((f1-f0))  fps=$(python3 -c "print(round(($f1-$f0)/($t1-$t0),2))")"
log "IDLE   gps_requests_active=$(gps)  keep_screen_on=$(adb shell dumpsys window | grep -c 'FLAG_KEEP_SCREEN_ON\|KEEP_SCREEN_ON')"

# --- STANDBY: screen off, not riding ---
adb shell input keyevent KEYCODE_SLEEP; sleep 5
c0=$(cpu); t0=$(date +%s)
sleep $STBY
c1=$(cpu); t1=$(date +%s)
log "STANDBY ${STBY}s  cpu_ticks=$((c1-c0))  cpu_pct=$(python3 -c "print(round(($c1-$c0)/($t1-$t0),2))")"
log "STANDBY gps: $(adb shell dumpsys location | grep -A4 'gps provider' | grep -o 'ProviderRequest\[[^]]*\]' | head -1)"
log "STANDBY wakelocks: $(wakelocks | tr '\n' ';')"
log "STANDBY ble_adv: $(adb shell dumpsys bluetooth_manager 2>/dev/null | grep -iE 'advertis' | head -3 | tr -s ' ' | tr '\n' ';')"
adb shell dumpsys batterystats --charged $PKG > $OUT/$L-batterystats.txt 2>/dev/null
log "batterystats: $(grep -E 'Wake lock|Sensor|Wifi|Bluetooth|Total cpu time|Estimated power' $OUT/$L-batterystats.txt | head -12 | tr -s ' ' | tr '\n' ';')"
adb shell input keyevent KEYCODE_WAKEUP
