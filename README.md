# Form Head Unit (`form-headunit`)

Dedicated, battery-first native Kotlin Android bike computer for **Form Endurance** (built for a stripped-down Pixel 3 / Pixel 7 / Galaxy S8–S10e).

## Highlights
- **Zero Google Play Services dependency** — works on debloated stock Android or bare LineageOS.
- **Pure `#000000` AMOLED UI + 1 Hz metric redraws** — black pixels are physically off, maximizing battery life.
- **True Kiosk Bike Computer** — boots straight into Today's Workout via `setup-pixel.sh`.
- **Bluetooth Companion Sync (`form-mobile`)** — receives FTP/zones + upcoming workouts over BLE and automatically streams finished `.fit` rides back to `form-mobile` for upload to `/api/v1/activities/upload`.
- **Sensors:** 1 Hz GPS, Hardware Barometer (`Sensor.TYPE_PRESSURE` for elevation & grade %), BLE Heart Rate, Cycling Power (3s + 30s NP + L/R balance), Cadence, Rear Radar (Varia/Coospo TR70 + live raw packet inspector), and **DJI Osmo Action 4** BLE remote control.
- **Physical Side Buttons during rides:**
  - `Volume Up` / `Volume Down`: Switch pages (Workout ↔ Full Metrics)
  - `Long-press Volume Up`: Manual Lap
  - `Long-press Volume Down`: Start / Stop **DJI Osmo Action 4** recording

## Build & Flash to Pixel 3
```bash
# 1. Install Android CLI tools (once on Mac)
brew install android-platform-tools gradle

# 2. Build release APK (or open form-headunit/ in Android Studio)
cd form-headunit && gradle assembleRelease

# 3. Factory reset Pixel 3 (skip Google sign-in), enable USB Debugging, plug in USB-C:
bash scripts/setup-pixel.sh app/build/outputs/apk/release/app-release.apk
```
