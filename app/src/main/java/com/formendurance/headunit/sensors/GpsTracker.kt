package com.formendurance.headunit.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/**
 * Pure Android LocationManager 1 Hz GPS tracker.
 * Zero Google Play Services dependency — works identically on bare LineageOS or debloated stock Android.
 */
class GpsTracker(
    context: Context,
    private val onFix: (Location) -> Unit
) : LocationListener {
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    var lastLocation: Location? = null
        private set

    val isLocked: Boolean
        get() {
            val loc = lastLocation ?: return false
            val fresh = if (loc.elapsedRealtimeNanos > 0L) {
                (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) < 8_000_000_000L
            } else {
                (System.currentTimeMillis() - loc.time) < 8_000L
            }
            return fresh && loc.accuracy <= 25f
        }

    @SuppressLint("MissingPermission")
    fun start() {
        runCatching {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1_000L, // 1 Hz
                    0f,
                    this,
                    Looper.getMainLooper()
                )
            }
        }
    }

    fun stop() {
        runCatching { lm.removeUpdates(this) }
    }

    override fun onLocationChanged(location: Location) {
        if (location.accuracy > 50f) return
        lastLocation = location
        onFix(location)
    }

    @Deprecated("Required on API 28")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit
}
