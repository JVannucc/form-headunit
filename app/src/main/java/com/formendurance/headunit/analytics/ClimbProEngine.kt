package com.formendurance.headunit.analytics

import android.location.Location
import com.formendurance.headunit.model.ClimbProState
import com.formendurance.headunit.model.CourseClimb
import com.formendurance.headunit.model.CoursePoint
import com.formendurance.headunit.model.SyncedCourse
import kotlin.math.max
import kotlin.math.min

/**
 * Garmin ClimbPro-style engine for loaded GPX courses:
 *  - Auto-detects categorized climbs if the GPX didn't already carry Form's server-side climbs
 *  - Snaps live GPS position to the course in < 0.05 ms (windowed search around last index)
 *  - Computes distance remaining, ascent remaining, avg grade remaining, and off-course distance
 */
class ClimbProEngine {
    /** Where the route being followed came from. */
    private sealed class Source {
        object None : Source()
        /** The rider chose this route for the ride. */
        data class Planned(val course: SyncedCourse) : Source()
        /** Picked up automatically on passing the foot of a known climb; dropped on leaving it. */
        data class Freeride(val course: SyncedCourse) : Source()

        val courseOrNull: SyncedCourse?
            get() = when (this) {
                is None -> null
                is Planned -> course
                is Freeride -> course
            }
    }

    private var source: Source = Source.None
    private var climbs: List<CourseClimb> = emptyList()
    /**
     * One synced route prepared for the Freeride scan, so a tick does not re-run climb detection
     * on every route: its climbs, the point where each climb starts (null when it has no GPS
     * point) and a box around those start points, widened by the pick-up radius.
     */
    private class FreerideEntry(
        val course: SyncedCourse,
        val climbs: List<CourseClimb>,
        val basePoints: List<CoursePoint?>,
        val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double
    ) {
        val hasBase: Boolean get() = minLat <= maxLat
    }

    private var freerideLibrary: List<FreerideEntry> = emptyList()
    /** Ticks left before the Freeride scan runs again; it only needs to run every few seconds. */
    private var freerideScanWait = 0
    /** Profile slice of each climb of the followed route, built the first time it is needed. */
    private var climbSlices: Array<List<CoursePoint>?> = emptyArray()
    /** Index of the route segment (point i to i+1) the rider was last matched to. */
    private var lastMatchedIdx: Int = 0
    /** Seconds in a row the rider has been further than [OFF_COURSE_M] from the route. */
    private var offCourseSec = 0

    var lastCourseDistanceM: Double = 0.0
        private set

    /** True while the rider is on the route. Turn cues and ClimbPro only make sense when it is. */
    var isOnCourse: Boolean = false
        private set

    /** True once the rider has been on this route at all. Until then they are riding to it, not off it. */
    var hasJoinedCourse: Boolean = false
        private set

    /** How far the rider is from the route, or null with no route or no GPS fix. */
    var offCourseMeters: Double? = null
        private set

    val activeCourse: SyncedCourse? get() = source.courseOrNull

    /** Indexes all synced GPX routes / regional climb packs for automatic Freeride ClimbPro (no GPX needed). */
    fun loadFreerideLibrary(courses: List<SyncedCourse>) {
        freerideScanWait = 0
        freerideLibrary = courses.map { course ->
            val cls = climbsFor(course)
            val bases = cls.map { cl ->
                course.profile.firstOrNull { it.distanceM >= cl.startM && it.lat != null && it.lon != null }
            }
            var minLat = Double.POSITIVE_INFINITY; var maxLat = Double.NEGATIVE_INFINITY
            var minLon = Double.POSITIVE_INFINITY; var maxLon = Double.NEGATIVE_INFINITY
            for (b in bases) {
                if (b == null) continue
                val la = b.lat ?: continue
                val lo = b.lon ?: continue
                if (la < minLat) minLat = la
                if (la > maxLat) maxLat = la
                if (lo < minLon) minLon = lo
                if (lo > maxLon) maxLon = lo
            }
            FreerideEntry(course, cls, bases, minLat, maxLat, minLon, maxLon)
        }
    }

    fun loadCourse(next: SyncedCourse?) {
        follow(if (next == null) Source.None else Source.Planned(next))
    }

    private fun follow(next: Source) {
        source = next
        lastMatchedIdx = 0
        lastCourseDistanceM = 0.0
        offCourseSec = 0
        isOnCourse = false
        hasJoinedCourse = false
        offCourseMeters = null
        val c = next.courseOrNull
        climbs = if (c == null) emptyList() else climbsFor(c)
        climbSlices = arrayOfNulls(climbs.size)
    }

    private class Match(val segIdx: Int, val alongM: Double, val distM: Double)

    /**
     * Nearest point ON the route (not merely the nearest route vertex) among segments
     * [fromSeg]..[toSeg]. Routes are thinned to a few hundred points, so vertices can be
     * hundreds of metres apart: snapping to a vertex made the distance along the route jump
     * from one vertex to the next, which skipped straight over the 10-200 m window a turn cue
     * needs, and reported the rider as up to half a spacing "off course" while on the road.
     */
    private fun nearestOnRoute(pts: List<CoursePoint>, lat: Double, lon: Double, fromSeg: Int, toSeg: Int): Match? {
        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * kotlin.math.cos(Math.toRadians(lat))
        var best: Match? = null
        for (i in fromSeg..toSeg) {
            val a = pts[i]
            val b = pts[i + 1]
            val aLat = a.lat ?: continue; val aLon = a.lon ?: continue
            val bLat = b.lat ?: continue; val bLon = b.lon ?: continue
            // Flat-earth metres with the rider at the origin: exact enough over one segment.
            val ax = (aLon - lon) * mPerDegLon; val ay = (aLat - lat) * mPerDegLat
            val bx = (bLon - lon) * mPerDegLon; val by = (bLat - lat) * mPerDegLat
            val dx = bx - ax; val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq < 1e-6) 0.0 else (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
            val cx = ax + t * dx; val cy = ay + t * dy
            val dist = kotlin.math.sqrt(cx * cx + cy * cy)
            if (best == null || dist < best.distM) {
                best = Match(i, a.distanceM + t * (b.distanceM - a.distanceM), dist)
            }
        }
        return best
    }

    /**
     * Freeride ClimbPro: auto-attach any known regional route if rider passes within 180 m of a climb base.
     * A route whose climb-start box (widened past 180 m) does not hold the rider is skipped without
     * measuring anything; the exact distance is only taken for routes that pass that cheap test.
     */
    private fun scanFreeride(lat: Double, lon: Double) {
        val latMargin = 0.002
        val lonMargin = 0.0025 / max(0.1, kotlin.math.cos(Math.toRadians(lat)))
        val res = FloatArray(1)
        for (entry in freerideLibrary) {
            if (!entry.hasBase) continue
            if (lat < entry.minLat - latMargin || lat > entry.maxLat + latMargin) continue
            if (lon < entry.minLon - lonMargin || lon > entry.maxLon + lonMargin) continue
            for (basePt in entry.basePoints) {
                if (basePt == null) continue
                Location.distanceBetween(lat, lon, basePt.lat!!, basePt.lon!!, res)
                if (res[0] <= 180f) {
                    follow(Source.Freeride(entry.course.copy(climbs = entry.climbs)))
                    return
                }
            }
        }
    }

    /** Matches live GPS (lat, lon) onto the loaded GPX course, or auto-detects nearby Freeride climbs. */
    fun updatePosition(lat: Double?, lon: Double?, fallbackDistanceM: Double): ClimbProState? {
        if (source is Source.None && lat != null && lon != null && freerideLibrary.isNotEmpty()) {
            if (freerideScanWait > 0) {
                freerideScanWait--
            } else {
                freerideScanWait = FREERIDE_SCAN_EVERY_SEC - 1
                scanFreeride(lat, lon)
            }
        }
        val c = source.courseOrNull ?: return null
        val pts = c.profile
        if (pts.size < 2) return null

        var courseDistM = fallbackDistanceM
        var offCourseM = 0.0

        if (lat != null && lon != null) {
            val lastSeg = pts.lastIndex - 1
            var best = nearestOnRoute(pts, lat, lon, max(0, lastMatchedIdx - 25), min(lastSeg, lastMatchedIdx + 120))
            if (best == null || best.distM > OFF_COURSE_M) {
                // Not near where we last were. Look along the whole route: the rider may have
                // joined part-way, taken a short cut, or come round a loop. Straight away the
                // first time, then every few seconds while still off the route.
                if (offCourseSec % REACQUIRE_EVERY_SEC == 0) {
                    val anywhere = nearestOnRoute(pts, lat, lon, 0, lastSeg)
                    if (anywhere != null && (best == null || anywhere.distM < best.distM)) best = anywhere
                }
            }
            if (best != null && best.distM <= OFF_COURSE_M) {
                isOnCourse = true
                hasJoinedCourse = true
                offCourseSec = 0
                lastMatchedIdx = best.segIdx
                lastCourseDistanceM = best.alongM
            } else {
                // Riding to the start, or off on a detour: keep the last place on the route and
                // say nothing. Snapping to the nearest point anyway used to announce turns and
                // start climbs for a route the rider was kilometres away from.
                isOnCourse = false
                offCourseSec++
                if (source is Source.Freeride && offCourseSec >= FREERIDE_DETACH_SEC) {
                    follow(Source.None) // left that climb; free to pick up the next one
                    return null
                }
            }
            courseDistM = lastCourseDistanceM
            offCourseM = best?.distM ?: 0.0
            offCourseMeters = best?.distM
        } else {
            offCourseMeters = null
        }

        if (!isOnCourse && lat != null && lon != null) return null
        if (climbs.isEmpty()) return null

        // Find active climb or next climb within 600 m
        for (i in climbs.indices) {
            val cl = climbs[i]
            val active = courseDistM >= cl.startM && courseDistM <= cl.endM
            val approaching = !active && cl.startM > courseDistM && (cl.startM - courseDistM) <= 600.0
            if (active || approaching) {
                val slice = climbSlices[i] ?: pts.filter { it.distanceM in (cl.startM - 40.0)..(cl.endM + 40.0) }
                    .also { climbSlices[i] = it }
                val distRem = if (active) max(0.0, cl.endM - courseDistM) else cl.lengthM
                val prog = if (active && cl.lengthM > 0) {
                    ((courseDistM - cl.startM) / cl.lengthM).toFloat().coerceIn(0f, 1f)
                } else 0f

                val curEle = pts.getOrNull(lastMatchedIdx)?.elevationM ?: slice.firstOrNull()?.elevationM ?: 0.0
                val ascRem = if (active) max(0.0, cl.topElevationM - curEle) else cl.gainM
                val avgGradeRem = if (distRem > 20.0) (ascRem / distRem) * 100.0 else cl.avgGradientPct

                return ClimbProState(
                    climbNumber = i + 1,
                    totalClimbs = climbs.size,
                    category = cl.category,
                    label = cl.label,
                    active = active,
                    distanceToStartM = max(0.0, cl.startM - courseDistM),
                    distanceRemainingM = distRem,
                    ascentRemainingM = ascRem,
                    avgGradeRemainingPct = avgGradeRem,
                    progressFrac = prog,
                    profileSlice = slice,
                    offCourseMeters = offCourseM,
                    climbStartM = cl.startM,
                    climbEndM = cl.endM,
                    courseDistanceM = courseDistM
                )
            }
        }
        return null
    }

    companion object {
        /** Further than this from the route counts as off it. Wider than GPS error plus a road's width. */
        private const val OFF_COURSE_M = 75.0
        private const val REACQUIRE_EVERY_SEC = 5
        private const val FREERIDE_DETACH_SEC = 60
        private const val FREERIDE_SCAN_EVERY_SEC = 3

        /**
         * The climbs on a route, in riding order: the ones it was synced with, or else the ones
         * found in its elevation profile. The route list and ClimbPro both read this, so the
         * climbs a rider is shown before the ride are the ones announced during it.
         */
        fun climbsFor(course: SyncedCourse): List<CourseClimb> =
            if (course.climbs.isNotEmpty()) course.climbs.sortedBy { it.startM } else detectClimbs(course.profile)

        /** Fallback client-side climb detector (>= 400 m length, >= 3.0% avg grade). */
        private fun detectClimbs(pts: List<CoursePoint>): List<CourseClimb> {
            if (pts.size < 4) return emptyList()
            val found = mutableListOf<CourseClimb>()
            var startIdx = -1
            for (i in 1 until pts.size) {
                val dM = pts[i].distanceM - pts[i - 1].distanceM
                val dE = pts[i].elevationM - pts[i - 1].elevationM
                val g = if (dM > 1.0) (dE / dM) * 100.0 else 0.0
                if (g >= 2.5) {
                    if (startIdx == -1) startIdx = i - 1
                } else if (startIdx != -1 && g < 0.5) {
                    maybeAddClimb(pts, startIdx, i - 1, found)
                    startIdx = -1
                }
            }
            if (startIdx != -1) maybeAddClimb(pts, startIdx, pts.lastIndex, found)
            return found
        }

        private fun maybeAddClimb(pts: List<CoursePoint>, s: Int, e: Int, out: MutableList<CourseClimb>) {
            val len = pts[e].distanceM - pts[s].distanceM
            val gain = pts[e].elevationM - pts[s].elevationM
            if (len < 400.0 || gain < 20.0) return
            val avgG = (gain / len) * 100.0
            if (avgG < 3.0) return
            val score = len * avgG
            val cat = when {
                score >= 80_000 -> "HC"
                score >= 64_000 -> "1"
                score >= 32_000 -> "2"
                score >= 16_000 -> "3"
                else -> "4"
            }
            out += CourseClimb(
                category = cat,
                label = "Climb ${out.size + 1}",
                startM = pts[s].distanceM,
                endM = pts[e].distanceM,
                lengthM = len,
                gainM = gain,
                avgGradientPct = avgG,
                maxGradientPct = avgG * 1.4,
                topElevationM = pts[e].elevationM
            )
        }
    }
}
