package com.formendurance.headunit.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Exact Kotlin match for Form Endurance's ComputerProfile & ComputerLayout
 * (form-mobile/src/ride/profiles.ts & computerFields.ts).
 * Synced over BLE so your exact custom profiles (Road, Gravel, Trainer, Race)
 * and custom data pages appear automatically on the Pixel 3 head unit.
 */
data class ComputerPageSpec(
    val hero: String = "power3s",
    val showHero: Boolean = true,
    val grid: List<String> = listOf("speed", "hr", "cadence", "grade", "distanceKm", "time")
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("hero", hero)
        put("showHero", showHero)
        put("grid", JSONArray().apply { grid.forEach { put(it) } })
    }

    companion object {
        fun fromJson(o: JSONObject): ComputerPageSpec {
            val gArr = o.optJSONArray("grid") ?: JSONArray()
            val list = (0 until gArr.length()).mapNotNull { gArr.optString(it).takeIf { s -> s.isNotBlank() } }
            return ComputerPageSpec(
                hero = o.optString("hero", "power3s"),
                showHero = o.optBoolean("showHero", true),
                grid = if (list.isNotEmpty()) list else listOf("speed", "hr", "cadence", "grade", "distanceKm", "time")
            )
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
                id = o.optString("id", "default"),
                name = o.optString("name", "Road"),
                pages = if (pages.isNotEmpty()) pages else listOf(ComputerPageSpec())
            )
        }
    }
}

/** Resolves any Form Endurance field ID to (UPPERCASE LABEL, formatted value) from LiveRideSnapshot. */
object FieldFormatter {
    fun format(fieldId: String, s: LiveRideSnapshot): Pair<String, String> = when (fieldId) {
        "power" -> "POWER W" to (s.powerWatts?.toString() ?: "--")
        "power3s" -> "3S POWER W" to ((s.power3sWatts ?: s.powerWatts)?.toString() ?: "--")
        "avgPower" -> "AVG POWER W" to (s.avgPowerWatts?.toString() ?: "--")
        "np" -> "NORM POWER W" to (s.normalizedPowerWatts?.toString() ?: "--")
        "if" -> "INTENSITY IF" to (s.intensityFactor?.let { String.format(Locale.US, "%.2f", it) } ?: "--")
        "tss" -> "LIVE TSS" to (s.tss?.toInt()?.toString() ?: "--")
        "wkg" -> "LIVE W/KG" to (s.wPerKg?.let { String.format(Locale.US, "%.2f", it) } ?: "--")
        "kj", "calories" -> "WORK KJ" to s.workKj.toString()
        "hr" -> "HEART RATE" to (s.heartRateBpm?.toString() ?: "--")
        "cadence" -> "CADENCE RPM" to (s.cadenceRpm?.toString() ?: "--")
        "speed" -> "SPEED KM/H" to String.format(Locale.US, "%.1f", s.speedKmh)
        "distanceKm" -> "DISTANCE KM" to String.format(Locale.US, "%.2f", s.distanceM / 1000.0)
        "ascent" -> "ASCENT M" to s.ascentM.toInt().toString()
        "elevation" -> "ELEVATION M" to (s.altitudeM?.toInt()?.toString() ?: "--")
        "grade" -> "GRADE %" to (s.gradePercent?.let { String.format(Locale.US, "%+.1f", it) } ?: "--")
        "time" -> "MOVING TIME" to formatClock(s.movingSec)
        "lap" -> "LAP" to s.lapCount.toString()
        "wbal" -> "W'BAL TANK" to "${s.wBalPercent}%"
        "vam" -> "CLIMB VAM" to (if (s.liveVamMph > 0) s.liveVamMph.toString() else "--")
        else -> fieldId.uppercase(Locale.US) to "--"
    }

    private fun formatClock(sec: Int): String {
        val h = sec / 3600; val m = (sec % 3600) / 60; val r = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, r)
        else String.format(Locale.US, "%02d:%02d", m, r)
    }
}
