package com.formendurance.headunit.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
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
 *  9. Battery: a crash needs the rider to have been moving, so the sensor is switched off after
 *     [DORMANT_AFTER_MS] without GPS speed above [RIDING_MPS] and back on at the first fix that
 *     is. The impact check already needs that speed, so nothing that could count is missed. While
 *     on, readings are batched for up to a second on a worker thread instead of waking the main
 *     thread 50 times a second. Batching delays a reading by up to a second, so "was the rider
 *     moving" also accepts a moving fix from the 2 s before the impact: the speed falls away
 *     quickly after a hit and would otherwise be judged after it had already dropped.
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
        /** Switched on but the rider has been stopped for a while, so the sensor is off until they move. */
        object Dormant : State()
        /** Impact seen; waiting out the tumble before judging stillness. */
        data class Settling(val impactAtNs: Long) : State()
        /** Waiting for an unbroken still period. */
        data class WatchingForStillness(val impactAtNs: Long, val stillSinceNs: Long) : State()
        /** Incident reported; waiting for the rider or the service to clear it. */
        object Alerted : State()
    }

    // [state] is changed from the main thread (start, stop, speed) and the sensor thread, so every
    // read and change goes through [lock].
    private val lock = Any()
    private var state: State = State.Off
    private var worker: HandlerThread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** [SystemClock.elapsedRealtime] of the last GPS speed at riding pace. */
    private var lastMovingMs = 0L
    /** Same moment on the sensor clock ([SystemClock.elapsedRealtimeNanos]). */
    private var lastMovingNs = Long.MIN_VALUE / 4
    private val dormantCheck = Runnable { checkDormant() }

    fun start() {
        val s = accel ?: return
        synchronized(lock) {
            if (state != State.Off) return
            val t = HandlerThread("crash-detector").also { it.start() }
            worker = t
            state = State.Armed
            // Starting a ride: the first fix has not come yet, so count the start as moving.
            lastMovingMs = SystemClock.elapsedRealtime()
            registerLocked(s, t)
        }
        mainHandler.removeCallbacks(dormantCheck)
        mainHandler.postDelayed(dormantCheck, DORMANT_AFTER_MS)
    }

    fun stop() {
        mainHandler.removeCallbacks(dormantCheck)
        synchronized(lock) {
            if (state == State.Off) return
            sm.unregisterListener(this)
            worker?.quitSafely()
            worker = null
            state = State.Off
        }
    }

    /** The rider cancelled or dismissed the alert: go back to listening. */
    fun cancelAlert() {
        synchronized(lock) {
            if (state != State.Off && state != State.Dormant) state = State.Armed
        }
    }

    /** Latest GPS speed in m/s, fed by the service on every fix. Wakes the sensor when the rider moves. */
    fun onSpeed(mps: Double) {
        if (mps < RIDING_MPS) return
        var rearmed = false
        synchronized(lock) {
            lastMovingMs = SystemClock.elapsedRealtime()
            lastMovingNs = SystemClock.elapsedRealtimeNanos()
            if (state == State.Dormant) {
                val s = accel
                val t = worker
                if (s != null && t != null) {
                    state = State.Armed
                    registerLocked(s, t)
                    rearmed = true
                }
            }
        }
        if (rearmed) {
            mainHandler.removeCallbacks(dormantCheck)
            mainHandler.postDelayed(dormantCheck, DORMANT_AFTER_MS)
        }
    }

    private fun registerLocked(s: Sensor, t: HandlerThread) {
        // 50 Hz as before, but batched for up to 1 s and delivered off the main thread.
        sm.registerListener(this, s, SAMPLING_US, MAX_LATENCY_US, Handler(t.looper))
    }

    /** Switches the sensor off once the rider has been stopped for [DORMANT_AFTER_MS]. */
    private fun checkDormant() {
        val sinceMoving = SystemClock.elapsedRealtime() - synchronized(lock) { lastMovingMs }
        if (sinceMoving < DORMANT_AFTER_MS) {
            mainHandler.postDelayed(dormantCheck, DORMANT_AFTER_MS - sinceMoving)
            return
        }
        // No GPS speed (tunnel, cold start): stay armed, the detector then judges impact plus stillness.
        val gpsKnown = speedMps() != null
        val gone = synchronized(lock) {
            if (state == State.Armed && gpsKnown) {
                sm.unregisterListener(this)
                state = State.Dormant
                true
            } else false
        }
        // Mid-incident (waiting out stillness) or no GPS: look again later.
        if (!gone) mainHandler.postDelayed(dormantCheck, RECHECK_MS)
    }

    override fun onSensorChanged(event: SensorEvent) {
        var fire = false
        synchronized(lock) { fire = handleReading(event) }
        if (fire) mainHandler.post { onIncidentDetected() }
    }

    /** Runs the state machine for one reading. Returns true when an incident has just been detected. */
    private fun handleReading(event: SensorEvent): Boolean {
        var detected = false
        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
        val g = sqrt((x * x + y * y + z * z).toDouble()) / SensorManager.GRAVITY_EARTH
        val now = event.timestamp
        val isImpact = g >= IMPACT_G
        val isStill = g in STILL_MIN_G..STILL_MAX_G

        state = when (val s = state) {
            is State.Off, is State.Dormant, is State.Alerted -> s
            is State.Armed ->
                if (isImpact && wasRiding(now)) State.Settling(now) else s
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
                    detected = true
                    State.Alerted
                }
                else -> s
            }
        }
        return detected
    }

    private fun wasRiding(eventNs: Long): Boolean =
        speedMps()?.let { it >= RIDING_MPS || eventNs - lastMovingNs <= RIDING_GRACE_NS } ?: true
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
        const val RIDING_GRACE_NS = 2_000_000_000L
        const val DORMANT_AFTER_MS = 120_000L
        const val RECHECK_MS = 30_000L
        const val SAMPLING_US = 20_000        // 50 Hz
        const val MAX_LATENCY_US = 1_000_000  // batch up to 1 s
    }
}
