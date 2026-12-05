package com.formendurance.headunit.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.formendurance.headunit.ui.HeadUnitActivity

/**
 * Automatically relaunches Form Head Unit after:
 *  - Device boot (BOOT_COMPLETED)
 *  - Silent OTA firmware replacement (MY_PACKAGE_REPLACED)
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
        }
    }
}
