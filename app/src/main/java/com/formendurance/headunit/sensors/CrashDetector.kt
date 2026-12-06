package com.formendurance.headunit.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Crash / incident detector on the phone's accelerometer.
 *
 * A crash is: riding at speed, a hard impact, then the rider and bike lying still.
 * [onIncidentDetected] fires once, and the service then runs a cancellable SOS countdown.
 *
 * Ways this can go wrong, and what the design does about each:
 *  1. The impact is missed. A spike lasts tens of milliseconds, so the sensor is read at 50 Hz.
 *  2. A real crash is thrown away because the bike bounces or slides after the hit. Movement
 *     during the first [SETTLE_NS] is ignored, and later movement only restarts the stillness
 *     clock instead of cancelling the incident.
 *  3. A pothole or kerb raises an alarm while the rider carries on. The rider must be stopped
 *     (GPS speed under [STOPPED_MPS]) for the whole stillness window; riding on disarms it.
 *  4. A bike knocked over at the cafe raises an alarm. The rider must have been moving faster
 *     than [RIDING_MPS] when the impact happened.
 *  5. The rider gets up and moves the bike. That never satisfies the stillness window, and the
 *     incident is dropped [GIVE_UP_NS] after the impact.
 *  6. The wall clock jumps (first GPS or network time sync). Only sensor timestamps are used.
 *  7. No GPS speed (indoors, tunnel, cold start). Speed gates pass when speed is unknown, so
 *     the detector falls back to impact plus stillness rather than going blind.
 *  8. The alert repeats while the countdown is already showing. After firing, nothing more
 *     happens until [cancelAlert] or [stop].
 *
 * The thresholds are first-principles values and have not been tuned against recorded crashes.
 */
class CrashDetector(
    context: Context,
    /** Current GPS speed in m/s, or null when there is no recent fix. */
    private val speedMps: () -> Double?,
    private val onIncidentDetected: () -> Unit
) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private sealed class State {
        /** Not listening. */
        object Off : State()
        /** Listening for an impact. */
        object Armed : State()
        /** Impact seen; waiting out the tumble before judging stillness. */
        data class Settling(val impactAtNs: Long) : State()
        /** Waiting for an unbroken still period. */
        data class WatchingForStillness(val impactAtNs: Long, val stillSinceNs: Long) : State()
        /** Incident reported; waiting for the rider or the service to clear it. */
        object Alerted : State()
    }

    private var state: State = State.Off

    fun start() {
        val s = accel ?: return
        if (state != State.Off) return
        state = State.Armed
        sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        if (state == State.Off) return
        sm.unregisterListener(this)
        state = State.Off
    }

    /** The rider cancelled or dismissed the alert: go back to listening. */
    fun cancelAlert() {
        if (state != State.Off) state = State.Armed
    }

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
        val g = sqrt((x * x + y * y + z * z).toDouble()) / SensorManager.GRAVITY_EARTH
        val now = event.timestamp
        val isImpact = g >= IMPACT_G
        val isStill = g in STILL_MIN_G..STILL_MAX_G

        state = when (val s = state) {
            is State.Off, is State.Alerted -> s
            is State.Armed ->
                if (isImpact && wasRiding()) State.Settling(now) else s
            is State.Settling -> when {
                isImpact -> State.Settling(now) // still tumbling: restart the settle window
                now - s.impactAtNs >= SETTLE_NS -> State.WatchingForStillness(s.impactAtNs, stillSinceNs = now)
                else -> s
            }
            is State.WatchingForStillness -> when {
                isImpact -> State.Settling(now)
                hasRiddenOn() || now - s.impactAtNs >= GIVE_UP_NS -> State.Armed
                !isStill -> s.copy(stillSinceNs = now)
                now - s.stillSinceNs >= STILL_NS -> {
                    onIncidentDetected()
                    State.Alerted
                }
                else -> s
            }
        }
    }

    private fun wasRiding(): Boolean = speedMps()?.let { it >= RIDING_MPS } ?: true
    private fun hasRiddenOn(): Boolean = speedMps()?.let { it >= STOPPED_MPS } ?: false

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        const val IMPACT_G = 4.5
        const val STILL_MIN_G = 0.65
        const val STILL_MAX_G = 1.45
        const val RIDING_MPS = 2.8   // 10 km/h
        const val STOPPED_MPS = 1.5  // 5.4 km/h; a stationary GPS still jitters below this
        const val SETTLE_NS = 3_000_000_000L
        const val STILL_NS = 12_000_000_000L
        const val GIVE_UP_NS = 60_000_000_000L
    }
}
