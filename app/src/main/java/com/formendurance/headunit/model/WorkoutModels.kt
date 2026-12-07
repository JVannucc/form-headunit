package com.formendurance.headunit.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Matches Form Endurance's PickableWorkout & WorkoutStep schema from form-mobile/src/types.ts.
 * Synced over BLE from form-mobile and cached locally for instant boot display.
 */
data class AthleteProfile(
    val ftpWatts: Int = 250,
    val maxHrBpm: Int = 190,
    val athleteName: String = "Rider",
    val emergencyContactName: String? = null,
    val emergencyContactPhone: String? = null,
    val syncedAtMs: Long = 0L,
    /** Body weight for W/kg. Null when the phone has not sent one (or sent nonsense). */
    val weightKg: Double? = null,
    /** Anaerobic work capacity in joules. Null means the engine's default. */
    val wPrimeJ: Double? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ftpWatts", ftpWatts)
        put("maxHrBpm", maxHrBpm)
        put("athleteName", athleteName)
        if (emergencyContactName != null) put("emergencyContactName", emergencyContactName)
        if (emergencyContactPhone != null) put("emergencyContactPhone", emergencyContactPhone)
        put("syncedAtMs", syncedAtMs)
        if (weightKg != null) put("weightKg", weightKg)
        if (wPrimeJ != null) put("wPrimeJ", wPrimeJ)
    }

    companion object {
        private fun JSONObject.optRanged(key: String, range: ClosedFloatingPointRange<Double>): Double? {
            val v = optDouble(key, Double.NaN)
            return if (!v.isNaN() && v in range) v else null
        }

        fun fromJson(obj: JSONObject?): AthleteProfile {
            if (obj == null) return AthleteProfile()
            return AthleteProfile(
                ftpWatts = obj.optInt("ftpWatts", 250).coerceIn(80, 600),
                maxHrBpm = obj.optInt("maxHrBpm", 190).coerceIn(120, 230),
                athleteName = obj.optText("athleteName", "Rider"),
                emergencyContactName = obj.optTextOrNull("emergencyContactName"),
                emergencyContactPhone = obj.optTextOrNull("emergencyContactPhone"),
                syncedAtMs = obj.optLong("syncedAtMs", 0L),
                weightKg = obj.optRanged("weightKg", 30.0..200.0),
                wPrimeJ = obj.optRanged("wPrimeJ", 5_000.0..50_000.0)
            )
        }
    }
}

data class WorkoutStep(
    val phase: String = "work",
    val repeat: Int = 1,
    val durationSeconds: Int? = null,
    val durationMinutes: Double? = null,
    val restSeconds: Int? = null,
    val targetType: String? = null,
    val targetValue: String? = null,
    val targetMin: Double? = null,
    val targetMax: Double? = null,
    val targetUnit: String? = null,
    val notes: String? = null
) {
    val resolvedDurationSec: Int
        // The 10 s floor now covers a zero or negative durationSeconds too; it used to apply
        // only to the minutes fallback, and a 0 s step skewed the whole workout timeline.
        get() = (durationSeconds?.takeIf { it > 0 } ?: ((durationMinutes ?: 5.0) * 60.0).toInt()).coerceAtLeast(10)

    fun toJson(): JSONObject = JSONObject().apply {
        put("phase", phase)
        put("repeat", repeat)
        if (durationSeconds != null) put("durationSeconds", durationSeconds)
        if (durationMinutes != null) put("durationMinutes", durationMinutes)
        if (restSeconds != null) put("restSeconds", restSeconds)
        if (targetType != null) put("targetType", targetType)
        if (targetValue != null) put("targetValue", targetValue)
        if (targetMin != null) put("targetMin", targetMin)
        if (targetMax != null) put("targetMax", targetMax)
        if (targetUnit != null) put("targetUnit", targetUnit)
        if (notes != null) put("notes", notes)
    }

    companion object {
        fun fromJson(obj: JSONObject): WorkoutStep = WorkoutStep(
            phase = obj.optText("phase", "work"),
            repeat = obj.optInt("repeat", 1).coerceAtLeast(1),
            durationSeconds = if (obj.has("durationSeconds") && !obj.isNull("durationSeconds")) obj.optInt("durationSeconds") else null,
            durationMinutes = if (obj.has("durationMinutes") && !obj.isNull("durationMinutes")) obj.optDouble("durationMinutes") else null,
            restSeconds = if (obj.has("restSeconds") && !obj.isNull("restSeconds")) obj.optInt("restSeconds") else null,
            targetType = obj.optTextOrNull("targetType"),
            targetValue = obj.optTextOrNull("targetValue"),
            targetMin = if (obj.has("targetMin") && !obj.isNull("targetMin")) obj.optDouble("targetMin") else null,
            targetMax = if (obj.has("targetMax") && !obj.isNull("targetMax")) obj.optDouble("targetMax") else null,
            targetUnit = obj.optTextOrNull("targetUnit"),
            notes = obj.optTextOrNull("notes")
        )
    }
}

data class SyncedWorkout(
    val id: String,
    val name: String,
    val date: String,
    val durationMinutes: Int,
    val description: String? = null,
    val planName: String? = null,
    val steps: List<WorkoutStep> = emptyList(),
    val source: String = "plan",
    val brickGroup: String? = null,
    val brickRunMinutes: Int? = null,
    val brickRunName: String? = null
) {
    val isBrick: Boolean get() = !brickGroup.isNullOrBlank()
    fun flatten(ftpWatts: Int): List<FlatInterval> {
        val out = mutableListOf<FlatInterval>()
        for (step in steps) {
            val reps = step.repeat.coerceAtLeast(1)
            val (minW, maxW) = resolvePowerBounds(step, ftpWatts)
            val label = step.notes?.takeIf { it.isNotBlank() }
                ?: step.phase.replaceFirstChar { it.uppercase() }
            for (r in 1..reps) {
                val repLabel = if (reps > 1) "$label ($r/$reps)" else label
                out += FlatInterval(
                    label = repLabel,
                    phase = step.phase,
                    durationSec = step.resolvedDurationSec,
                    targetMinWatts = minW,
                    targetMaxWatts = maxW,
                    targetLabel = formatTarget(minW, maxW, step)
                )
                val rest = step.restSeconds ?: 0
                if (rest > 0 && (r < reps || reps == 1)) {
                    out += FlatInterval(
                        label = "Recovery",
                        phase = "recovery",
                        durationSec = rest,
                        targetMinWatts = (ftpWatts * 0.45).toInt(),
                        targetMaxWatts = (ftpWatts * 0.58).toInt(),
                        targetLabel = "${(ftpWatts * 0.50).toInt()} W"
                    )
                }
            }
        }
        return out
    }

    private fun resolvePowerBounds(step: WorkoutStep, ftp: Int): Pair<Int?, Int?> {
        val unit = step.targetUnit?.lowercase() ?: ""
        val type = step.targetType?.lowercase() ?: ""
        val min = step.targetMin
        val max = step.targetMax
        // A heart-rate, RPE, cadence or zone-number target is not a power target. Without this,
        // "Zone 2" became a 2 x FTP watt target and "85 %HRmax" became 85% of FTP.
        val notPower = listOf("heart", "hr", "bpm", "rpe", "cadence", "rpm", "zone", "pace", "speed")
            .any { type.contains(it) || unit.contains(it) }
        if (notPower) return Pair(null, null)
        if (min != null || max != null) {
            val lo = min ?: max!!
            val hi = max ?: min!!
            return if (unit.contains("%") || unit.contains("ftp") || (lo <= 2.5 && hi <= 2.5)) {
                val scale = if (hi <= 2.5) ftp.toDouble() else ftp / 100.0
                Pair((lo * scale).toInt(), (hi * scale).toInt())
            } else if (type.contains("power") || unit == "w" || unit == "watts") {
                Pair(lo.toInt(), hi.toInt())
            } else {
                Pair(null, null)
            }
        }
        // Fallback by phase so the interval graph still has a sensible profile
        return when (step.phase.lowercase()) {
            "warmup" -> Pair((ftp * 0.50).toInt(), (ftp * 0.65).toInt())
            "cooldown" -> Pair((ftp * 0.45).toInt(), (ftp * 0.55).toInt())
            "recovery", "rest" -> Pair((ftp * 0.45).toInt(), (ftp * 0.58).toInt())
            else -> Pair((ftp * 0.75).toInt(), (ftp * 0.85).toInt())
        }
    }

    private fun formatTarget(minW: Int?, maxW: Int?, step: WorkoutStep): String {
        if (minW != null && maxW != null) {
            return if (kotlin.math.abs(maxW - minW) <= 5) "${(minW + maxW) / 2} W" else "$minW–$maxW W"
        }
        return step.targetValue ?: step.phase.uppercase()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("date", date)
        put("durationMinutes", durationMinutes)
        put("source", source)
        if (description != null) put("description", description)
        if (planName != null) put("planName", planName)
        if (brickGroup != null) put("brickGroup", brickGroup)
        if (brickRunMinutes != null) put("brickRunMinutes", brickRunMinutes)
        if (brickRunName != null) put("brickRunName", brickRunName)
        put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): SyncedWorkout {
            val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
            val list = mutableListOf<WorkoutStep>()
            for (i in 0 until stepsArr.length()) {
                stepsArr.optJSONObject(i)?.let { list += WorkoutStep.fromJson(it) }
            }
            val rawBrickMins = if (obj.has("brickRunMinutes") && !obj.isNull("brickRunMinutes")) {
                obj.optInt("brickRunMinutes", 0).takeIf { it > 0 }
            } else null
            return SyncedWorkout(
                id = obj.optText("id", "workout"),
                name = obj.optText("name", "Ride Workout"),
                date = obj.optText("date", ""),
                durationMinutes = obj.optInt("durationMinutes", 60),
                description = obj.optTextOrNull("description"),
                planName = obj.optTextOrNull("planName"),
                steps = list,
                source = obj.optText("source", "plan"),
                brickGroup = obj.optTextOrNull("brickGroup"),
                brickRunMinutes = rawBrickMins,
                brickRunName = obj.optTextOrNull("brickRunName")
            )
        }
    }
}

data class FlatInterval(
    val label: String,
    val phase: String,
    val durationSec: Int,
    val targetMinWatts: Int?,
    val targetMaxWatts: Int?,
    val targetLabel: String
)

enum class TargetCompliance { UNDER, IN_ZONE, OVER, NONE }

data class WorkoutProgress(
    val workoutName: String,
    val intervals: List<FlatInterval>,
    val currentIndex: Int,
    val stepElapsedSec: Int,
    val stepRemainingSec: Int,
    val totalElapsedSec: Int,
    val totalDurationSec: Int,
    val finished: Boolean
) {
    val current: FlatInterval? get() = intervals.getOrNull(currentIndex)
    val next: FlatInterval? get() = intervals.getOrNull(currentIndex + 1)

    fun compliance(livePower3s: Int?): TargetCompliance {
        val step = current ?: return TargetCompliance.NONE
        val p = livePower3s ?: return TargetCompliance.NONE
        val lo = step.targetMinWatts ?: return TargetCompliance.NONE
        val hi = step.targetMaxWatts ?: return TargetCompliance.NONE
        return when {
            p < lo - 5 -> TargetCompliance.UNDER
            p > hi + 5 -> TargetCompliance.OVER
            else -> TargetCompliance.IN_ZONE
        }
    }
}
