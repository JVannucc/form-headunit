package com.formendurance.headunit.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Matches Form Endurance's RaceCourse, CoursePoint, and CourseClimb from form-mobile/src/types.ts.
 * Synced over BLE from form-mobile (compressed to ~300-500 points per route) for instant offline
 * GPX navigation and Garmin ClimbPro-style hill profiles.
 */
data class CoursePoint(
    val distanceM: Double,
    val elevationM: Double,
    val lat: Double?,
    val lon: Double?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("distance", distanceM)
        put("elevation", elevationM)
        if (lat != null) put("lat", lat)
        if (lon != null) put("lon", lon)
    }

    companion object {
        fun fromJson(o: JSONObject): CoursePoint = CoursePoint(
            distanceM = o.optDouble("distance", 0.0),
            elevationM = o.optDouble("elevation", 0.0),
            lat = if (o.has("lat") && !o.isNull("lat")) o.optDouble("lat") else null,
            lon = if (o.has("lon") && !o.isNull("lon")) o.optDouble("lon") else null
        )
    }
}

data class CourseClimb(
    val category: String, // "4" | "3" | "2" | "1" | "HC"
    val label: String,
    val startM: Double,
    val endM: Double,
    val lengthM: Double,
    val gainM: Double,
    val avgGradientPct: Double,
    val maxGradientPct: Double,
    val topElevationM: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("category", category)
        put("label", label)
        put("startKm", startM / 1000.0)
        put("endKm", endM / 1000.0)
        put("lengthM", lengthM)
        put("gainM", gainM)
        put("avgGradientPct", avgGradientPct)
        put("maxGradientPct", maxGradientPct)
        put("topElevationM", topElevationM)
    }

    companion object {
        fun fromJson(o: JSONObject): CourseClimb = CourseClimb(
            category = o.optText("category", "4"),
            label = o.optText("label", "Climb"),
            startM = o.optDouble("startKm", 0.0) * 1000.0,
            endM = o.optDouble("endKm", 0.0) * 1000.0,
            lengthM = o.optDouble("lengthM", 0.0),
            gainM = o.optDouble("gainM", 0.0),
            avgGradientPct = o.optDouble("avgGradientPct", 0.0),
            maxGradientPct = o.optDouble("maxGradientPct", 0.0),
            topElevationM = o.optDouble("topElevationM", 0.0)
        )
    }
}

data class SyncedCourse(
    val id: String,
    val name: String,
    val distanceKm: Double,
    val elevationGainM: Double,
    val profile: List<CoursePoint>,
    val climbs: List<CourseClimb>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("distanceKm", distanceKm)
        put("elevationGainM", elevationGainM)
        put("profile", JSONArray().apply { profile.forEach { put(it.toJson()) } })
        put("climbs", JSONArray().apply { climbs.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): SyncedCourse {
            val ptsArr = o.optJSONArray("profile") ?: JSONArray()
            val pts = (0 until ptsArr.length()).mapNotNull { ptsArr.optJSONObject(it)?.let { p -> CoursePoint.fromJson(p) } }
            val climbsArr = o.optJSONArray("climbs") ?: JSONArray()
            val climbs = (0 until climbsArr.length()).mapNotNull { climbsArr.optJSONObject(it)?.let { c -> CourseClimb.fromJson(c) } }
            return SyncedCourse(
                id = o.optText("id", "course"),
                name = o.optText("name", "GPX Route"),
                distanceKm = o.optDouble("distanceKm", (pts.lastOrNull()?.distanceM ?: 0.0) / 1000.0),
                elevationGainM = o.optDouble("elevationGainM", 0.0),
                profile = pts,
                climbs = climbs
            )
        }
    }
}

/** Live Garmin ClimbPro-style state for the active or approaching hill on the loaded GPX course. */
data class ClimbProState(
    val climbNumber: Int,
    val totalClimbs: Int,
    val category: String,
    val label: String,
    val active: Boolean,             // true = currently on the climb, false = approaching within 600 m
    val distanceToStartM: Double,
    val distanceRemainingM: Double,
    val ascentRemainingM: Double,
    val avgGradeRemainingPct: Double,
    val progressFrac: Float,         // 0f..1f across the climb
    val profileSlice: List<CoursePoint>,
    val offCourseMeters: Double,
    /** The climb's start and end, as distance along the route: the same axis as [profileSlice]. */
    val climbStartM: Double = 0.0,
    val climbEndM: Double = 0.0,
    /** The rider's distance along the route, the same axis again; the profile cursor sits here. */
    val courseDistanceM: Double = 0.0
)
