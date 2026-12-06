package com.formendurance.headunit.device

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.location.Location
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.formendurance.headunit.ui.HeadUnitDeviceAdminReceiver
import kotlin.math.abs

/**
 * Sets the wall clock from GPS time on a dedicated unit (this app is Device Owner).
 *
 * Units run in airplane mode with no network time, so the clock drifts and rides get stamped with
 * the wrong time. A GPS fix carries UTC straight from the satellites. On an ordinary phone, or
 * any device where this app is not Device Owner, every call is a quiet no-op.
 *
 * Callers must only use this while no ride is being recorded: moving the wall clock in the middle
 * of a ride would put a jump into the ride's timestamps.
 */
object ClockDiscipline {
    /** Anything before 2024-01-01 UTC is a receiver that has not got real time yet. */
    private const val EARLIEST_PLAUSIBLE_UTC_MS = 1_704_067_200_000L
    private const val MAX_FIX_AGE_MS = 2_000L
    private const val TOLERANCE_MS = 2_000L
    private const val MIN_RETRY_MS = 60_000L

    /** Earliest [SystemClock.elapsedRealtime] for the next attempt. That clock ignores wall-clock changes. */
    private var nextAttemptAtMs = 0L

    fun syncFromGps(context: Context, loc: Location) {
        runCatching {
            val nowElapsedMs = SystemClock.elapsedRealtime()
            if (nowElapsedMs < nextAttemptAtMs) return
            if (loc.time < EARLIEST_PLAUSIBLE_UTC_MS) return
            if (loc.elapsedRealtimeNanos <= 0L) return
            val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
            if (ageMs !in 0..MAX_FIX_AGE_MS) return

            val app = context.applicationContext
            val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(app.packageName)) return

            // The fix's time was true ageMs ago; add that back to get the time now.
            val trueNowMs = loc.time + ageMs
            if (abs(trueNowMs - System.currentTimeMillis()) <= TOLERANCE_MS) return

            nextAttemptAtMs = nowElapsedMs + MIN_RETRY_MS
            val admin = ComponentName(app, HeadUnitDeviceAdminReceiver::class.java)
            // setTime is refused while automatic time is on.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dpm.setAutoTimeEnabled(admin, false)
            } else {
                @Suppress("DEPRECATION")
                dpm.setGlobalSetting(admin, Settings.Global.AUTO_TIME, "0")
            }
            dpm.setTime(admin, trueNowMs)
        }
    }
}
