package com.formendurance.headunit.fit

import com.formendurance.headunit.model.FinishedRide
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Exact Kotlin port of form-mobile/src/record/fitWriter.ts & form-mobile/src/ride/fit.ts.
 * Produces standard FIT 2.0 cycling activity files compatible with Form Endurance's
 * POST /api/v1/activities/upload endpoint and Garmin/Strava decoders.
 */
object FitWriter {
    private const val FIT_EPOCH_OFFSET_S = 631065600L
    private const val MANUFACTURER_DEVELOPMENT = 255
    private const val FILE_ACTIVITY = 4
    private const val SPORT_CYCLING = 2
    private const val SUB_SPORT_GENERIC = 0

    private const val EVENT_TIMER = 0
    private const val EVENT_SESSION = 8
    private const val EVENT_LAP = 9
    private const val EVENT_ACTIVITY = 26
    private const val EVENT_TYPE_START = 0
    private const val EVENT_TYPE_STOP = 1
    private const val EVENT_TYPE_STOP_ALL = 4
    private const val SESSION_TRIGGER_ACTIVITY_END = 0
    private const val ACTIVITY_MANUAL = 0

    private enum class BaseType(val code: Int, val size: Int, val invalid: Long, val signed: Boolean = false) {
        ENUM(0x00, 1, 0xFF),
        UINT8(0x02, 1, 0xFF),
        SINT16(0x83, 2, 0x7FFF, true),
        UINT16(0x84, 2, 0xFFFF),
        SINT32(0x85, 4, 0x7FFFFFFF, true),
        UINT32(0x86, 4, 0xFFFFFFFFL),
        UINT32Z(0x8C, 4, 0L),
        STRING16(0x07, 16, 0L)
    }

    private data class Field(val num: Int, val type: BaseType)
    private data class Definition(val global: Int, val local: Int, val fields: List<Field>)

    private val FILE_ID = Definition(0, 0, listOf(
        Field(0, BaseType.ENUM),
        Field(1, BaseType.UINT16),
        Field(2, BaseType.UINT16),
        Field(3, BaseType.UINT32Z),
        Field(4, BaseType.UINT32),
        Field(8, BaseType.STRING16)
    ))

    private val EVENT = Definition(21, 1, listOf(
        Field(253, BaseType.UINT32),
        Field(0, BaseType.ENUM),
        Field(1, BaseType.ENUM)
    ))

    private val RECORD = Definition(20, 2, listOf(
        Field(253, BaseType.UINT32), // timestamp
        Field(0, BaseType.SINT32),   // position_lat
        Field(1, BaseType.SINT32),   // position_long
        Field(5, BaseType.UINT32),   // distance m*100
        Field(73, BaseType.UINT32),  // enhanced_speed m/s*1000
        Field(78, BaseType.UINT32),  // enhanced_altitude (m+500)*5
        Field(9, BaseType.SINT16),   // grade %*100
        Field(3, BaseType.UINT8),    // heart_rate
        Field(4, BaseType.UINT8),    // cadence
        Field(7, BaseType.UINT16),   // power
        Field(30, BaseType.UINT8)    // left_right_balance
    ))

    private val LAP = Definition(19, 3, listOf(
        Field(254, BaseType.UINT16),
        Field(253, BaseType.UINT32),
        Field(0, BaseType.ENUM),
        Field(1, BaseType.ENUM),
        Field(2, BaseType.UINT32),
        Field(3, BaseType.SINT32),
        Field(4, BaseType.SINT32),
        Field(5, BaseType.SINT32),
        Field(6, BaseType.SINT32),
        Field(7, BaseType.UINT32),
        Field(8, BaseType.UINT32),
        Field(9, BaseType.UINT32),
        Field(110, BaseType.UINT32),
        Field(111, BaseType.UINT32),
        Field(15, BaseType.UINT8),
        Field(16, BaseType.UINT8),
        Field(17, BaseType.UINT8),
        Field(18, BaseType.UINT8),
        Field(21, BaseType.UINT16),
        Field(22, BaseType.UINT16),
        Field(24, BaseType.ENUM),
        Field(25, BaseType.ENUM),
        Field(19, BaseType.UINT16),
        Field(20, BaseType.UINT16),
        Field(33, BaseType.UINT16),
        Field(41, BaseType.UINT32)
    ))

    private val SESSION = Definition(18, 4, listOf(
        Field(254, BaseType.UINT16),
        Field(253, BaseType.UINT32),
        Field(0, BaseType.ENUM),
        Field(1, BaseType.ENUM),
        Field(2, BaseType.UINT32),
        Field(3, BaseType.SINT32),
        Field(4, BaseType.SINT32),
        Field(5, BaseType.ENUM),
        Field(6, BaseType.ENUM),
        Field(7, BaseType.UINT32),
        Field(8, BaseType.UINT32),
        Field(9, BaseType.UINT32),
        Field(124, BaseType.UINT32),
        Field(125, BaseType.UINT32),
        Field(16, BaseType.UINT8),
        Field(17, BaseType.UINT8),
        Field(18, BaseType.UINT8),
        Field(19, BaseType.UINT8),
        Field(22, BaseType.UINT16),
        Field(23, BaseType.UINT16),
        Field(25, BaseType.UINT16),
        Field(26, BaseType.UINT16),
        Field(28, BaseType.ENUM),
        Field(20, BaseType.UINT16),
        Field(21, BaseType.UINT16),
        Field(34, BaseType.UINT16),
        Field(35, BaseType.UINT16),
        Field(36, BaseType.UINT16),
        Field(45, BaseType.UINT16),
        Field(48, BaseType.UINT32)
    ))

    private val ACTIVITY = Definition(34, 5, listOf(
        Field(253, BaseType.UINT32),
        Field(0, BaseType.UINT32),
        Field(1, BaseType.UINT16),
        Field(2, BaseType.ENUM),
        Field(3, BaseType.ENUM),
        Field(4, BaseType.ENUM),
        Field(5, BaseType.UINT32)
    ))

    private val CRC_TABLE = intArrayOf(
        0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
        0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400
    )

    private fun crc16(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): Int {
        var crc = 0
        for (i in start until end) {
            val b = bytes[i].toInt() and 0xFF
            var tmp = CRC_TABLE[crc and 0xF]
            crc = (crc shr 4) and 0x0FFF
            crc = crc xor tmp xor CRC_TABLE[b and 0xF]
            tmp = CRC_TABLE[crc and 0xF]
            crc = (crc shr 4) and 0x0FFF
            crc = crc xor tmp xor CRC_TABLE[(b shr 4) and 0xF]
        }
        return crc and 0xFFFF
    }

    private fun fitTime(ms: Long): Long = (ms / 1000L) - FIT_EPOCH_OFFSET_S
    private fun semicircles(deg: Double?): Long? = deg?.let { (it * 2147483648.0 / 180.0).roundToLong() }
    private fun scaled(v: Double?, scale: Double, offset: Double = 0.0): Long? = v?.let { ((it + offset) * scale).roundToLong() }

    private fun balanceByte(leftPct: Int?): Long? {
        if (leftPct == null || leftPct !in 0..100) return null
        return (0x80 or (100 - leftPct)).toLong()
    }

    fun encode(ride: FinishedRide, utcOffsetMinutes: Int, productName: String = "FormHeadUnit"): ByteArray {
        val dataOut = ByteArrayOutputStream(64 * 1024)
        val start = fitTime(ride.startedAtMs)
        val end = fitTime(ride.endedAtMs)
        val firstPos = ride.records.firstOrNull { it.lat != null && it.lon != null }

        writeDefinition(dataOut, FILE_ID)
        writeData(dataOut, FILE_ID, listOf(FILE_ACTIVITY, MANUFACTURER_DEVELOPMENT, 1, 1, start, productName))

        writeDefinition(dataOut, EVENT)
        writeDefinition(dataOut, RECORD)
        writeData(dataOut, EVENT, listOf(start, EVENT_TIMER, EVENT_TYPE_START))

        val pauses = ride.pauses.sortedBy { it.startMs }
        // A pause that is still open when the ride is saved runs to the end of the ride: it gets
        // its stop but no resume, and the closing stop below is then already written.
        var endsStopped = false
        fun writePause(p: com.formendurance.headunit.model.RidePause) {
            writeData(dataOut, EVENT, listOf(fitTime(p.startMs), EVENT_TIMER, EVENT_TYPE_STOP_ALL))
            if (p.endMs < ride.endedAtMs) {
                writeData(dataOut, EVENT, listOf(fitTime(p.endMs), EVENT_TIMER, EVENT_TYPE_START))
            } else {
                endsStopped = true
            }
        }
        var pIdx = 0
        for (rec in ride.records) {
            while (pIdx < pauses.size && pauses[pIdx].startMs < rec.tMs) {
                writePause(pauses[pIdx])
                pIdx++
            }
            writeData(dataOut, RECORD, listOf(
                fitTime(rec.tMs),
                semicircles(rec.lat),
                semicircles(rec.lon),
                scaled(rec.distanceM, 100.0),
                scaled(rec.speedMps, 1000.0),
                scaled(rec.altitudeM, 5.0, 500.0),
                scaled(rec.gradePercent, 100.0),
                rec.heartRateBpm,
                rec.cadenceRpm,
                rec.powerWatts,
                balanceByte(rec.leftPercent)
            ))
        }
        while (pIdx < pauses.size) {
            writePause(pauses[pIdx])
            pIdx++
        }
        if (!endsStopped) writeData(dataOut, EVENT, listOf(end, EVENT_TIMER, EVENT_TYPE_STOP_ALL))

        writeDefinition(dataOut, LAP)
        ride.laps.forEachIndexed { idx, lap ->
            writeData(dataOut, LAP, listOf(
                idx,
                fitTime(lap.endMs),
                EVENT_LAP,
                EVENT_TYPE_STOP,
                fitTime(lap.startMs),
                semicircles(lap.startLat),
                semicircles(lap.startLon),
                semicircles(lap.endLat),
                semicircles(lap.endLon),
                scaled(lap.elapsedSec, 1000.0),
                scaled(lap.movingSec, 1000.0),
                scaled(lap.distanceM, 100.0),
                scaled(lap.avgSpeedMps, 1000.0),
                scaled(lap.maxSpeedMps, 1000.0),
                lap.avgHr,
                lap.maxHr,
                lap.avgCadence,
                lap.maxCadence,
                lap.ascentM.roundToInt(),
                lap.descentM.roundToInt(),
                lap.trigger,
                SPORT_CYCLING,
                lap.avgPower,
                lap.maxPower,
                lap.normalizedPower,
                lap.workJoules
            ))
        }

        val t = ride.totals
        writeDefinition(dataOut, SESSION)
        writeData(dataOut, SESSION, listOf(
            0,
            end,
            EVENT_SESSION,
            EVENT_TYPE_STOP,
            start,
            semicircles(firstPos?.lat),
            semicircles(firstPos?.lon),
            SPORT_CYCLING,
            com.formendurance.headunit.model.RideSubtype.fromKey(ride.subtype).fitSubSport,
            scaled(t.elapsedSec, 1000.0),
            scaled(t.movingSec, 1000.0),
            scaled(t.distanceM, 100.0),
            scaled(t.avgSpeedMps, 1000.0),
            scaled(t.maxSpeedMps, 1000.0),
            t.avgHr,
            t.maxHr,
            t.avgCadence,
            t.maxCadence,
            t.ascentM.roundToInt(),
            t.descentM.roundToInt(),
            0,
            ride.laps.size,
            SESSION_TRIGGER_ACTIVITY_END,
            t.avgPower,
            t.maxPower,
            t.normalizedPower,
            scaled(t.trainingStress, 10.0),
            scaled(t.intensityFactor, 1000.0),
            if (t.intensityFactor != null) ride.ftpWatts else null,
            t.workJoules
        ))

        writeDefinition(dataOut, ACTIVITY)
        writeData(dataOut, ACTIVITY, listOf(
            end,
            scaled(t.movingSec, 1000.0),
            1,
            ACTIVITY_MANUAL,
            EVENT_ACTIVITY,
            EVENT_TYPE_STOP,
            end + utcOffsetMinutes * 60L
        ))

        val dataBytes = dataOut.toByteArray()
        val header = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(14.toByte())
            put(0x20.toByte())
            putShort(2132.toShort())
            putInt(dataBytes.size)
            put('.'.code.toByte())
            put('F'.code.toByte())
            put('I'.code.toByte())
            put('T'.code.toByte())
        }.array()
        val headerCrc = crc16(header, 0, 12)
        header[12] = (headerCrc and 0xFF).toByte()
        header[13] = ((headerCrc shr 8) and 0xFF).toByte()

        val full = ByteArray(14 + dataBytes.size + 2)
        System.arraycopy(header, 0, full, 0, 14)
        System.arraycopy(dataBytes, 0, full, 14, dataBytes.size)
        val fileCrc = crc16(full, 0, 14 + dataBytes.size)
        full[full.size - 2] = (fileCrc and 0xFF).toByte()
        full[full.size - 1] = ((fileCrc shr 8) and 0xFF).toByte()
        return full
    }

    private fun writeDefinition(out: ByteArrayOutputStream, def: Definition) {
        out.write(0x40 or def.local)
        out.write(0) // reserved
        out.write(0) // little-endian
        out.write(def.global and 0xFF)
        out.write((def.global shr 8) and 0xFF)
        out.write(def.fields.size)
        for (f in def.fields) {
            out.write(f.num)
            out.write(f.type.size)
            out.write(f.type.code)
        }
    }

    private fun writeData(out: ByteArrayOutputStream, def: Definition, values: List<Any?>) {
        out.write(def.local)
        def.fields.forEachIndexed { i, f ->
            val v = values.getOrNull(i)
            if (f.type == BaseType.STRING16) {
                val s = (v as? String) ?: ""
                for (c in 0 until 16) {
                    val ch = if (c < s.length && c < 15) s[c].code else 0
                    out.write(if (ch in 1..127) ch else if (ch == 0) 0 else '?'.code)
                }
                return@forEachIndexed
            }
            val raw = when (v) {
                is Number -> v.toLong()
                else -> f.type.invalid
            }
            val bounded = when (f.type.size) {
                1 -> if (raw < 0L || raw > 0xFFL) f.type.invalid else raw
                2 -> if (f.type.signed) {
                    if (raw < -0x8000L || raw > 0x7FFFL) f.type.invalid else raw
                } else {
                    if (raw < 0L || raw > 0xFFFFL) f.type.invalid else raw
                }
                else -> if (f.type.signed) {
                    if (raw < -0x80000000L || raw > 0x7FFFFFFFL) f.type.invalid else raw
                } else {
                    if (raw < 0L || raw > 0xFFFFFFFFL) f.type.invalid else raw
                }
            }
            when (f.type.size) {
                1 -> out.write((bounded and 0xFF).toInt())
                2 -> {
                    out.write((bounded and 0xFF).toInt())
                    out.write(((bounded shr 8) and 0xFF).toInt())
                }
                4 -> {
                    out.write((bounded and 0xFF).toInt())
                    out.write(((bounded shr 8) and 0xFF).toInt())
                    out.write(((bounded shr 16) and 0xFF).toInt())
                    out.write(((bounded shr 24) and 0xFF).toInt())
                }
            }
        }
    }
}
