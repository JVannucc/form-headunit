package com.formendurance.headunit.trainer

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class TrainerRemoteSnapshot(
    val laptopConnected: Boolean = false,
    val powerWatts: Int? = null,
    val targetWatts: Int? = null,
    val heartRateBpm: Int? = null,
    val cadenceRpm: Int? = null,
    val speedKmh: Double? = null,
    val distanceKm: Double? = null,
    val gradePercent: Double? = null,
    val elapsedSec: Int = 0,
    val remainingSec: Int? = null,
    val controlMode: String = "simulation", // simulation | power | off
    val workoutName: String? = null,
    val stepLabel: String? = null,
    val paused: Boolean = false
)

/**
 * Ultra-fast native Kotlin client for Form Endurance's 3D Indoor Trainer Remote API:
 *   GET  {origin}/ride/computer/{code}/state   (Header: X-Form-Remote-Key: {secret})
 *   POST {origin}/ride/computer/{code}/command (Header: X-Form-Remote-Key: {secret})
 *
 * Matches TrainerRemoteController.php & TrainerRemoteService::ACTIONS 100%.
 * Zero WebView overhead — polls at 2 Hz and fires instant commands from physical buttons or taps.
 */
class TrainerRemoteClient(
    private val onState: (TrainerRemoteSnapshot) -> Unit,
    private val onError: (String) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    private var origin: String = "https://app.formendurance.com"
    private var code: String = ""
    private var secret: String = ""

    fun start(origin: String, code: String, secret: String) {
        stop()
        this.origin = origin.trimEnd('/')
        this.code = code.uppercase().trim()
        this.secret = secret.trim()
        running = true
        executor.execute { pollLoop() }
    }

    fun stop() {
        running = false
    }

    /** Sends any valid TrainerRemoteService::ACTIONS command immediately. */
    fun sendAction(action: String, extras: Map<String, Any> = emptyMap()) {
        if (!running || code.isEmpty() || secret.isEmpty()) return
        executor.execute {
            runCatching {
                val url = URL("$origin/ride/computer/$code/command")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 4_000
                    readTimeout = 4_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("X-Form-Remote-Key", secret)
                    setRequestProperty("X-Requested-With", "XMLHttpRequest")
                }
                val body = JSONObject().apply {
                    put("action", action)
                    extras.forEach { (k, v) -> put(k, v) }
                }.toString()
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                conn.responseCode // flush
                conn.disconnect()
            }.onFailure { err ->
                mainHandler.post { onError(err.message ?: "Command failed") }
            }
        }
    }

    fun pause() = sendAction("pause")
    fun startRide() = sendAction("start")
    fun lap() = sendAction("lap")
    fun harder() = sendAction("harder")
    fun easier() = sendAction("easier")
    fun save() = sendAction("save")
    fun setPower(watts: Int) = sendAction("set-power", mapOf("watts" to watts.coerceIn(30, 2000)))
    fun setControlMode(mode: String) = sendAction("set-control-mode", mapOf("controlMode" to mode))

    private fun pollLoop() {
        while (running) {
            runCatching {
                val url = URL("$origin/ride/computer/$code/state")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4_000
                    readTimeout = 4_000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("X-Form-Remote-Key", secret)
                    setRequestProperty("X-Requested-With", "XMLHttpRequest")
                }
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val parsed = parseState(JSONObject(text))
                    mainHandler.post { onState(parsed) }
                } else {
                    mainHandler.post { onError("Trainer HTTP ${conn.responseCode}") }
                }
                conn.disconnect()
            }.onFailure { err ->
                mainHandler.post { onError(err.message ?: "Trainer offline") }
            }
            try {
                Thread.sleep(500L) // 2 Hz snappy remote sync
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun parseState(root: JSONObject): TrainerRemoteSnapshot {
        val laptop = root.optBoolean("laptopConnected", false)
        val snap = root.optJSONObject("snapshot") ?: return TrainerRemoteSnapshot(laptopConnected = laptop)
        return TrainerRemoteSnapshot(
            laptopConnected = laptop,
            powerWatts = optIntOrNull(snap, "power") ?: optIntOrNull(snap, "power3s"),
            targetWatts = optIntOrNull(snap, "target") ?: optIntOrNull(snap, "targetWatts"),
            heartRateBpm = optIntOrNull(snap, "hr"),
            cadenceRpm = optIntOrNull(snap, "cadence"),
            speedKmh = optDoubleOrNull(snap, "speed"),
            distanceKm = optDoubleOrNull(snap, "distanceKm"),
            gradePercent = optDoubleOrNull(snap, "grade"),
            elapsedSec = snap.optInt("time", snap.optInt("elapsedSec", 0)),
            remainingSec = optIntOrNull(snap, "remaining"),
            controlMode = snap.optString("controlMode", "simulation"),
            workoutName = snap.optString("workoutName").takeIf { it.isNotEmpty() },
            stepLabel = snap.optString("stepLabel").takeIf { it.isNotEmpty() },
            paused = snap.optBoolean("paused", false)
        )
    }

    private fun optIntOrNull(o: JSONObject, key: String): Int? =
        if (o.has(key) && !o.isNull(key)) o.optInt(key) else null

    private fun optDoubleOrNull(o: JSONObject, key: String): Double? =
        if (o.has(key) && !o.isNull(key)) o.optDouble(key) else null
}
