package com.formendurance.headunit.ui

import android.app.admin.DeviceAdminReceiver

/**
 * Registered as Device Owner via `adb shell dpm set-device-owner com.formendurance.headunit/.ui.HeadUnitDeviceAdminReceiver`
 * so the Pixel 3 boots directly into true single-app Kiosk LockTask mode with zero Android UI.
 */
class HeadUnitDeviceAdminReceiver : DeviceAdminReceiver()
