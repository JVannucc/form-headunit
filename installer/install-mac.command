#!/usr/bin/env bash
# ==============================================================================
# Form Head Unit — 1-Click Installer for macOS & Linux
# Double-click this file (install-mac.command) or run: bash install-mac.command
# Zero prerequisites: auto-downloads Android platform-tools (adb) if missing!
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TOOLS_DIR="$SCRIPT_DIR/.tools"
PKG="com.formendurance.headunit"
ADMIN="$PKG/.ui.HeadUnitDeviceAdminReceiver"
RELEASE_APK_URL="${FORM_HEADUNIT_APK_URL:-https://github.com/JVannucc/form-headunit/releases/latest/download/form-headunit.apk}"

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
    curl -fsSL "$RELEASE_APK_URL" -o "$APK_PATH"
  fi
fi

# 3. Wait for device & authorization
echo "==> Waiting for your Android phone over USB..."
echo "    (If a popup appears on the phone screen, tap 'Always allow' -> OK)"
"$ADB_BIN" wait-for-device

MODEL="$("$ADB_BIN" shell getprop ro.product.model | tr -d '\r')"
ANDROID_VER="$("$ADB_BIN" shell getprop ro.build.version.release | tr -d '\r')"
echo ""
echo "  ✓ Connected: $MODEL (Android $ANDROID_VER)"
echo ""

# 4. Install APK
echo "==> [1/6] Installing Form Head Unit..."
"$ADB_BIN" install -r -g "$APK_PATH" >/dev/null

# 5. Grant permissions & whitelist Doze
echo "==> [2/6] Granting GPS, Barometer, and Bluetooth permissions..."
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

# 6. Battery optimization: Airplane Mode (Cellular + Wi-Fi OFF, Bluetooth + GPS ON) + 0 animations
echo "==> [3/6] Optimizing radios & battery (Airplane Mode + Bluetooth + GPS)..."
"$ADB_BIN" shell settings put global airplane_mode_radios cell,wifi,nfc,wimax
"$ADB_BIN" shell settings put global airplane_mode_on 1
"$ADB_BIN" shell am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null 2>&1 || true
"$ADB_BIN" shell svc wifi disable >/dev/null 2>&1 || true
"$ADB_BIN" shell svc data disable >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put secure location_mode 3 >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put global window_animation_scale 0
"$ADB_BIN" shell settings put global transition_animation_scale 0
"$ADB_BIN" shell settings put global animator_duration_scale 0
"$ADB_BIN" shell settings put system screen_off_timeout 600000

# 7. Strip phone & Google bloatware (100% reversible via restore-mac.command or factory reset)
echo "==> [4/6] Stripping phone & Google background bloatware..."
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
)
DISABLED_COUNT=0
for p in "${BLOAT_PKGS[@]}"; do
  if "$ADB_BIN" shell pm disable-user --user 0 "$p" >/dev/null 2>&1; then
    DISABLED_COUNT=$((DISABLED_COUNT + 1))
  fi
done
echo "    Disabled $DISABLED_COUNT background bloat packages."

# 8. Lock as Home Launcher + Device Owner Kiosk Mode
echo "==> [5/6] Setting Form Head Unit as dedicated Bike Computer Launcher..."
"$ADB_BIN" shell cmd package set-home-activity "$PKG/.ui.HeadUnitActivity" >/dev/null 2>&1 || true
if "$ADB_BIN" shell dpm set-device-owner "$ADMIN" >/dev/null 2>&1; then
  echo "    ✓ Device Owner Kiosk Mode ACTIVE (silent OTA updates enabled!)"
else
  echo "    ! Kiosk lock skipped (a Google account is still signed in on this phone)."
  echo "      Form Head Unit still works great — remove all accounts & re-run for full Kiosk lock."
fi

# 9. Launch!
echo "==> [6/6] Booting Form Head Unit..."
"$ADB_BIN" shell am start -n "$PKG/.ui.HeadUnitActivity" >/dev/null

echo ""
echo "================================================================"
echo "  DONE! Your $MODEL is now a dedicated Form Bike Computer."
echo "  Unplug USB-C and open Form Mobile -> Devices -> Sync Head Unit."
echo "================================================================"
echo ""
read -n 1 -s -r -p "Press any key to close..." || true
