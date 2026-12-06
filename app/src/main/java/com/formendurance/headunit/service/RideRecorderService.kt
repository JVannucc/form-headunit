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
        data class Stopped(val reason: StopReason, val sinceMs: Long) : RideState()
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
            // Auto to manual (or back) is one continuous stop, not two.
            stoppedSince != null -> RideState.Stopped(reason, stoppedSince)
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
    private val pauses = mutableListOf<RidePause>()
    private val laps = mutableListOf<RideLap>()
    private var lapStartMs = 0L
    private var lapStartRecordIdx = 0
    private var lapStartDistM = 0.0
    private var lapStartAscentM = 0.0
    private var lapStartDescentM = 0.0

    // Structured workout + cue state
    private var activeWorkoutName: String? = null
    private var activeIntervals: List<FlatInterval> = emptyList()
    private var workoutElapsedSec = 0
    private var lastStepIndex = -1
    private var hadRadarThreat = false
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
            nextTickAtMs += 1_000L
            if (nextTickAtMs <= now) nextTickAtMs = now + 1_000L // fell behind: resume, do not burst
            handler.postAtTime(this, nextTickAtMs)
        }
    }

    private fun startTicking() {
        handler.removeCallbacks(tickRunnable)
        nextTickAtMs = SystemClock.uptimeMillis()
        handler.post(tickRunnable)
    }

    override fun onCreate() {
        super.onCreate()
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
        djiRemote = DjiActionRemote(this) { emitSnapshot() }
        barometer = BarometerTracker(this)
        gps = GpsTracker(this) { loc -> onGpsFix(loc) }
        crashDetector = com.formendurance.headunit.sensors.CrashDetector(
            context = this,
            speedMps = { if (gps.hasFreshFix(3_000L)) speedMps else null }
        ) {
            if (isRecording && crash == CrashAlert.None) {
                crash = CrashAlert.Countdown(secondsLeft = 30)
                audioCues.radarAlert(true)
                emitSnapshot()
            }
        }

        startForegroundNotification()
        gps.start()
        barometer.start()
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
        gps.stop()
        barometer.stop()
        bleSensors.disconnectAll()
        djiRemote.disconnect()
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
        gps.stop()
        barometer.stop()
        bleSensors.disconnectAll()
        djiRemote.disconnect()
        releaseWakeLock()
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
        gps.start()
        barometer.start()
        reconnectSavedSensors()
        startTicking()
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
    ) {
        // Starting over would wipe the ride in progress and truncate its crash-recovery journal.
        if (isRecording) return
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
        crashDetector.start()

        ride = RideState.Moving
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
        trackPreview.clear()
        pauses.clear()
        laps.clear()
        barometer.resetTotals()
        barometer.setAccumulating(true)

        lapStartMs = startedAtMs
        lapStartRecordIdx = 0
        lapStartDistM = 0.0
        lapStartAscentM = 0.0
        lapStartDescentM = 0.0

        activeWorkoutName = workout?.name
        activeIntervals = workout?.flatten(profile.ftpWatts) ?: emptyList()
        workoutElapsedSec = 0
        lastStepIndex = 0
        hadRadarThreat = false
        journal.begin(startedAtMs, activeWorkoutName, profile.ftpWatts)

        acquireWakeLock()
        audioCues.intervalStartWork()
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
            laps = previewLaps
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

        closeCurrentLap(endMs, trigger = 7)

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
        // A rider who is saving the ride is not lying in a ditch: an unanswered countdown must
        // not carry on and raise an SOS after the ride has been put away.
        crash = CrashAlert.None
        activeFuelMsg = null
        activeTurnText = null
        activeWorkoutName = null
        activeIntervals = emptyList()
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
        lastGpsLoc = null
        lastGpsFixMs = 0L
        activeWorkoutName = null
        activeIntervals = emptyList()
        records.clear()
        journalFlushedIdx = 0
        trackPreview.clear()
        pauses.clear()
        laps.clear()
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
        if (!force && unqueued < 10) return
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
            laps = laps
        )
    }

    private fun onGpsFix(loc: Location) {
        // Only between rides: moving the wall clock mid-ride would corrupt the ride's timestamps.
        if (!isRecording) com.formendurance.headunit.device.ClockDiscipline.syncFromGps(this, loc)
        if (loc.hasAltitude() && loc.accuracy <= 15f) {
            // First calibration moves the altitude by tens of metres in one step; restart the
            // grade window, or the next 25 m would show a ±25% wall that is not there.
            if (barometer.calibrateFromGps(loc.altitude)) {
                gradeRefAltM = null
                gradeRefDistM = distanceM
            }
        }
        if (djiRemote.state.connected) {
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

        // Lightweight breadcrumb trail: one point per ~10 m travelled. The distance is summed
        // across fixes; testing a single 1 Hz hop against 10 m only ever passed above 36 km/h.
        distSinceCrumbM += d
        if (trackPreview.isEmpty() || distSinceCrumbM >= 10.0) {
            distSinceCrumbM = 0.0
            trackPreview += Pair(loc.latitude, loc.longitude)
            if (trackPreview.size > 1200) trackPreview.removeAt(0)
        }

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

    private fun tick1Hz() {
        djiRemote.tickOneSecond()

        // Location permission may be granted after the service starts; keep asking until
        // Android accepts the request (a no-op once it has, and while sensors are in standby).
        if (sensorPower == SensorPower.AWAKE && !gps.isListening) gps.start()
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
            if (activeIntervals.isNotEmpty()) {
                workoutElapsedSec++
                val wp = buildWorkoutProgress()
                if (wp != null && !wp.finished) {
                    if (wp.stepRemainingSec in 1..3) audioCues.intervalCountdown()
                    if (wp.currentIndex != lastStepIndex) {
                        lastStepIndex = wp.currentIndex
                        val phase = wp.current?.phase?.lowercase() ?: ""
                        if (phase == "recovery" || phase == "cooldown" || phase == "rest") {
                            audioCues.intervalStartRecovery()
                        } else {
                            audioCues.intervalStartWork()
                        }
                    }
                }
            }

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

            records += RideRecord(
                tMs = System.currentTimeMillis(),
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
            flushJournal()
        } else if (isRecording) {
            // Stopped (paused, auto-paused or on the summary): the W' tank keeps refilling at
            // zero power. This adds no moving time and no work.
            analytics.recoverWhileStopped()
        }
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
        val currentLap = buildLapFromSlice(System.currentTimeMillis(), trigger = 0)
        out += LiveLapItem(number = laps.size + 1, isCurrent = true, lap = currentLap)
        return out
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
    }

    private fun computeNormalizedPower(): Int? =
        if (npSampleCount == 0) null else (npFourthSum / npSampleCount).pow(0.25).toInt()

    private fun buildWorkoutProgress(): WorkoutProgress? {
        val name = activeWorkoutName ?: return null
        if (activeIntervals.isEmpty()) return null
        val totalDur = activeIntervals.sumOf { it.durationSec }
        var acc = 0
        for (i in activeIntervals.indices) {
            val d = activeIntervals[i].durationSec
            if (workoutElapsedSec < acc + d) {
                val stepElapsed = workoutElapsedSec - acc
                return WorkoutProgress(name, activeIntervals, i, stepElapsed, d - stepElapsed, workoutElapsedSec, totalDur, false)
            }
            acc += d
        }
        return WorkoutProgress(name, activeIntervals, activeIntervals.lastIndex, 0, 0, totalDur, totalDur, true)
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
                currentLap = if (isRecording) buildLapFromSlice(System.currentTimeMillis(), trigger = 0) else null,
                lastLap = laps.lastOrNull(),
                gpsLocked = gps.isLocked,
                hrConnected = bleSensors.isHrConnected,
                powerConnected = bleSensors.isPowerConnected,
                radarConnected = bleSensors.isRadarConnected,
                radarTargets = bleSensors.activeRadarTargets(),
                djiState = djiRemote.state,
                workoutProgress = buildWorkoutProgress(),
                climbPro = lastClimbPro,
                fuelAlertMessage = activeFuelMsg,
                upcomingTurnText = activeTurnText,
                courseTrack = if (isRecording) activeCourseCoords else emptyList(),
                route = buildRouteProgress(),
                powerSparkline = analytics.getPowerSparkline(),
                hrSparkline = getHrSparkline(),
                elevationSparkline = getElevationSparkline(),
                trackPreview = trackPreview.toList(),
                batteryPercent = readBatteryPercent()
            )
        )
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
}
