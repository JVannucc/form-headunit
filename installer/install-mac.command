#!/usr/bin/env bash
# ==============================================================================
# Form Head Unit — 1-Click Installer for macOS & Linux
# Double-click this file (install-mac.command) or run: bash install-mac.command [path/to.apk]
# Zero prerequisites: auto-downloads Android platform-tools (adb) if missing!
#
# Environment:
#   ANDROID_SERIAL          which phone to set up, when more than one is plugged in
#   FORM_ASSUME_YES=1       skip the "is this the right phone?" question (scripted use)
#   FORM_SCREEN_TIMEOUT_MS  screen-off timeout to set (default 30000)
#   FORM_HEADUNIT_APK_URL   where to download the APK from if none is beside this script
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TOOLS_DIR="$SCRIPT_DIR/.tools"
PKG="com.formendurance.headunit"
ADMIN="$PKG/.ui.HeadUnitDeviceAdminReceiver"
RELEASE_APK_URL="${FORM_HEADUNIT_APK_URL:-https://github.com/JVannucc/form-headunit/releases/latest/download/form-headunit.apk}"
SCREEN_TIMEOUT_MS="${FORM_SCREEN_TIMEOUT_MS:-30000}"

fail() {
  echo ""
  echo "  ✗ $1"
  echo "    Nothing further was changed on the phone."
  echo ""
  [[ -t 0 ]] && read -n 1 -s -r -p "Press any key to close..." || true
  exit 1
}

clear 2>/dev/null || true
echo "================================================================"
echo "  FORM ENDURANCE — 1-CLICK BIKE COMPUTER INSTALLER (macOS/Linux)"
echo "================================================================"
echo ""
echo "Before you start (takes 60 seconds):"
echo "  1. Factory-reset your spare Android phone (skip Google sign-in!)"
echo "  2. Enable USB Debugging:"
echo "     Settings -> About phone -> tap Build number 7 times"
echo "     Settings -> System -> Developer options -> USB debugging ON"
echo "  3. Plug the phone into your computer with a USB cable"
echo ""

# 1. Ensure adb exists (auto-download official Google platform-tools if missing)
ADB_BIN="$(command -v adb || true)"
if [[ -z "$ADB_BIN" ]]; then
  mkdir -p "$TOOLS_DIR"
  if [[ -x "$TOOLS_DIR/platform-tools/adb" ]]; then
    ADB_BIN="$TOOLS_DIR/platform-tools/adb"
  else
    echo "==> Downloading official Google Android platform-tools (adb)..."
    OS="$(uname -s)"
    if [[ "$OS" == "Darwin" ]]; then
      PT_URL="https://dl.google.com/android/repository/platform-tools-latest-darwin.zip"
    else
      PT_URL="https://dl.google.com/android/repository/platform-tools-latest-linux.zip"
    fi
    curl -fsSL "$PT_URL" -o "$TOOLS_DIR/platform-tools.zip"
    unzip -qo "$TOOLS_DIR/platform-tools.zip" -d "$TOOLS_DIR"
    rm -f "$TOOLS_DIR/platform-tools.zip"
    ADB_BIN="$TOOLS_DIR/platform-tools/adb"
    chmod +x "$ADB_BIN"
  fi
fi

# 2. Locate or download form-headunit.apk
APK_PATH="${1:-}"
if [[ -z "$APK_PATH" ]]; then
  if [[ -f "$SCRIPT_DIR/form-headunit.apk" ]]; then
    APK_PATH="$SCRIPT_DIR/form-headunit.apk"
  elif [[ -f "$SCRIPT_DIR/../app/build/outputs/apk/release/app-release.apk" ]]; then
    APK_PATH="$SCRIPT_DIR/../app/build/outputs/apk/release/app-release.apk"
  else
    echo "==> Downloading latest Form Head Unit APK..."
    mkdir -p "$TOOLS_DIR"
    APK_PATH="$TOOLS_DIR/form-headunit.apk"
    curl -fsSL "$RELEASE_APK_URL" -o "$APK_PATH" || fail "Could not download the Form Head Unit app."
  fi
fi
[[ -f "$APK_PATH" ]] || fail "No app file found at: $APK_PATH"

# 3. Wait for device & authorization. This script switches off the phone's dialler, messages
#    and Google services, so it must never run against the wrong phone.
echo "==> Waiting for your Android phone over USB..."
echo "    (If a popup appears on the phone screen, tap 'Always allow' -> OK)"
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  ATTACHED="$("$ADB_BIN" devices | awk 'NR>1 && $2=="device" {print $1}')"
  if [[ "$(echo "$ATTACHED" | grep -c . || true)" -gt 1 ]]; then
    echo ""
    echo "  More than one Android device is connected:"
    echo "$ATTACHED" | sed 's/^/    /'
    fail "Unplug the others, or run again with ANDROID_SERIAL=<one of the above>."
  fi
fi
"$ADB_BIN" wait-for-device

SERIAL="$("$ADB_BIN" get-serialno | tr -d '\r')"
MODEL="$("$ADB_BIN" shell getprop ro.product.model | tr -d '\r')"
ANDROID_VER="$("$ADB_BIN" shell getprop ro.build.version.release | tr -d '\r')"
SDK_INT="$("$ADB_BIN" shell getprop ro.build.version.sdk | tr -d '\r')"
[[ "$SDK_INT" =~ ^[0-9]+$ ]] || SDK_INT=0
echo ""
echo "  ✓ Connected: $MODEL (Android $ANDROID_VER, serial $SERIAL)"
echo ""
if [[ "${FORM_ASSUME_YES:-}" != "1" ]]; then
  echo "  This turns $MODEL into a dedicated bike computer: phone calls, messages,"
  echo "  the Play Store and Google apps are switched off, and the phone is locked to Form."
  read -r -p "  Type YES to continue with this phone: " CONFIRM
  [[ "$CONFIRM" == "YES" ]] || fail "Cancelled."
fi

# 4. Install APK. Everything after this assumes the app is on the phone, so stop if it is not.
echo "==> [1/7] Installing Form Head Unit..."
if ! INSTALL_OUT="$("$ADB_BIN" install -r -g "$APK_PATH" 2>&1)"; then
  echo "$INSTALL_OUT" | tail -3 | sed 's/^/    /'
  fail "The app did not install."
fi
"$ADB_BIN" shell pm path "$PKG" 2>/dev/null | grep -q "^package:" || fail "The app is not on the phone after installing."

# 5. Grant permissions & whitelist Doze
echo "==> [2/7] Granting GPS, Barometer, and Bluetooth permissions..."
for perm in \
  android.permission.ACCESS_FINE_LOCATION \
  android.permission.ACCESS_COARSE_LOCATION \
  android.permission.ACCESS_BACKGROUND_LOCATION \
  android.permission.BLUETOOTH_SCAN \
  android.permission.BLUETOOTH_CONNECT \
  android.permission.BLUETOOTH_ADVERTISE; do
  "$ADB_BIN" shell pm grant "$PKG" "$perm" 2>/dev/null || true
done
"$ADB_BIN" shell dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true

# 6. Battery optimization: Airplane Mode (Cellular OFF, Bluetooth + GPS ON) + 0 animations.
#    Wi-Fi is switched off but left OUT of the airplane-mode radios, so the head unit can still
#    wake it for a firmware update (Android refuses to enable a radio that airplane mode owns).
echo "==> [3/7] Optimizing radios & battery (Airplane Mode + Bluetooth + GPS)..."
"$ADB_BIN" shell settings put global airplane_mode_radios cell,nfc,wimax
if ! "$ADB_BIN" shell cmd connectivity airplane-mode enable >/dev/null 2>&1; then
  # Android 10 and older have no such command; the setting takes effect at the next reboot.
  "$ADB_BIN" shell settings put global airplane_mode_on 1
fi
"$ADB_BIN" shell svc wifi disable >/dev/null 2>&1 || true
"$ADB_BIN" shell svc data disable >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put secure location_mode 3 >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put global window_animation_scale 0
"$ADB_BIN" shell settings put global transition_animation_scale 0
"$ADB_BIN" shell settings put global animator_duration_scale 0
"$ADB_BIN" shell settings put system screen_off_timeout "$SCREEN_TIMEOUT_MS"

# Idle battery: the same settings the app re-applies to itself at every start (device/PowerPolicy.kt),
# set here too so they hold before the app first runs. All best effort: a phone that lacks one
# of them must not stop the install.
"$ADB_BIN" shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true
"$ADB_BIN" shell appops set "$PKG" WRITE_SETTINGS allow >/dev/null 2>&1 || true
for kv in \
  global:automatic_power_save_mode=0 global:low_power_trigger_level=0 \
  global:wifi_scan_always_enabled=0 global:ble_scan_always_enabled=0 global:wifi_wakeup_enabled=0 \
  global:network_recommendations_enabled=0 global:mobile_data_always_on=0 \
  global:adaptive_battery_management_enabled=0 \
  secure:doze_enabled=0 secure:doze_pulse_on_pick_up=0 secure:doze_pulse_on_double_tap=0 \
  secure:doze_tap_gesture=0 secure:doze_wake_screen_gesture=0 secure:wake_gesture_enabled=0 \
  secure:screensaver_enabled=0 secure:camera_double_tap_power_gesture_disabled=1 \
  system:peak_refresh_rate=60.0 system:min_refresh_rate=60.0 \
  system:haptic_feedback_enabled=0 system:sound_effects_enabled=0; do
  scope="${kv%%:*}"; pair="${kv#*:}"
  "$ADB_BIN" shell settings put "$scope" "${pair%%=*}" "${pair#*=}" >/dev/null 2>&1 || true
done
# Battery Saver must not switch GPS off when the screen is off mid-ride.
"$ADB_BIN" shell settings put global battery_saver_constants "location_mode=0" >/dev/null 2>&1 || true
# The app uses GPS only; Android 9 and older have a GPS-only location mode (later versions ignore it).
if [[ "$SDK_INT" -gt 0 && "$SDK_INT" -le 28 ]]; then
  "$ADB_BIN" shell settings put secure location_mode 1 >/dev/null 2>&1 || true
fi
"$ADB_BIN" shell svc nfc disable >/dev/null 2>&1 || true
# Nothing else turns Bluetooth on, and the sensors need it.
"$ADB_BIN" shell svc bluetooth enable >/dev/null 2>&1 || "$ADB_BIN" shell cmd bluetooth_manager enable >/dev/null 2>&1 || true

# 7. Form look for everything Android itself draws (power menu, volume panel, Wi-Fi panel):
#    dark system theme, no always-on clock, no stock lock screen.
echo "==> [4/7] Styling the system to match Form (dark theme, no lock screen)..."
"$ADB_BIN" shell cmd uimode night yes >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put secure doze_always_on 0 >/dev/null 2>&1 || true
"$ADB_BIN" shell locksettings set-disabled true >/dev/null 2>&1 || true

# 8. Strip phone & Google bloatware (reversible via restore-mac.command or factory reset).
#    Keep this list identical to the one in restore-mac.command and install-windows.bat.
echo "==> [5/7] Stripping phone & Google background bloatware..."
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
DISABLED_COUNT=0
for p in "${BLOAT_PKGS[@]}"; do
  if "$ADB_BIN" shell pm disable-user --user 0 "$p" >/dev/null 2>&1; then
    DISABLED_COUNT=$((DISABLED_COUNT + 1))
  fi
done
echo "    Disabled $DISABLED_COUNT background bloat packages."

# 9. Lock as Home Launcher + Device Owner Kiosk Mode
echo "==> [6/7] Setting Form Head Unit as dedicated Bike Computer Launcher..."
"$ADB_BIN" shell cmd package set-home-activity "$PKG/.ui.HeadUnitActivity" >/dev/null 2>&1 || true
KIOSK=0
if "$ADB_BIN" shell dpm set-device-owner "$ADMIN" 2>&1 | grep -qi "success"; then
  KIOSK=1
elif "$ADB_BIN" shell dumpsys device_policy 2>/dev/null | grep -q "$PKG/.ui.HeadUnitDeviceAdminReceiver"; then
  KIOSK=1 # already Device Owner from an earlier run
fi

# 10. Launch!
echo "==> [7/7] Booting Form Head Unit..."
"$ADB_BIN" shell am start -n "$PKG/.ui.HeadUnitActivity" >/dev/null

echo ""
echo "================================================================"
if [[ "$KIOSK" == "1" ]]; then
  echo "  DONE! Your $MODEL is now a dedicated Form Bike Computer."
  echo "  Kiosk mode is ACTIVE: firmware updates install by themselves."
else
  echo "  INSTALLED, BUT NOT LOCKED: an account is still signed in on this phone."
  echo "  Form Head Unit runs, but it is not a kiosk and CANNOT update itself:"
  echo "  every firmware update will need this cable again."
  echo "  To fix: Settings -> Passwords & accounts -> remove every account, then re-run."
fi
if [[ "$SDK_INT" -gt 0 && "$SDK_INT" -lt 30 ]]; then
  echo ""
  echo "  >> RESTART THE PHONE ONCE NOW (hold Power, tap Restart): on Android 9 and 10"
  echo "     airplane mode only takes effect after a restart."
fi
echo "  Unplug USB-C and open Form Mobile -> Devices -> Sync Head Unit."
echo "================================================================"
echo ""
[[ -t 0 ]] && read -n 1 -s -r -p "Press any key to close..." || true
