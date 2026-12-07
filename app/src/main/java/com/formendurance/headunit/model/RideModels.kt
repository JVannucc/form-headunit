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
    val trigger: Int // FIT lap_trigger: 0 = manual, 1 = time (a workout step), 2 = distance (auto-lap), 7 = sessionEnd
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
            val outcome = o.optText("outcome", "").trim().takeIf { it in VALID_OUTCOMES }
            val discomfort = if (o.has("discomfort") && !o.isNull("discomfort")) o.optBoolean("discomfort") else null
            val note = if (o.has("note") && !o.isNull("note")) {
                o.optText("note", "").trim().takeIf { it.isNotEmpty() }?.take(1000)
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
    val laps: List<RideLap>,
    val brickRunMinutes: Int? = null,
    val brickRunName: String? = null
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

/**
 * The ride lifecycle as one value. A ride is in exactly one of these at any moment, so
 * "paused but not recording" and similar combinations cannot be represented.
 */
enum class RidePhase {
    /** No ride in progress. */
    IDLE,
    /** Timer running, samples being recorded. */
    RECORDING,
    /** Ride in progress but the rider has stopped moving; the timer resumes on its own. */
    AUTO_PAUSED,
    /** Rider pressed Pause; only Resume, Finish or Discard leave this phase. */
    PAUSED
}

/** Crash / incident alert lifecycle, from nothing through a cancellable countdown to the SOS. */
sealed class CrashAlert {
    object None : CrashAlert()
    /** Impact detected; the rider has [secondsLeft] to cancel. */
    data class Countdown(val secondsLeft: Int) : CrashAlert()
    /** Countdown ran out but no phone is linked to carry the SOS; retried every second. */
    object SosWaitingForPhone : CrashAlert()
    /** SOS handed to the phone. */
    object SosSent : CrashAlert()
}

data class LiveRideSnapshot(
    val phase: RidePhase = RidePhase.IDLE,
    val crash: CrashAlert = CrashAlert.None,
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
    /** The lap being ridden now, and the one before it. Null when not recording / no lap closed yet. */
    /** Distance from the loaded route in metres; null with no route or no GPS fix. */
    val offCourseMeters: Double? = null,
    val currentLap: RideLap? = null,
    val lastLap: RideLap? = null,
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
    val courseTrack: List<Pair<Double, Double>> = emptyList(),
    /** The route the rider chose to follow on this ride; null on a ride without one. */
    val route: RouteProgress? = null,
    val powerSparkline: IntArray = IntArray(0),
    val hrSparkline: IntArray = IntArray(0),
    val elevationSparkline: FloatArray = FloatArray(0),
    val trackPreview: List<Pair<Double, Double>> = emptyList(),
    val batteryPercent: Int = 100,
    /** Whether to ask the rider, who is riding without recording, if they forgot to press Start. */
    val startPrompt: StartPrompt = StartPrompt.None,
    /** Battery of each linked sensor that reports one, in percent. Sensors without a Battery service are absent. */
    val sensorBatteries: Map<SensorRole, Int> = emptyMap(),
    /** One line such as "Power meter 8 % · Heart rate 12 %", lowest first, while it should be on show. */
    val sensorBatteryWarning: String? = null
) {
    // Read-only views of [phase] and [crash]. They are derived, never stored, so they cannot disagree.
    val isRecording: Boolean get() = phase != RidePhase.IDLE
    val isPaused: Boolean get() = phase == RidePhase.PAUSED
    val autoPaused: Boolean get() = phase == RidePhase.AUTO_PAUSED
    val crashDetected: Boolean get() = crash !is CrashAlert.None
}

/**
 * The "Forgot to start?" offer. Times are wall-clock milliseconds, for display.
 * Only ever something other than [None] while no ride exists.
 */
sealed class StartPrompt {
    object None : StartPrompt()
    /** Riding was seen from [sinceMs]; accepting keeps the riding recorded from [bufferedFromMs]. */
    data class Offered(val sinceMs: Long, val bufferedFromMs: Long) : StartPrompt()
    /** The rider said no. Not offered again before [untilMs], nor until they have stopped for 2 minutes after it. */
    data class Dismissed(val untilMs: Long) : StartPrompt()
}

/** The sensors whose battery is read. [key] is the role name the sensor manager uses for the link. */
enum class SensorRole(val key: String, val label: String) {
    HEART_RATE("hr", "Heart rate"),
    POWER("pwr", "Power meter"),
    SPEED_CADENCE("csc", "Speed/cadence");

    companion object {
        fun fromKey(key: String): SensorRole? = values().firstOrNull { it.key == key }
    }
}

/** Where the rider is along the route they chose for this ride. */
data class RouteProgress(
    val id: String,
    val name: String,
    val totalM: Double,
    /** Distance along the route at the last point the rider was on it. */
    val doneM: Double,
    /** False while riding to the start, or off on a detour. */
    val onCourse: Boolean,
    /** False until the rider first reaches the route: before that they are on the way to it. */
    val joined: Boolean
) {
    val remainingM: Double get() = (totalM - doneM).coerceAtLeast(0.0)
    /** Within the last 50 m of the route, on it. */
    val finished: Boolean get() = onCourse && remainingM <= 50.0
}
