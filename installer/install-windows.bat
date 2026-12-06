@echo off
setlocal enabledelayedexpansion
title Form Endurance - 1-Click Bike Computer Installer (Windows)

echo ================================================================
echo   FORM ENDURANCE - 1-CLICK BIKE COMPUTER INSTALLER (Windows)
echo ================================================================
echo.
echo Before you start (takes 60 seconds):
echo   1. Factory-reset your spare Android phone (skip Google sign-in!)
echo   2. Enable USB Debugging:
echo      Settings -^> About phone -^> tap Build number 7 times
echo      Settings -^> System -^> Developer options -^> USB debugging ON
echo   3. Plug the phone into your PC with a USB cable
echo.

set "SCRIPT_DIR=%~dp0"
set "TOOLS_DIR=%SCRIPT_DIR%.tools"
set "ADB_BIN=%TOOLS_DIR%\platform-tools\adb.exe"
set "PKG=com.formendurance.headunit"
set "ADMIN=%PKG%/.ui.HeadUnitDeviceAdminReceiver"
set "APK_URL=https://github.com/JVannucc/form-headunit/releases/latest/download/form-headunit.apk"

where adb >nul 2>nul
if %errorlevel%==0 (
  set "ADB_BIN=adb"
) else (
  if not exist "%ADB_BIN%" (
    echo ==^> Downloading official Google Android platform-tools ^(adb^)...
    if not exist "%TOOLS_DIR%" mkdir "%TOOLS_DIR%"
    powershell -NoProfile -Command "Invoke-WebRequest -Uri 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile '%TOOLS_DIR%\pt.zip'; Expand-Archive -Path '%TOOLS_DIR%\pt.zip' -DestinationPath '%TOOLS_DIR%' -Force; Remove-Item '%TOOLS_DIR%\pt.zip'"
  )
)

set "APK_PATH=%SCRIPT_DIR%form-headunit.apk"
if not exist "%APK_PATH%" (
  echo ==^> Downloading latest Form Head Unit APK...
  if not exist "%TOOLS_DIR%" mkdir "%TOOLS_DIR%"
  set "APK_PATH=%TOOLS_DIR%\form-headunit.apk"
  rem Delayed expansion is needed here: a percent variable inside a block keeps its old value.
  powershell -NoProfile -Command "Invoke-WebRequest -Uri '%APK_URL%' -OutFile '!APK_PATH!'"
)
if not exist "%APK_PATH%" (
  echo.
  echo   The Form Head Unit app could not be downloaded. Nothing was changed on the phone.
  pause
  exit /b 1
)

echo ==^> Waiting for your Android phone over USB...
echo     ^(Tap 'Always allow' -^> OK if a USB debugging prompt pops up^)
"%ADB_BIN%" wait-for-device

for /f "delims=" %%m in ('"%ADB_BIN%" shell getprop ro.product.model') do set "MODEL=%%m"
for /f "delims=" %%s in ('"%ADB_BIN%" get-serialno') do set "SERIAL=%%s"
echo.
echo   Connected: %MODEL% ^(serial %SERIAL%^)
echo.
echo   This turns %MODEL% into a dedicated bike computer: phone calls, messages,
echo   the Play Store and Google apps are switched off, and the phone is locked to Form.
echo   If more than one phone is plugged in, unplug the others first.
set "CONFIRM="
set /p "CONFIRM=  Type YES to continue with this phone: "
if /i not "%CONFIRM%"=="YES" (
  echo   Cancelled. Nothing was changed on the phone.
  pause
  exit /b 1
)

echo ==^> [1/7] Installing Form Head Unit...
"%ADB_BIN%" install -r -g "%APK_PATH%"
if errorlevel 1 goto :install_failed
"%ADB_BIN%" shell pm path %PKG% | findstr /b "package:" >nul
if errorlevel 1 goto :install_failed

echo ==^> [2/7] Granting GPS, Barometer, and Bluetooth permissions...
for %%p in (
  android.permission.ACCESS_FINE_LOCATION
  android.permission.ACCESS_COARSE_LOCATION
  android.permission.ACCESS_BACKGROUND_LOCATION
  android.permission.BLUETOOTH_SCAN
  android.permission.BLUETOOTH_CONNECT
  android.permission.BLUETOOTH_ADVERTISE
) do "%ADB_BIN%" shell pm grant %PKG% %%p >nul 2>nul
"%ADB_BIN%" shell dumpsys deviceidle whitelist +%PKG% >nul 2>nul

echo ==^> [3/7] Optimizing radios and battery ^(Airplane Mode + BT + GPS^)...
rem Wi-Fi is switched off but left out of the airplane-mode radios, so the head unit can
rem still wake it for a firmware update.
"%ADB_BIN%" shell settings put global airplane_mode_radios cell,nfc,wimax
"%ADB_BIN%" shell cmd connectivity airplane-mode enable >nul 2>nul
if errorlevel 1 "%ADB_BIN%" shell settings put global airplane_mode_on 1
"%ADB_BIN%" shell svc wifi disable >nul 2>nul
"%ADB_BIN%" shell svc data disable >nul 2>nul
"%ADB_BIN%" shell settings put secure location_mode 3 >nul 2>nul
"%ADB_BIN%" shell settings put global window_animation_scale 0
"%ADB_BIN%" shell settings put global transition_animation_scale 0
"%ADB_BIN%" shell settings put global animator_duration_scale 0
"%ADB_BIN%" shell settings put system screen_off_timeout 60000

echo ==^> [4/7] Styling the system to match Form ^(dark theme, no lock screen^)...
"%ADB_BIN%" shell cmd uimode night yes >nul 2>nul
"%ADB_BIN%" shell settings put secure doze_always_on 0 >nul 2>nul
"%ADB_BIN%" shell locksettings set-disabled true >nul 2>nul

rem Keep this list identical to the one in install-mac.command and restore-mac.command.
echo ==^> [5/7] Stripping phone and Google background bloatware...
for %%b in (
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
) do "%ADB_BIN%" shell pm disable-user --user 0 %%b >nul 2>nul

echo ==^> [6/7] Setting Form Head Unit as dedicated Bike Computer Launcher...
"%ADB_BIN%" shell cmd package set-home-activity %PKG%/.ui.HeadUnitActivity >nul 2>nul
"%ADB_BIN%" shell dpm set-device-owner %ADMIN% >nul 2>nul
rem dpm's exit code is not reliable, so ask the phone whether Form is now its Device Owner.
set "KIOSK=0"
"%ADB_BIN%" shell dumpsys device_policy | findstr /c:"%ADMIN%" >nul
if not errorlevel 1 set "KIOSK=1"

echo ==^> [7/7] Launching Form Head Unit...
"%ADB_BIN%" shell am start -n %PKG%/.ui.HeadUnitActivity >nul

echo.
echo ================================================================
if "%KIOSK%"=="1" (
  echo   DONE. Your %MODEL% is now a dedicated Form Bike Computer.
  echo   Kiosk mode is ACTIVE: firmware updates install by themselves.
) else (
  echo   INSTALLED, BUT NOT LOCKED: an account is still signed in on this phone.
  echo   Form Head Unit runs, but it is not a kiosk and CANNOT update itself:
  echo   every firmware update will need this cable again.
  echo   To fix: remove every account in the phone's Settings, then run this again.
)
echo   Unplug USB and open Form Mobile -^> Devices -^> Sync Head Unit.
echo ================================================================
echo.
pause
exit /b 0

:install_failed
echo.
echo   The app did not install. Nothing further was changed on the phone.
echo.
pause
exit /b 1
