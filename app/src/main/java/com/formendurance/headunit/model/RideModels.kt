package com.formendurance.headunit.model

data class RideRecord(
    val tMs: Long,
    val lat: Double?,
    val lon: Double?,
    val distanceM: Double,
    val speedMps: Double?,
    val altitudeM: Double?,
    val gradePercent: Double?,
    val heartRateBpm: Int?,
    val cadenceRpm: Int?,
    val powerWatts: Int?,
    val leftPercent: Int? = null
)

data class RidePause(val startMs: Long, val endMs: Long)

data class RideLap(
    val startMs: Long,
    val endMs: Long,
    val startLat: Double?,
    val startLon: Double?,
    val endLat: Double?,
    val endLon: Double?,
    val elapsedSec: Double,
    val movingSec: Double,
    val distanceM: Double,
    val avgSpeedMps: Double?,
    val maxSpeedMps: Double?,
    val avgHr: Int?,
    val maxHr: Int?,
    val avgCadence: Int?,
    val maxCadence: Int?,
    val ascentM: Double,
    val descentM: Double,
    val avgPower: Int?,
    val maxPower: Int?,
    val normalizedPower: Int?,
    val workJoules: Long?,
    val trigger: Int // 0 = manual, 7 = sessionEnd
)

data class LiveLapItem(
    val number: Int,
    val isCurrent: Boolean,
    val lap: RideLap
)

data class RideTotals(
    val elapsedSec: Double,
    val movingSec: Double,
    val distanceM: Double,
    val avgSpeedMps: Double?,
    val maxSpeedMps: Double?,
    val avgHr: Int?,
    val maxHr: Int?,
    val avgCadence: Int?,
    val maxCadence: Int?,
    val ascentM: Double,
    val descentM: Double,
    val avgPower: Int?,
    val maxPower: Int?,
    val normalizedPower: Int?,
    val intensityFactor: Double?,
    val trainingStress: Double?,
    val workJoules: Long?
)

enum class RideSubtype(
    val key: String,
    val label: String,
    val assetPath: String,
    val fitSubSport: Int
) {
    ROAD("road", "Road", "art/cycling.jpg", 7),
    GRAVEL("gravel", "Gravel", "art/cycling-gravel.jpg", 46),
    MOUNTAIN("mountain", "Mountain", "art/cycling-mountain.jpg", 8),
    TIME_TRIAL("time_trial", "Time trial", "art/cycling-time-trial.jpg", 0),
    INDOOR("indoor", "Indoor", "art/cycling-indoor.jpg", 6);

    companion object {
        fun fromKey(raw: String?): RideSubtype {
            val clean = raw?.trim()?.lowercase() ?: return ROAD
            return values().firstOrNull { it.key == clean } ?: ROAD
        }
    }
}

data class FinishedRide(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val ftpWatts: Int,
    val subtype: String = "road",
    val records: List<RideRecord>,
    val pauses: List<RidePause>,
    val laps: List<RideLap>,
    val totals: RideTotals
)

/** Post-ride subjective feedback matching Form WorkoutDebrief fields. */
data class RideDebrief(
    val effort: Int? = null,         // 1..10 (RPE)
    val outcome: String? = null,     // completed | too_hard | time_limited | device_issue | changed | stopped
    val discomfort: Boolean? = null, // true | false | null
    val note: String? = null
) {
    fun hasAnyFeedback(): Boolean =
        effort != null || !outcome.isNullOrBlank() || discomfort != null || !note.isNullOrBlank()

    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        effort?.let { put("effort", it.coerceIn(1, 10)) }
        outcome?.takeIf { it in VALID_OUTCOMES }?.let { put("outcome", it) }
        discomfort?.let { put("discomfort", it) }
        note?.trim()?.takeIf { it.isNotEmpty() }?.let { put("note", it.take(1000)) }
    }

    companion object {
        val VALID_OUTCOMES = setOf(
            "completed", "too_hard", "time_limited", "device_issue", "changed", "stopped"
        )

        fun fromJson(o: org.json.JSONObject?): RideDebrief? {
            if (o == null) return null
            val effort = if (o.has("effort") && !o.isNull("effort")) {
                o.optInt("effort", -1).takeIf { it in 1..10 }
            } else null
            val outcome = o.optString("outcome", "").trim().takeIf { it in VALID_OUTCOMES }
            val discomfort = if (o.has("discomfort") && !o.isNull("discomfort")) o.optBoolean("discomfort") else null
            val note = if (o.has("note") && !o.isNull("note")) {
                o.optString("note", "").trim().takeIf { it.isNotEmpty() }?.take(1000)
            } else null
            val d = RideDebrief(effort = effort, outcome = outcome, discomfort = discomfort, note = note)
            return if (d.hasAnyFeedback()) d else null
        }
    }
}

/** Preview snapshot for the Post-Ride Summary & Check-In screen before saving or discarding. */
data class PendingRideSummary(
    val startedAtMs: Long,
    val defaultName: String,
    val subtype: String = "road",
    val totals: RideTotals,
    val laps: List<RideLap>
)

data class RadarTarget(
    val distanceMeters: Int,
    val speedKmh: Int,
    val threatLevel: Int // 0 = none, 1 = approaching, 2 = fast approaching
)

data class DjiCameraState(
    val connected: Boolean = false,
    val recording: Boolean = false,
    val recordingSec: Int = 0,
    val batteryPercent: Int? = null,
    val mode: String = "VIDEO", // VIDEO | SLOW-MO | PHOTO | HYPERLAPSE
    val deviceName: String? = null,
    val statusText: String? = null
)

data class LiveRideSnapshot(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val autoPaused: Boolean = false,
    val movingSec: Int = 0,
    val elapsedSec: Int = 0,
    val distanceM: Double = 0.0,
    val speedKmh: Double = 0.0,
    val avgSpeedKmh: Double = 0.0,
    val powerWatts: Int? = null,
    val power3sWatts: Int? = null,
    val avgPowerWatts: Int? = null,
    val maxPowerWatts: Int? = null,
    val normalizedPowerWatts: Int? = null,
    val intensityFactor: Double? = null,
    val tss: Double? = null,
    val workKj: Int = 0,
    val wBalPercent: Int = 100,
    val wPerKg: Double? = null,
    val leftBalancePct: Int? = null,
    val ftpWatts: Int = 250,
    val heartRateBpm: Int? = null,
    val avgHrBpm: Int? = null,
    val maxHrBpm: Int? = null,
    val cadenceRpm: Int? = null,
    val avgCadenceRpm: Int? = null,
    val altitudeM: Double? = null,
    val gradePercent: Double? = null,
    val ascentM: Double = 0.0,
    val isClimbing: Boolean = false,
    val climbAscentM: Double = 0.0,
    val liveVamMph: Int = 0,
    val lapCount: Int = 1,
    val gpsLocked: Boolean = false,
    val hrConnected: Boolean = false,
    val powerConnected: Boolean = false,
    val radarConnected: Boolean = false,
    val radarTargets: List<RadarTarget> = emptyList(),
    val djiState: DjiCameraState = DjiCameraState(),
    val workoutProgress: WorkoutProgress? = null,
    val climbPro: ClimbProState? = null,
    val fuelAlertMessage: String? = null,
    val upcomingTurnText: String? = null,
    val crashDetected: Boolean = false,
    val crashCountdownSec: Int = 0,
    val crashSosDispatched: Boolean = false,
    val courseTrack: List<Pair<Double, Double>> = emptyList(),
    val powerSparkline: IntArray = IntArray(0),
    val hrSparkline: IntArray = IntArray(0),
    val elevationSparkline: FloatArray = FloatArray(0),
    val trackPreview: List<Pair<Double, Double>> = emptyList(),
    val batteryPercent: Int = 100
)
