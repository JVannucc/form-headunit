package com.formendurance.headunit.trainer

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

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
 * Zero WebView overhead — polls at 1 Hz (2 Hz briefly after a command) and fires instant commands from physical buttons or taps.
 */
class TrainerRemoteClient(
    private val onState: (TrainerRemoteSnapshot) -> Unit,
    private val onError: (String) -> Unit
) {
    /**
     * One hand-off to a trainer. Polling and commands each get their own thread: they used to
     * share one, and because the poll loop never returned, every button press sat in the queue
     * until Exit and then fired in a burst.
     */
    private class Session(val origin: String, val code: String, val secret: String) {
        val poller: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        val commands: ExecutorService = Executors.newSingleThreadExecutor()
        val canSend: Boolean get() = code.isNotEmpty() && secret.isNotEmpty()

        /** Whether the poll loop is meant to be running. Suspended while the screen is off. */
        @Volatile var polling: Polling = Polling.Running
        /** Bumped each time the loop is stopped or restarted, so a loop step already queued dies. */
        @Volatile var loopId = 0
        /** Until this uptime the poll runs at 2 Hz, so the effect of a tap shows up quickly. */
        @Volatile var fastUntilMs = 0L
        /** Failures in a row; only touched on the poller thread. */
        var errorsInRow = 0

        fun shutdown() {
            poller.shutdownNow()
            // Drops anything still queued, so a stale tap can never reach the trainer later.
            commands.shutdownNow()
        }
    }

    private enum class Polling { Running, Suspended }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Null when the remote is closed. Read from worker threads to drop results of an old session. */
    @Volatile private var session: Session? = null

    fun start(origin: String, code: String, secret: String) {
        stop()
        val s = Session(origin.trimEnd('/'), code.uppercase().trim(), secret.trim())
        session = s
        scheduleLoop(s, s.loopId, 0L)
    }

    /**
     * Stops polling while keeping the session (code and key), for when the screen goes off:
     * nothing is fetched that nobody can see. [resumePolling] carries on from the same session.
     */
    fun suspendPolling() {
        val s = session ?: return
        s.polling = Polling.Suspended
        s.loopId++
    }

    fun resumePolling() {
        val s = session ?: return
        if (s.polling == Polling.Running) return
        s.polling = Polling.Running
        s.loopId++
        scheduleLoop(s, s.loopId, 0L)
    }

    /** One step of the poll loop: polls, then queues the next step at the pace the last result calls for. */
    private fun scheduleLoop(s: Session, id: Int, delayMs: Long) {
        runCatching {
            s.poller.schedule(Runnable {
                if (s.loopId != id || s.polling != Polling.Running) return@Runnable
                pollOnce(s)
                scheduleLoop(s, id, nextPollDelayMs(s))
            }, delayMs, TimeUnit.MILLISECONDS)
        } // RejectedExecutionException: the session closed.
    }

    private fun nextPollDelayMs(s: Session): Long = when {
        s.errorsInRow >= ERRORS_BEFORE_BACKOFF -> BACKOFF_POLL_MS
        SystemClock.elapsedRealtime() < s.fastUntilMs -> FAST_POLL_MS
        else -> NORMAL_POLL_MS
    }

    fun stop() {
        session?.shutdown()
        session = null
    }

    /** Reports to the UI only while [s] is still the open session. */
    private fun deliver(s: Session, block: () -> Unit) {
        mainHandler.post { if (session === s) block() }
    }

    /** Sends any valid TrainerRemoteService::ACTIONS command immediately. */
    fun sendAction(action: String, extras: Map<String, Any> = emptyMap()) {
        val s = session ?: return
        if (!s.canSend) return
        s.fastUntilMs = SystemClock.elapsedRealtime() + FAST_POLL_WINDOW_MS
        runCatching {
            s.commands.execute {
                runCatching {
                    val url = URL("${s.origin}/ride/computer/${s.code}/command")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 4_000
                        readTimeout = 4_000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("X-Form-Remote-Key", s.secret)
                        setRequestProperty("X-Requested-With", "XMLHttpRequest")
                    }
                    val body = JSONObject().apply {
                        put("action", action)
                        extras.forEach { (k, v) -> put(k, v) }
                    }.toString()
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                    val status = conn.responseCode
                    // Reading the reply to the end and closing it hands the connection back for reuse.
                    drainAndClose(conn, status)
                    if (status !in 200..299) deliver(s) { onError("Command failed (HTTP $status)") }
                }.onFailure { err ->
                    deliver(s) { onError(err.message ?: "Command failed") }
                }
            }
        } // RejectedExecutionException: the session closed between the check and the submit.
    }

    fun pause() = sendAction("pause")
    fun startRide() = sendAction("start")
    fun lap() = sendAction("lap")
    fun harder() = sendAction("harder")
    fun easier() = sendAction("easier")
    fun save() = sendAction("save")
    fun setPower(watts: Int) = sendAction("set-power", mapOf("watts" to watts.coerceIn(30, 2000)))
    fun setControlMode(mode: String) = sendAction("set-control-mode", mapOf("controlMode" to mode))

    private fun pollOnce(s: Session) {
        if (!s.canSend) return
        runCatching {
            val url = URL("${s.origin}/ride/computer/${s.code}/state")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 4_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Form-Remote-Key", s.secret)
                setRequestProperty("X-Requested-With", "XMLHttpRequest")
            }
            val status = conn.responseCode
            if (status in 200..299) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val parsed = parseState(JSONObject(text))
                s.errorsInRow = 0
                deliver(s) { onState(parsed) }
            } else {
                drainAndClose(conn, status)
                s.errorsInRow++
                deliver(s) { onError("Trainer HTTP $status") }
            }
        }.onFailure { err ->
            s.errorsInRow++
            deliver(s) { onError(err.message ?: "Trainer offline") }
        }
    }

    /** Reads whatever the server sent and closes the stream, without dropping the connection. */
    private fun drainAndClose(conn: HttpURLConnection, status: Int) {
        runCatching {
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            stream?.use { it.readBytes() }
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
            workoutName = optStringOrNull(snap, "workoutName"),
            stepLabel = optStringOrNull(snap, "stepLabel"),
            paused = snap.optBoolean("paused", false)
        )
    }

    /** `optString` turns a JSON null into the text "null"; this does not. */
    private fun optStringOrNull(o: JSONObject, key: String): String? =
        if (o.has(key) && !o.isNull(key)) o.optString(key).takeIf { it.isNotEmpty() } else null

    private fun optIntOrNull(o: JSONObject, key: String): Int? =
        if (o.has(key) && !o.isNull(key)) o.optInt(key) else null

    private fun optDoubleOrNull(o: JSONObject, key: String): Double? =
        if (o.has(key) && !o.isNull(key)) o.optDouble(key) else null

    private companion object {
        const val NORMAL_POLL_MS = 1_000L
        const val FAST_POLL_MS = 500L
        const val FAST_POLL_WINDOW_MS = 5_000L
        const val BACKOFF_POLL_MS = 5_000L
        const val ERRORS_BEFORE_BACKOFF = 3
    }
}
