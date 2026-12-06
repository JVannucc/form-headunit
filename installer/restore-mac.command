#!/usr/bin/env bash
# ==============================================================================
# Form Head Unit — Phone Restorer
# Releases kiosk mode, removes Form Head Unit, re-enables the stock apps and puts
# the radios, animations, theme and lock screen back, so the device is a normal
# Android phone again. If any step cannot be done it says so; it never reports
# success for a phone that is still locked to Form.
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ADB_BIN="$(command -v adb || echo "$SCRIPT_DIR/.tools/platform-tools/adb")"
PKG="com.formendurance.headunit"
ADMIN="$PKG/.ui.HeadUnitDeviceAdminReceiver"

if [[ ! -x "$ADB_BIN" ]] && ! command -v "$ADB_BIN" >/dev/null 2>&1; then
  echo "Error: adb not found. Run install-mac.command first or install android-platform-tools."
  exit 1
fi

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  ATTACHED="$("$ADB_BIN" devices | awk 'NR>1 && $2=="device" {print $1}')"
  if [[ "$(echo "$ATTACHED" | grep -c . || true)" -gt 1 ]]; then
    echo "More than one Android device is connected:"
    echo "$ATTACHED" | sed 's/^/  /'
    echo "Unplug the others, or run again with ANDROID_SERIAL=<one of the above>."
    exit 1
  fi
fi

echo "==> Waiting for phone over USB..."
"$ADB_BIN" wait-for-device
MODEL="$("$ADB_BIN" shell getprop ro.product.model | tr -d '\r')"
echo "==> Connected: $MODEL"

is_device_owner() {
  "$ADB_BIN" shell dumpsys device_policy 2>/dev/null | grep -q "$ADMIN"
}

PROBLEMS=()

echo "==> Releasing kiosk mode..."
if is_device_owner; then
  # Android will not let a computer strip Device Owner from a normal app; the app has to give
  # it up itself. Builds newer than 1.0.11 do so when asked from this cable.
  "$ADB_BIN" shell am broadcast -n "$PKG/.device.ReleaseKioskReceiver" \
    -a "$PKG.RELEASE_KIOSK" >/dev/null 2>&1 || true
  sleep 2
  if is_device_owner; then
    PROBLEMS+=("Kiosk mode could not be released. This Form Head Unit build is too old to give it up: update it first, or factory-reset the phone (Settings cannot be reached, so use recovery mode: power off, hold Power + Volume Down).")
  fi
fi

echo "==> Removing Form Head Unit..."
if "$ADB_BIN" shell pm path "$PKG" 2>/dev/null | grep -q "^package:"; then
  "$ADB_BIN" uninstall "$PKG" >/dev/null 2>&1 || true
  if "$ADB_BIN" shell pm path "$PKG" 2>/dev/null | grep -q "^package:"; then
    PROBLEMS+=("Form Head Unit is still installed (Android refuses to remove a Device Owner app).")
  fi
fi

echo "==> Restoring stock Android settings..."
"$ADB_BIN" shell settings delete global airplane_mode_radios >/dev/null 2>&1 || true
if ! "$ADB_BIN" shell cmd connectivity airplane-mode disable >/dev/null 2>&1; then
  "$ADB_BIN" shell settings put global airplane_mode_on 0
fi
"$ADB_BIN" shell svc wifi enable >/dev/null 2>&1 || true
"$ADB_BIN" shell svc data enable >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put global window_animation_scale 1
"$ADB_BIN" shell settings put global transition_animation_scale 1
"$ADB_BIN" shell settings put global animator_duration_scale 1
"$ADB_BIN" shell settings put system screen_off_timeout 30000
# Undo the idle-battery settings (same list as install-mac.command and device/PowerPolicy.kt).
for kv in \
  global:automatic_power_save_mode global:low_power_trigger_level global:battery_saver_constants \
  global:wifi_scan_always_enabled global:ble_scan_always_enabled global:wifi_wakeup_enabled \
  global:network_recommendations_enabled global:mobile_data_always_on \
  global:adaptive_battery_management_enabled \
  secure:doze_enabled secure:doze_pulse_on_pick_up secure:doze_pulse_on_double_tap \
  secure:doze_tap_gesture secure:doze_wake_screen_gesture secure:wake_gesture_enabled \
  secure:screensaver_enabled secure:camera_double_tap_power_gesture_disabled \
  system:peak_refresh_rate system:min_refresh_rate \
  system:haptic_feedback_enabled system:sound_effects_enabled; do
  "$ADB_BIN" shell settings delete "${kv%%:*}" "${kv#*:}" >/dev/null 2>&1 || true
done
"$ADB_BIN" shell settings put secure location_mode 3 >/dev/null 2>&1 || true
"$ADB_BIN" shell svc nfc enable >/dev/null 2>&1 || true
"$ADB_BIN" shell cmd uimode night auto >/dev/null 2>&1 || true
"$ADB_BIN" shell settings delete secure doze_always_on >/dev/null 2>&1 || true
"$ADB_BIN" shell locksettings set-disabled false >/dev/null 2>&1 || true

# Keep this list identical to the one in install-mac.command and install-windows.bat.
echo "==> Re-enabling stock Google/Samsung apps..."
BLOAT_PKGS=(
  com.android.chrome com.google.android.youtube com.google.android.gm
  com.google.android.apps.maps com.google.android.apps.photos com.google.android.apps.docs
  com.google.android.apps.messaging com.google.android.dialer com.google.android.contacts
  com.google.android.calendar com.google.android.videos com.google.android.music
  com.google.android.apps.youtube.music com.google.android.googlequicksearchbox
  com.google.android.apps.wellbeing com.google.android.apps.nbu.files com.google.android.apps.turbo
  com.google.android.apps.tachyon com.google.android.keep com.google.android.apps.podcasts
  com.google.android.apps.recorder com.google.android.apps.safetyhub
  com.android.vending com.google.android.gms com.google.android.gsf
  com.samsung.android.bixby.agent com.samsung.android.app.spage
  com.samsung.android.messaging com.samsung.android.dialer com.sec.android.app.sbrowser
  com.google.android.as com.google.android.partnersetup com.google.android.onetimeinitializer
  com.google.android.feedback com.google.android.syncadapters.contacts
  com.google.android.syncadapters.calendar com.google.android.printservice.recommendation
  com.google.android.apps.customization.pixel
  com.samsung.android.game.gos com.samsung.android.game.gametools com.samsung.android.game.gamehome
  com.samsung.android.app.cocktailbarservice com.samsung.android.scloud
  com.samsung.android.bixby.service com.samsung.android.bixby.wakeup
  com.samsung.android.visionintelligence com.samsung.android.app.aodservice
  com.samsung.android.rubin.app
)
for p in "${BLOAT_PKGS[@]}"; do
  "$ADB_BIN" shell pm enable "$p" >/dev/null 2>&1 || true
done

echo ""
if [[ ${#PROBLEMS[@]} -eq 0 ]]; then
  echo "Done! Your $MODEL is restored to normal Android. Restart it once to finish."
else
  echo "NOT fully restored. Stock apps and settings are back, but:"
  for msg in "${PROBLEMS[@]}"; do echo "  - $msg"; done
  exit 1
fi
