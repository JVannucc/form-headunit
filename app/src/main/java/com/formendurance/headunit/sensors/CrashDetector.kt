package com.formendurance.headunit.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Garmin-style Crash / Incident Detector using the Pixel 3's hardware accelerometer.
 * Detects a sharp high-G impact (> 4.5 G) followed by 15s of near-zero movement while riding.
 * Invokes onIncidentDetected() so the UI starts a 30s cancelable SOS countdown.
 */
class CrashDetector(
    context: Context,
    private val onIncidentDetected: () -> Unit
) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var impactAtMs = 0L
    private var triggered = false

    fun start() {
        val s = accel ?: return
        impactAtMs = 0L
        triggered = false
        sm.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL, 500_000)
    }

    fun stop() {
        sm.unregisterListener(this)
        impactAtMs = 0L
        triggered = false
    }

    fun cancelAlert() {
        impactAtMs = 0L
        triggered = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
        val gForce = sqrt((x * x + y * y + z * z).toDouble()) / 9.81
        val now = System.currentTimeMillis()

        if (gForce >= 4.5) {
            impactAtMs = now
            triggered = false
        } else if (impactAtMs > 0L && !triggered) {
            // If rider is still moving/shaking phone (> 1.4 G), cancel suspected crash
            if (gForce > 1.45 || gForce < 0.65) {
                impactAtMs = 0L
            } else if (now - impactAtMs >= 15_000L) {
                triggered = true
                onIncidentDetected()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
