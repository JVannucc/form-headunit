#!/usr/bin/env bash
# ==============================================================================
# Form Head Unit — Pixel 3 (or Galaxy S8/S9/S10e) OS Strip-Down & Kiosk Script
# ==============================================================================
# Turns a factory-reset Android phone into a dedicated, ultra-long-battery
# Form Endurance bike computer:
#   1. Installs form-headunit APK
#   2. Grants GPS + BLE permissions automatically
#   3. Strips phone/Google/Samsung bloatware (reversible via factory reset)
#   4. Enables Airplane Mode (cellular + Wi-Fi off) with Bluetooth + GPS ON
#   5. Kills all UI animations & background restrictions for Form Head Unit
#   6. Sets Form Head Unit as Device Owner + Default Home Launcher (Kiosk Mode)
#
# Usage:
#   1. Factory reset the Pixel 3 (skip adding a Google account!)
#   2. Enable Developer Options -> USB Debugging
#   3. Connect via USB-C and run:
#        bash form-headunit/scripts/setup-pixel.sh [path/to/app-release.apk]
# ==============================================================================

set -euo pipefail

APK_PATH="${1:-form-headunit/app/build/outputs/apk/release/app-release.apk}"
PKG="com.formendurance.headunit"
ADMIN="$PKG/.ui.HeadUnitDeviceAdminReceiver"

if ! command -v adb >/dev/null 2>&1; then
  echo "Error: adb not found. Install with: brew install android-platform-tools"
  exit 1
fi

echo "==> Waiting for Android device over USB..."
adb wait-for-device
MODEL="$(adb shell getprop ro.product.model | tr -d '\r')"
echo "==> Connected: $MODEL"

if [[ -f "$APK_PATH" ]]; then
  echo "==> Installing $APK_PATH..."
  adb install -r "$APK_PATH"
else
  echo "!! APK not found at $APK_PATH (skipping install; pass APK path as arg 1 to install)"
fi

echo "==> Granting GPS + BLE permissions..."
for perm in \
  android.permission.ACCESS_FINE_LOCATION \
  android.permission.ACCESS_COARSE_LOCATION \
  android.permission.ACCESS_BACKGROUND_LOCATION \
  android.permission.BLUETOOTH_SCAN \
  android.permission.BLUETOOTH_CONNECT \
  android.permission.BLUETOOTH_ADVERTISE; do
  adb shell pm grant "$PKG" "$perm" 2>/dev/null || true
done

echo "==> Whitelisting Form Head Unit from Doze / battery kills..."
adb shell dumpsys deviceidle whitelist +"$PKG" >/dev/null || true

echo "==> Setting Airplane Mode ON (Cellular + Wi-Fi OFF, Bluetooth + GPS ON)..."
adb shell settings put global airplane_mode_radios cell,wifi,nfc,wimax
adb shell settings put global airplane_mode_on 1
adb shell am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null 2>&1 || true
adb shell svc wifi disable || true
adb shell svc data disable || true
adb shell settings put secure location_mode 3 || true

echo "==> Disabling all Android animations (instant transitions, lower GPU drain)..."
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell settings put system screen_off_timeout 600000

echo "==> Stripping unnecessary phone & Google bloatware for user 0..."
BLOAT_PKGS=(
  com.android.chrome
  com.google.android.youtube
  com.google.android.gm
  com.google.android.apps.maps
  com.google.android.apps.photos
  com.google.android.apps.docs
  com.google.android.apps.messaging
  com.google.android.dialer
  com.google.android.contacts
  com.google.android.calendar
  com.google.android.videos
  com.google.android.music
  com.google.android.apps.youtube.music
  com.google.android.googlequicksearchbox
  com.google.android.apps.wellbeing
  com.google.android.apps.nbu.files
  com.google.android.apps.tachyon
  com.google.android.keep
  com.google.android.apps.podcasts
  com.google.android.apps.recorder
  com.google.android.apps.safetyhub
  com.android.vending
  com.google.android.gms
  com.google.android.gsf
  com.samsung.android.bixby.agent
  com.samsung.android.app.spage
  com.samsung.android.messaging
  com.samsung.android.dialer
  com.sec.android.app.sbrowser
)
for p in "${BLOAT_PKGS[@]}"; do
  adb shell pm disable-user --user 0 "$p" >/dev/null 2>&1 && echo "   disabled $p" || true
done

echo "==> Setting Form Head Unit as Default Home Launcher..."
adb shell cmd package set-home-activity "$PKG/.ui.HeadUnitActivity" 2>/dev/null || true

echo "==> Enabling Device Owner Kiosk Mode (requires no Google account on device)..."
if adb shell dpm set-device-owner "$ADMIN" 2>/dev/null; then
  echo "   Device Owner Kiosk Mode ACTIVE!"
else
  echo "   (Skipped Device Owner — remove any signed-in accounts on the phone and re-run to lock Kiosk Mode)"
fi

echo "==> Launching Form Head Unit..."
adb shell am start -n "$PKG/.ui.HeadUnitActivity"

echo "Done! Your $MODEL is now a dedicated Form Endurance bike computer."
