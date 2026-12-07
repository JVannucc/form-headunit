package com.formendurance.headunit.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.BatteryManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.formendurance.headunit.analytics.RideAnalyticsEngine
import com.formendurance.headunit.audio.AudioCueEngine
import com.formendurance.headunit.fit.FitWriter
import com.formendurance.headunit.model.AthleteProfile
import com.formendurance.headunit.model.CrashAlert
import com.formendurance.headunit.model.DjiCameraState
import com.formendurance.headunit.model.FinishedRide
import com.formendurance.headunit.model.FlatInterval
import com.formendurance.headunit.model.LiveLapItem
import com.formendurance.headunit.model.LiveRideSnapshot
import com.formendurance.headunit.model.PendingRideSummary
import com.formendurance.headunit.model.RideDebrief
import com.formendurance.headunit.model.RideLap
import com.formendurance.headunit.model.RidePause
import com.formendurance.headunit.model.RidePhase
import com.formendurance.headunit.model.RideRecord
import com.formendurance.headunit.model.RideSubtype
import com.formendurance.headunit.model.RideTotals
import com.formendurance.headunit.model.SensorRole
import com.formendurance.headunit.model.StartPrompt
import com.formendurance.headunit.model.SyncedWorkout
import com.formendurance.headunit.model.WorkoutProgress
import com.formendurance.headunit.sensors.BarometerTracker
import com.formendurance.headunit.sensors.BleSensorManager
import com.formendurance.headunit.sensors.DjiActionRemote
import com.formendurance.headunit.sensors.GpsTracker
import com.formendurance.headunit.sync.LocalStore
import com.formendurance.headunit.sync.RideJournal
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Foreground service owning the 1 Hz ride loop, GPS, Barometer, BLE sensors,
 * DJI Action 4 remote, Skiba W'bal, Climb Detector, Audio/Haptic cues, and FIT output.
 */
class RideRecorderService : Service() {

    inner class LocalBinder : Binder() {
        val service: RideRecorderService get() = this@RideRecorderService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())

    lateinit var store: LocalStore; private set
    private lateinit var journal: RideJournal
    lateinit var bleSensors: BleSensorManager; private set
    lateinit var djiRemote: DjiActionRemote; private set
    lateinit var audioCues: AudioCueEngine; private set
    @Volatile var lastRecoveredRideName: String? = null
    private val analytics = RideAnalyticsEngine()
    private val climbProEngine = com.formendurance.headunit.analytics.ClimbProEngine()
    private val fuelEngine = com.formendurance.headunit.analytics.FuelReminderEngine()
    private val turnCueEngine = com.formendurance.headunit.analytics.TurnCueEngine()
    private lateinit var crashDetector: com.formendurance.headunit.sensors.CrashDetector
    /** The route the rider chose to follow on this ride, if any. Changed only by [applyCourse]. */
    private var plannedCourse: com.formendurance.headunit.model.SyncedCourse? = null
    private var activeCourseCoords: List<Pair<Double, Double>> = emptyList()
    private var lastClimbPro: com.formendurance.headunit.model.ClimbProState? = null
    private var activeFuelMsg: String? = null
    private var activeTurnText: String? = null
    private var crash: CrashAlert = CrashAlert.None
    /** Hands the SOS to the phone link. Returns false when there is no phone to take it. */
    var onCrashSosFire: ((lat: Double?, lon: Double?) -> Boolean)? = null
    private lateinit var barometer: BarometerTracker
    private lateinit var gps: GpsTracker
    private var wakeLock: PowerManager.WakeLock? = null

    var onSnapshot: ((LiveRideSnapshot) -> Unit)? = null

    /** Ride lifecycle. Every transition assigns [ride]; nothing else stores "recording" or "paused". */
    private sealed class RideState {
        object Idle : RideState()
        /** Timer running: samples are being recorded. */
        object Moving : RideState()
        /** Timer stopped since [sinceMs]. An AUTO stop is re-derived every tick; a MANUAL one is the rider's Pause. */
        data class Stopped(val reason: StopReason, val sinceMs: Long, val reasonSinceMs: Long = sinceMs) : RideState()
        /**
         * The post-ride summary was opened at [atMs]. The timer is stopped there so that what the
         * rider reads on the summary is exactly what gets saved, even if they take a minute.
         */
        data class Finishing(val atMs: Long) : RideState()
    }

    private enum class StopReason { AUTO, MANUAL }

    private var ride: RideState = RideState.Idle
    private val isRecording: Boolean get() = ride !is RideState.Idle
    /** True only while samples are being recorded: in a ride, not paused and not auto-paused. */
    private val isAccumulating: Boolean get() = ride is RideState.Moving

    /**
     * The one place the timer starts or stops during a ride. A null [reason] means running again.
     * Every stretch of stopped time is written to [pauses] here, so the FIT file's timer events
     * cover auto-pauses as well as the rider's own.
     */
    private fun changeStop(reason: StopReason?, nowMs: Long) {
        val cur = ride
        val stoppedSince = when (cur) {
            is RideState.Stopped -> cur.sinceMs
            is RideState.Finishing -> cur.atMs
            else -> null
        }
        ride = when {
            reason == null -> {
                if (stoppedSince != null) addPause(stoppedSince, nowMs)
                RideState.Moving
            }
            // Auto to manual (or back) is one continuous stop, not two. [reasonSinceMs] restarts at the
            // switch, so a rider who pauses after a long auto-pause is not treated as paused for long.
            stoppedSince != null ->
                RideState.Stopped(reason, stoppedSince, if (cur is RideState.Stopped && cur.reason == reason) cur.reasonSinceMs else nowMs)
            else -> RideState.Stopped(reason, nowMs)
        }
    }

    /** Adjacent stops are one pause: the summary closes a stop that the rider may then resume. */
    private fun addPause(startMs: Long, endMs: Long) {
        val last = pauses.lastOrNull()
        if (last != null && last.endMs == startMs) {
            pauses[pauses.lastIndex] = RidePause(last.startMs, endMs)
        } else {
            pauses += RidePause(startMs, endMs)
        }
    }

    /** Whether GPS, barometer, BLE links and the 1 Hz loop are running or parked for deep sleep. */
    private enum class SensorPower { AWAKE, STANDBY }
    private var sensorPower = SensorPower.AWAKE

    /**
     * Whether the first GPS and barometer start after a wake or service start may happen yet.
     * It is held for [SENSOR_WAKE_DELAY_MS] so a glance at the screen does not start a satellite
     * search; a ride opens it at once.
     */
    private enum class SensorGate { HELD, OPEN }
    private var sensorGate = SensorGate.HELD
    private val openGateRunnable = Runnable {
        sensorGate = SensorGate.OPEN
        syncLocationSensors()
    }

    /** Whether the wall clock still needs setting from GPS since the last wake (see [onGpsFix]). */
    private enum class ClockSync { PENDING, DONE }
    private var clockSync = ClockSync.PENDING
    private var nextClockTryMs = 0L

    private var activeRideSubtype: String = "road"
    private var startedAtMs = 0L
    private var movingSec = 0

    private var lastGpsLoc: Location? = null
    private var lastGpsFixMs = 0L
    private var distanceM = 0.0
    private var distSinceCrumbM = 0.0
    private var journalFlushedIdx = 0
    private var speedMps = 0.0
    private var maxSpeedMps = 0.0

    private var gradeRefDistM = 0.0
    private var gradeRefAltM: Double? = null
    private var currentGradePct: Double? = null

    private val power3sWindow = ArrayDeque<Int>()
    private val power30sWindow = ArrayDeque<Int>()
    private var npFourthSum = 0.0
    private var npSampleCount = 0
    private var powerSum = 0L
    private var powerCount = 0
    private var maxPower = 0
    private var workJoules = 0L

    private var hrSum = 0L; private var hrCount = 0; private var maxHr = 0
    private var cadSum = 0L; private var cadCount = 0; private var maxCad = 0

    // 60-second rolling HR & Elevation sparkline ring buffers (matching analytics.powerSparkline)
    private val hrSparkRing = IntArray(60)
    private var hrSparkIdx = 0
    private var hrSparkCount = 0
    private val elevSparkRing = FloatArray(60)
    private var elevSparkIdx = 0
    private var elevSparkCount = 0

    private val records = mutableListOf<RideRecord>()
    private val trackPreview = mutableListOf<Pair<Double, Double>>()
    /** Bumped whenever [trackPreview] changes, so the snapshot copy is made only when it has. */
    private var trackPreviewVersion = 0
    private var trackPreviewCopy: List<Pair<Double, Double>> = emptyList()
    private var trackPreviewCopyVersion = 0
    private val pauses = mutableListOf<RidePause>()
    private val laps = mutableListOf<RideLap>()
    private var lapStartMs = 0L
    private var lapStartRecordIdx = 0
    private var lapStartDistM = 0.0
    private var lapStartAscentM = 0.0
    private var lapStartDescentM = 0.0
    /** Running totals of the lap in progress, updated once per recorded second (see [buildLiveLap]). */
    private val lapStats = LapStats()

    // Structured workout + cue state
    private var activeWorkoutName: String? = null
    private var activeBrickRunMinutes: Int? = null
    private var activeBrickRunName: String? = null
    private var activeIntervals: List<FlatInterval> = emptyList()
    private var workoutElapsedSec = 0
    private var workoutLaps: WorkoutLaps = WorkoutLaps.None
    private var autoLap: AutoLap = AutoLap.Off
    private var hadRadarThreat = false

    /**
     * Where a workout ride is, as far as its laps go: each step is one lap (see [advanceWorkout]).
     * Set at every ride start (A11).
     */
    private sealed class WorkoutLaps {
        /** No workout on this ride. */
        object None : WorkoutLaps()
        /** In step [index]; its lap closes when the step ends. */
        data class InStep(val index: Int) : WorkoutLaps()
        /** The last step's lap is closed (A4); riding on after the workout is one more lap. */
        object Done : WorkoutLaps()
    }

    /** Auto-lap on a ride without a workout. [nextAtM] is the next multiple of [stepM] of ride distance. */
    private sealed class AutoLap {
        object Off : AutoLap()
        data class Every(val stepM: Double, val nextAtM: Double) : AutoLap()
    }

    /**
     * The "forgot to start?" watcher, on the [SystemClock.elapsedRealtime] clock so that the idle
     * unit setting its own wall clock from GPS cannot move it (C10). The snapshot's [StartPrompt]
     * is derived from this. Changed only by [setStartWatch].
     */
    private sealed class StartWatch {
        object Watching : StartWatch()
        data class Offered(val sinceAtMs: Long, val fromAtMs: Long) : StartWatch()
        /** [lastFixAtMs] is the newest fix seen, to tell when the unit has been away for long (C19). */
        data class Dismissed(val untilAtMs: Long, val lastFixAtMs: Long) : StartWatch()
    }
    private var startWatch: StartWatch = StartWatch.Watching

    /** A usable GPS fix seen while no ride exists. [atMs] is on the elapsedRealtime clock. */
    private class IdleFix(val loc: Location, val atMs: Long, val speedMps: Double, val altitudeM: Double?)
    /** The last [FTS_BUFFER_MS] of usable idle fixes, at most one per second (C3, C8). Memory only. */
    private val idleFixes = ArrayDeque<IdleFix>()

    /** The sensor battery banner. Each role warns once per ride ([batteryWarnedRoles], D9). */
    private sealed class BatteryNotice {
        object None : BatteryNotice()
        data class Showing(val text: String, val untilMs: Long) : BatteryNotice()
    }
    private var batteryNotice: BatteryNotice = BatteryNotice.None
    private val batteryWarnedRoles = HashSet<SensorRole>()

    private val workoutMemo = WorkoutProgressMemo()
    private var cachedProfile = com.formendurance.headunit.model.AthleteProfile()
    private var cachedBatteryPct = 100
    private var lastBatteryReadMs = 0L

    // Ticks are scheduled against a fixed timeline rather than "one second after the last tick
    // finished": every tick counts as one second of moving time, NP window and work, so a loop
    // that drifts by the tick's own run time under-reports all three over a long ride.
    private var nextTickAtMs = 0L
    private val tickRunnable = object : Runnable {
        override fun run() {
            tick1Hz()
            val now = SystemClock.uptimeMillis()
            val period = tickPeriodMs
            nextTickAtMs += period
            if (nextTickAtMs <= now) nextTickAtMs = now + period // fell behind: resume, do not burst
            handler.postAtTime(this, nextTickAtMs)
        }
    }

    /** One second while a ride exists; with nothing recorded there is nothing to count, so every 2 s. */
    private val tickPeriodMs: Long get() = if (isRecording) 1_000L else IDLE_TICK_MS

    private fun startTicking() {
        handler.removeCallbacks(tickRunnable)
        nextTickAtMs = SystemClock.uptimeMillis()
        handler.post(tickRunnable)
    }

    override fun onCreate() {
        super.onCreate()
        com.formendurance.headunit.device.PowerPolicy.apply(this)
        store = LocalStore(this)
        journal = RideJournal(this)
        // A failure here (for example a full disk) must not take the service down at every
        // start. The journal is only cleared after a successful save, so the ride is kept
        // and recovery is tried again next time.
        runCatching { recoverInterruptedRideIfNeeded() }
        // If the app died in the middle of a firmware download, Wi-Fi was left on for it.
        com.formendurance.headunit.sync.WifiController.consumeAutoOffAfterOta(this)
        cachedProfile = store.loadProfile()
        configureAnalytics(cachedProfile)
        audioCues = AudioCueEngine(this)
        bleSensors = BleSensorManager(this)
        djiRemote = DjiActionRemote(this) { onDjiStateChanged(it) }
        barometer = BarometerTracker(this)
        gps = GpsTracker(this) { loc -> onGpsFix(loc) }
        crashDetector = com.formendurance.headunit.sensors.CrashDetector(
            context = this,
            // GPS switched off on purpose during a long pause counts as stopped, not as "no signal".
            speedMps = { if (gps.hasFreshFix(3_000L)) speedMps else if (!gpsNeededNow()) 0.0 else null }
        ) {
            if (isRecording && crash == CrashAlert.None) {
                crash = CrashAlert.Countdown(secondsLeft = 30)
                audioCues.radarAlert(true)
                emitSnapshot()
            }
        }

        startForegroundNotification()
        // Nothing is riding yet, so the satellite search waits a few seconds (see [SensorGate]).
        holdSensorGate()
        reconnectSavedSensors()
        startTicking()
    }

    private fun recoverInterruptedRideIfNeeded() {
        if (!journal.hasRecoverableRide()) return
        val recovered = journal.loadRecoveredRide()
        if (recovered == null) {
            journal.clear()
            return
        }
        val (workoutName, finished) = recovered
        val utcOffsetMin = TimeZone.getDefault().getOffset(finished.startedAtMs) / 60_000
        val fitBytes = FitWriter.encode(finished, utcOffsetMin, "FormHeadUnit")
        val rideId = "ride_${finished.startedAtMs}"
        store.savePendingFit(rideId, fitBytes)
        val displayName = workoutName ?: "Recovered Ride"
        // Same shape as a normally finished ride, so the Activities list and detail screen treat it alike.
        store.saveActivityDetail(rideId, buildLocalActivityDetail(finished, store.loadProfile(), null))
        store.addRideHistoryEntry(
            org.json.JSONObject().apply {
                put("id", rideId)
                put("startedAtMs", finished.startedAtMs)
                put("date", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(finished.startedAtMs)))
                put("type", "Ride")
                put("subtype", finished.subtype)
                put("name", displayName)
                put("distanceKm", finished.totals.distanceM / 1000.0)
                put("movingSec", finished.totals.movingSec.toInt())
                put("ascentM", finished.totals.ascentM.toInt())
                finished.totals.avgPower?.let { put("avgPower", it) }
                finished.totals.normalizedPower?.let { put("np", it) }
                finished.totals.trainingStress?.let { put("tss", it.toInt()) }
            }
        )
        lastRecoveredRideName = displayName
        journal.clear()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        flushJournal(force = true)
        journal.flushSync()
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(openGateRunnable)
        crashDetector.stop()
        gps.stop()
        barometer.stop()
        bleSensors.disconnectAll()
        djiRemote.disconnect()
        handler.removeCallbacks(djiEmitRunnable)
        audioCues.release()
        releaseWakeLock()
        super.onDestroy()
    }

    fun reconnectSavedSensors() {
        val all = store.loadSavedDevices()
        val roleMap = mapOf(
            "heartRate" to "hr",
            "power" to "pwr",
            "speedCadence" to "csc",
            "radar" to "radar"
        )
        val unresolved = mutableListOf<Pair<String, String>>()
        for (dev in all) {
            if (dev.role == "dji") {
                dev.macAddress?.let { djiRemote.connect(it) }
                continue
            }
            val internalRole = roleMap[dev.role] ?: continue
            if (dev.macAddress != null) {
                bleSensors.connectSensor(internalRole, dev.macAddress)
            } else {
                unresolved += Pair(internalRole, dev.name)
            }
        }
        // Legacy single-address fallback
        store.getPairedAddress("hr")?.let { bleSensors.connectSensor("hr", it) }
        store.getPairedAddress("pwr")?.let { bleSensors.connectSensor("pwr", it) }
        store.getPairedAddress("csc")?.let { bleSensors.connectSensor("csc", it) }
        store.getPairedAddress("radar")?.let { bleSensors.connectSensor("radar", it) }
        store.getPairedAddress("dji")?.let { djiRemote.connect(it) }

        if (unresolved.isNotEmpty()) {
            bleSensors.resolveByNameIfNeeded(unresolved) { internalRole, name, mac ->
                val canonicalRole = roleMap.entries.firstOrNull { it.value == internalRole }?.key ?: internalRole
                store.addOrUpdateDevice(
                    com.formendurance.headunit.sync.SavedBleDevice(
                        id = mac, name = name, role = canonicalRole, macAddress = mac
                    )
                )
            }
        }
    }

    fun toggleDjiRecording() {
        val nextRec = !djiRemote.state.recording
        djiRemote.toggleRecording()
        audioCues.cameraToggle(nextRec)
    }

    /**
     * Deep-Sleep Standby power management:
     * When the screen turns off and NO ride is recording, immediately stop GPS, barometer,
     * and BLE sensor connections so Android enters Deep Doze (~1-2% battery drain / 24h)
     * while waking instantaneously (<0.2s) on the next power-button press.
     */
    private fun enterStandbyIfIdle() {
        if (isRecording || visibleUis.isNotEmpty() || sensorPower == SensorPower.STANDBY) return
        sensorPower = SensorPower.STANDBY
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(openGateRunnable)
        gps.stop()
        barometer.stop()
        bleSensors.disconnectAll()
        djiRemote.disconnect()
        handler.removeCallbacks(djiEmitRunnable)
        audioCues.releaseIdle()
        releaseWakeLock()
        // C6: no offer survives a standby and no fix is kept through it. A dismissal does
        // survive, or turning the screen off and on would undo it (C18).
        idleFixes.clear()
        if (startWatch is StartWatch.Offered) setStartWatch(StartWatch.Watching)
    }

    /**
     * The screens showing the app right now. Standby is allowed only while there are none.
     *
     * Each screen reports for itself, because Android starts a rebuilt screen before it stops
     * the one it replaces. With a plain "wake" on start and "sleep" on stop, the old screen's
     * stop arrived last and put GPS and the 1 Hz clock to sleep under the new, visible screen,
     * where they stayed until the display was next turned off and on.
     */
    private val visibleUis = HashSet<Any>()

    fun uiShown(ui: Any) {
        visibleUis += ui
        wakeFromStandby()
    }

    fun uiHidden(ui: Any) {
        visibleUis -= ui
        enterStandbyIfIdle()
    }

    /** Instant wake when the user presses Power to turn the bike computer screen back on. */
    private fun wakeFromStandby() {
        // Only undo a real standby. Waking an already-awake service used to tear down and
        // re-pair the camera link every time the activity came back to the foreground.
        if (sensorPower == SensorPower.AWAKE) return
        sensorPower = SensorPower.AWAKE
        // Satellites and the barometer wait a few seconds: the screen is often woken just to look.
        // Saved sensors and the camera start at once, as the rider expects them to show up.
        holdSensorGate()
        clockSync = ClockSync.PENDING
        reconnectSavedSensors()
        djiRemote.resumeRetries()
        startTicking()
    }

    private fun holdSensorGate() {
        sensorGate = SensorGate.HELD
        handler.removeCallbacks(openGateRunnable)
        handler.postDelayed(openGateRunnable, SENSOR_WAKE_DELAY_MS)
    }

    /** Opens the gate now, for a ride. */
    private fun openSensorGate() {
        handler.removeCallbacks(openGateRunnable)
        sensorGate = SensorGate.OPEN
    }

    /**
     * Whether the GPS receiver should be running right now. Idle, any ride that is moving, and an
     * auto-pause all need it (auto-pause has to see the rider move again). It is off for indoor
     * rides, and for a manual pause or the summary screen once they have lasted
     * [GPS_PAUSE_OFF_MS], and starts again the moment the ride carries on.
     */
    private fun gpsNeededNow(): Boolean {
        val now = System.currentTimeMillis()
        val indoor = activeRideSubtype == RideSubtype.INDOOR.key
        return when (val r = ride) {
            is RideState.Idle -> true
            is RideState.Moving -> !indoor
            is RideState.Stopped -> !indoor && (r.reason == StopReason.AUTO || now - r.reasonSinceMs <= GPS_PAUSE_OFF_MS)
            is RideState.Finishing -> !indoor && now - r.atMs <= GPS_PAUSE_OFF_MS
        }
    }

    /** Brings GPS and barometer in line with [sensorPower], [sensorGate] and the ride state. Cheap; safe to call often. */
    private fun syncLocationSensors() {
        val open = sensorPower == SensorPower.AWAKE && sensorGate == SensorGate.OPEN
        if (open != barometer.isRunning) {
            if (open) barometer.start() else barometer.stop()
        }
        val wantGps = open && gpsNeededNow()
        // A start that failed (no permission yet) is retried on every call.
        if (wantGps) {
            if (!gps.isListening) gps.start()
        } else if (gps.isListening) {
            gps.stop()
        }
    }

    /** Where the rider is, if there is a GPS fix from the last few seconds. */
    fun currentLatLon(): Pair<Double, Double>? =
        gps.lastLocation?.takeIf { gps.hasFreshFix(10_000L) }?.let { Pair(it.latitude, it.longitude) }

    fun reloadProfileCache() {
        cachedProfile = store.loadProfile()
        // Configuring refills the W' tank, so never while a ride is running.
        if (!isRecording) configureAnalytics(cachedProfile)
    }

    private fun configureAnalytics(profile: AthleteProfile) {
        analytics.configure(ftp = profile.ftpWatts, weightKg = profile.weightKg, wPrimeJ = profile.wPrimeJ)
    }

    /**
     * Follows [course] from here on, or stops following a route when it is null. Works during a
     * ride: the rider who set off without a route, or picked the wrong one, does not have to
     * throw the ride away to fix it. The ride record itself is untouched.
     */
    fun followCourse(course: com.formendurance.headunit.model.SyncedCourse?) {
        if (!isRecording) return
        applyCourse(course)
        emitSnapshot()
    }

    /** The one place the followed route changes: every engine that reads it is reset together. */
    private fun applyCourse(course: com.formendurance.headunit.model.SyncedCourse?) {
        plannedCourse = course
        climbProEngine.loadCourse(course)
        turnCueEngine.loadCourse(course?.profile ?: emptyList())
        activeCourseCoords = course?.profile?.mapNotNull { p ->
            if (p.lat != null && p.lon != null) Pair(p.lat, p.lon) else null
        } ?: emptyList()
        activeTurnText = null
        lastClimbPro = null
    }

    private fun buildRouteProgress(): com.formendurance.headunit.model.RouteProgress? {
        val c = plannedCourse ?: return null
        if (!isRecording) return null
        val totalM = c.profile.lastOrNull()?.distanceM?.takeIf { it > 0.0 } ?: (c.distanceKm * 1000.0)
        return com.formendurance.headunit.model.RouteProgress(
            id = c.id,
            name = c.name,
            totalM = totalM,
            doneM = climbProEngine.lastCourseDistanceM.coerceIn(0.0, totalM),
            onCourse = climbProEngine.isOnCourse,
            joined = climbProEngine.hasJoinedCourse
        )
    }

    fun startRide(
        workout: SyncedWorkout?,
        course: com.formendurance.headunit.model.SyncedCourse? = null,
        rideSubtype: String? = null
    ) = beginRide(workout, course, rideSubtype, backfill = emptyList())

    /**
     * Starts a ride. [backfill] is the riding seen before the rider accepted "forgot to start?"
     * ([acceptForgottenStart]), each fix with its wall-clock time: strictly increasing, one per
     * second, all before now. The ride then starts at the first of them.
     */
    private fun beginRide(
        workout: SyncedWorkout?,
        course: com.formendurance.headunit.model.SyncedCourse?,
        rideSubtype: String?,
        backfill: List<Pair<IdleFix, Long>>
    ) {
        // Starting over would wipe the ride in progress and truncate its crash-recovery journal.
        if (isRecording) return
        // C4: any start ends the watcher; it starts again from nothing after this ride.
        idleFixes.clear()
        setStartWatch(StartWatch.Watching)
        batteryWarnedRoles.clear() // D11
        batteryNotice = BatteryNotice.None
        // A ride cannot run on sleeping sensors: without this, one started while in standby
        // recorded no GPS and never ticked, for its whole length.
        wakeFromStandby()
        cachedProfile = store.loadProfile()
        val profile = cachedProfile
        activeRideSubtype = RideSubtype.fromKey(rideSubtype ?: store.selectedRideType).key
        configureAnalytics(profile)
        analytics.reset()
        climbProEngine.loadFreerideLibrary(store.loadCourses())
        applyCourse(course)
        fuelEngine.reset()
        activeFuelMsg = null
        crash = CrashAlert.None
        // Indoors there is no road to crash on and no satellites to see: skip both.
        val indoor = activeRideSubtype == RideSubtype.INDOOR.key
        if (!indoor) crashDetector.start()

        ride = RideState.Moving
        // A ride needs GPS and the barometer now, not after the wake delay.
        openSensorGate()
        syncLocationSensors()
        djiRemote.resumeRetries()
        startedAtMs = System.currentTimeMillis()
        movingSec = 0
        lastGpsLoc = null
        lastGpsFixMs = 0L
        distanceM = 0.0
        distSinceCrumbM = 0.0
        speedMps = 0.0
        maxSpeedMps = 0.0
        gradeRefDistM = 0.0
        gradeRefAltM = barometer.currentAltitudeM
        currentGradePct = null

        power3sWindow.clear()
        power30sWindow.clear()
        npFourthSum = 0.0; npSampleCount = 0
        powerSum = 0L; powerCount = 0; maxPower = 0; workJoules = 0L
        hrSum = 0L; hrCount = 0; maxHr = 0
        cadSum = 0L; cadCount = 0; maxCad = 0
        hrSparkRing.fill(0); hrSparkIdx = 0; hrSparkCount = 0
        elevSparkRing.fill(0f); elevSparkIdx = 0; elevSparkCount = 0

        records.clear()
        journalFlushedIdx = 0
        clearTrackPreview()
        pauses.clear()
        laps.clear()
        lapStats.reset()
        barometer.resetTotals()
        barometer.setAccumulating(true)

        lapStartMs = startedAtMs
        lapStartRecordIdx = 0
        lapStartDistM = 0.0
        lapStartAscentM = 0.0
        lapStartDescentM = 0.0

        activeWorkoutName = workout?.name
        activeBrickRunMinutes = if (workout?.isBrick == true) workout.brickRunMinutes else null
        activeBrickRunName = if (workout?.isBrick == true) workout.brickRunName else null
        activeIntervals = workout?.flatten(profile.ftpWatts) ?: emptyList()
        workoutElapsedSec = 0
        // A1: the first step is already running; its lap is the one opened at the start.
        workoutLaps = if (activeIntervals.isNotEmpty()) WorkoutLaps.InStep(0) else WorkoutLaps.None
        hadRadarThreat = false
        // Before the journal starts, so the ride's start time is the first buffered fix (C9).
        if (backfill.isNotEmpty()) replayForgottenStart(backfill)
        // After the backfill, so the grid counts its distance as ride distance. Off with a workout (B2).
        autoLap = autoLapFor(store.autoLapKm)
        journal.begin(startedAtMs, activeWorkoutName, profile.ftpWatts)
        // C14: the buffered minutes reach the crash journal now, not 30 s from now.
        if (backfill.isNotEmpty()) flushJournal(force = true)

        acquireWakeLock()
        audioCues.intervalStartWork()
        // The first second of the ride counts from here, not from the slower idle tick.
        handler.removeCallbacks(tickRunnable)
        nextTickAtMs = SystemClock.uptimeMillis() + 1_000L
        handler.postAtTime(tickRunnable, nextTickAtMs)
        emitSnapshot()
    }

    fun togglePause() {
        val now = System.currentTimeMillis()
        when (val r = ride) {
            is RideState.Idle -> return
            is RideState.Moving -> changeStop(StopReason.MANUAL, now)
            is RideState.Stopped -> {
                if (r.reason == StopReason.AUTO) {
                    changeStop(StopReason.MANUAL, now)
                } else {
                    resumeFromManualStop(now)
                }
            }
            // Pause from the summary screen: the rider backed out and carries on.
            is RideState.Finishing -> resumeFromManualStop(now)
        }
        barometer.setAccumulating(isAccumulating)
        syncLocationSensors()
        flushJournal(force = true)
        emitSnapshot()
    }

    private fun resumeFromManualStop(now: Long) {
        changeStop(if (analytics.autoPaused) StopReason.AUTO else null, now)
        lastGpsLoc = null
        lastGpsFixMs = 0L
    }

    /** The rider left the post-ride summary without saving: the ride carries on from where it stopped. */
    fun cancelFinish() {
        if (ride !is RideState.Finishing) return
        resumeFromManualStop(System.currentTimeMillis())
        barometer.setAccumulating(isAccumulating)
        syncLocationSensors()
        flushJournal(force = true)
        emitSnapshot()
    }

    fun markManualLap() {
        if (!isRecording) return
        closeCurrentLap(System.currentTimeMillis(), trigger = 0)
        flushJournal(force = true)
        audioCues.lapMarked()
        emitSnapshot()
    }

    fun dismissAlerts() {
        fuelEngine.dismiss()
        activeFuelMsg = null
        crash = CrashAlert.None
        crashDetector.cancelAlert()
        batteryNotice = BatteryNotice.None // D10
        emitSnapshot()
    }

    /**
     * Builds the post-ride summary. Recording stops here (see [RideState.Finishing]) so the totals
     * the rider reads are the totals [finishAndSaveRide] saves. Nothing is discarded: the ride
     * can still be resumed with [cancelFinish] or the pause button.
     */
    fun buildFinishPreview(): PendingRideSummary? {
        if (!isRecording) return null
        val profile = store.loadProfile()
        if (ride !is RideState.Finishing) {
            val now = System.currentTimeMillis()
            (ride as? RideState.Stopped)?.let { addPause(it.sinceMs, now) }
            ride = RideState.Finishing(now)
            barometer.setAccumulating(false)
            flushJournal(force = true)
            emitSnapshot()
        }
        val endMs = (ride as RideState.Finishing).atMs
        val totals = computeTotals(endMs, profile)
        val previewLaps = laps.toMutableList()
        if (lapStartRecordIdx < records.size || previewLaps.isEmpty()) {
            previewLaps += buildLapFromSlice(endMs, trigger = 7)
        }
        val defaultName = activeWorkoutName?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultRideNameForTime(startedAtMs)
        return PendingRideSummary(
            startedAtMs = startedAtMs,
            defaultName = defaultName,
            subtype = activeRideSubtype,
            totals = totals,
            laps = previewLaps,
            brickRunMinutes = activeBrickRunMinutes,
            brickRunName = activeBrickRunName
        )
    }

    fun finishAndSaveRide(
        customName: String? = null,
        debrief: RideDebrief? = null,
        subtype: String? = null
    ): String? {
        crashDetector.stop()
        if (!isRecording) return null
        barometer.setAccumulating(false)
        // With the summary open the ride already ended where the rider saw it end.
        val endMs = (ride as? RideState.Finishing)?.atMs ?: System.currentTimeMillis()
        (ride as? RideState.Stopped)?.let { addPause(it.sinceMs, endMs) }

        // A5: the same rule as the summary, so the saved laps are the ones the rider read. A
        // workout step or auto-lap that closed on the last recorded second leaves nothing after it.
        if (lapStartRecordIdx < records.size || laps.isEmpty()) closeCurrentLap(endMs, trigger = 7)

        val profile = store.loadProfile()
        val totals = computeTotals(endMs, profile)
        val finalSubtype = RideSubtype.fromKey(subtype ?: activeRideSubtype).key
        val finished = FinishedRide(
            startedAtMs = startedAtMs,
            endedAtMs = endMs,
            ftpWatts = profile.ftpWatts,
            subtype = finalSubtype,
            records = records.toList(),
            pauses = pauses.toList(),
            laps = laps.toList(),
            totals = totals
        )

        val finalName = customName?.trim()?.takeIf { it.isNotEmpty() }?.take(120)
            ?: activeWorkoutName?.trim()?.takeIf { it.isNotEmpty() }?.take(120)
            ?: defaultRideNameForTime(startedAtMs)

        val utcOffsetMin = TimeZone.getDefault().getOffset(startedAtMs) / 60_000
        val fitBytes = FitWriter.encode(finished, utcOffsetMin, "FormHeadUnit")
        val rideId = "ride_${startedAtMs}"
        store.savePendingFit(rideId, fitBytes)
        val meta = debrief?.toJson() ?: JSONObject()
        meta.put("name", finalName)
        meta.put("subtype", finalSubtype)
        store.savePendingRideMeta(rideId, meta)
        journal.clear()

        val cleanedDebrief = debrief?.takeIf { it.hasAnyFeedback() }
        store.saveActivityDetail(rideId, buildLocalActivityDetail(finished, profile, cleanedDebrief))

        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        store.addRideHistoryEntry(
            JSONObject().apply {
                put("id", rideId)
                put("startedAtMs", startedAtMs)
                put("date", isoFmt.format(Date(startedAtMs)))
                put("type", "Ride")
                put("subtype", finalSubtype)
                put("name", finalName)
                put("distanceKm", distanceM / 1000.0)
                put("movingSec", movingSec)
                put("ascentM", barometer.totalAscentM.toInt())
                totals.avgPower?.let { put("avgPower", it) }
                totals.normalizedPower?.let { put("np", it) }
                totals.avgHr?.let { put("avgHr", it) }
                totals.trainingStress?.let { put("tss", it.toInt()) }
                totals.intensityFactor?.let { put("intensity", (it * 100.0).roundToInt()) }
                totals.workJoules?.let { put("workKj", (it / 1000L).toInt()) }
                cleanedDebrief?.let { put("debrief", it.toJson()) }
            }
        )

        ride = RideState.Idle
        syncLocationSensors()
        // A rider who is saving the ride is not lying in a ditch: an unanswered countdown must
        // not carry on and raise an SOS after the ride has been put away.
        crash = CrashAlert.None
        activeFuelMsg = null
        activeTurnText = null
        activeWorkoutName = null
        activeBrickRunMinutes = null
        activeBrickRunName = null
        activeIntervals = emptyList()
        workoutLaps = WorkoutLaps.None
        autoLap = AutoLap.Off
        batteryNotice = BatteryNotice.None // D11
        releaseWakeLock()
        emitSnapshot()
        return rideId
    }

    private fun computeTotals(endMs: Long, profile: AthleteProfile): RideTotals {
        val elapsedSec = ((endMs - startedAtMs) / 1000.0).coerceAtLeast(1.0)
        val movSec = movingSec.toDouble().coerceAtLeast(1.0)
        val avgPower = if (powerCount > 0) (powerSum / powerCount).toInt() else null
        val np = computeNormalizedPower()
        val ifVal = if (np != null && profile.ftpWatts > 0) np.toDouble() / profile.ftpWatts else null
        val tss = if (np != null && ifVal != null && profile.ftpWatts > 0) {
            (movSec * np * ifVal) / (profile.ftpWatts * 36.0)
        } else null
        return RideTotals(
            elapsedSec = elapsedSec,
            movingSec = movSec,
            distanceM = distanceM,
            avgSpeedMps = distanceM / movSec,
            maxSpeedMps = maxSpeedMps.takeIf { it > 0.0 },
            avgHr = if (hrCount > 0) (hrSum / hrCount).toInt() else null,
            maxHr = maxHr.takeIf { it > 0 },
            avgCadence = if (cadCount > 0) (cadSum / cadCount).toInt() else null,
            maxCadence = maxCad.takeIf { it > 0 },
            ascentM = barometer.totalAscentM,
            descentM = barometer.totalDescentM,
            avgPower = avgPower,
            maxPower = maxPower.takeIf { it > 0 },
            normalizedPower = np,
            intensityFactor = ifVal,
            trainingStress = tss,
            workJoules = workJoules.takeIf { it > 0L }
        )
    }

    private fun defaultRideNameForTime(atMs: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = atMs }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return when {
            hour in 5..10 -> "Morning ride"
            hour in 11..13 -> "Lunch ride"
            hour in 14..16 -> "Afternoon ride"
            hour in 17..20 -> "Evening ride"
            else -> "Night ride"
        }
    }

    private fun buildLocalActivityDetail(
        finished: FinishedRide,
        profile: AthleteProfile,
        debrief: RideDebrief?
    ): JSONObject {
        val recs = finished.records
        val route = JSONArray()
        val gpsRecs = recs.filter { it.lat != null && it.lon != null }
        val routeStep = maxOf(1, (gpsRecs.size + 149) / 150)
        for (i in gpsRecs.indices step routeStep) {
            val r = gpsRecs[i]
            route.put(JSONArray().put(r.lat!!).put(r.lon!!))
        }
        if (gpsRecs.size >= 2 && (gpsRecs.lastIndex % routeStep) != 0) {
            val last = gpsRecs.last()
            route.put(JSONArray().put(last.lat!!).put(last.lon!!))
        }

        val streams = JSONObject()
        fun addStream(key: String, extractor: (RideRecord) -> Double?) {
            val pts = ArrayList<Pair<Int, Double>>()
            for (r in recs) {
                val v = extractor(r) ?: continue
                val tSec = ((r.tMs - finished.startedAtMs) / 1000L).toInt().coerceAtLeast(0)
                pts += Pair(tSec, v)
            }
            if (pts.size < 2) return
            val step = maxOf(1, (pts.size + 119) / 120)
            val arr = JSONArray()
            for (i in pts.indices step step) {
                arr.put(JSONArray().put(pts[i].first).put(pts[i].second))
            }
            if (pts.lastIndex % step != 0) {
                arr.put(JSONArray().put(pts.last().first).put(pts.last().second))
            }
            streams.put(key, arr)
        }
        addStream("heartRate") { it.heartRateBpm?.toDouble() }
        addStream("power") { it.powerWatts?.toDouble() }
        addStream("pace") { it.speedMps?.let { mps -> ((mps * 3.6) * 10.0).roundToInt() / 10.0 } }
        addStream("altitude") { it.altitudeM?.let { alt -> (alt * 10.0).roundToInt() / 10.0 } }
        addStream("cadence") { it.cadenceRpm?.toDouble() }
        addStream("grade") { it.gradePercent?.let { g -> (g * 10.0).roundToInt() / 10.0 } }

        val splitsArr = JSONArray()
        finished.laps.forEachIndexed { idx, lap ->
            splitsArr.put(JSONObject().apply {
                put("number", idx + 1)
                put("seconds", lap.movingSec.roundToInt())
                put("distanceKm", (lap.distanceM / 1000.0 * 100.0).roundToInt() / 100.0)
                lap.avgPower?.let { put("averagePower", it) }
                lap.avgHr?.let { put("averageHr", it) }
            })
        }

        val zonesArr = JSONArray()
        val powerRecs = recs.mapNotNull { it.powerWatts }
        if (powerRecs.size >= 5 && profile.ftpWatts > 0) {
            val ftp = profile.ftpWatts.toDouble()
            val limitsPct = listOf(55, 75, 90, 105, null)
            val names = listOf("Z1 Recovery", "Z2 Endurance", "Z3 Tempo", "Z4 Threshold", "Z5 VO2 Max")
            val counts = IntArray(5)
            for (w in powerRecs) {
                val pct = (w / ftp) * 100.0
                val zi = when {
                    pct <= 55.0 -> 0
                    pct <= 75.0 -> 1
                    pct <= 90.0 -> 2
                    pct <= 105.0 -> 3
                    else -> 4
                }
                counts[zi]++
            }
            val rows = JSONArray()
            for (i in 0..4) {
                val pct = ((counts[i] * 100.0) / powerRecs.size).roundToInt()
                rows.put(JSONObject().apply {
                    put("name", names[i])
                    put("seconds", counts[i])
                    put("percent", pct)
                    limitsPct[i]?.let { put("upper", it) }
                })
            }
            zonesArr.put(JSONObject().apply {
                put("name", "Power")
                put("source", "FTP ${profile.ftpWatts} W")
                put("unit", "% FTP")
                put("zones", rows)
            })
        }
        val hrRecs = recs.mapNotNull { it.heartRateBpm }
        if (hrRecs.size >= 5 && profile.maxHrBpm > 0) {
            val maxHr = profile.maxHrBpm.toDouble()
            val b1 = (maxHr * 0.60).roundToInt()
            val b2 = (maxHr * 0.70).roundToInt()
            val b3 = (maxHr * 0.80).roundToInt()
            val b4 = (maxHr * 0.90).roundToInt()
            val uppers = listOf(b1, b2, b3, b4, null)
            val names = listOf("Z1 Easy", "Z2 Aerobic", "Z3 Tempo", "Z4 Threshold", "Z5 Max")
            val counts = IntArray(5)
            for (h in hrRecs) {
                val zi = when {
                    h <= b1 -> 0
                    h <= b2 -> 1
                    h <= b3 -> 2
                    h <= b4 -> 3
                    else -> 4
                }
                counts[zi]++
            }
            val rows = JSONArray()
            for (i in 0..4) {
                val pct = ((counts[i] * 100.0) / hrRecs.size).roundToInt()
                rows.put(JSONObject().apply {
                    put("name", names[i])
                    put("seconds", counts[i])
                    put("percent", pct)
                    uppers[i]?.let { put("upper", it) }
                })
            }
            zonesArr.put(JSONObject().apply {
                put("name", "Heart rate")
                put("source", "Max HR ${profile.maxHrBpm} bpm")
                put("unit", "bpm")
                put("zones", rows)
            })
        }

        return JSONObject().apply {
            put("subtype", finished.subtype)
            put("paceMode", "speed")
            put("ascentM", finished.totals.ascentM.roundToInt())
            put("route", route)
            put("streams", streams)
            put("splits", splitsArr)
            put("zones", zonesArr)
            debrief?.let { put("debrief", it.toJson()) }
        }
    }

    /** Stops and discards the active ride without writing a FIT file or history entry. */
    fun discardRide() {
        crashDetector.stop()
        if (!isRecording) return
        barometer.setAccumulating(false)
        journal.clear()
        ride = RideState.Idle
        syncLocationSensors()
        lastGpsLoc = null
        lastGpsFixMs = 0L
        activeWorkoutName = null
        activeBrickRunMinutes = null
        activeBrickRunName = null
        activeIntervals = emptyList()
        workoutLaps = WorkoutLaps.None
        autoLap = AutoLap.Off
        batteryNotice = BatteryNotice.None // D11
        records.clear()
        journalFlushedIdx = 0
        clearTrackPreview()
        pauses.clear()
        laps.clear()
        lapStats.reset()
        hrSparkRing.fill(0); hrSparkIdx = 0; hrSparkCount = 0
        elevSparkRing.fill(0f); elevSparkIdx = 0; elevSparkCount = 0
        activeFuelMsg = null
        activeTurnText = null
        crash = CrashAlert.None
        releaseWakeLock()
        emitSnapshot()
    }

    private fun flushJournal(force: Boolean = false) {
        if (!isRecording || startedAtMs <= 0L) return
        val unqueued = records.size - journalFlushedIdx
        // Samples go to flash in batches of ~30 s; a forced flush also syncs the lap/pause meta.
        if (!force && unqueued < JOURNAL_BATCH_SEC) return
        val batch = if (unqueued > 0) records.subList(journalFlushedIdx, records.size).toList() else emptyList()
        journalFlushedIdx = records.size
        journal.appendBatch(
            startedAtMs = startedAtMs,
            workoutName = activeWorkoutName,
            ftpWatts = cachedProfile.ftpWatts,
            newRecords = batch,
            distanceM = distanceM,
            movingSec = movingSec,
            ascentM = barometer.totalAscentM,
            descentM = barometer.totalDescentM,
            pauses = pauses,
            laps = laps,
            force = force
        )
    }

    private fun onGpsFix(loc: Location) {
        // Only between rides: moving the wall clock mid-ride would corrupt the ride's timestamps.
        if (!isRecording) syncClockFromGps(loc)
        if (loc.hasAltitude() && loc.accuracy <= 15f) {
            // First calibration moves the altitude by tens of metres in one step; restart the
            // grade window, or the next 25 m would show a ±25% wall that is not there.
            if (barometer.calibrateFromGps(loc.altitude)) {
                gradeRefAltM = null
                gradeRefDistM = distanceM
            }
        }
        // The camera only embeds telemetry while it is filming, and only a recorded ride needs it.
        if (isRecording && djiRemote.state.recording) {
            djiRemote.pushGpsLocation(loc)
        }
        val nowMs = if (loc.elapsedRealtimeNanos > 0L) {
            loc.elapsedRealtimeNanos / 1_000_000L
        } else {
            System.currentTimeMillis()
        }
        val prev = lastGpsLoc
        val prevMs = lastGpsFixMs
        speedMps = when {
            loc.hasSpeed() -> loc.speed.toDouble()
            // Some receivers report position without speed. Reading that as 0 km/h auto-paused
            // the whole ride, so work it out from the last two positions instead.
            prev != null && nowMs > prevMs && prevMs > 0L ->
                (prev.distanceTo(loc) / ((nowMs - prevMs) / 1000.0)).coerceIn(0.0, 40.0)
            else -> 0.0
        }
        crashDetector.onSpeed(speedMps)
        // C7: only the fixes the idle GPS delivers anyway; nothing asks for more.
        if (!isRecording) watchForForgottenStart(loc, speedMps)

        // [lastGpsLoc] is the anchor distance is measured from. While nothing is being recorded
        // it simply follows the rider, so stopping, pausing or coasting never adds a jump later.
        if (!isAccumulating || prev == null) {
            lastGpsLoc = loc
            lastGpsFixMs = nowMs
            return
        }
        // A poor fix must not become the anchor, or the next good fix measures from a wrong place.
        if (loc.accuracy > 25f) return
        val d = prev.distanceTo(loc).toDouble()
        // Hold the anchor until a full metre has built up. Dropping each sub-metre hop on its own
        // meant a rider grinding up a climb below 3.6 km/h recorded no distance at all.
        if (d < 1.0) return
        lastGpsLoc = loc
        lastGpsFixMs = nowMs

        val dtSec = if (prevMs > 0L) ((nowMs - prevMs) / 1000.0).coerceIn(0.5, 30.0) else 1.0
        val impliedMps = d / dtSec
        if (impliedMps > 38.0 || (speedMps < 0.8 && impliedMps < 1.2)) return

        distanceM += d
        if (speedMps > maxSpeedMps) maxSpeedMps = speedMps
        addTrackCrumb(d, loc)

        val alt = barometer.currentAltitudeM ?: if (loc.hasAltitude()) loc.altitude else null
        if (alt != null) {
            val refAlt = gradeRefAltM
            if (refAlt == null) {
                gradeRefAltM = alt
                gradeRefDistM = distanceM
            } else if (distanceM - gradeRefDistM >= 25.0) {
                val grade = ((alt - refAlt) / (distanceM - gradeRefDistM)) * 100.0
                currentGradePct = grade.coerceIn(-25.0, 25.0)
                gradeRefAltM = alt
                gradeRefDistM = distanceM
            }
        }
    }

    /**
     * Lightweight breadcrumb trail: one point per ~10 m travelled. The distance is summed
     * across fixes; testing a single 1 Hz hop against 10 m only ever passed above 36 km/h.
     */
    private fun addTrackCrumb(d: Double, loc: Location) {
        distSinceCrumbM += d
        if (trackPreview.isEmpty() || distSinceCrumbM >= 10.0) {
            distSinceCrumbM = 0.0
            trackPreview += Pair(loc.latitude, loc.longitude)
            if (trackPreview.size > 1200) trackPreview.removeAt(0)
            trackPreviewVersion++
        }
    }

    // ── "Forgot to start?" ────────────────────────────────────────────────────

    /** A fix's time on the elapsedRealtime clock, which the wall-clock setting cannot move (C10). */
    private fun fixAtMs(loc: Location): Long =
        if (loc.elapsedRealtimeNanos > 0L) loc.elapsedRealtimeNanos / 1_000_000L else SystemClock.elapsedRealtime()

    /** Wall-clock time of a moment on the elapsedRealtime clock, as of now. */
    private fun wallTimeOf(atMs: Long): Long = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - atMs)

    /** Keeps the idle fix buffer and moves the watcher on. Called for every fix while no ride exists. */
    private fun watchForForgottenStart(loc: Location, speed: Double) {
        if (sensorPower == SensorPower.STANDBY) return // C6
        if (store.selectedRideType == RideSubtype.INDOOR.key) {
            // C5: never indoors. A dismissal is left alone; an offer goes.
            idleFixes.clear()
            if (startWatch is StartWatch.Offered) setStartWatch(StartWatch.Watching)
            return
        }
        if (loc.accuracy > FTS_USABLE_ACCURACY_M) return // C2
        val at = fixAtMs(loc)
        val last = idleFixes.lastOrNull()
        if (last != null && at <= last.atMs) return // C3: a repeat or an older fix
        // C3: one fix per second, the newest, so "60 of 75 seconds" counts seconds, not fixes.
        if (last != null && at / 1000L == last.atMs / 1000L) idleFixes.removeLast()
        val alt = barometer.currentAltitudeM ?: if (loc.hasAltitude()) loc.altitude else null
        idleFixes.addLast(IdleFix(loc, at, speed, alt))
        while (idleFixes.first().atMs < at - FTS_BUFFER_MS) idleFixes.removeFirst() // C8

        val next = when (val s = startWatch) {
            is StartWatch.Watching ->
                if (ridingSeen(at)) StartWatch.Offered(sinceAtMs = at, fromAtMs = ridingBeganAtMs()) else s
            is StartWatch.Offered -> when {
                stoppedForMs(at) >= FTS_STOP_MS -> StartWatch.Watching // C16
                // C15: what can be kept starts no earlier than the oldest fix still buffered.
                else -> s.copy(fromAtMs = maxOf(s.fromAtMs, idleFixes.first().atMs))
            }
            is StartWatch.Dismissed -> when {
                at - s.lastFixAtMs >= FTS_FORGET_MS -> StartWatch.Watching // C19
                // C18: 15 minutes, then a 2-minute stop that lies wholly after them.
                at - FTS_STOP_MS >= s.untilAtMs && stoppedForMs(at) >= FTS_STOP_MS -> StartWatch.Watching
                else -> s.copy(lastFixAtMs = at)
            }
        }
        setStartWatch(next)
    }

    /** The one place [startWatch] changes. A change the rider can see is shown at once. */
    private fun setStartWatch(next: StartWatch) {
        if (next == startWatch) return
        val visibleChange = (next is StartWatch.Offered) != (startWatch is StartWatch.Offered)
        startWatch = next
        if (visibleChange) emitSnapshot()
    }

    /** C1, C2: at least 60 separate seconds of the last 75 at riding speed (and not vehicle speed). */
    private fun ridingSeen(nowAtMs: Long): Boolean {
        var riding = 0
        for (f in idleFixes) {
            if (f.atMs > nowAtMs - FTS_WINDOW_MS && f.speedMps >= FTS_RIDING_MPS && f.speedMps <= FTS_VEHICLE_MPS) riding++
        }
        return riding >= FTS_RIDING_SEC
    }

    /**
     * How long the rider has been still (every fix under 1 m/s) up to [nowAtMs], counting only
     * stretches GPS actually saw: a gap of more than [FTS_MAX_GAP_MS] ends the count (C18).
     */
    private fun stoppedForMs(nowAtMs: Long): Long {
        var earliest = nowAtMs
        var newer: IdleFix? = null
        for (i in idleFixes.indices.reversed()) {
            val f = idleFixes[i]
            if (f.speedMps >= FTS_STILL_MPS) break
            if (newer != null && newer.atMs - f.atMs > FTS_MAX_GAP_MS) break
            if (newer == null && nowAtMs - f.atMs > FTS_MAX_GAP_MS) break
            earliest = f.atMs
            newer = f
        }
        return nowAtMs - earliest
    }

    /**
     * C20: the riding began at the first moving fix after the last stop of [FTS_START_STILL_MS] or
     * more, or after the last GPS gap, or at the oldest fix kept. Walks back from the newest fix;
     * a stop at the newest end (the rider halted just now) is stepped over, not taken as the start.
     */
    private fun ridingBeganAtMs(): Long {
        var startAtMs: Long? = null
        var stillNewestAtMs: Long? = null
        for (i in idleFixes.indices.reversed()) {
            val f = idleFixes[i]
            if (i < idleFixes.lastIndex && idleFixes[i + 1].atMs - f.atMs > FTS_MAX_GAP_MS) break
            if (f.speedMps >= FTS_STILL_MPS) {
                startAtMs = f.atMs
                stillNewestAtMs = null
            } else if (startAtMs != null) {
                val since = stillNewestAtMs ?: f.atMs
                stillNewestAtMs = since
                if (since - f.atMs >= FTS_START_STILL_MS) break
            }
        }
        return startAtMs ?: idleFixes.last().atMs
    }

    /**
     * Starts the ride the rider forgot to start, the same way the Start button does (selected
     * route and ride type, no workout), keeping the riding seen since it began. Returns false,
     * and starts nothing, when there is no offer open (it was just withdrawn) or a ride exists (C17).
     */
    fun acceptForgottenStart(): Boolean {
        val offer = startWatch as? StartWatch.Offered ?: return false
        if (isRecording || store.selectedRideType == RideSubtype.INDOOR.key) return false
        // C9, C10: wall times worked out once, now, from the monotonic clock; then only fixes in
        // strictly later FIT seconds, and none in the current second, so the first live sample
        // (a second from now) is later still.
        val nowWall = System.currentTimeMillis()
        val wallOffsetMs = nowWall - SystemClock.elapsedRealtime()
        val nowWallSec = nowWall / 1000L
        val backfill = ArrayList<Pair<IdleFix, Long>>()
        for (f in idleFixes) {
            if (f.atMs < offer.fromAtMs) continue
            val wall = f.atMs + wallOffsetMs
            val sec = wall / 1000L
            if (sec >= nowWallSec) continue
            val prevSec = backfill.lastOrNull()?.second?.div(1000L)
            if (prevSec != null && sec <= prevSec) continue
            backfill += Pair(f, wall)
        }
        val courseId = store.selectedCourseId
        val course = courseId?.let { id -> store.loadCourses().firstOrNull { it.id == id } }
        beginRide(workout = null, course = course, rideSubtype = store.selectedRideType, backfill = backfill)
        return isRecording
    }

    /** The rider said no: not again for 15 minutes, nor until they have stopped for 2 minutes after that (C18). */
    fun dismissForgottenStart() {
        if (startWatch !is StartWatch.Offered) return
        val now = SystemClock.elapsedRealtime()
        setStartWatch(StartWatch.Dismissed(untilAtMs = now + FTS_DISMISS_MS, lastFixAtMs = idleFixes.lastOrNull()?.atMs ?: now))
    }

    /**
     * Turns the buffered fixes into the ride's first records, as if it had been recording all
     * along (GPS data only, C21). Called by [beginRide] after it has reset the ride.
     */
    private fun replayForgottenStart(backfill: List<Pair<IdleFix, Long>>) {
        startedAtMs = backfill.first().second // C9: the ride starts at the first buffered fix
        lapStartMs = startedAtMs
        var anchor = backfill.first().first
        for ((i, pair) in backfill.withIndex()) {
            val (f, wall) = pair
            if (i > 0) {
                // C11: the same filters as live riding in [onGpsFix].
                val d = anchor.loc.distanceTo(f.loc).toDouble()
                if (d >= 1.0) {
                    val dtSec = ((f.atMs - anchor.atMs) / 1000.0).coerceIn(0.5, 30.0)
                    val impliedMps = d / dtSec
                    anchor = f
                    if (!(impliedMps > 38.0 || (f.speedMps < 0.8 && impliedMps < 1.2))) {
                        distanceM += d
                        if (f.speedMps > maxSpeedMps) maxSpeedMps = f.speedMps
                        addTrackCrumb(d, f.loc)
                    }
                }
            }
            if (trackPreview.isEmpty()) addTrackCrumb(0.0, f.loc)
            // C12: one record and one moving second per buffered second, in the lap's totals too.
            movingSec++
            lapStats.add(f.loc.latitude, f.loc.longitude, f.speedMps, null, null, null)
            records += RideRecord(
                tMs = wall,
                lat = f.loc.latitude,
                lon = f.loc.longitude,
                distanceM = distanceM,
                speedMps = f.speedMps,
                altitudeM = f.altitudeM,
                gradePercent = null,
                heartRateBpm = null,
                cadenceRpm = null,
                powerWatts = null
            )
        }
        // C11: the first live fix measures from the last buffered one, so nothing is lost at the join.
        lastGpsLoc = anchor.loc
        lastGpsFixMs = if (anchor.loc.elapsedRealtimeNanos > 0L) anchor.loc.elapsedRealtimeNanos / 1_000_000L else 0L
        // C13: the grade window starts here, not at distance 0 with today's altitude.
        gradeRefDistM = distanceM
    }

    /**
     * Sets the wall clock from a GPS fix until it has agreed with GPS once since the last wake.
     * After that, every later fix would only repeat the same checks for nothing. [ClockDiscipline]
     * is a quiet no-op on a unit that is not Device Owner, so a try is also limited to one per 30 s.
     */
    private fun syncClockFromGps(loc: Location) {
        if (clockSync == ClockSync.DONE) return
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs < nextClockTryMs) return
        nextClockTryMs = nowMs + 30_000L
        com.formendurance.headunit.device.ClockDiscipline.syncFromGps(this, loc)
        // Agreement is judged here, after the call, so it covers both "was already right" and "just set".
        val ageMs = if (loc.elapsedRealtimeNanos > 0L) {
            (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        } else 0L
        val plausible = loc.time >= 1_704_067_200_000L // before 2024: the receiver has no real time yet
        if (plausible && ageMs in 0..2_000L && kotlin.math.abs(loc.time + ageMs - System.currentTimeMillis()) <= 2_000L) {
            clockSync = ClockSync.DONE
        }
    }

    private fun tick1Hz() {
        djiRemote.tickOneSecond(if (isRecording) 1 else 2)

        // Location permission may be granted after the service starts, a long pause may have
        // switched GPS off, and a wake may still be holding it: keep GPS and the barometer in line
        // with the ride (a no-op once they are, and while sensors are in standby).
        syncLocationSensors()
        // With no fix for 3 s the last road speed is no longer true: without this a rider who
        // walked into a cafe kept "riding" at their last speed on screen and in the file.
        if (!gps.hasFreshFix(3_000L)) speedMps = 0.0
        if (activeFuelMsg != null) activeFuelMsg = fuelEngine.currentAlert()?.message

        // Crash SOS: 30-second cancellable countdown, then the SOS goes to form-mobile, which
        // contacts the emergency contact. With no phone linked it keeps retrying every second
        // and says so on screen, rather than claiming an SOS that never left the device.
        when (val c = crash) {
            is CrashAlert.None, is CrashAlert.SosSent -> Unit
            is CrashAlert.Countdown -> {
                val left = c.secondsLeft - 1
                if (left > 0) {
                    crash = CrashAlert.Countdown(left)
                    if (left <= 5) audioCues.radarAlert(true)
                } else {
                    crash = if (dispatchCrashSos()) CrashAlert.SosSent else CrashAlert.SosWaitingForPhone
                }
            }
            is CrashAlert.SosWaitingForPhone -> {
                if (dispatchCrashSos()) crash = CrashAlert.SosSent
            }
        }

        val pwr = bleSensors.activePower()
        val hr = bleSensors.activeHeartRate()
        val cad = bleSensors.activeCadence()
        val radar = bleSensors.activeRadarTargets()

        // Radar audio alerts
        if (isRecording) {
            val hasThreat = radar.isNotEmpty()
            if (hasThreat && !hadRadarThreat) {
                audioCues.radarAlert(radar.any { it.threatLevel >= 2 })
            } else if (!hasThreat && hadRadarThreat) {
                audioCues.radarClear()
            }
            hadRadarThreat = hasThreat
        }

        if (pwr != null) {
            power3sWindow.addLast(pwr)
            if (power3sWindow.size > 3) power3sWindow.removeFirst()
        } else {
            // No fresh reading: drop the window, or the 3 s figure freezes on the last values
            // for as long as the power meter stays silent.
            power3sWindow.clear()
        }

        val r = ride
        val autoEvaluated = r is RideState.Moving || (r is RideState.Stopped && r.reason == StopReason.AUTO)
        if (autoEvaluated) {
            val auto = if (activeRideSubtype == RideSubtype.INDOOR.key) {
                // Indoors GPS speed means nothing: go by power alone, and never auto-pause a
                // rider who has no power meter (a locked GPS reading 0 km/h used to pause them
                // for the whole session). Once a meter has reported on this ride, silence from
                // it means the rider has stopped and the meter has gone to sleep.
                (pwr != null || powerCount > 0) &&
                    analytics.updateAutoPause(0.0, pwr ?: 0, cad, RideAnalyticsEngine.GpsFix.LOCKED)
            } else {
                val fix = when {
                    gps.isLocked -> RideAnalyticsEngine.GpsFix.LOCKED
                    gps.hasFreshFix(10_000L) -> RideAnalyticsEngine.GpsFix.WEAK
                    else -> RideAnalyticsEngine.GpsFix.LOST
                }
                analytics.updateAutoPause(speedMps, pwr, cad, fix)
            }
            if (auto && r is RideState.Moving) changeStop(StopReason.AUTO, System.currentTimeMillis())
            else if (!auto && r is RideState.Stopped) changeStop(null, System.currentTimeMillis())
        }
        barometer.setAccumulating(isAccumulating)
        if (isRecording && wakeLock?.isHeld != true) acquireWakeLock()

        if (isAccumulating) {
            movingSec++
            // A6: steps move on recorded seconds only, as this whole block does.
            val stepLapTrigger = advanceWorkout()

            // Only a current fix says where the rider is; an old one would pin them to the
            // place they lost signal.
            val loc = gps.lastLocation?.takeIf { gps.hasFreshFix(5_000L) }
            val alt = barometer.currentAltitudeM ?: loc?.takeIf { it.hasAltitude() }?.altitude
            analytics.tick1Hz(pwr, alt, currentGradePct)
            lastClimbPro = climbProEngine.updatePosition(loc?.latitude, loc?.longitude, distanceM)

            // Eat / Drink fueling reminder
            val prevFuel = activeFuelMsg
            val fuel = fuelEngine.tick(movingSec, (workJoules / 1000L).toInt())
            activeFuelMsg = fuel?.message
            if (activeFuelMsg != null && prevFuel == null) audioCues.fuelReminder()

            // Offline Turn-by-Turn GPX cues
            val (turn, isNewTurn) = if (climbProEngine.isOnCourse) {
                turnCueEngine.check(climbProEngine.lastCourseDistanceM)
            } else {
                Pair(null, false)
            }
            activeTurnText = turn?.let { "${it.direction} IN ${it.distanceAwayM} m" }
            if (isNewTurn) audioCues.turnAlert()

            if (pwr != null) {
                powerSum += pwr; powerCount++
                if (pwr > maxPower) maxPower = pwr
                workJoules += pwr.toLong()

                power30sWindow.addLast(pwr)
                if (power30sWindow.size > 30) power30sWindow.removeFirst()
                if (power30sWindow.size == 30) {
                    val avg30 = power30sWindow.average()
                    npFourthSum += avg30.pow(4.0)
                    npSampleCount++
                }
            }
            if (hr != null) {
                hrSum += hr; hrCount++; if (hr > maxHr) maxHr = hr
                hrSparkRing[hrSparkIdx] = hr
                hrSparkIdx = (hrSparkIdx + 1) % hrSparkRing.size
                if (hrSparkCount < hrSparkRing.size) hrSparkCount++
            }
            if (alt != null) {
                elevSparkRing[elevSparkIdx] = alt.toFloat()
                elevSparkIdx = (elevSparkIdx + 1) % elevSparkRing.size
                if (elevSparkCount < elevSparkRing.size) elevSparkCount++
            }
            if (cad != null) { cadSum += cad; cadCount++; if (cad > maxCad) maxCad = cad }

            lapStats.add(loc?.latitude, loc?.longitude, speedMps, pwr, hr, cad)
            val sampleMs = System.currentTimeMillis()
            records += RideRecord(
                tMs = sampleMs,
                lat = loc?.latitude,
                lon = loc?.longitude,
                distanceM = distanceM,
                speedMps = speedMps,
                altitudeM = alt,
                gradePercent = currentGradePct,
                heartRateBpm = hr,
                cadenceRpm = cad,
                powerWatts = pwr,
                leftPercent = bleSensors.leftBalancePct
            )
            // A2, B6: a step or auto-lap closes after this second's sample, so it belongs to the
            // lap that is ending and each step lap holds exactly its step's seconds.
            val lapTrigger = stepLapTrigger ?: autoLapDue()
            if (lapTrigger != null) {
                closeCurrentLap(sampleMs, lapTrigger)
                flushJournal(force = true) // A9, B9: the lap reaches the crash journal now
            } else {
                flushJournal()
            }
        } else if (isRecording) {
            // Stopped (paused, auto-paused or on the summary): the W' tank keeps refilling at
            // zero power. This adds no moving time and no work.
            analytics.recoverWhileStopped()
        }
        if (isRecording) checkSensorBatteries()
        emitSnapshot()
    }

    private fun dispatchCrashSos(): Boolean {
        val loc = gps.lastLocation
        return onCrashSosFire?.invoke(loc?.latitude, loc?.longitude) == true
    }

    fun getLiveLapItems(): List<LiveLapItem> {
        if (!isRecording) return emptyList()
        val out = ArrayList<LiveLapItem>(laps.size + 1)
        laps.forEachIndexed { idx, lap ->
            out += LiveLapItem(number = idx + 1, isCurrent = false, lap = lap)
        }
        val currentLap = buildLiveLap(System.currentTimeMillis())
        out += LiveLapItem(number = laps.size + 1, isCurrent = true, lap = currentLap)
        return out
    }

    /**
     * The lap in progress, from [lapStats] instead of a pass over every sample of the lap. It must
     * give exactly what [buildLapFromSlice] gives for the same samples; that one stays for closing
     * a lap and finishing, where the result is saved.
     */
    private fun buildLiveLap(endMs: Long): RideLap {
        val st = lapStats
        val lapDist = (distanceM - lapStartDistM).coerceAtLeast(0.0)
        val lapMov = st.count.toDouble()
        return RideLap(
            startMs = lapStartMs, endMs = endMs,
            startLat = st.startLat, startLon = st.startLon,
            endLat = st.endLat, endLon = st.endLon,
            elapsedSec = ((endMs - lapStartMs) / 1000.0).coerceAtLeast(0.0),
            movingSec = lapMov, distanceM = lapDist,
            avgSpeedMps = if (lapMov > 0.0) lapDist / lapMov else 0.0,
            maxSpeedMps = st.maxSpeed,
            avgHr = if (st.hrCount > 0) (st.hrSum.toDouble() / st.hrCount).roundToInt() else null,
            maxHr = if (st.hrCount > 0) st.hrMax else null,
            avgCadence = if (st.cadCount > 0) (st.cadSum.toDouble() / st.cadCount).roundToInt() else null,
            maxCadence = if (st.cadCount > 0) st.cadMax else null,
            ascentM = (barometer.totalAscentM - lapStartAscentM).coerceAtLeast(0.0),
            descentM = (barometer.totalDescentM - lapStartDescentM).coerceAtLeast(0.0),
            avgPower = if (st.pwrCount > 0) (st.pwrSum.toDouble() / st.pwrCount).roundToInt() else null,
            maxPower = if (st.pwrCount > 0) st.pwrMax else null,
            normalizedPower = st.normalizedPower(),
            workJoules = if (st.pwrCount > 0) st.pwrSum else null,
            trigger = 0
        )
    }

    private fun computeLapNormalizedPower(pwrs: List<Int>): Int? {
        if (pwrs.isEmpty()) return null
        if (pwrs.size < 30) return pwrs.average().roundToInt()
        var windowSum = 0.0
        for (i in 0 until 30) windowSum += pwrs[i]
        var fourthSum = (windowSum / 30.0).pow(4.0)
        var count = 1
        for (i in 30 until pwrs.size) {
            windowSum += pwrs[i] - pwrs[i - 30]
            fourthSum += (windowSum / 30.0).pow(4.0)
            count++
        }
        return (fourthSum / count).pow(0.25).roundToInt()
    }

    private fun buildLapFromSlice(endMs: Long, trigger: Int): RideLap {
        val slice = if (lapStartRecordIdx < records.size) {
            records.subList(lapStartRecordIdx, records.size).toList()
        } else emptyList()
        val pwrs = slice.mapNotNull { it.powerWatts }
        val hrs = slice.mapNotNull { it.heartRateBpm }
        val cads = slice.mapNotNull { it.cadenceRpm }
        val spds = slice.mapNotNull { it.speedMps }
        val lapDist = (distanceM - lapStartDistM).coerceAtLeast(0.0)
        val lapMov = slice.size.toDouble()
        val avgPwr = if (pwrs.isNotEmpty()) pwrs.average().roundToInt() else null

        return RideLap(
            startMs = lapStartMs, endMs = endMs,
            startLat = slice.firstOrNull { it.lat != null }?.lat,
            startLon = slice.firstOrNull { it.lon != null }?.lon,
            endLat = slice.lastOrNull { it.lat != null }?.lat,
            endLon = slice.lastOrNull { it.lon != null }?.lon,
            elapsedSec = ((endMs - lapStartMs) / 1000.0).coerceAtLeast(0.0),
            movingSec = lapMov, distanceM = lapDist,
            avgSpeedMps = if (lapMov > 0.0) lapDist / lapMov else 0.0,
            maxSpeedMps = spds.maxOrNull(),
            avgHr = if (hrs.isNotEmpty()) hrs.average().roundToInt() else null,
            maxHr = hrs.maxOrNull(),
            avgCadence = if (cads.isNotEmpty()) cads.average().roundToInt() else null,
            maxCadence = cads.maxOrNull(),
            ascentM = (barometer.totalAscentM - lapStartAscentM).coerceAtLeast(0.0),
            descentM = (barometer.totalDescentM - lapStartDescentM).coerceAtLeast(0.0),
            avgPower = avgPwr,
            maxPower = pwrs.maxOrNull(),
            normalizedPower = computeLapNormalizedPower(pwrs),
            workJoules = if (pwrs.isNotEmpty()) pwrs.sum().toLong() else null,
            trigger = trigger
        )
    }

    private fun closeCurrentLap(endMs: Long, trigger: Int) {
        laps += buildLapFromSlice(endMs, trigger)
        lapStartMs = endMs; lapStartRecordIdx = records.size
        lapStartDistM = distanceM
        lapStartAscentM = barometer.totalAscentM
        lapStartDescentM = barometer.totalDescentM
        lapStats.reset()
    }

    /**
     * Moves the workout on by one recorded second, plays the step cues, and says when a step has
     * just ended so the tick closes its lap (FIT lap_trigger time, A10). Null on a free ride and
     * once the workout is over (A3, A4).
     */
    private fun advanceWorkout(): Int? {
        val at = workoutLaps as? WorkoutLaps.InStep ?: return null
        workoutElapsedSec++
        val wp = buildWorkoutProgress() ?: return null
        if (wp.finished) {
            // A3: the last step closes its lap here, once (A4); riding on is the next lap.
            workoutLaps = WorkoutLaps.Done
            return LAP_TRIGGER_TIME
        }
        if (wp.stepRemainingSec in 1..3) audioCues.intervalCountdown()
        // A8: a jump over zero-length steps is still one step change and one lap.
        if (wp.currentIndex == at.index) return null
        workoutLaps = WorkoutLaps.InStep(wp.currentIndex)
        val phase = wp.current?.phase?.lowercase() ?: ""
        if (phase == "recovery" || phase == "cooldown" || phase == "rest") {
            audioCues.intervalStartRecovery()
        } else {
            audioCues.intervalStartWork()
        }
        return LAP_TRIGGER_TIME
    }

    /**
     * Auto-lap for the ride in progress from [km]. Off on any ride with a workout, also once the
     * workout is over (B2). The next lap is at the next multiple above the distance ridden so
     * far, so turning it on mid-ride never cuts laps for multiples already passed (B7).
     */
    private fun autoLapFor(km: Int): AutoLap {
        if (km <= 0 || workoutLaps !is WorkoutLaps.None) return AutoLap.Off
        val stepM = km * 1000.0
        return AutoLap.Every(stepM, nextMultipleAbove(distanceM, stepM))
    }

    private fun nextMultipleAbove(distM: Double, stepM: Double): Double = (floor(distM / stepM) + 1.0) * stepM

    /**
     * Distance lap due this second (FIT lap_trigger distance, B10), or null. A manual lap does
     * not touch the grid (B3). A jump past several multiples cuts one lap and moves on to the
     * next multiple above the distance (B4). Only called for a recorded second (B5).
     */
    private fun autoLapDue(): Int? {
        val a = autoLap as? AutoLap.Every ?: return null
        if (distanceM < a.nextAtM) return null
        autoLap = a.copy(nextAtM = nextMultipleAbove(distanceM, a.stepM))
        return LAP_TRIGGER_DISTANCE
    }

    /** The rider's auto-lap distance in km, one of [LocalStore.autoLapKmChoices]; 0 is off. */
    val autoLapKm: Int get() = store.autoLapKm

    /** Changes the auto-lap distance. Applies to the ride in progress from its current distance (B7). */
    fun setAutoLapKm(km: Int) {
        store.autoLapKm = km // B1: anything but 0, 1, 5 or 10 is stored as off
        if (isRecording) autoLap = autoLapFor(store.autoLapKm)
        emitSnapshot()
    }

    /**
     * D9: the first time a sensor's battery is at or below [LOW_SENSOR_BATTERY_PCT] on this ride
     * (at the start, or when it drops), one line lists every low sensor, lowest first. Each role
     * warns once per ride. The line shows for [BATTERY_NOTICE_MS] (D10).
     */
    private fun checkSensorBatteries() {
        val now = System.currentTimeMillis()
        val low = bleSensors.batteryLevels.filter { it.value <= LOW_SENSOR_BATTERY_PCT }
        if (low.keys.any { it !in batteryWarnedRoles }) {
            batteryWarnedRoles += low.keys
            val text = low.entries.sortedBy { it.value }.joinToString(" · ") { "${it.key.label} ${it.value} %" }
            batteryNotice = BatteryNotice.Showing(text, now + BATTERY_NOTICE_MS)
        } else {
            val n = batteryNotice
            if (n is BatteryNotice.Showing && now >= n.untilMs) batteryNotice = BatteryNotice.None
        }
    }

    private fun computeNormalizedPower(): Int? =
        if (npSampleCount == 0) null else (npFourthSum / npSampleCount).pow(0.25).toInt()

    /**
     * Where the rider is in the workout. The tick and the snapshot both ask once a second, so the
     * answer is kept until the workout, its name or the elapsed second changes, and the total
     * length is added up once per workout rather than once per call.
     */
    private fun buildWorkoutProgress(): WorkoutProgress? {
        val name = activeWorkoutName ?: return null
        val intervals = activeIntervals
        if (intervals.isEmpty()) return null
        val memo = workoutMemo
        if (memo.intervals === intervals && memo.name == name && memo.elapsedSec == workoutElapsedSec) return memo.value
        if (memo.intervals !== intervals) {
            memo.intervals = intervals
            memo.totalSec = intervals.sumOf { it.durationSec }
        }
        val totalDur = memo.totalSec
        var result: WorkoutProgress? = null
        var acc = 0
        for (i in intervals.indices) {
            val d = intervals[i].durationSec
            if (workoutElapsedSec < acc + d) {
                val stepElapsed = workoutElapsedSec - acc
                result = WorkoutProgress(name, intervals, i, stepElapsed, d - stepElapsed, workoutElapsedSec, totalDur, false)
                break
            }
            acc += d
        }
        if (result == null) {
            result = WorkoutProgress(name, intervals, intervals.lastIndex, 0, 0, totalDur, totalDur, true)
        }
        memo.name = name
        memo.elapsedSec = workoutElapsedSec
        memo.value = result
        return result
    }

    private fun readBatteryPercent(): Int {
        val now = System.currentTimeMillis()
        if (now - lastBatteryReadMs < 30_000L) return cachedBatteryPct
        lastBatteryReadMs = now
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return cachedBatteryPct
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, cachedBatteryPct)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        cachedBatteryPct = (level * 100) / scale
        return cachedBatteryPct
    }

    private fun emitSnapshot() {
        lastSnapshotAtMs = SystemClock.uptimeMillis()
        val djiNow = djiRemote.state
        djiShown = djiNow
        val profile = cachedProfile
        val p3 = if (power3sWindow.isNotEmpty()) power3sWindow.average().toInt() else null
        val np = computeNormalizedPower()
        val ifVal = if (np != null && profile.ftpWatts > 0) np.toDouble() / profile.ftpWatts else null
        val tssVal = if (np != null && ifVal != null && movingSec > 0) (movingSec * np * ifVal) / (profile.ftpWatts * 36.0) else null

        onSnapshot?.invoke(
            LiveRideSnapshot(
                phase = when (val r = ride) {
                    is RideState.Idle -> RidePhase.IDLE
                    is RideState.Moving -> RidePhase.RECORDING
                    is RideState.Stopped -> if (r.reason == StopReason.AUTO) RidePhase.AUTO_PAUSED else RidePhase.PAUSED
                    is RideState.Finishing -> RidePhase.PAUSED
                },
                crash = crash,
                movingSec = movingSec,
                elapsedSec = if (isRecording) ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt() else 0,
                distanceM = distanceM,
                speedKmh = speedMps * 3.6,
                avgSpeedKmh = if (movingSec > 0) (distanceM / movingSec) * 3.6 else 0.0,
                powerWatts = bleSensors.activePower(),
                power3sWatts = p3,
                avgPowerWatts = if (powerCount > 0) (powerSum / powerCount).toInt() else null,
                maxPowerWatts = maxPower.takeIf { it > 0 },
                normalizedPowerWatts = np,
                intensityFactor = ifVal,
                tss = tssVal,
                workKj = (workJoules / 1000L).toInt(),
                wBalPercent = analytics.wBalPercent,
                wPerKg = analytics.wattsPerKg(p3),
                leftBalancePct = bleSensors.leftBalancePct,
                ftpWatts = profile.ftpWatts,
                heartRateBpm = bleSensors.activeHeartRate(),
                avgHrBpm = if (hrCount > 0) (hrSum / hrCount).toInt() else null,
                maxHrBpm = maxHr.takeIf { it > 0 },
                cadenceRpm = bleSensors.activeCadence(),
                avgCadenceRpm = if (cadCount > 0) (cadSum / cadCount).toInt() else null,
                altitudeM = barometer.currentAltitudeM ?: gps.lastLocation?.takeIf { it.hasAltitude() }?.altitude,
                gradePercent = currentGradePct,
                ascentM = barometer.totalAscentM,
                isClimbing = analytics.isClimbing,
                climbAscentM = analytics.climbAscentM,
                liveVamMph = analytics.liveVamMph,
                lapCount = laps.size + 1,
                offCourseMeters = if (isRecording) climbProEngine.offCourseMeters else null,
                currentLap = if (isRecording) buildLiveLap(System.currentTimeMillis()) else null,
                lastLap = laps.lastOrNull(),
                gpsLocked = gps.isLocked,
                hrConnected = bleSensors.isHrConnected,
                powerConnected = bleSensors.isPowerConnected,
                radarConnected = bleSensors.isRadarConnected,
                radarTargets = bleSensors.activeRadarTargets(),
                djiState = djiNow,
                // No ride, no workout: skip the lookup rather than build it for nothing.
                workoutProgress = if (isRecording) buildWorkoutProgress() else null,
                climbPro = lastClimbPro,
                fuelAlertMessage = activeFuelMsg,
                upcomingTurnText = activeTurnText,
                courseTrack = if (isRecording) activeCourseCoords else emptyList(),
                route = buildRouteProgress(),
                powerSparkline = analytics.getPowerSparkline(),
                hrSparkline = getHrSparkline(),
                elevationSparkline = getElevationSparkline(),
                trackPreview = trackPreviewSnapshot(),
                batteryPercent = readBatteryPercent(),
                // C4: never anything but None while a ride exists, summary included.
                startPrompt = if (isRecording) StartPrompt.None else when (val s = startWatch) {
                    is StartWatch.Watching -> StartPrompt.None
                    is StartWatch.Offered -> StartPrompt.Offered(sinceMs = wallTimeOf(s.sinceAtMs), bufferedFromMs = wallTimeOf(s.fromAtMs))
                    is StartWatch.Dismissed -> StartPrompt.Dismissed(untilMs = wallTimeOf(s.untilAtMs))
                },
                sensorBatteries = bleSensors.batteryLevels,
                sensorBatteryWarning = if (isRecording) (batteryNotice as? BatteryNotice.Showing)?.text else null
            )
        )
    }

    private fun clearTrackPreview() {
        trackPreview.clear()
        trackPreviewVersion++
    }

    /** A copy of the breadcrumb trail for the snapshot, made again only after the trail has changed. */
    private fun trackPreviewSnapshot(): List<Pair<Double, Double>> {
        if (trackPreviewCopyVersion != trackPreviewVersion) {
            trackPreviewCopy = trackPreview.toList()
            trackPreviewCopyVersion = trackPreviewVersion
        }
        return trackPreviewCopy
    }

    // The camera reports many small changes; the screen only needs the ones it shows, and at
    // most once a second (the 1 Hz loop publishes a snapshot with the camera state anyway).
    private var djiShown: DjiCameraState? = null
    private var lastSnapshotAtMs = 0L
    private val djiEmitRunnable = Runnable { if (djiRemote.state != djiShown) emitSnapshot() }

    private fun onDjiStateChanged(next: DjiCameraState) {
        if (next == djiShown) return
        val sinceLast = SystemClock.uptimeMillis() - lastSnapshotAtMs
        handler.removeCallbacks(djiEmitRunnable)
        if (sinceLast >= 1_000L) emitSnapshot() else handler.postDelayed(djiEmitRunnable, 1_000L - sinceLast)
    }

    private fun getHrSparkline(): IntArray {
        val out = IntArray(hrSparkCount)
        val start = if (hrSparkCount < hrSparkRing.size) 0 else hrSparkIdx
        for (i in 0 until hrSparkCount) {
            out[i] = hrSparkRing[(start + i) % hrSparkRing.size]
        }
        return out
    }

    private fun getElevationSparkline(): FloatArray {
        val out = FloatArray(elevSparkCount)
        val start = if (elevSparkCount < elevSparkRing.size) 0 else elevSparkIdx
        for (i in 0 until elevSparkCount) {
            out[i] = elevSparkRing[(start + i) % elevSparkRing.size]
        }
        return out
    }

    private fun startForegroundNotification() {
        val channelId = "form_headunit_ride"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(channelId, "Ride Recording", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("Form Head Unit")
            .setContentText("Sensors active")
            .setSmallIcon(com.formendurance.headunit.R.drawable.ic_stat_form)
            .setColor(com.formendurance.headunit.ui.FormTheme.DOT_ACCENT)
            .build()
        startForeground(1, notif)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "form:headunit_ride").apply {
            acquire(16 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    /** Memo for [buildWorkoutProgress]. */
    private class WorkoutProgressMemo {
        var intervals: List<FlatInterval>? = null
        var name: String? = null
        var elapsedSec = -1
        var totalSec = 0
        var value: WorkoutProgress? = null
    }

    /**
     * Totals of the samples of the lap in progress, added to once per recorded second. Gives the
     * same numbers as averaging, maxing and normalising the lap's samples afterwards: sums of
     * whole numbers are exact, and the normalised-power window is advanced with the same
     * additions in the same order.
     */
    private class LapStats {
        var count = 0
        var startLat: Double? = null; var startLon: Double? = null
        var endLat: Double? = null; var endLon: Double? = null
        var maxSpeed: Double? = null
        var pwrCount = 0; var pwrSum = 0L; var pwrMax = 0
        var hrCount = 0; var hrSum = 0L; var hrMax = 0
        var cadCount = 0; var cadSum = 0L; var cadMax = 0
        private val npWindow = IntArray(30)
        private var npWindowSum = 0.0
        private var npFourthSum = 0.0
        private var npWindows = 0

        fun reset() {
            count = 0
            startLat = null; startLon = null; endLat = null; endLon = null
            maxSpeed = null
            pwrCount = 0; pwrSum = 0L; pwrMax = 0
            hrCount = 0; hrSum = 0L; hrMax = 0
            cadCount = 0; cadSum = 0L; cadMax = 0
            npWindowSum = 0.0; npFourthSum = 0.0; npWindows = 0
        }

        fun add(lat: Double?, lon: Double?, speed: Double, pwr: Int?, hr: Int?, cad: Int?) {
            count++
            if (lat != null) { if (startLat == null) startLat = lat; endLat = lat }
            if (lon != null) { if (startLon == null) startLon = lon; endLon = lon }
            val m = maxSpeed
            if (m == null || speed > m) maxSpeed = speed
            if (pwr != null) {
                val slot = pwrCount % 30
                if (pwrCount < 30) {
                    npWindowSum += pwr
                    if (pwrCount == 29) {
                        npFourthSum = (npWindowSum / 30.0).pow(4.0)
                        npWindows = 1
                    }
                } else {
                    npWindowSum += pwr - npWindow[slot]
                    npFourthSum += (npWindowSum / 30.0).pow(4.0)
                    npWindows++
                }
                npWindow[slot] = pwr
                pwrSum += pwr
                if (pwrCount == 0 || pwr > pwrMax) pwrMax = pwr
                pwrCount++
            }
            if (hr != null) { hrSum += hr; if (hrCount == 0 || hr > hrMax) hrMax = hr; hrCount++ }
            if (cad != null) { cadSum += cad; if (cadCount == 0 || cad > cadMax) cadMax = cad; cadCount++ }
        }

        /** Same rule as the lap's slice calculation: a plain average under 30 samples, else 30 s rolling to the 4th. */
        fun normalizedPower(): Int? = when {
            pwrCount == 0 -> null
            pwrCount < 30 -> (pwrSum.toDouble() / pwrCount).roundToInt()
            else -> (npFourthSum / npWindows).pow(0.25).roundToInt()
        }
    }

    private companion object {
        /** Delay before the first GPS fix and barometer reading after a wake (see [SensorGate]). */
        const val SENSOR_WAKE_DELAY_MS = 8_000L
        /** A manual pause or the summary screen this long switches GPS off. */
        const val GPS_PAUSE_OFF_MS = 60_000L
        /** Tick period while no ride exists. */
        const val IDLE_TICK_MS = 2_000L
        /** Recorded seconds per journal write. */
        const val JOURNAL_BATCH_SEC = 30

        /** FIT lap_trigger values for the laps the recorder cuts on its own. */
        const val LAP_TRIGGER_TIME = 1
        const val LAP_TRIGGER_DISTANCE = 2

        // "Forgot to start?" (see docs/RIDE-ASSISTS.md, C).
        /** Worse than this many metres is not a usable fix; the recorder's own distance limit. */
        const val FTS_USABLE_ACCURACY_M = 25f
        const val FTS_RIDING_MPS = 4.0
        /** Faster than this is a car on an open road, not a rider. */
        const val FTS_VEHICLE_MPS = 25.0
        const val FTS_WINDOW_MS = 75_000L
        const val FTS_RIDING_SEC = 60
        const val FTS_BUFFER_MS = 3 * 60_000L
        const val FTS_STILL_MPS = 1.0
        const val FTS_STOP_MS = 2 * 60_000L
        /** A stop this long before the riding means the riding began after it. */
        const val FTS_START_STILL_MS = 10_000L
        /** Longer than this without a fix is not a stretch GPS saw. */
        const val FTS_MAX_GAP_MS = 15_000L
        const val FTS_DISMISS_MS = 15 * 60_000L
        /** This long without a single fix and the ride the rider dismissed is over. */
        const val FTS_FORGET_MS = 30 * 60_000L

        /** A sensor battery at or below this percent is called out. */
        const val LOW_SENSOR_BATTERY_PCT = 15
        const val BATTERY_NOTICE_MS = 30_000L
    }
}
