package com.formendurance.headunit.device

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.formendurance.headunit.ui.HeadUnitDeviceAdminReceiver

/**
 * Hands the phone back to its owner: gives up Device Owner so the app can be uninstalled and
 * the phone used normally again.
 *
 * Android does not let a computer strip Device Owner from a normal (non-test) app over USB, and
 * the app had no way to give it up, so the restore script reported success while the phone
 * stayed locked to this app. The script now sends this broadcast first:
 *
 *   adb shell am broadcast -n com.formendurance.headunit/.device.ReleaseKioskReceiver \
 *       -a com.formendurance.headunit.RELEASE_KIOSK
 *
 * The manifest restricts senders to holders of android.permission.DUMP, which in practice
 * means adb shell: no other app on the phone, and nothing over Bluetooth, can trigger it.
 */
class ReleaseKioskReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_RELEASE_KIOSK = "com.formendurance.headunit.RELEASE_KIOSK"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RELEASE_KIOSK) return
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm == null || !dpm.isDeviceOwnerApp(context.packageName)) {
            resultData = "not_device_owner"
            return
        }
        val admin = ComponentName(context, HeadUnitDeviceAdminReceiver::class.java)
        // Put the power settings back while the app can still write them (it cannot once it is
        // no longer Device Owner and the screen-timeout change is a Device Owner call).
        PowerPolicy.release(context)
        runCatching { dpm.setKeyguardDisabled(admin, false) }
        runCatching { dpm.setLockTaskPackages(admin, emptyArray()) }
        @Suppress("DEPRECATION")
        val released = runCatching { dpm.clearDeviceOwnerApp(context.packageName) }.isSuccess
        resultData = if (released) "released" else "release_failed"
    }
}
