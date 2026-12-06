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

data class FinishedRide(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val ftpWatts: Int,
    val records: List<RideRecord>,
    val pauses: List<RidePause>,
    val laps: List<RideLap>,
    val totals: RideTotals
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
