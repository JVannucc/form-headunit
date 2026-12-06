package com.formendurance.headunit.analytics

import com.formendurance.headunit.model.CoursePoint
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class TurnCue(
    val direction: String, // "LEFT" | "RIGHT" | "SHARP LEFT" | "SHARP RIGHT" | "U-TURN"
    val distanceAlongM: Double
)

data class UpcomingTurn(
    val direction: String,
    val distanceAwayM: Int
)

/**
 * 100% offline Turn-by-Turn GPX navigation cue extractor.
 * Scans any synced GPX course for heading changes > 42° and alerts the rider
 * when approaching within 200 m.
 */
class TurnCueEngine {
    private var cues: List<TurnCue> = emptyList()
    private var lastAlertedIdx = -1

    fun loadCourse(profile: List<CoursePoint>) {
        lastAlertedIdx = -1
        // Drop repeated points: two identical positions have no bearing between them (it comes
        // out as due north), which read as a sharp turn or U-turn that is not on the road.
        val pts = mutableListOf<CoursePoint>()
        for (p in profile) {
            if (p.lat == null || p.lon == null) continue
            val last = pts.lastOrNull()
            if (last != null && p.distanceM - last.distanceM < 1.0) continue
            pts += p
        }
        if (pts.size < 4) {
            cues = emptyList()
            return
        }
        val out = mutableListOf<TurnCue>()
        var lastCueDist = -200.0
        for (i in 1 until pts.lastIndex) {
            val prev = pts[i - 1]
            val cur = pts[i]
            val next = pts[i + 1]
            if (cur.distanceM - lastCueDist < 120.0) continue
            val b1 = bearingDeg(prev.lat!!, prev.lon!!, cur.lat!!, cur.lon!!)
            val b2 = bearingDeg(cur.lat!!, cur.lon!!, next.lat!!, next.lon!!)
            var delta = (b2 - b1 + 540.0) % 360.0 - 180.0
            val absD = kotlin.math.abs(delta)
            if (absD >= 42.0) {
                val dir = when {
                    absD >= 145.0 -> "U-TURN"
                    delta > 95.0 -> "SHARP RIGHT"
                    delta < -95.0 -> "SHARP LEFT"
                    delta > 0 -> "RIGHT"
                    else -> "LEFT"
                }
                out += TurnCue(dir, cur.distanceM)
                lastCueDist = cur.distanceM
            }
        }
        cues = out
    }

    /** Returns an upcoming turn within 200 m, plus whether this is the first alert (for audio chirp). */
    fun check(courseDistanceM: Double): Pair<UpcomingTurn?, Boolean> {
        for (i in cues.indices) {
            val dist = cues[i].distanceAlongM - courseDistanceM
            if (dist in 10.0..200.0) {
                val isNew = i != lastAlertedIdx
                if (isNew) lastAlertedIdx = i
                return Pair(UpcomingTurn(cues[i].direction, dist.toInt()), isNew)
            }
        }
        return Pair(null, false)
    }

    private fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r1 = Math.toRadians(lat1); val r2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(r2)
        val x = cos(r1) * sin(r2) - sin(r1) * cos(r2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }
}
