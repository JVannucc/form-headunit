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

    // Read by the crash detector's sensor thread as well as the main thread.
    @Volatile var lastLocation: Location? = null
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

    /** True when a fix (of any accuracy we accept) arrived within the last [maxAgeMs]. */
    fun hasFreshFix(maxAgeMs: Long): Boolean {
        val loc = lastLocation ?: return false
        val ageMs = if (loc.elapsedRealtimeNanos > 0L) {
            (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        } else {
            System.currentTimeMillis() - loc.time
        }
        return ageMs in 0..maxAgeMs
    }

    /** Whether Android has accepted our request for fixes. */
    var isListening = false
        private set

    /**
     * Asks for 1 Hz fixes. Safe to call again and again: it does nothing once listening.
     *
     * It no longer checks that the GPS provider is switched on first. That check, made once at
     * service start, meant a ride begun right after granting the location permission (or with
     * location toggled on a moment later) had no GPS for its whole length. A request made while
     * the provider is off simply starts delivering when it comes on.
     */
    @SuppressLint("MissingPermission")
    fun start() {
        if (isListening) return
        isListening = runCatching {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                1_000L, // 1 Hz
                0f,
                this,
                Looper.getMainLooper()
            )
        }.isSuccess // fails without the permission; the service keeps retrying
    }

    fun stop() {
        runCatching { lm.removeUpdates(this) }
        isListening = false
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
