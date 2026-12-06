package com.formendurance.headunit.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs
import kotlin.math.pow

/**
 * Hardware barometer (Sensor.TYPE_PRESSURE) tracker for smooth, responsive elevation and grade %.
 * Auto-calibrates sea-level reference from the first accurate GPS altitude fix.
 * Samples at 1 Hz with 5 s hardware batching on a worker thread to minimize CPU wakeups.
 */
class BarometerTracker(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val pressureSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)

    val hasBarometer: Boolean get() = pressureSensor != null

    /** True between [start] and [stop]. */
    val isRunning: Boolean get() = synchronized(lock) { worker != null }

    private var seaLevelHpa = SensorManager.PRESSURE_STANDARD_ATMOSPHERE
    private var calibrated = false
    private var filteredAltitudeM: Double? = null
    private var lastAscentRefM: Double? = null
    @Volatile var accumulateTotals: Boolean = false
        private set

    // Written on the sensor worker thread (and by main-thread calls under the same lock), read
    // from the main thread.
    private val lock = Any()
    private var worker: HandlerThread? = null

    @Volatile var currentAltitudeM: Double? = null
        private set
    @Volatile var totalAscentM: Double = 0.0
        private set
    @Volatile var totalDescentM: Double = 0.0
        private set

    fun start() {
        val sensor = pressureSensor ?: return
        synchronized(lock) {
            if (worker != null) sensorManager.unregisterListener(this)
            worker?.quitSafely()
            worker = null
        }
        // Start clean after standby: the first new sample sets the altitude outright. Otherwise
        // the smoothing filter spent its first seconds catching up from a reading that could be
        // hours old, and a ride started right after waking counted that as climbing or descending.
        val t = HandlerThread("baro").also { it.start() }
        synchronized(lock) {
            filteredAltitudeM = null
            currentAltitudeM = null
            lastAscentRefM = null
            lastRawPressureHpa = null
            worker = t
        }
        // ~1 Hz sampling, batched for 5 s in the sensor hub, delivered off the main thread so the
        // CPU wakes about once per 5 s instead of every second.
        sensorManager.registerListener(this, sensor, 1_000_000, 5_000_000, Handler(t.looper))
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        synchronized(lock) {
            worker?.quitSafely()
            worker = null
        }
    }

    fun setAccumulating(active: Boolean) = synchronized(lock) {
        if (active && !accumulateTotals) {
            lastAscentRefM = filteredAltitudeM
        }
        accumulateTotals = active
    }

    fun resetTotals() = synchronized(lock) {
        totalAscentM = 0.0
        totalDescentM = 0.0
        lastAscentRefM = filteredAltitudeM
    }

    /**
     * Sets the sea-level reference from a good GPS altitude.
     *
     * The first good fix sets it outright. After that, while no ride is being recorded, each
     * good fix nudges it, so a unit that stays switched on for days follows the weather (a
     * 10 hPa change is roughly 85 m of altitude error). During a ride the reference is left
     * alone so the elevation trace never steps.
     *
     * Returns true when the reported altitude just jumped (first calibration), so the caller
     * can restart anything measured from the old altitude, such as its grade window.
     */
    fun calibrateFromGps(gpsAltitudeM: Double, lastPressureHpa: Float? = lastRawPressureHpa): Boolean = synchronized(lock) {
        if (lastPressureHpa == null || lastPressureHpa <= 300f || !gpsAltitudeM.isFinite()) return false
        if (gpsAltitudeM < -500.0 || gpsAltitudeM > 9_000.0) return false
        val target = (lastPressureHpa / (1.0 - gpsAltitudeM / 44330.0).pow(5.255)).toFloat()
        if (!calibrated) {
            seaLevelHpa = target
            calibrated = true
            filteredAltitudeM = gpsAltitudeM
            currentAltitudeM = gpsAltitudeM
            lastAscentRefM = gpsAltitudeM
            return true
        }
        if (!accumulateTotals) seaLevelHpa += 0.05f * (target - seaLevelHpa)
        return false
    }

    private var lastRawPressureHpa: Float? = null

    override fun onSensorChanged(event: SensorEvent): Unit = synchronized(lock) {
        val hpa = event.values.firstOrNull() ?: return
        if (hpa < 300f || hpa > 1100f) return
        lastRawPressureHpa = hpa

        val rawAlt = SensorManager.getAltitude(seaLevelHpa, hpa).toDouble()
        val prev = filteredAltitudeM
        // Exponential moving average (alpha = 0.25) kills wind-gust pressure spikes
        val smooth = if (prev == null) rawAlt else prev + 0.25 * (rawAlt - prev)
        filteredAltitudeM = smooth
        currentAltitudeM = smooth

        val ref = lastAscentRefM
        if (ref == null) {
            lastAscentRefM = smooth
        } else if (accumulateTotals) {
            val delta = smooth - ref
            // 1.5 m hysteresis deadband matches Garmin/Wahoo ascent accumulation
            if (abs(delta) >= 1.5) {
                if (delta > 0) totalAscentM += delta else totalDescentM += -delta
                lastAscentRefM = smooth
            }
        }
        Unit
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
