package com.formendurance.headunit.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.pow

/**
 * Hardware barometer (Sensor.TYPE_PRESSURE) tracker for smooth, responsive elevation and grade %.
 * Auto-calibrates sea-level reference from the first accurate GPS altitude fix.
 * Uses hardware batching (maxReportLatencyUs = 1_000_000) to minimize CPU wakeups.
 */
class BarometerTracker(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val pressureSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)

    val hasBarometer: Boolean get() = pressureSensor != null

    private var seaLevelHpa = SensorManager.PRESSURE_STANDARD_ATMOSPHERE
    private var calibrated = false
    private var filteredAltitudeM: Double? = null
    private var lastAscentRefM: Double? = null
    @Volatile var accumulateTotals: Boolean = false
        private set

    var currentAltitudeM: Double? = null
        private set
    var totalAscentM: Double = 0.0
        private set
    var totalDescentM: Double = 0.0
        private set

    fun start() {
        val sensor = pressureSensor ?: return
        // Start clean after standby: the first new sample sets the altitude outright. Otherwise
        // the smoothing filter spent its first seconds catching up from a reading that could be
        // hours old, and a ride started right after waking counted that as climbing or descending.
        filteredAltitudeM = null
        currentAltitudeM = null
        lastAscentRefM = null
        lastRawPressureHpa = null
        // ~1 Hz sampling with 1 s hardware FIFO batching for low power draw
        sensorManager.registerListener(this, sensor, 1_000_000, 1_000_000)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    fun setAccumulating(active: Boolean) {
        if (active && !accumulateTotals) {
            lastAscentRefM = filteredAltitudeM
        }
        accumulateTotals = active
    }

    fun resetTotals() {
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
    fun calibrateFromGps(gpsAltitudeM: Double, lastPressureHpa: Float? = lastRawPressureHpa): Boolean {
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

    override fun onSensorChanged(event: SensorEvent) {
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
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
