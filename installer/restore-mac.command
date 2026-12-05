#!/usr/bin/env bash
# ==============================================================================
# Form Head Unit — 1-Click Phone Restorer (100% Reversible!)
# Re-enables all stock apps, turns off Airplane Mode, restores animations,
# and removes Kiosk Mode so the device is back to a normal Android phone.
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ADB_BIN="$(command -v adb || echo "$SCRIPT_DIR/.tools/platform-tools/adb")"
PKG="com.formendurance.headunit"

if [[ ! -x "$ADB_BIN" ]] && ! command -v "$ADB_BIN" >/dev/null 2>&1; then
  echo "Error: adb not found. Run install-mac.command first or install android-platform-tools."
  exit 1
fi

echo "==> Waiting for phone over USB..."
"$ADB_BIN" wait-for-device

echo "==> Restoring stock Android settings & animations..."
"$ADB_BIN" shell settings put global airplane_mode_on 0
"$ADB_BIN" shell svc wifi enable >/dev/null 2>&1 || true
"$ADB_BIN" shell settings put global window_animation_scale 1
"$ADB_BIN" shell settings put global transition_animation_scale 1
"$ADB_BIN" shell settings put global animator_duration_scale 1

echo "==> Re-enabling stock Google/Samsung apps..."
for p in \
  com.android.vending com.google.android.gms com.google.android.gsf \
  com.android.chrome com.google.android.youtube com.google.android.gm \
  com.google.android.apps.maps com.google.android.apps.photos \
  com.google.android.apps.messaging com.google.android.dialer com.google.android.contacts \
  com.google.android.calendar com.google.android.googlequicksearchbox; do
  "$ADB_BIN" shell pm enable "$p" >/dev/null 2>&1 || true
done

echo "==> Removing Form Head Unit..."
"$ADB_BIN" shell dpm remove-active-admin "$PKG/.ui.HeadUnitDeviceAdminReceiver" >/dev/null 2>&1 || true
"$ADB_BIN" uninstall "$PKG" >/dev/null 2>&1 || true

echo "Done! Your phone is restored to normal Android."
