package com.formendurance.headunit.sync

import android.content.Context
import com.formendurance.headunit.model.FinishedRide
import com.formendurance.headunit.model.RideLap
import com.formendurance.headunit.model.RidePause
import com.formendurance.headunit.model.RideRecord
import com.formendurance.headunit.model.RideTotals
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.os.SystemClock
import kotlin.math.pow

/**
 * Crash-proof mid-ride append-only journal.
 * Persists every ~30 s on a dedicated single-thread writer so a crash, reboot, or flat battery
 * never destroys an in-progress ride (at most the last ~30 s of samples can be lost);
 * auto-recovers into a valid .fit file on next boot.
 *
 * Flash writes are the cost here, so the two files are treated differently. Samples are appended
 * and synced on every batch. meta.json (laps, pauses, workout name) is rewritten and synced only
 * when laps or pauses change, or when the caller forces it. In between, the running totals
 * (distance, moving time, ascent, descent) go to meta.live.json about once a minute with no sync:
 * if that file is torn by a power cut it is ignored, and the synced meta.json is never put at risk.
 */
class RideJournal(context: Context) {
    private val dir = File(context.filesDir, "active_ride_journal").apply { mkdirs() }
    private val metaFile = File(dir, "meta.json")
    private val metaTmpFile = File(dir, "meta.json.tmp")
    private val liveFile = File(dir, "meta.live.json")
    private val recordsFile = File(dir, "records.jsonl")
    private val executor = Executors.newSingleThreadExecutor()

    /** What the last synced meta.json held, to tell when laps or pauses have changed since. */
    private data class MetaShape(val lapCount: Int, val pauseCount: Int, val lastPauseEndMs: Long)
    // Only touched on the executor thread.
    private var syncedShape: MetaShape? = null
    private var lastMetaWriteMs = 0L

    fun begin(startedAtMs: Long, workoutName: String?, ftpWatts: Int) {
        executor.execute {
            runCatching {
                dir.mkdirs()
                recordsFile.writeText("")
                liveFile.delete() // a leftover from an earlier ride must not be read as this one's
                syncedShape = MetaShape(0, 0, 0L)
                lastMetaWriteMs = SystemClock.elapsedRealtime()
                writeMetaAtomic(
                    startedAtMs = startedAtMs,
                    workoutName = workoutName,
                    ftpWatts = ftpWatts,
                    distanceM = 0.0,
                    movingSec = 0,
                    ascentM = 0.0,
                    descentM = 0.0,
                    pauses = emptyList(),
                    laps = emptyList()
                )
            }
        }
    }

    fun appendBatch(
        startedAtMs: Long,
        workoutName: String?,
        ftpWatts: Int,
        newRecords: List<RideRecord>,
        distanceM: Double,
        movingSec: Int,
        ascentM: Double,
        descentM: Double,
        pauses: List<RidePause>,
        laps: List<RideLap>,
        force: Boolean = false
    ) {
        val recordsCopy = newRecords.toList()
        val pausesCopy = pauses.toList()
        val lapsCopy = laps.toList()
        executor.execute {
            runCatching {
                dir.mkdirs()
                if (recordsCopy.isNotEmpty()) {
                    val sb = StringBuilder(recordsCopy.size * 120)
                    for (r in recordsCopy) {
                        sb.append(recordToJson(r).toString()).append('\n')
                    }
                    appendDurably(recordsFile, sb.toString())
                }
                val shape = MetaShape(lapsCopy.size, pausesCopy.size, pausesCopy.lastOrNull()?.endMs ?: 0L)
                val now = SystemClock.elapsedRealtime()
                if (force || shape != syncedShape) {
                    writeMetaAtomic(
                        startedAtMs = startedAtMs,
                        workoutName = workoutName,
                        ftpWatts = ftpWatts,
                        distanceM = distanceM,
                        movingSec = movingSec,
                        ascentM = ascentM,
                        descentM = descentM,
                        pauses = pausesCopy,
                        laps = lapsCopy
                    )
                    syncedShape = shape
                    lastMetaWriteMs = now
                } else if (now - lastMetaWriteMs >= LIVE_META_EVERY_MS) {
                    writeLiveTotals(startedAtMs, distanceM, movingSec, ascentM, descentM)
                    lastMetaWriteMs = now
                }
            }
        }
    }

    fun flushSync() {
        runCatching {
            executor.submit { }.get(1_500L, TimeUnit.MILLISECONDS)
        }
    }

    fun hasRecoverableRide(): Boolean {
        // The samples are the ride. meta.json only adds totals, laps and the workout name, so a
        // missing or unreadable meta must never be a reason to throw the samples away.
        if (!recordsFile.exists()) return false
        return runCatching {
            var lines = 0
            recordsFile.forEachLine { line ->
                if (line.isNotBlank()) lines++
            }
            lines >= 5
        }.getOrDefault(false)
    }

    fun loadRecoveredRide(): Pair<String?, FinishedRide>? {
        if (!recordsFile.exists()) return null
        return runCatching {
            val records = mutableListOf<RideRecord>()
            recordsFile.forEachLine { raw ->
                val line = raw.trim()
                if (line.isNotEmpty()) {
                    runCatching { jsonToRecord(JSONObject(line)) }.getOrNull()?.let { records += it }
                }
            }
            if (records.size < 5) return null

            // Fall back to an empty meta (and the first sample's time) if meta.json did not survive.
            val meta = runCatching { JSONObject(metaFile.readText()) }.getOrNull() ?: JSONObject()
            val startedAtMs = meta.optLong("startedAtMs", 0L).takeIf { it > 0L } ?: (records.first().tMs - 1_000L)
            val workoutName = if (meta.isNull("workoutName")) null else meta.optString("workoutName").takeIf { it.isNotBlank() }
            val ftpWatts = meta.optInt("ftpWatts", 250).coerceIn(80, 600)

            val lastRec = records.last()
            val endedAtMs = lastRec.tMs.coerceAtLeast(startedAtMs + records.size * 1000L)
            val pauses = mutableListOf<RidePause>()
            meta.optJSONArray("pauses")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { o ->
                        val s = o.optLong("startMs", 0L)
                        val e = o.optLong("endMs", 0L)
                        if (s > 0L && e >= s) pauses += RidePause(s, e)
                    }
                }
            }

            val laps = mutableListOf<RideLap>()
            meta.optJSONArray("laps")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { o -> laps += jsonToLap(o) }
                }
            }

            // The synced meta can be a minute behind the samples; the live totals (if they belong to
            // this ride and survived intact) are newer. Totals only ever grow, so take the larger.
            val live = runCatching { JSONObject(liveFile.readText()) }.getOrNull()
                ?.takeIf { meta.optLong("startedAtMs", 0L) > 0L && it.optLong("startedAtMs", -1L) == meta.optLong("startedAtMs", 0L) }
            val distanceM = maxOf(meta.optDouble("distanceM", 0.0), live?.optDouble("distanceM", 0.0) ?: 0.0, lastRec.distanceM)
            val movingSec = maxOf(meta.optInt("movingSec", records.size), live?.optInt("movingSec", 0) ?: 0)
                .coerceAtLeast(records.size).toDouble()
            val elapsedSec = ((endedAtMs - startedAtMs) / 1000.0).coerceAtLeast(movingSec)
            val ascentM = maxOf(meta.optDouble("ascentM", 0.0), live?.optDouble("ascentM", 0.0) ?: 0.0).coerceAtLeast(0.0)
            val descentM = maxOf(meta.optDouble("descentM", 0.0), live?.optDouble("descentM", 0.0) ?: 0.0).coerceAtLeast(0.0)

            val pwrs = records.mapNotNull { it.powerWatts }
            val hrs = records.mapNotNull { it.heartRateBpm }
            val cads = records.mapNotNull { it.cadenceRpm }
            val spds = records.mapNotNull { it.speedMps }

            val avgPower = if (pwrs.isNotEmpty()) pwrs.average().toInt() else null
            val maxPower = pwrs.maxOrNull()
            val workJoules = if (pwrs.isNotEmpty()) pwrs.sumOf { it.toLong() } else null
            val np = computeNormalizedPower(records)
            val ifVal = if (np != null && ftpWatts > 0) np.toDouble() / ftpWatts else null
            val tssVal = if (np != null && ifVal != null && ftpWatts > 0) {
                (movingSec * np * ifVal) / (ftpWatts * 36.0)
            } else null

            val lastLapEndMs = laps.lastOrNull()?.endMs ?: startedAtMs
            val tailRecords = records.filter { it.tMs >= lastLapEndMs }
            if (laps.isEmpty() || tailRecords.size >= 2) {
                val tailPwrs = tailRecords.mapNotNull { it.powerWatts }
                val tailHrs = tailRecords.mapNotNull { it.heartRateBpm }
                val tailCads = tailRecords.mapNotNull { it.cadenceRpm }
                val tailSpds = tailRecords.mapNotNull { it.speedMps }
                val lapStartDist = laps.sumOf { it.distanceM }
                val lapDist = (distanceM - lapStartDist).coerceAtLeast(0.0)
                val lapMov = tailRecords.size.toDouble().coerceAtLeast(1.0)
                val lapAscCovered = laps.sumOf { it.ascentM }
                val lapDescCovered = laps.sumOf { it.descentM }
                laps += RideLap(
                    startMs = lastLapEndMs,
                    endMs = endedAtMs,
                    startLat = tailRecords.firstOrNull { it.lat != null }?.lat,
                    startLon = tailRecords.firstOrNull { it.lon != null }?.lon,
                    endLat = tailRecords.lastOrNull { it.lat != null }?.lat,
                    endLon = tailRecords.lastOrNull { it.lon != null }?.lon,
                    elapsedSec = ((endedAtMs - lastLapEndMs) / 1000.0).coerceAtLeast(1.0),
                    movingSec = lapMov,
                    distanceM = lapDist,
                    avgSpeedMps = lapDist / lapMov,
                    maxSpeedMps = tailSpds.maxOrNull(),
                    avgHr = if (tailHrs.isNotEmpty()) tailHrs.average().toInt() else null,
                    maxHr = tailHrs.maxOrNull(),
                    avgCadence = if (tailCads.isNotEmpty()) tailCads.average().toInt() else null,
                    maxCadence = tailCads.maxOrNull(),
                    ascentM = (ascentM - lapAscCovered).coerceAtLeast(0.0),
                    descentM = (descentM - lapDescCovered).coerceAtLeast(0.0),
                    avgPower = if (tailPwrs.isNotEmpty()) tailPwrs.average().toInt() else null,
                    maxPower = tailPwrs.maxOrNull(),
                    normalizedPower = if (tailPwrs.isNotEmpty()) tailPwrs.average().toInt() else null,
                    workJoules = if (tailPwrs.isNotEmpty()) tailPwrs.sumOf { it.toLong() } else null,
                    trigger = 7
                )
            }

            val totals = RideTotals(
                elapsedSec = elapsedSec,
                movingSec = movingSec,
                distanceM = distanceM,
                avgSpeedMps = distanceM / movingSec.coerceAtLeast(1.0),
                maxSpeedMps = spds.maxOrNull(),
                avgHr = if (hrs.isNotEmpty()) hrs.average().toInt() else null,
                maxHr = hrs.maxOrNull(),
                avgCadence = if (cads.isNotEmpty()) cads.average().toInt() else null,
                maxCadence = cads.maxOrNull(),
                ascentM = ascentM,
                descentM = descentM,
                avgPower = avgPower,
                maxPower = maxPower,
                normalizedPower = np,
                intensityFactor = ifVal,
                trainingStress = tssVal,
                workJoules = workJoules
            )

            Pair(
                workoutName,
                FinishedRide(
                    startedAtMs = startedAtMs,
                    endedAtMs = endedAtMs,
                    ftpWatts = ftpWatts,
                    records = records,
                    pauses = pauses,
                    laps = laps,
                    totals = totals
                )
            )
        }.getOrNull()
    }

    fun clear() {
        executor.execute {
            runCatching {
                metaFile.delete()
                metaTmpFile.delete()
                liveFile.delete()
                recordsFile.delete()
            }
        }
    }

    /** Totals-only update between synced meta writes. Plain overwrite, no sync: see the class note. */
    private fun writeLiveTotals(startedAtMs: Long, distanceM: Double, movingSec: Int, ascentM: Double, descentM: Double) {
        val root = JSONObject().apply {
            put("startedAtMs", startedAtMs)
            put("distanceM", distanceM)
            put("movingSec", movingSec)
            put("ascentM", ascentM)
            put("descentM", descentM)
        }
        liveFile.writeText(root.toString())
    }

    private fun writeMetaAtomic(
        startedAtMs: Long,
        workoutName: String?,
        ftpWatts: Int,
        distanceM: Double,
        movingSec: Int,
        ascentM: Double,
        descentM: Double,
        pauses: List<RidePause>,
        laps: List<RideLap>
    ) {
        val root = JSONObject().apply {
            put("startedAtMs", startedAtMs)
            put("workoutName", workoutName ?: JSONObject.NULL)
            put("ftpWatts", ftpWatts)
            put("distanceM", distanceM)
            put("movingSec", movingSec)
            put("ascentM", ascentM)
            put("descentM", descentM)
            put("pauses", JSONArray().apply {
                pauses.forEach { p ->
                    put(JSONObject().put("startMs", p.startMs).put("endMs", p.endMs))
                }
            })
            put("laps", JSONArray().apply {
                laps.forEach { l -> put(lapToJson(l)) }
            })
        }
        // Force the bytes to flash before the rename. Without it a battery that dies right after
        // the rename can leave meta.json present but empty, which is exactly the crash this
        // journal exists to survive.
        FileOutputStream(metaTmpFile).use { out ->
            out.write(root.toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!metaTmpFile.renameTo(metaFile)) {
            FileOutputStream(metaFile).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            metaTmpFile.delete()
        }
    }

    private fun appendDurably(file: File, text: String) {
        FileOutputStream(file, true).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    private companion object {
        /** Gap between unsynced totals updates. Batches come every ~30 s, so this lands on every second one. */
        const val LIVE_META_EVERY_MS = 50_000L
    }

    private fun recordToJson(r: RideRecord): JSONObject = JSONObject().apply {
        put("t", r.tMs)
        if (r.lat != null) put("la", r.lat)
        if (r.lon != null) put("lo", r.lon)
        put("d", r.distanceM)
        if (r.speedMps != null) put("sp", r.speedMps)
        if (r.altitudeM != null) put("al", r.altitudeM)
        if (r.gradePercent != null) put("gr", r.gradePercent)
        if (r.heartRateBpm != null) put("hr", r.heartRateBpm)
        if (r.cadenceRpm != null) put("cd", r.cadenceRpm)
        if (r.powerWatts != null) put("pw", r.powerWatts)
        if (r.leftPercent != null) put("lp", r.leftPercent)
    }

    private fun jsonToRecord(o: JSONObject): RideRecord = RideRecord(
        tMs = o.getLong("t"),
        lat = if (o.has("la") && !o.isNull("la")) o.getDouble("la") else null,
        lon = if (o.has("lo") && !o.isNull("lo")) o.getDouble("lo") else null,
        distanceM = o.optDouble("d", 0.0),
        speedMps = if (o.has("sp") && !o.isNull("sp")) o.getDouble("sp") else null,
        altitudeM = if (o.has("al") && !o.isNull("al")) o.getDouble("al") else null,
        gradePercent = if (o.has("gr") && !o.isNull("gr")) o.getDouble("gr") else null,
        heartRateBpm = if (o.has("hr") && !o.isNull("hr")) o.getInt("hr") else null,
        cadenceRpm = if (o.has("cd") && !o.isNull("cd")) o.getInt("cd") else null,
        powerWatts = if (o.has("pw") && !o.isNull("pw")) o.getInt("pw") else null,
        leftPercent = if (o.has("lp") && !o.isNull("lp")) o.getInt("lp") else null
    )

    private fun lapToJson(l: RideLap): JSONObject = JSONObject().apply {
        put("startMs", l.startMs)
        put("endMs", l.endMs)
        if (l.startLat != null) put("startLat", l.startLat)
        if (l.startLon != null) put("startLon", l.startLon)
        if (l.endLat != null) put("endLat", l.endLat)
        if (l.endLon != null) put("endLon", l.endLon)
        put("elapsedSec", l.elapsedSec)
        put("movingSec", l.movingSec)
        put("distanceM", l.distanceM)
        if (l.avgSpeedMps != null) put("avgSpeedMps", l.avgSpeedMps)
        if (l.maxSpeedMps != null) put("maxSpeedMps", l.maxSpeedMps)
        if (l.avgHr != null) put("avgHr", l.avgHr)
        if (l.maxHr != null) put("maxHr", l.maxHr)
        if (l.avgCadence != null) put("avgCadence", l.avgCadence)
        if (l.maxCadence != null) put("maxCadence", l.maxCadence)
        put("ascentM", l.ascentM)
        put("descentM", l.descentM)
        if (l.avgPower != null) put("avgPower", l.avgPower)
        if (l.maxPower != null) put("maxPower", l.maxPower)
        if (l.normalizedPower != null) put("normalizedPower", l.normalizedPower)
        if (l.workJoules != null) put("workJoules", l.workJoules)
        put("trigger", l.trigger)
    }

    private fun jsonToLap(o: JSONObject): RideLap = RideLap(
        startMs = o.getLong("startMs"),
        endMs = o.getLong("endMs"),
        startLat = if (o.has("startLat") && !o.isNull("startLat")) o.getDouble("startLat") else null,
        startLon = if (o.has("startLon") && !o.isNull("startLon")) o.getDouble("startLon") else null,
        endLat = if (o.has("endLat") && !o.isNull("endLat")) o.getDouble("endLat") else null,
        endLon = if (o.has("endLon") && !o.isNull("endLon")) o.getDouble("endLon") else null,
        elapsedSec = o.optDouble("elapsedSec", 1.0),
        movingSec = o.optDouble("movingSec", 1.0),
        distanceM = o.optDouble("distanceM", 0.0),
        avgSpeedMps = if (o.has("avgSpeedMps") && !o.isNull("avgSpeedMps")) o.getDouble("avgSpeedMps") else null,
        maxSpeedMps = if (o.has("maxSpeedMps") && !o.isNull("maxSpeedMps")) o.getDouble("maxSpeedMps") else null,
        avgHr = if (o.has("avgHr") && !o.isNull("avgHr")) o.getInt("avgHr") else null,
        maxHr = if (o.has("maxHr") && !o.isNull("maxHr")) o.getInt("maxHr") else null,
        avgCadence = if (o.has("avgCadence") && !o.isNull("avgCadence")) o.getInt("avgCadence") else null,
        maxCadence = if (o.has("maxCadence") && !o.isNull("maxCadence")) o.getInt("maxCadence") else null,
        ascentM = o.optDouble("ascentM", 0.0),
        descentM = o.optDouble("descentM", 0.0),
        avgPower = if (o.has("avgPower") && !o.isNull("avgPower")) o.getInt("avgPower") else null,
        maxPower = if (o.has("maxPower") && !o.isNull("maxPower")) o.getInt("maxPower") else null,
        normalizedPower = if (o.has("normalizedPower") && !o.isNull("normalizedPower")) o.getInt("normalizedPower") else null,
        workJoules = if (o.has("workJoules") && !o.isNull("workJoules")) o.getLong("workJoules") else null,
        trigger = o.optInt("trigger", 0)
    )

    private fun computeNormalizedPower(records: List<RideRecord>): Int? {
        val window = ArrayDeque<Int>()
        var fourthSum = 0.0
        var count = 0
        for (rec in records) {
            val p = rec.powerWatts ?: continue
            window.addLast(p)
            if (window.size > 30) window.removeFirst()
            if (window.size == 30) {
                fourthSum += window.average().pow(4.0)
                count++
            }
        }
        return if (count == 0) null else (fourthSum / count).pow(0.25).toInt()
    }
}
