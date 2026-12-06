package com.formendurance.headunit.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Exact Kotlin match for Form Endurance's ComputerProfile & ComputerLayout
 * (form-mobile/src/ride/profiles.ts & computerFields.ts).
 * Synced over BLE and directly editable on the Pixel 3 Head Unit.
 */
data class ComputerPageSpec(
    val hero: String = "power3s",
    val showHero: Boolean = true,
    val columns: Int = 2,
    val rows: Int = 3,
    val grid: List<String> = listOf("speed", "distanceKm", "hr", "cadence", "time", "grade"),
    /**
     * Chosen fields that do not fit the current grid size, in slot order after the visible ones.
     * Kept so that shrinking the grid and growing it again restores them. [grid] is always
     * exactly the visible fields; only the editor and the saved profile ever look at this.
     */
    val overflow: List<String> = emptyList()
) {
    fun normalized(): ComputerPageSpec {
        val cols = columns.coerceIn(1, 2)
        val r = rows.coerceIn(2, 4)
        val needed = cols * r
        val fallbackPool = listOf(
            "speed", "distanceKm", "hr", "cadence",
            "time", "grade", "elevation", "ascent",
            "avgPower", "np", "if", "tss"
        )
        val filled = grid.toMutableList()
        // Growing the grid: bring back the fields that were pushed out, in their old slots.
        val stored = overflow.toMutableList()
        while (filled.size < needed && stored.isNotEmpty()) filled.add(stored.removeAt(0))
        var idx = 0
        while (filled.size < needed && idx < fallbackPool.size) {
            val candidate = fallbackPool[idx++]
            if (candidate !in filled) filled.add(candidate)
        }
        while (filled.size < needed) {
            filled.add(fallbackPool[filled.size % fallbackPool.size])
        }
        return copy(
            columns = cols,
            rows = r,
            grid = filled.take(needed),
            overflow = filled.drop(needed) + stored
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        val norm = normalized()
        put("hero", norm.hero)
        put("showHero", norm.showHero)
        put("columns", norm.columns)
        put("rows", norm.rows)
        put("gridSize", norm.columns * norm.rows)
        put("grid", JSONArray().apply { norm.grid.forEach { put(it) } })
        // Absent when empty so the saved shape is unchanged for pages that never shrank.
        if (norm.overflow.isNotEmpty()) put("overflow", JSONArray().apply { norm.overflow.forEach { put(it) } })
    }

    companion object {
        fun fromJson(o: JSONObject): ComputerPageSpec {
            val gArr = o.optJSONArray("grid") ?: JSONArray()
            val list = (0 until gArr.length()).mapNotNull { gArr.optString(it).takeIf { s -> s.isNotBlank() } }
            val oArr = o.optJSONArray("overflow")
            val extra = if (oArr == null) emptyList() else
                (0 until oArr.length()).mapNotNull { oArr.optString(it).takeIf { s -> s.isNotBlank() } }
            val cols = if (o.has("columns")) o.optInt("columns", 2).coerceIn(1, 2) else 2
            val gridSize = o.optInt("gridSize", 0)
            val inferredRows = when {
                o.has("rows") -> o.optInt("rows", 3)
                gridSize in listOf(4, 6, 8) -> (gridSize / cols).coerceIn(2, 4)
                list.size <= 4 -> 2
                list.size >= 8 -> 4
                else -> 3
            }.coerceIn(2, 4)
            return ComputerPageSpec(
                hero = o.optText("hero", "power3s"),
                showHero = o.optBoolean("showHero", true),
                columns = cols,
                rows = inferredRows,
                grid = if (list.isNotEmpty()) list else listOf("speed", "distanceKm", "hr", "cadence", "time", "grade"),
                overflow = extra
            ).normalized()
        }
    }
}

data class SyncedComputerProfile(
    val id: String,
    val name: String,
    val pages: List<ComputerPageSpec>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("layout", JSONObject().put("pages", JSONArray().apply { pages.forEach { put(it.toJson()) } }))
    }

    companion object {
        fun fromJson(o: JSONObject): SyncedComputerProfile {
            val layout = o.optJSONObject("layout")
            val pagesArr = layout?.optJSONArray("pages") ?: JSONArray()
            val pages = (0 until pagesArr.length()).mapNotNull {
                pagesArr.optJSONObject(it)?.let { p -> ComputerPageSpec.fromJson(p) }
            }
            return SyncedComputerProfile(
                id = o.optText("id", "default"),
                name = o.optText("name", "Road"),
                pages = if (pages.isNotEmpty()) pages else FieldCatalog.defaultProfiles().first().pages
            )
        }
    }
}

data class FieldSpec(
    val id: String,
    val label: String,
    val unit: String,
    val group: String,
    val sample: String,
    val isGraph: Boolean = false,
    val trainerOnly: Boolean = false
)

object FieldCatalog {
    const val MAX_PAGES = 4
    val groups: List<String> = listOf("Power", "Heart", "Ride", "Graphs")

    val all: List<FieldSpec> = listOf(
        // Power
        FieldSpec("power", "Power", "W", "Power", "278"),
        FieldSpec("power3s", "3s Power", "W", "Power", "284"),
        FieldSpec("avgPower", "Avg Power", "W", "Power", "241"),
        FieldSpec("np", "Weighted Power", "W", "Power", "256"),
        FieldSpec("maxPower", "Max Power", "W", "Power", "642"),
        FieldSpec("wkg", "W/kg", "", "Power", "3.89"),
        FieldSpec("kj", "Work", "kJ", "Power", "1420"),
        FieldSpec("calories", "Calories", "kcal", "Power", "1420"),
        FieldSpec("if", "Intensity IF", "", "Power", "0.83"),
        FieldSpec("tss", "Load TSS", "", "Power", "118"),
        FieldSpec("ftp", "FTP", "W", "Power", "295"),
        FieldSpec("wbal", "W'bal Tank", "%", "Power", "86"),
        FieldSpec("target", "Target", "", "Power", "285W", trainerOnly = true),
        FieldSpec("remaining", "Step Left", "", "Power", "04:15", trainerOnly = true),
        FieldSpec("lr", "L/R Balance", "%", "Power", "49/51"),
        FieldSpec("lapPower", "Lap Power", "W", "Power", "264"),
        FieldSpec("lastLapPower", "Last Lap Power", "W", "Power", "271"),
        // Heart
        FieldSpec("hr", "Heart Rate", "bpm", "Heart", "154"),
        FieldSpec("avgHr", "Avg HR", "bpm", "Heart", "148"),
        FieldSpec("maxHr", "Max HR", "bpm", "Heart", "179"),
        FieldSpec("lapHr", "Lap HR", "bpm", "Heart", "156"),
        // Ride
        FieldSpec("speed", "Speed", "km/h", "Ride", "34.2"),
        FieldSpec("avgSpeed", "Avg Speed", "km/h", "Ride", "31.8"),
        FieldSpec("distanceKm", "Distance", "km", "Ride", "42.65"),
        FieldSpec("cadence", "Cadence", "rpm", "Ride", "89"),
        FieldSpec("avgCadence", "Avg Cadence", "rpm", "Ride", "87"),
        FieldSpec("time", "Moving Time", "", "Ride", "1:14:22"),
        FieldSpec("elevation", "Elevation", "m", "Ride", "412"),
        FieldSpec("ascent", "Ascent", "m", "Ride", "680"),
        FieldSpec("grade", "Grade", "%", "Ride", "+4.2"),
        FieldSpec("vam", "Climb VAM", "m/h", "Ride", "1040"),
        FieldSpec("lap", "Lap", "", "Ride", "3"),
        FieldSpec("lapTime", "Lap Time", "", "Ride", "12:08"),
        FieldSpec("lapCadence", "Lap Cadence", "rpm", "Ride", "91"),
        FieldSpec("lapDistanceKm", "Lap Dist", "km", "Ride", "6.40"),
        FieldSpec("lastLapTime", "Last Lap Time", "", "Ride", "11:52"),
        FieldSpec("gear", "Gear", "", "Ride", "14", trainerOnly = true),
        // Graphs (60s rolling live telemetry + workout profile)
        FieldSpec("powerGraph", "Power Graph", "W", "Graphs", "60s", isGraph = true),
        FieldSpec("hrGraph", "Heart-Rate Graph", "bpm", "Graphs", "60s", isGraph = true),
        FieldSpec("elevationGraph", "Elevation Graph", "m", "Graphs", "60s", isGraph = true),
        FieldSpec("workoutGraph", "Workout Graph", "ERG", "Graphs", "Plan", isGraph = true, trainerOnly = true)
    )

    fun byId(id: String): FieldSpec =
        all.firstOrNull { it.id == id } ?: FieldSpec(id, id, "", "Ride", "—")

    fun isGraphField(id: String): Boolean =
        id == "powerGraph" || id == "hrGraph" || id == "elevationGraph" || id == "workoutGraph"

    fun defaultProfiles(): List<SyncedComputerProfile> = listOf(
        SyncedComputerProfile(
            id = "road",
            name = "Road",
            pages = listOf(
                ComputerPageSpec(
                    hero = "power3s",
                    showHero = true,
                    columns = 2,
                    rows = 3,
                    grid = listOf("speed", "distanceKm", "hr", "cadence", "time", "grade")
                ),
                ComputerPageSpec(
                    hero = "powerGraph",
                    showHero = true,
                    columns = 2,
                    rows = 3,
                    grid = listOf("np", "avgPower", "if", "tss", "wkg", "wbal")
                )
            )
        )
    )
}

/** Resolves any Form Endurance field ID to (UPPERCASE LABEL, formatted value) from LiveRideSnapshot. */
object FieldFormatter {
    fun format(fieldId: String, s: LiveRideSnapshot): Pair<String, String> = when (fieldId) {
        "power" -> "POWER W" to (s.powerWatts?.toString() ?: "—")
        "power3s" -> "3S POWER W" to ((s.power3sWatts ?: s.powerWatts)?.toString() ?: "—")
        "avgPower" -> "AVG POWER W" to (s.avgPowerWatts?.toString() ?: "—")
        "np" -> "NORM POWER W" to (s.normalizedPowerWatts?.toString() ?: "—")
        "maxPower" -> "MAX POWER W" to (s.maxPowerWatts?.toString() ?: "—")
        "if" -> "INTENSITY IF" to (s.intensityFactor?.let { String.format(Locale.US, "%.2f", it) } ?: "—")
        "tss" -> "LIVE TSS" to (s.tss?.toInt()?.toString() ?: "—")
        "wkg" -> "LIVE W/KG" to (s.wPerKg?.let { String.format(Locale.US, "%.2f", it) } ?: "—")
        "kj" -> "WORK KJ" to s.workKj.toString()
        "calories" -> "CALORIES" to s.workKj.toString()
        "ftp" -> "FTP W" to s.ftpWatts.toString()
        "lr" -> "L/R BALANCE" to (s.leftBalancePct?.let { "$it/${100 - it}" } ?: "—")
        "lapPower" -> "LAP POWER W" to (s.currentLap?.avgPower?.toString() ?: "—")
        "lastLapPower" -> "LAST LAP W" to (s.lastLap?.avgPower?.toString() ?: "—")
        "target" -> "TARGET W" to (s.workoutProgress?.current?.let { step ->
            val lo = step.targetMinWatts
            val hi = step.targetMaxWatts
            when {
                lo != null && hi != null && lo != hi -> "$lo–$hi"
                lo != null -> "$lo"
                hi != null -> "$hi"
                else -> "—"
            }
        } ?: "—")
        "remaining" -> "STEP LEFT" to (s.workoutProgress?.let { formatClock(it.stepRemainingSec) } ?: "—")
        "hr" -> "HEART RATE" to (s.heartRateBpm?.toString() ?: "—")
        "avgHr" -> "AVG HR BPM" to (s.avgHrBpm?.toString() ?: "—")
        "maxHr" -> "MAX HR BPM" to (s.maxHrBpm?.toString() ?: "—")
        "lapHr" -> "LAP HR BPM" to (s.currentLap?.avgHr?.toString() ?: "—")
        "cadence" -> "CADENCE RPM" to (s.cadenceRpm?.toString() ?: "—")
        "avgCadence" -> "AVG CADENCE" to (s.avgCadenceRpm?.toString() ?: "—")
        "speed" -> "SPEED KM/H" to String.format(Locale.US, "%.1f", s.speedKmh)
        "avgSpeed" -> "AVG SPEED" to String.format(Locale.US, "%.1f", s.avgSpeedKmh)
        "distanceKm" -> "DISTANCE KM" to String.format(Locale.US, "%.2f", s.distanceM / 1000.0)
        "ascent" -> "ASCENT M" to s.ascentM.toInt().toString()
        "elevation" -> "ELEVATION M" to (s.altitudeM?.toInt()?.toString() ?: "—")
        "grade" -> "GRADE %" to (s.gradePercent?.let { String.format(Locale.US, "%+.1f", it) } ?: "—")
        "time" -> "MOVING TIME" to formatClock(s.movingSec)
        "lap" -> "LAP" to s.lapCount.toString()
        "lapTime" -> "LAP TIME" to (s.currentLap?.let { formatClock(it.movingSec.toInt()) } ?: "—")
        "lapCadence" -> "LAP CADENCE" to (s.currentLap?.avgCadence?.toString() ?: "—")
        "lapDistanceKm" -> "LAP DIST KM" to
            (s.currentLap?.let { String.format(Locale.US, "%.2f", it.distanceM / 1000.0) } ?: "—")
        "lastLapTime" -> "LAST LAP" to (s.lastLap?.let { formatClock(it.movingSec.toInt()) } ?: "—")
        "gear" -> "GEAR" to "—"
        "wbal" -> "W'BAL TANK" to "${s.wBalPercent}%"
        "vam" -> "CLIMB VAM" to (if (s.liveVamMph > 0) s.liveVamMph.toString() else "—")
        "powerGraph" -> "POWER 60S" to ((s.power3sWatts ?: s.powerWatts)?.let { "$it W" } ?: "—")
        "hrGraph" -> "HEART RATE 60S" to (s.heartRateBpm?.let { "$it bpm" } ?: "—")
        "elevationGraph" -> "ELEVATION 60S" to (s.altitudeM?.let { "${it.toInt()} m" } ?: "—")
        "workoutGraph" -> "WORKOUT" to (s.workoutProgress?.current?.label ?: "FREE RIDE")
        else -> FieldCatalog.byId(fieldId).label.uppercase(Locale.US) to "—"
    }

    private fun formatClock(sec: Int): String {
        val h = sec / 3600; val m = (sec % 3600) / 60; val r = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, r)
        else String.format(Locale.US, "%02d:%02d", m, r)
    }
}
