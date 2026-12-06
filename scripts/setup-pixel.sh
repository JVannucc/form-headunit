#!/usr/bin/env bash
# ==============================================================================
# Form Head Unit — developer set-up of a Pixel 3 (or Galaxy S8/S9/S10e)
# ==============================================================================
# Same steps as the rider-facing installer (installer/install-mac.command), which this now
# simply runs, so there is one list of steps to keep correct instead of two:
#   1. Installs the form-headunit APK (and stops if that fails)
#   2. Grants GPS + BLE permissions
#   3. Airplane mode with Bluetooth + GPS on, animations off, idle-battery settings, NFC off
#   4. Styles the system to match Form (dark theme, no lock screen)
#   5. Strips phone/Google/Samsung bloatware (reversible: installer/restore-mac.command)
#   6. Sets Form Head Unit as Device Owner + Home launcher (kiosk mode)
#
# Usage:
#   1. Factory reset the phone (skip adding a Google account!)
#   2. Enable Developer Options -> USB Debugging
#   3. Connect via USB-C and run, from the repository root:
#        ./gradlew assembleRelease     # a SIGNED build; see README "Signing"
#        bash scripts/setup-pixel.sh app/build/outputs/apk/release/app-release.apk
#
# With more than one device plugged in, say which: ANDROID_SERIAL=<serial> bash scripts/setup-pixel.sh ...
# ==============================================================================

set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APK_PATH="${1:-$REPO_DIR/app/build/outputs/apk/release/app-release.apk}"

if [[ ! -f "$APK_PATH" ]]; then
  echo "Error: no APK at $APK_PATH"
  echo "Build one first (./gradlew assembleRelease) or pass its path as the first argument."
  echo "Nothing was changed on the phone."
  exit 1
fi

# Bench units keep the screen on for 10 minutes rather than the rider default of 1.
FORM_SCREEN_TIMEOUT_MS="${FORM_SCREEN_TIMEOUT_MS:-600000}" \
  exec bash "$REPO_DIR/installer/install-mac.command" "$APK_PATH"
