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
    private var wPrimeJoules: Double = 20_000.0,
    private var riderWeightKg: Double = 72.0
) {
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

    fun configure(ftp: Int, weightKg: Double = 72.0, wPrimeJ: Double = 20_000.0) {
        ftpWatts = ftp.coerceIn(80, 600)
        riderWeightKg = weightKg.coerceIn(40.0, 140.0)
        wPrimeJoules = wPrimeJ.coerceIn(8_000.0, 40_000.0)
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

    /** Updates auto-pause state. Returns true if ride should currently be auto-paused. */
    fun updateAutoPause(speedMps: Double, powerWatts: Int?, gpsLocked: Boolean): Boolean {
        if (!gpsLocked && (powerWatts == null || powerWatts < 20)) return autoPaused
        val moving = speedMps >= 1.0 || (powerWatts != null && powerWatts >= 35)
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
        if (p > ftpWatts) {
            wBalJoules = max(0.0, wBalJoules - (p - ftpWatts))
        } else {
            val dCp = max(1.0, (ftpWatts - p).toDouble())
            val tau = 546.0 * exp(-0.01 * dCp) + 316.0
            wBalJoules += (wPrimeJoules - wBalJoules) * (1.0 - exp(-1.0 / tau))
            if (wBalJoules > wPrimeJoules) wBalJoules = wPrimeJoules
        }

        // 3. Live Climb Detector (enters climb after 6s at >= 3.0% grade)
        val g = gradePercent ?: 0.0
        if (g >= 3.0) {
            consecutiveClimbSec++
            consecutiveFlatSec = 0
            if (!isClimbing && consecutiveClimbSec >= 6 && altitudeM != null) {
                isClimbing = true
                climbStartAltM = altitudeM
                climbAscentM = 0.0
                climbDurationSec = consecutiveClimbSec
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

    fun wattsPerKg(powerWatts: Int?): Double? =
        powerWatts?.let { it / riderWeightKg }

    /** Returns ordered 60-second power samples (oldest -> newest) for sparkline rendering. */
    fun getPowerSparkline(): IntArray {
        val out = IntArray(sparkCount)
        val start = if (sparkCount < sparkline.size) 0 else sparkIdx
        for (i in 0 until sparkCount) {
            out[i] = sparkline[(start + i) % sparkline.size]
        }
        return out
    }
}
