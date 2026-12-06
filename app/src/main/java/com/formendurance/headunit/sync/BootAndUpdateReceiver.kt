package com.formendurance.headunit.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.formendurance.headunit.ui.HeadUnitActivity

/**
 * Automatically relaunches Form Head Unit after:
 *  - Device boot (BOOT_COMPLETED)
 *  - Silent OTA firmware replacement (MY_PACKAGE_REPLACED)
 * and receives Android's verdict on an OTA install (ACTION_OTA_RESULT).
 */
class BootAndUpdateReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_OTA_RESULT = "com.formendurance.headunit.OTA_INSTALL_RESULT"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                WifiController.consumeAutoOffAfterOta(context)
                val launch = Intent(context, HeadUnitActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(launch)
            }
            ACTION_OTA_RESULT -> {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                // Success replaces this app; MY_PACKAGE_REPLACED then finishes the job.
                if (status == PackageInstaller.STATUS_SUCCESS) return
                // Anything else means the update did not install: wrong signing key, a downgrade,
                // a corrupt file, or (when the app is not Device Owner) Android wanting a person to
                // confirm, which a kiosk cannot show. This used to be ignored, leaving the
                // screen on "Restarting…" and Wi-Fi switched on until the next reboot.
                val reason = when (status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> "needs Device Owner"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "incompatible"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "invalid APK"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "storage full"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "signed with a different key"
                    else -> intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "failed"
                }
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                    if (sessionId >= 0) {
                        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                    }
                }
                WifiController.consumeAutoOffAfterOta(context)
                OtaUpdater.onInstallFailed?.invoke(reason)
            }
        }
    }
}
