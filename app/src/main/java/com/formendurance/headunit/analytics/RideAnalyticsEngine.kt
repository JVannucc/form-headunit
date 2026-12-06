package com.formendurance.headunit.analytics

import kotlin.math.exp
import kotlin.math.max

/**
 * Pro-grade real-time cycling analytics engine:
 *  - Skiba W'bal (anaerobic battery balance in Joules and %)
 *  - Live Climb Detector (ClimbPro-style ascent, grade, and VAM in m/h)
 *  - 60-second power sparkline ring buffer
 *  - Auto-pause detector
 */
class RideAnalyticsEngine(
    private var ftpWatts: Int = 250,
    private var wPrimeJoules: Double = DEFAULT_W_PRIME_J,
    private var riderWeightKg: Double? = null
) {
    /** How much the engine trusts the position fix when deciding whether the rider is moving. */
    enum class GpsFix {
        /** A fresh, accurate fix: speed from it can be believed. */
        LOCKED,
        /** A fix seen recently but poor or ageing: hold the current state unless power shows effort. */
        WEAK,
        /** No fresh fix for about 10 s: speed says nothing, so the sensors decide. */
        LOST
    }

    // W'bal state (Skiba differential model)
    var wBalJoules: Double = wPrimeJoules
        private set
    val wBalPercent: Int
        get() = ((wBalJoules / wPrimeJoules) * 100.0).toInt().coerceIn(0, 100)

    // Climb state
    var isClimbing: Boolean = false
        private set
    var climbAscentM: Double = 0.0
        private set
    var climbDurationSec: Int = 0
        private set
    var liveVamMph: Int = 0
        private set

    private var climbStartAltM: Double? = null
    private var consecutiveClimbSec = 0
    private var consecutiveFlatSec = 0

    // 60-second rolling power history for the live sparkline
    private val sparkline = IntArray(60)
    private var sparkIdx = 0
    private var sparkCount = 0

    // Auto-pause state
    private var slowSeconds = 0
    var autoPaused: Boolean = false
        private set

    /**
     * [weightKg] stays unknown (null) unless it is a believable body weight: W/kg computed from an
     * invented weight is wrong for everyone who is not that weight. [wPrimeJ] falls back to the
     * default, because a rough W' still gives a usable tank.
     */
    fun configure(ftp: Int, weightKg: Double? = null, wPrimeJ: Double? = null) {
        ftpWatts = ftp.coerceIn(80, 600)
        riderWeightKg = weightKg?.takeIf { it in 30.0..200.0 }
        wPrimeJoules = wPrimeJ?.takeIf { it in 5_000.0..50_000.0 } ?: DEFAULT_W_PRIME_J
        wBalJoules = wPrimeJoules
    }

    fun reset() {
        wBalJoules = wPrimeJoules
        isClimbing = false
        climbAscentM = 0.0
        climbDurationSec = 0
        liveVamMph = 0
        climbStartAltM = null
        consecutiveClimbSec = 0
        consecutiveFlatSec = 0
        sparkline.fill(0)
        sparkIdx = 0
        sparkCount = 0
        slowSeconds = 0
        autoPaused = false
    }

    /**
     * Updates auto-pause state. Returns true if ride should currently be auto-paused.
     * With [GpsFix.LOST] there is no speed to read, so any power or cadence counts as moving and
     * their absence lets the pause start (a rider stopped at a cafe with the GPS gone).
     */
    fun updateAutoPause(speedMps: Double, powerWatts: Int?, cadenceRpm: Int?, gps: GpsFix): Boolean {
        if (gps == GpsFix.WEAK && (powerWatts == null || powerWatts < 20)) return autoPaused
        val moving = if (gps == GpsFix.LOST) {
            (powerWatts != null && powerWatts > 0) || (cadenceRpm != null && cadenceRpm > 0)
        } else {
            speedMps >= 1.0 || (powerWatts != null && powerWatts >= 35)
        }
        if (!moving) {
            slowSeconds++
            if (slowSeconds >= 4) autoPaused = true
        } else {
            slowSeconds = 0
            autoPaused = false
        }
        return autoPaused
    }

    /** 1 Hz update during moving seconds. */
    fun tick1Hz(powerWatts: Int?, altitudeM: Double?, gradePercent: Double?) {
        val p = powerWatts ?: 0

        // 1. Update 60s sparkline ring buffer
        sparkline[sparkIdx] = p
        sparkIdx = (sparkIdx + 1) % sparkline.size
        if (sparkCount < sparkline.size) sparkCount++

        // 2. Skiba differential W'bal update (dt = 1s)
        stepWBal(p)

        // 3. Live Climb Detector (enters climb after 6s at >= 3.0% grade)
        val g = gradePercent ?: 0.0
        if (g >= 3.0) {
            consecutiveClimbSec++
            consecutiveFlatSec = 0
            if (!isClimbing && consecutiveClimbSec >= 6 && altitudeM != null) {
                isClimbing = true
                climbStartAltM = altitudeM
                climbAscentM = 0.0
                // The clock starts with the ascent. Seeding it with the 6 s it took to detect
                // the climb, while ascent started from zero, under-read VAM by half at first.
                climbDurationSec = 0
            }
        } else if (g < 1.5) {
            consecutiveFlatSec++
            consecutiveClimbSec = 0
            if (isClimbing && consecutiveFlatSec >= 10) {
                isClimbing = false
                climbStartAltM = null
                liveVamMph = 0
            }
        }

        if (isClimbing && altitudeM != null) {
            climbDurationSec++
            val start = climbStartAltM ?: altitudeM
            climbAscentM = max(0.0, altitudeM - start)
            liveVamMph = if (climbDurationSec >= 15) {
                ((climbAscentM / climbDurationSec) * 3600.0).toInt().coerceIn(0, 3500)
            } else 0
        }
    }

    /**
     * One second of rest for the W' tank. Called for every second the rider is stopped (paused or
     * auto-paused): the tank refills while standing still, but no work is added and no moving
     * time is counted.
     */
    fun recoverWhileStopped() = stepWBal(0)

    /** Skiba differential model, one second at [p] watts. */
    private fun stepWBal(p: Int) {
        if (p > ftpWatts) {
            wBalJoules = max(0.0, wBalJoules - (p - ftpWatts))
        } else {
            val dCp = max(1.0, (ftpWatts - p).toDouble())
            val tau = 546.0 * exp(-0.01 * dCp) + 316.0
            wBalJoules += (wPrimeJoules - wBalJoules) * (1.0 - exp(-1.0 / tau))
            if (wBalJoules > wPrimeJoules) wBalJoules = wPrimeJoules
        }
    }

    /** Null while the rider's weight is unknown: the screen shows a dash rather than a guess. */
    fun wattsPerKg(powerWatts: Int?): Double? {
        val kg = riderWeightKg ?: return null
        return powerWatts?.let { it / kg }
    }

    /** Returns ordered 60-second power samples (oldest -> newest) for sparkline rendering. */
    fun getPowerSparkline(): IntArray {
        val out = IntArray(sparkCount)
        val start = if (sparkCount < sparkline.size) 0 else sparkIdx
        for (i in 0 until sparkCount) {
            out[i] = sparkline[(start + i) % sparkline.size]
        }
        return out
    }

    companion object {
        const val DEFAULT_W_PRIME_J = 20_000.0
    }
}
