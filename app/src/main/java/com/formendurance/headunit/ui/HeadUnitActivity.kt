package com.formendurance.headunit.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.ServiceConnection
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.widget.TextViewCompat
import com.formendurance.headunit.model.ComputerPageSpec
import com.formendurance.headunit.model.CrashAlert
import com.formendurance.headunit.model.FieldCatalog
import com.formendurance.headunit.model.FieldFormatter
import com.formendurance.headunit.model.LiveRideSnapshot
import com.formendurance.headunit.model.StartPrompt
import com.formendurance.headunit.model.RideDebrief
import com.formendurance.headunit.model.RideSubtype
import com.formendurance.headunit.model.SyncedComputerProfile
import com.formendurance.headunit.model.SyncedWorkout
import com.formendurance.headunit.sensors.ScannedBleDevice
import com.formendurance.headunit.service.RideRecorderService
import com.formendurance.headunit.sync.BleCompanionServer
import com.formendurance.headunit.sync.LocalStore
import com.formendurance.headunit.sync.SavedBleDevice
import com.formendurance.headunit.sync.WifiController
import com.formendurance.headunit.device.AutoUpdater
import com.formendurance.headunit.trainer.TrainerRemoteClient
import com.formendurance.headunit.trainer.TrainerRemoteSnapshot
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Form Head Unit — dedicated OLED bike computer shell.
 *
 * Editorial shell tabs (edge-to-edge monochrome bottom nav, #06090C ground):
 *  - Overview.   : Hero session card, Free ride, GPX Route & Screen Profile chips, This week
 *  - Activities. : Synced & pending rides with rich Ride Detail breakdown
 *  - Screens.    : WYSIWYG Data Screens editor & grouped Field Picker (POWER/HEART/RIDE/GRAPHS)
 *  - Trainer     : Smart-trainer remote control over local relay
 *  - Sensors.    : Grouped BLE sensors, Rear Radar tail light, DJI Osmo Action 4 remote
 *
 * Live Ride HUD (#000000 pure OLED black, ~90% glanceable data):
 *  - Page 0      : Power Arc Target Gauge + Interval Graph (default on structured workouts)
 *  - Pages 1..N  : Dynamic custom data screens (Hero + 1–2 cols × 2–4 rows + live 60s graphs)
 *  - Page N+1    : GPS Track, GPX Course & 60s Power Sparkline
 *  - Swipe left/right, tap, or Vol± to flip pages; Long Vol+ = Lap; Long Vol- = DJI Rec
 *  - Minimal gloved bottom ride bar (Lap / More / Pause) + collapsible Quick Drawer
 */
class HeadUnitActivity : AppCompatActivity() {

    private lateinit var store: LocalStore
    private lateinit var offlineMaps: com.formendurance.headunit.map.OfflineMapManager
    private lateinit var companionServer: BleCompanionServer
    private lateinit var trainerRemote: TrainerRemoteClient
    private var recorder: RideRecorderService? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    // Read by the companion link from Bluetooth threads to refuse firmware updates mid-ride.
    @Volatile private var currentSnap = LiveRideSnapshot()
    private var cachedProfile = com.formendurance.headunit.model.AthleteProfile()
    private var syncStatus = "BLE Ready"
    private var ridePage = 0

    private enum class MainTab(val key: String) {
        OVERVIEW("overview"), ACTIVITIES("activities"), SCREENS("screens"), SENSORS("sensors")
    }

    /**
     * What is on screen, as one value. [show] is the only place it changes and the only place
     * view visibility is set, so the views can never disagree with it or with each other.
     */
    private sealed class Screen {
        /** Idle shell: one of the bottom-nav tabs. */
        data class Tab(val tab: MainTab) : Screen()
        /** Live ride HUD. */
        object Ride : Screen()
        /** Screens editor opened from the ride's quick drawer; Done or Back returns to the ride. */
        object EditFieldsMidRide : Screen()
        /** Finish / save / discard sheet. The ride is paused, not ended, while this shows. */
        object PostRideSummary : Screen()
        /** Camera remote, opened over [returnTo]. */
        data class DjiSheet(val returnTo: Screen) : Screen()
        /** Smart-trainer remote control. */
        object TrainerRemote : Screen()
        /** Route list and route pages, opened from Overview or from the ride's quick drawer. */
        data class Routes(val returnTo: Screen) : Screen()
        /** Form's own Wi-Fi network picker, opened over [returnTo]. */
        data class Wifi(val returnTo: Screen) : Screen()
    }

    private var screen: Screen = Screen.Tab(MainTab.OVERVIEW)
    private fun isOnTab(tab: MainTab): Boolean = (screen as? Screen.Tab)?.tab == tab

    /** A trainer session stays live while the camera sheet is open over it. */
    private val Screen.keepsTrainerAlive: Boolean
        get() = this is Screen.TrainerRemote || (this is Screen.DjiSheet && returnTo is Screen.TrainerRemote)
    private val inTrainerSession: Boolean get() = screen.keepsTrainerAlive

    /** Quick drawer over the ride HUD. Discard needs two taps; the first only arms it. */
    private sealed class Drawer {
        object Closed : Drawer()
        data class Open(val discardArmed: Boolean = false) : Drawer()
    }
    private var drawer: Drawer = Drawer.Closed
    private val quickDrawerOpen: Boolean get() = drawer is Drawer.Open

    private var lastTrainerSnap = TrainerRemoteSnapshot()

    /**
     * Whether this window is on show. While [Hidden] (screen off, another app on top) nothing is
     * drawn; only the work that must go on regardless runs. Changed in onStart and onStop only.
     */
    private enum class WindowState { Shown, Hidden }
    private var windowState = WindowState.Hidden

    /**
     * What the screen is doing about power on the ride HUD. Awake: full brightness, kept on.
     * Still: the rider has stopped, the clock runs, brightness unchanged. Dimmed: nearly black,
     * still kept on. Released: the keep-on flag is cleared so the system timeout ends the screen.
     * Changed only by [setScreenPower], decided only by [stepScreenPower].
     */
    private sealed class ScreenPower {
        object Awake : ScreenPower()
        data class Still(val sinceMs: Long) : ScreenPower()
        data class Dimmed(val sinceMs: Long) : ScreenPower()
        object Released : ScreenPower()
    }
    private var screenPower: ScreenPower = ScreenPower.Awake

    /** What the ride bar's "More" dot and the quick drawer show, so they are only redrawn on a change. */
    private data class DrawerKey(
        val live: Boolean,
        val phone: Boolean,
        val dji: com.formendurance.headunit.model.DjiCameraState,
        val route: com.formendurance.headunit.model.RouteProgress?,
        val paused: Boolean
    )
    private var lastDrawerKey: DrawerKey? = null

    /** The top bar has two looks; the font, size and spacing are only applied when it changes. */
    private enum class StatusBarLook { None, Ride, Shell }
    private var statusBarLook = StatusBarLook.None

    // Computer profiles state
    private var computerProfiles: MutableList<SyncedComputerProfile> = mutableListOf()
    private var activeProfileIndex = 0
    private var editingPageIndex = 0

    // Sensors scan state
    private var isScanningSensors = false
    private var lastScannedDevices: List<ScannedBleDevice> = emptyList()

    // Top bar & chrome
    private lateinit var topBar: LinearLayout
    private lateinit var topBarLeftText: TextView
    private lateinit var topBarRightText: TextView
    private lateinit var djiRecBadge: TextView
    private lateinit var rideZoneBar: View
    private lateinit var contentHost: FrameLayout
    private lateinit var climbBannerText: TextView
    private lateinit var climbProView: ClimbProView
    private lateinit var radarOverlay: RadarOverlayView
    private lateinit var splashOverlay: FormSplashOverlayView
    private var liveTrackEnabled = true
    private var lastLiveRelaySec = -1

    // Persistent Edge-to-Edge Bottom Nav Bar
    private data class NavTabHolder(
        val key: String,
        val col: LinearLayout,
        val pill: FrameLayout,
        val icon: NavIconView,
        val label: TextView
    )
    private lateinit var bottomNavBar: LinearLayout
    private val navTabs = mutableListOf<NavTabHolder>()

    // Screens
    private lateinit var outerFrame: FrameLayout
    private lateinit var mainCol: LinearLayout
    private lateinit var homeView: LinearLayout
    private lateinit var rideView: LinearLayout
    private lateinit var postRideSummaryView: PostRideSummaryView
    private lateinit var activitiesView: ActivitiesScreenView
    private lateinit var routesView: RoutesView
    private lateinit var wifiPickerView: WifiPickerView
    private lateinit var phoneApprovalView: PhoneApprovalView
    /** "Forgot to start?": the same sheet, its own instance so it never answers a phone's question. */
    private lateinit var startPromptView: PhoneApprovalView
    private var formKeyboard: FormKeyboard? = null
    private lateinit var screensView: ScreensEditorView
    private lateinit var sensorsView: SensorsScreenView
    private lateinit var trainerView: LinearLayout
    private lateinit var djiSheetView: LinearLayout

    // Trainer remote widgets
    private lateinit var trainerStatusText: TextView
    private lateinit var trainerGauge: PowerArcGaugeView
    private lateinit var trainerMetricsText: TextView
    private lateinit var trainerPauseBtn: Button

    // DJI sheet widgets
    private lateinit var djiSheetStatus: TextView
    private lateinit var djiRecBigBtn: Button

    // Home widgets (Editorial Form Overview 1:1)
    private lateinit var homeDateText: TextView
    private lateinit var heroSessionCard: EditorialHeroCardView
    private lateinit var freeRideCardView: View
    private lateinit var freeRideSpacer: View
    private lateinit var freeRideSubtitleText: TextView
    private lateinit var homeRideTypeCards: RideTypeCardsView
    private lateinit var routesChipText: TextView
    private lateinit var freeRideTitleText: TextView
    private lateinit var profileChipText: TextView
    private lateinit var weekDoneText: TextView
    private lateinit var weekRightText: TextView
    private lateinit var weekRightLabel: TextView
    private lateinit var weekProgressFill: View

    // Ride HUD pages & bindings
    private lateinit var pageHost: SwipeFrameLayout
    private lateinit var page0Workout: LinearLayout
    private lateinit var page3Track: TrackMapView
    private lateinit var page4Laps: LiveLapsPageView
    private lateinit var pageIndicatorRow: LinearLayout

    private sealed class DynamicCellBinding(val fieldId: String) {
        class Metric(
            fieldId: String,
            val labelView: TextView,
            val valueView: TextView,
            val unitView: TextView? = null
        ) : DynamicCellBinding(fieldId)

        class LiveGraph(
            fieldId: String,
            val kind: LiveMetricGraphView.MetricKind,
            val graphView: LiveMetricGraphView
        ) : DynamicCellBinding(fieldId)

        class WorkoutMiniGraph(
            fieldId: String,
            val titleView: TextView,
            val graphView: WorkoutGraphView
        ) : DynamicCellBinding(fieldId)
    }

    private val dynamicPageViews = mutableListOf<LinearLayout>()
    private val dynamicBindings = mutableListOf<DynamicCellBinding>()
    /** The same bindings grouped by page (index 0 = ride page 1), so only the page on show is bound. */
    private val dynamicBindingsByPage = mutableListOf<List<DynamicCellBinding>>()

    // Page 0 widgets
    private lateinit var stepLabelText: TextView
    private lateinit var stepTimerText: TextView
    private lateinit var nextStepText: TextView
    private lateinit var powerArcGauge: PowerArcGaugeView
    private lateinit var rideGraphView: WorkoutGraphView
    private lateinit var miniFooterText: TextView

    // Minimal Gloved Bottom Ride Bar
    private lateinit var rideLeftBtn: Button
    private lateinit var rideMoreBtnWrap: FrameLayout
    private lateinit var rideMoreBtn: Button
    private lateinit var rideMoreDot: View
    private lateinit var rideRightBtn: Button

    // Collapsible Quick Drawer overlay
    private lateinit var quickDrawerScrim: FrameLayout
    private lateinit var drawerBellBtn: Button
    private lateinit var drawerFieldsBtn: Button
    private lateinit var drawerLiveBtn: Button
    private lateinit var drawerDjiBtn: Button
    private lateinit var drawerDiscardBtn: Button
    private lateinit var drawerRouteBtn: Button
    private val autoDismissDrawerRunnable = Runnable { setQuickDrawerOpen(false) }

    private var volDownHandledLong = false
    private var volUpHandledLong = false

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as RideRecorderService.LocalBinder).service
            recorder = svc
            // Bound after this screen was already on show: onStart had no service to tell.
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                svc.uiShown(this@HeadUnitActivity)
            }
            svc.onSnapshot = { snap -> runOnUiThread { renderSnapshot(snap) } }
            svc.onCrashSosFire = { lat, lon ->
                val p = cachedProfile
                // Returns whether a phone was there to take it; the service retries until one is.
                companionServer.sendLiveTrackEvent(
                    JSONObject().apply {
                        put("type", "CRASH_SOS")
                        put("lat", lat ?: JSONObject.NULL)
                        put("lon", lon ?: JSONObject.NULL)
                        if (p.emergencyContactName != null) put("contactName", p.emergencyContactName)
                        if (p.emergencyContactPhone != null) put("contactPhone", p.emergencyContactPhone)
                    }
                )
            }
            if (svc.lastRecoveredRideName != null) {
                syncStatus = "Recovered ride saved"
                refreshHomeWorkout()
                renderStatusBar()
            }
            if (isOnTab(MainTab.SENSORS)) renderSensorsView(force = true)
        }
        override fun onServiceDisconnected(name: ComponentName?) { recorder = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FormTheme.initFonts(this)

        store = LocalStore(this)
        offlineMaps = com.formendurance.headunit.map.OfflineMapManager(this)
        buildUi()
        hideSystemBars()
        page3Track.offlineMaps = offlineMaps
        // On a dedicated unit this grants the app's permissions by policy, so the stock
        // Android permission pop-ups never appear.
        com.formendurance.headunit.device.FormDeviceStyle.applyIfDedicatedUnit(this)

        val svcIntent = Intent(this, RideRecorderService::class.java)
        startForegroundService(svcIntent)
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE)

        trainerRemote = TrainerRemoteClient(
            onState = { snap -> renderTrainerSnapshot(snap) },
            onError = { err -> trainerStatusText.text = "TRAINER · $err" }
        )

        companionServer = BleCompanionServer(
            context = this,
            store = store,
            onWorkoutsUpdated = {
                val profilesBefore = computerProfiles.toList()
                loadOrInitComputerProfiles()
                refreshHomeWorkout()
                // Only rebuild the ride pages and the editor when the sync really changed the
                // screen profiles; re-binding on every sync threw away an edit in progress.
                if (computerProfiles != profilesBefore) {
                    rebuildDynamicRidePages()
                    when (screen) {
                        Screen.Tab(MainTab.SCREENS) -> bindScreensEditor(midRide = false)
                        is Screen.EditFieldsMidRide -> bindScreensEditor(midRide = true)
                        else -> Unit
                    }
                }
                if (isOnTab(MainTab.ACTIVITIES)) refreshActivitiesView()
                if (isOnTab(MainTab.SENSORS)) renderSensorsView(force = true)
                // The sync may have added or removed routes under an open route list.
                if (screen is Screen.Routes) bindRoutesView(fromTop = false)
            },
            onStatusChanged = { s -> runOnUiThread { syncStatus = s; renderStatusBar() } },
            isRideInProgress = { currentSnap.isRecording },
            // A phone this unit has not met: the rider answers on the unit's own screen.
            onPhoneApprovalNeeded = { phoneName, decide ->
                if (::phoneApprovalView.isInitialized) phoneApprovalView.show(phoneName, decide) else decide(false)
            },
            onPhoneApprovalCancelled = { if (::phoneApprovalView.isInitialized) phoneApprovalView.dismiss() },
            onTrainerLinkReceived = { origin, code, secret ->
                openTrainerRemote(origin, code, secret)
            },
            onMapDownloadRequested = { regionId, url ->
                offlineMaps.downloadPack(
                    id = regionId,
                    urlString = url,
                    onProgress = { pct -> runOnUiThread { syncStatus = "Map $regionId $pct%"; renderStatusBar() } },
                    onDone = { _, msg -> runOnUiThread { syncStatus = msg; renderStatusBar() } }
                )
            }
        )
        // Updates itself from GitHub while charging; schedules nothing new if already scheduled.
        AutoUpdater.ensureScheduled(this)
        AutoUpdater.installAllowedWhenScreenOn = { onOverviewForUpdate }
        companionServer.onTrainerNone = { runOnUiThread { onNoTrainerRide() } }
        // The rider opened Trainer before the phone was in reach: ask as soon as it is.
        companionServer.onPhoneLinked = {
            runOnUiThread { if (screen is Screen.TrainerRemote && !trainerLinked) askPhoneForTrainerRide() }
        }
        companionServer.start()
        refreshHomeWorkout()
        maybeEnterKioskMode()
        // Last, once everything the result callback touches exists: if Android rebuilds the
        // activity while a request is still open, it answers the new request on the spot.
        requestRuntimePermissions()
    }

    override fun onStart() {
        super.onStart()
        windowState = WindowState.Shown
        recorder?.uiShown(this)
        companionServer.start()
        // Back on show: the ride clock starts again from full brightness.
        setScreenPower(ScreenPower.Awake)
        updateKeepScreenOn()
        if (inTrainerSession) trainerRemote.resumePolling()
        if (!currentSnap.isRecording && !inTrainerSession) {
            splashOverlay.playWake(currentSnap.batteryPercent)
        }
        if (isOnTab(MainTab.SENSORS)) renderSensorsView(force = true)
        if (isOnTab(MainTab.OVERVIEW)) refreshHomeWorkout()
        // Snapshots were not drawn while hidden: draw the latest one now.
        renderSnapshot(currentSnap)
    }

    override fun onStop() {
        super.onStop()
        windowState = WindowState.Hidden
        setScreenPower(ScreenPower.Awake)
        updateKeepScreenOn()
        // A scan nobody can see only drains the radio.
        stopSensorsScan()
        // A trainer session keeps its code and key, but nothing is fetched with the screen off.
        if (inTrainerSession) trainerRemote.suspendPolling()
        // The service itself refuses to sleep during a ride or while another screen is showing.
        recorder?.uiHidden(this)
    }

    /** Any touch or button press: the rider is looking at the unit, so it comes fully back. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (screenPower !is ScreenPower.Awake) stepScreenPower(currentSnap, null, riderInput = true)
    }

    /**
     * Decides the next [ScreenPower] from the latest snapshot and whether the rider just touched
     * the unit. Dimming applies to the live ride HUD only, never to the summary or editors.
     */
    private fun stepScreenPower(snap: LiveRideSnapshot, prev: LiveRideSnapshot?, riderInput: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val applies = store.dimOnSteady && windowState == WindowState.Shown &&
            screen is Screen.Ride && snap.isRecording
        val moving = snap.speedKmh / 3.6 > MOVING_SPEED_MPS ||
            (snap.powerWatts ?: 0) > 0 || (snap.cadenceRpm ?: 0) > 0
        val alert = snap.crash !is CrashAlert.None || snap.upcomingTurnText != null ||
            snap.fuelAlertMessage != null || snap.radarTargets.isNotEmpty() ||
            (snap.isClimbing && prev?.isClimbing != true) || (snap.climbPro != null && prev?.climbPro == null)
        val cur = screenPower
        val next: ScreenPower = when {
            !applies || riderInput || alert || moving -> ScreenPower.Awake
            cur is ScreenPower.Awake -> ScreenPower.Still(now)
            cur is ScreenPower.Still -> {
                val after = if (snap.isPaused || snap.autoPaused) DIM_AFTER_PAUSED_MS else DIM_AFTER_STILL_MS
                if (now - cur.sinceMs >= after) ScreenPower.Dimmed(now) else cur
            }
            cur is ScreenPower.Dimmed -> if (now - cur.sinceMs >= RELEASE_AFTER_DIMMED_MS) ScreenPower.Released else cur
            else -> cur
        }
        setScreenPower(next)
    }

    /** The one place [screenPower] changes; the window follows from it. */
    private fun setScreenPower(next: ScreenPower) {
        if (next == screenPower) return
        screenPower = next
        updateKeepScreenOn()
    }

    /** Applies keep-on and brightness: both are derived from the ride state and [screenPower]. */
    private fun updateKeepScreenOn() {
        val released = screenPower is ScreenPower.Released
        val movingNotRecording = !currentSnap.isRecording && currentSnap.speedKmh >= RIDING_KMH
        val keepAwake = (currentSnap.isRecording || inTrainerSession || movingNotRecording ||
            currentSnap.startPrompt is StartPrompt.Offered) && !released
        val flagOn = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        if (keepAwake && !flagOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else if (!keepAwake && flagOn) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val brightness = when (screenPower) {
            is ScreenPower.Dimmed, is ScreenPower.Released -> DIM_BRIGHTNESS
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        val attrs = window.attributes
        if (attrs.screenBrightness != brightness) {
            attrs.screenBrightness = brightness
            window.attributes = attrs
        }
    }

    override fun onDestroy() {
        AutoUpdater.installAllowedWhenScreenOn = null
        uiHandler.removeCallbacks(autoDismissDrawerRunnable)
        offlineMaps.closeAll()
        trainerRemote.stop()
        companionServer.stop()
        recorder?.uiHidden(this)
        runCatching { unbindService(serviceConn) }
        if (::wifiPickerView.isInitialized) wifiPickerView.onHidden()
        formKeyboard?.uninstall()
        formKeyboard = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (formKeyboard?.isShowing == true) {
            formKeyboard?.hide()
            return
        }
        // The phone question must be answered, not backed out of into the screen underneath.
        if (phoneApprovalView.visibility == View.VISIBLE) return
        if (startPromptView.isAsking) {
            // Back means "not now", not a ride started by a stray press.
            startPromptView.dismiss()
            recorder?.dismissForgottenStart()
            return
        }
        if (quickDrawerOpen) {
            setQuickDrawerOpen(false)
            return
        }
        when (val sc = screen) {
            is Screen.DjiSheet -> toggleDjiSheet(false)
            is Screen.PostRideSummary -> keepRiding()
            is Screen.Wifi -> if (!wifiPickerView.back()) show(sc.returnTo)
            is Screen.EditFieldsMidRide -> if (!screensView.dismissSheets()) show(Screen.Ride)
            is Screen.TrainerRemote -> closeTrainerRemote()
            is Screen.Routes -> if (!routesView.back()) show(sc.returnTo)
            // Back never leaves a ride in progress: it only steps out of a lap's detail.
            is Screen.Ride -> if (ridePage == totalRidePages() - 1) page4Laps.backToList()
            is Screen.Tab -> when {
                sc.tab == MainTab.SCREENS && screensView.dismissSheets() -> Unit
                sc.tab == MainTab.ACTIVITIES && activitiesView.backToList() -> Unit
                sc.tab != MainTab.OVERVIEW -> selectMainTab(MainTab.OVERVIEW)
                // Overview is the root of the device's launcher: there is nothing behind it.
                // Passing Back on finished the activity on Android 9-11 and rebuilt it from scratch.
                else -> Unit
            }
        }
    }

    private fun hideSystemBars() {
        runCatching {
            val decor = window.decorView
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                decor.windowInsetsController?.let { c ->
                    c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    )
            }
        }
    }

    private fun maybeEnterKioskMode() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(this, HeadUnitDeviceAdminReceiver::class.java)
        if (dpm.isDeviceOwnerApp(packageName)) {
            dpm.setLockTaskPackages(admin, arrayOf(packageName, "com.android.settings"))
            runCatching { startLockTask() }
        }
    }

    /** Opens Form's Wi-Fi picker over the current screen. */
    private fun openWifiSettingsPanel() {
        val from = screen
        if (from is Screen.Wifi) return
        show(Screen.Wifi(returnTo = from))
    }

    /** Android's own Wi-Fi page: only for a phone that is not a dedicated Form unit. */
    private fun openStockWifiSettings() {
        val panel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        runCatching { startActivity(panel) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_ADVERTISE
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && ::companionServer.isInitialized) {
            companionServer.start()
        }
    }

    // ── Physical Side-Button Controls ─────────────────────────────────────────

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (currentSnap.isRecording || inTrainerSession) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                if (event.repeatCount == 0) volUpHandledLong = false
                event.startTracking()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (event.repeatCount == 0) volDownHandledLong = false
                event.startTracking()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (inTrainerSession) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                volUpHandledLong = true
                trainerRemote.lap()
                recorder?.audioCues?.lapMarked()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                volDownHandledLong = true
                trainerRemote.pause()
                recorder?.audioCues?.intervalCountdown()
                return true
            }
        }
        if (currentSnap.isRecording) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                volUpHandledLong = true
                recorder?.markManualLap()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                volDownHandledLong = true
                recorder?.toggleDjiRecording()
                return true
            }
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (inTrainerSession) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && !volUpHandledLong) {
                trainerRemote.harder()
                recorder?.audioCues?.intervalCountdown()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && !volDownHandledLong) {
                trainerRemote.easier()
                recorder?.audioCues?.intervalCountdown()
                return true
            }
        }
        if (currentSnap.isRecording) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                if (!volUpHandledLong) cycleRidePage(+1)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (!volDownHandledLong) cycleRidePage(-1)
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    // ── Computer Profiles State ───────────────────────────────────────────────

    private fun totalRidePages(): Int = 3 + activeComputerProfile().pages.size

    private fun cycleRidePage(delta: Int) {
        val total = totalRidePages().coerceAtLeast(1)
        ridePage = ((ridePage + delta) % total + total) % total
        updateRidePageVisibility()
    }

    private fun loadOrInitComputerProfiles() {
        val loaded = store.loadComputerProfiles()
        computerProfiles = if (loaded.isNotEmpty()) {
            loaded.toMutableList()
        } else {
            FieldCatalog.defaultProfiles().toMutableList()
        }
        if (activeProfileIndex !in computerProfiles.indices) activeProfileIndex = 0
        val pages = activeComputerProfile().pages
        if (editingPageIndex !in pages.indices) editingPageIndex = 0
    }

    private fun activeComputerProfile(): SyncedComputerProfile {
        if (computerProfiles.isEmpty()) {
            computerProfiles = FieldCatalog.defaultProfiles().toMutableList()
        }
        return computerProfiles[activeProfileIndex.coerceIn(0, computerProfiles.lastIndex)]
    }

    private fun updateProfileChip() {
        if (::profileChipText.isInitialized) {
            profileChipText.text = "Screens · ${activeComputerProfile().name}"
        }
    }

    // ── UI Construction ───────────────────────────────────────────────────────

    private fun buildUi() {
        loadOrInitComputerProfiles()
        outerFrame = FrameLayout(this).apply { setBackgroundColor(FormTheme.GROUND) }
        // On phones with a camera cut-out, Android otherwise letterboxes a fullscreen app with a
        // pure black band. Draw behind the cut-out so the band takes the screen's own ground,
        // and pad the content clear of it.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        outerFrame.setOnApplyWindowInsetsListener { v, insets ->
            val cutout = insets.displayCutout
            v.setPadding(
                cutout?.safeInsetLeft ?: 0, cutout?.safeInsetTop ?: 0,
                cutout?.safeInsetRight ?: 0, cutout?.safeInsetBottom ?: 0
            )
            insets
        }

        mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.GROUND)
            setPadding(0, dp(6), 0, 0)
        }

        // Clean top telemetry strip (zero idle button clutter; DJI REC pill only when recording)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28))
            setPadding(dp(16), 0, dp(16), 0)
        }
        topBarLeftText = TextView(this).apply {
            text = "FORM"
            setTextColor(FormTheme.MUTED)
            textSize = 11f
            typeface = FormTheme.fontMedium
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnLongClickListener {
                if (!currentSnap.isRecording) selectMainTab(MainTab.SENSORS)
                true
            }
        }
        topBarRightText = TextView(this).apply {
            text = ""
            setTextColor(FormTheme.MUTED)
            textSize = 10.5f
            typeface = FormTheme.fontMedium
            fontFeatureSettings = "tnum"
            maxLines = 1
            setPadding(dp(8), 0, 0, 0)
        }
        djiRecBadge = TextView(this).apply {
            text = "REC 00:00"
            textSize = 10f
            typeface = FormTheme.fontBold
            letterSpacing = 0.08f
            fontFeatureSettings = "tnum"
            setTextColor(FormTheme.WHITE)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = FormTheme.surfaceDrawable(this@HeadUnitActivity, FormTheme.ALERT_RED, null, 999f, 0f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            visibility = View.GONE
            setOnClickListener { toggleDjiSheet(true) }
        }
        topBar.addView(topBarLeftText)
        topBar.addView(topBarRightText)
        topBar.addView(djiRecBadge)
        mainCol.addView(topBar)

        // Restrained 3dp full-width semantic power zone bar (visible only during live ride)
        rideZoneBar = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3))
            setBackgroundColor(FormTheme.BAR_TRACK)
            visibility = View.GONE
        }
        mainCol.addView(rideZoneBar)

        // Priority alert banner (Crash SOS > Turn-by-Turn > Fuel > Live Climb)
        climbBannerText = TextView(this).apply {
            text = ""
            setTextColor(FormTheme.ACCENT)
            textSize = 12.5f
            typeface = FormTheme.fontBold
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = keyBg(FormTheme.PAD_BG, FormTheme.ACCENT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) }
            visibility = View.GONE
        }
        mainCol.addView(climbBannerText)

        // Garmin ClimbPro-style hill profile (auto-appears on GPX climb)
        climbProView = ClimbProView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148)).apply {
                setMargins(dp(12), dp(4), dp(12), 0)
            }
            visibility = View.GONE
        }
        mainCol.addView(climbProView)

        contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(dp(16), 0, dp(16), 0)
        }
        mainCol.addView(contentHost)

        buildHomeView()
        buildRideView()
        buildPostRideSummaryView()
        buildModularTabViews()
        buildTrainerRemoteView()
        buildDjiSheetView()
        buildBottomNavBar()
        buildQuickDrawerOverlay()

        contentHost.addView(homeView)
        contentHost.addView(rideView)
        contentHost.addView(postRideSummaryView)
        contentHost.addView(activitiesView)
        contentHost.addView(screensView)
        contentHost.addView(sensorsView)
        contentHost.addView(routesView)
        contentHost.addView(wifiPickerView)
        contentHost.addView(trainerView)
        contentHost.addView(djiSheetView)

        mainCol.addView(bottomNavBar)

        radarOverlay = RadarOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        splashOverlay = FormSplashOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }

        outerFrame.addView(mainCol)
        outerFrame.addView(quickDrawerScrim)
        outerFrame.addView(radarOverlay)
        startPromptView = PhoneApprovalView(this)
        outerFrame.addView(startPromptView)
        // Added last: a phone asking to connect sits above everything, the start prompt included.
        phoneApprovalView = PhoneApprovalView(this)
        outerFrame.addView(phoneApprovalView)
        outerFrame.addView(splashOverlay)
        setContentView(outerFrame)
        // Form's own keyboard: the stock one is the only Android surface a rider would otherwise see.
        formKeyboard = FormKeyboard.install(this, outerFrame, contentHost)
        show(Screen.Tab(MainTab.OVERVIEW))
    }

    /** Leaves the finish sheet without saving: the recorder restarts the timer it stopped for the summary. */
    private fun keepRiding() {
        recorder?.cancelFinish()
        show(Screen.Ride)
    }

    private fun buildPostRideSummaryView() {
        postRideSummaryView = PostRideSummaryView(
            context = this,
            onKeepRiding = { keepRiding() },
            onSaveRide = { name, subtype, debrief ->
                store.selectedRideType = subtype
                if (::homeRideTypeCards.isInitialized) homeRideTypeCards.setSelected(subtype)
                if (::page4Laps.isInitialized) page4Laps.resetSelection()
                if (liveTrackEnabled) companionServer.sendLiveTrackEvent(JSONObject().put("type", "LIVE_END"))
                // The route has been ridden. Leaving it chosen would put tomorrow's ride on it
                // without anyone asking; a discarded false start keeps it.
                if (currentSnap.route?.id == store.selectedCourseId) store.selectedCourseId = null
                recorder?.finishAndSaveRide(name, debrief, subtype)
                // The file is on disk now: a linked phone fetches it straight away.
                companionServer.notifyRideSaved()
                // Land on the list with the new ride on top, not on whichever ride's detail
                // page happened to be open before this one started.
                activitiesView.backToList()
                selectMainTab(MainTab.ACTIVITIES)
            },
            onDiscardRide = {
                if (::page4Laps.isInitialized) page4Laps.resetSelection()
                if (liveTrackEnabled) companionServer.sendLiveTrackEvent(JSONObject().put("type", "LIVE_END"))
                recorder?.discardRide()
                showHomeScreen()
            }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
    }

    private fun buildModularTabViews() {
        activitiesView = ActivitiesScreenView(
            context = this,
            onDeleteRide = { rideId ->
                store.deleteRideHistory(rideId)
                refreshHomeWorkout()
                refreshActivitiesView()
            },
            loadActivityDetail = { rideId -> store.loadActivityDetail(rideId) },
            onUpdateDebrief = { rideId, debrief ->
                store.updateRideHistoryEntry(rideId) { entry ->
                    if (debrief.hasAnyFeedback()) entry.put("debrief", debrief.toJson())
                    else entry.remove("debrief")
                }
                refreshActivitiesView()
            }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        wifiPickerView = WifiPickerView(
            this,
            onClose = { (screen as? Screen.Wifi)?.let { show(it.returnTo) } },
            onOpenStockSettings = { openStockWifiSettings() }
        ).apply { visibility = View.GONE }
        routesView = RoutesView(
            context = this,
            onClose = { (screen as? Screen.Routes)?.let { show(it.returnTo) } },
            onRideRoute = { course ->
                store.selectedCourseId = course.id
                if (currentSnap.isRecording) {
                    recorder?.followCourse(course)
                    // Straight to the map page, where the route now is.
                    ridePage = totalRidePages() - 2
                    show(Screen.Ride)
                } else {
                    show(Screen.Tab(MainTab.OVERVIEW))
                    // The map page: the route is what the rider just asked to see.
                    startRideAndShow(workout = null, landingPage = totalRidePages() - 2)
                }
            },
            onChooseForLater = { course ->
                store.selectedCourseId = course.id
                show(Screen.Tab(MainTab.OVERVIEW))
            },
            onClearRoute = {
                store.selectedCourseId = null
                if (currentSnap.isRecording) {
                    recorder?.followCourse(null)
                    show(Screen.Ride)
                } else {
                    show(Screen.Tab(MainTab.OVERVIEW))
                }
            }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        screensView = ScreensEditorView(
            context = this,
            onProfilesChanged = { updated, activeIdx ->
                computerProfiles = updated.toMutableList()
                activeProfileIndex = activeIdx.coerceIn(0, computerProfiles.lastIndex)
                store.saveComputerProfiles(computerProfiles, fromLocalEdit = true)
                rebuildDynamicRidePages()
                updateProfileChip()
            },
            onDoneMidRide = { show(Screen.Ride) }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        sensorsView = SensorsScreenView(
            context = this,
            onToggleScan = { start ->
                if (start) {
                    isScanningSensors = true
                    lastScannedDevices = emptyList()
                    renderSensorsView(force = true)
                    recorder?.bleSensors?.startScan(
                        onFound = { devices ->
                            runOnUiThread {
                                lastScannedDevices = devices
                                if (isOnTab(MainTab.SENSORS)) renderSensorsView()
                            }
                        },
                        // The scan stops itself after 40 s; the button must say so.
                        onFinished = {
                            runOnUiThread {
                                isScanningSensors = false
                                if (isOnTab(MainTab.SENSORS)) renderSensorsView(force = true)
                            }
                        }
                    )
                } else {
                    stopSensorsScan()
                    renderSensorsView(force = true)
                }
            },
            onPairDevice = { d ->
                val canonicalRole = when (d.kind) {
                    "DJI" -> "dji"
                    "RADAR" -> "radar"
                    "HR" -> "heartRate"
                    "PWR" -> "power"
                    else -> "speedCadence"
                }
                store.addOrUpdateDevice(
                    SavedBleDevice(
                        id = d.address,
                        name = d.name,
                        role = canonicalRole,
                        macAddress = d.address
                    )
                )
                when (d.kind) {
                    "DJI" -> recorder?.djiRemote?.connect(d.address, immediate = true)
                    "RADAR" -> recorder?.bleSensors?.connectSensor("radar", d.address, immediate = true)
                    "HR" -> recorder?.bleSensors?.connectSensor("hr", d.address, immediate = true)
                    "PWR" -> recorder?.bleSensors?.connectSensor("pwr", d.address, immediate = true)
                    else -> recorder?.bleSensors?.connectSensor("csc", d.address, immediate = true)
                }
                recorder?.audioCues?.intervalCountdown()
                renderSensorsView(force = true)
            },
            onForgetDevice = { dev ->
                store.removeDevice(dev.id)
                if (dev.macAddress != null) store.removeDevice(dev.macAddress)
                if (dev.role == "dji") recorder?.djiRemote?.disconnect()
                renderSensorsView(force = true)
            },
            onOpenDjiRemote = { toggleDjiSheet(true) },
            onToggleWifi = { enable ->
                val ok = WifiController.setWifiEnabled(this, enable)
                if (!ok) {
                    openWifiSettingsPanel()
                } else {
                    syncStatus = if (enable) "Wi-Fi On" else "Wi-Fi Off"
                    renderStatusBar()
                    renderSensorsView(force = true)
                    uiHandler.postDelayed({ if (isOnTab(MainTab.SENSORS)) renderSensorsView(force = true) }, 1200L)
                    uiHandler.postDelayed({ if (isOnTab(MainTab.SENSORS)) renderSensorsView(force = true) }, 3500L)
                }
            },
            onOpenWifiNetworks = { openWifiSettingsPanel() },
            onCycleAutoLap = {
                val choices = store.autoLapKmChoices
                val now = recorder?.autoLapKm ?: store.autoLapKm
                val next = choices[(choices.indexOf(now) + 1).mod(choices.size)]
                // Through the recorder when it is there, so a ride in progress picks it up.
                recorder?.setAutoLapKm(next) ?: run { store.autoLapKm = next }
                renderSensorsView(force = true)
            }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
    }

    private fun stopSensorsScan() {
        isScanningSensors = false
        recorder?.bleSensors?.stopScan()
    }

    private fun refreshActivitiesView() {
        val entries = store.loadRideHistory()
        val pendingIds = store.listPendingFits().map { it.nameWithoutExtension }.toSet()
        activitiesView.render(entries, pendingIds)
    }

    private fun bindScreensEditor(midRide: Boolean) {
        val pages = activeComputerProfile().pages
        editingPageIndex = editingPageIndex.coerceIn(0, pages.lastIndex.coerceAtLeast(0))
        screensView.bind(
            profiles = computerProfiles,
            activeProfileIndex = activeProfileIndex,
            initialPageIndex = editingPageIndex,
            midRide = midRide
        )
    }

    private fun renderSensorsView(force: Boolean = false) {
        if (!::sensorsView.isInitialized) return
        val s = currentSnap
        val wifi = WifiController.getStatus(this)
        sensorsView.render(
            SensorsViewState(
                savedDevices = store.loadSavedDevices(),
                scannedDevices = lastScannedDevices,
                isScanning = isScanningSensors,
                powerConnected = s.powerConnected,
                hrConnected = s.hrConnected,
                radarConnected = s.radarConnected,
                connectedAddresses = recorder?.bleSensors?.connectedAddresses,
                cadenceConnected = recorder?.bleSensors?.isCadenceConnected,
                djiState = s.djiState,
                livePowerWatts = s.power3sWatts ?: s.powerWatts,
                liveHrBpm = s.heartRateBpm,
                liveCadenceRpm = s.cadenceRpm,
                radarTargetCount = s.radarTargets.size,
                wifiEnabled = wifi.enabled,
                wifiConnected = wifi.connected,
                wifiSsid = wifi.ssid,
                batteries = s.sensorBatteries,
                autoLapKm = recorder?.autoLapKm ?: store.autoLapKm,
                updateLine = AutoUpdater.statusLine(this)
            ),
            force = force
        )
    }

    // ── Edge-to-Edge Persistent Monochrome Bottom Navbar ──────────────────────

    private fun buildBottomNavBar() {
        bottomNavBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.GROUND)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val hairline = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(FormTheme.LINE)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(14))
        }
        navTabs.clear()

        fun addTab(key: String, kind: NavIconView.Kind, title: String, onTap: () -> Unit) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                isFocusable = true
                setOnClickListener { onTap() }
            }
            val pill = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(32))
            }
            val icon = NavIconView(this, kind, FormTheme.DIM).apply {
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            }
            pill.addView(icon)
            val lbl = TextView(this).apply {
                text = title
                setTextColor(FormTheme.DIM)
                textSize = 10.5f
                typeface = FormTheme.fontRegular
                gravity = Gravity.CENTER_HORIZONTAL
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, dp(4), 0, 0)
                maxLines = 1
            }
            col.addView(pill)
            col.addView(lbl)
            row.addView(col)
            navTabs += NavTabHolder(key, col, pill, icon, lbl)
        }

        addTab("overview", NavIconView.Kind.OVERVIEW, "Overview") { selectMainTab(MainTab.OVERVIEW) }
        addTab("activities", NavIconView.Kind.ACTIVITIES, "Activities") { selectMainTab(MainTab.ACTIVITIES) }
        addTab("screens", NavIconView.Kind.SCREENS, "Screens") { selectMainTab(MainTab.SCREENS) }
        addTab("trainer", NavIconView.Kind.TRAINER, "Trainer") { openTrainerTab() }
        addTab("sensors", NavIconView.Kind.SENSORS, "Sensors") { selectMainTab(MainTab.SENSORS) }

        bottomNavBar.addView(hairline)
        bottomNavBar.addView(row)
    }

    private fun updateBottomNavHighlight(activeKey: String) {
        val activePillBg = GradientDrawable().apply {
            setColor(FormTheme.NAV_ACTIVE_PILL)
            cornerRadius = dp(999).toFloat()
        }
        for (t in navTabs) {
            val isActive = t.key == activeKey
            t.pill.background = if (isActive) activePillBg else null
            t.icon.setIconColor(if (isActive) FormTheme.INK else FormTheme.DIM)
            t.label.setTextColor(if (isActive) FormTheme.INK else FormTheme.DIM)
            t.label.typeface = if (isActive) FormTheme.fontSemiBold else FormTheme.fontRegular
        }
    }

    private fun selectMainTab(tab: MainTab) = show(Screen.Tab(tab))

    /**
     * The one screen transition. Releases what the old screen held, records the new one, and
     * sets every piece of chrome and every content view from it.
     */
    private fun show(next: Screen) {
        val prev = screen
        if (prev.keepsTrainerAlive && !next.keepsTrainerAlive) {
            trainerRemote.stop()
            trainerLinked = false
            uiHandler.removeCallbacks(trainerLookupTimeout)
            if (wifiOnForTrainer) {
                wifiOnForTrainer = false
                WifiController.setWifiEnabled(this, false)
            }
        }
        if (next != Screen.Tab(MainTab.SENSORS)) stopSensorsScan()
        screen = next
        onOverviewForUpdate = next == Screen.Tab(MainTab.OVERVIEW)

        // A change of screen counts as the rider's doing; leaving the HUD ends any dimming.
        stepScreenPower(currentSnap, null, riderInput = true)
        updateKeepScreenOn()
        setQuickDrawerOpen(false)

        val onRide = next is Screen.Ride
        val tab = (next as? Screen.Tab)?.tab
        setScreenGround(if (onRide || next is Screen.TrainerRemote) FormTheme.OLED_BLACK else FormTheme.GROUND)
        // The ride HUD runs edge to edge so its 1dp grid hairlines span the full OLED width.
        val topPad = if (onRide) dp(12) else dp(16)
        val sidePad = if (onRide) 0 else dp(16)
        topBar.setPadding(topPad, 0, topPad, 0)
        contentHost.setPadding(sidePad, 0, sidePad, 0)
        rideZoneBar.visibility = visibleIf(onRide)

        homeView.visibility = visibleIf(tab == MainTab.OVERVIEW)
        activitiesView.visibility = visibleIf(tab == MainTab.ACTIVITIES)
        screensView.visibility = visibleIf(tab == MainTab.SCREENS || next is Screen.EditFieldsMidRide)
        sensorsView.visibility = visibleIf(tab == MainTab.SENSORS)
        rideView.visibility = visibleIf(onRide)
        postRideSummaryView.visibility = visibleIf(next is Screen.PostRideSummary)
        trainerView.visibility = visibleIf(next is Screen.TrainerRemote)
        djiSheetView.visibility = visibleIf(next is Screen.DjiSheet)
        routesView.visibility = visibleIf(next is Screen.Routes)
        wifiPickerView.visibility = visibleIf(next is Screen.Wifi)
        if (prev is Screen.Wifi && next !is Screen.Wifi) wifiPickerView.onHidden()
        if (next is Screen.Wifi && prev !is Screen.Wifi) wifiPickerView.onShown()
        bottomNavBar.visibility = visibleIf(tab != null)
        if (tab != null) updateBottomNavHighlight(tab.key)

        renderStatusBar()
        renderAlertBanner(currentSnap)

        when (next) {
            is Screen.Tab -> when (next.tab) {
                MainTab.OVERVIEW -> refreshHomeWorkout()
                MainTab.ACTIVITIES -> refreshActivitiesView()
                MainTab.SCREENS -> bindScreensEditor(midRide = false)
                MainTab.SENSORS -> renderSensorsView(force = true)
            }
            is Screen.Ride -> {
                updateRidePageVisibility()
                updateDrawerState()
                if (currentSnap.isRecording) renderRideHud(currentSnap)
            }
            is Screen.EditFieldsMidRide -> bindScreensEditor(midRide = true)
            is Screen.DjiSheet -> updateDjiSheetUi()
            is Screen.Routes -> bindRoutesView(fromTop = prev !is Screen.Routes)
            is Screen.PostRideSummary, is Screen.TrainerRemote, is Screen.Wifi -> Unit
        }
    }

    /** Opens the route list over the current screen: Overview before a ride, the HUD during one. */
    private fun openRoutes() {
        val from = screen
        if (from is Screen.Routes) return
        show(Screen.Routes(returnTo = if (currentSnap.isRecording) Screen.Ride else from))
    }

    private fun bindRoutesView(fromTop: Boolean) {
        val riding = currentSnap.isRecording
        routesView.bind(
            courses = store.loadCourses(),
            // During a ride the route that counts is the one being followed, not the stored choice.
            chosenId = if (riding) currentSnap.route?.id else store.selectedCourseId,
            mode = if (riding) RoutesView.Mode.RIDING else RoutesView.Mode.BEFORE_RIDE,
            here = recorder?.currentLatLon(),
            fromTop = fromTop
        )
    }

    private fun visibleIf(shown: Boolean): Int = if (shown) View.VISIBLE else View.GONE

    // ── Overview Screen ───────────────────────────────────────────────────────

    private fun buildHomeView() {
        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.HOME_GROUND)
        }

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }

        // 1. Editorial header: "Sun, 6 Dec" + "Overview." + circular FormMark button
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(2), dp(2), dp(2), dp(14))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        homeDateText = TextView(this).apply {
            text = SimpleDateFormat("EEE, d MMM", Locale.US).format(Date())
            setTextColor(FormTheme.MUTED)
            textSize = 13f
            typeface = FormTheme.fontRegular
            setPadding(0, 0, 0, dp(2))
        }
        val overviewTitle = TextView(this).apply {
            text = FormTheme.editorialHeadline("Overview")
            setTextColor(FormTheme.INK)
            textSize = 32f
            letterSpacing = -0.04f
            typeface = FormTheme.fontSemiBold
            includeFontPadding = false
        }
        titleCol.addView(homeDateText)
        titleCol.addView(overviewTitle)

        val markBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 21)
            setOnClickListener { selectMainTab(MainTab.SENSORS) }
            addView(
                FormMarkView(this@HeadUnitActivity, FormTheme.INK).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
        }
        headerRow.addView(titleCol)
        headerRow.addView(markBtn)

        // 2. Full-bleed photography "Your next session · Today" Hero Card
        heroSessionCard = EditorialHeroCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(248))
            setOnClickListener {
                val workout = pickTodaysWorkout()
                startRideAndShow(workout, landingPage = if (workout != null) 0 else 1)
            }
        }

        // 3. Horizontal action banner card ("Free ride" + crisp white [ Start ] pill)
        freeRideCardView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 20)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            // Lands directly on the rider's primary custom data screen.
            setOnClickListener { startRideAndShow(workout = null, landingPage = 1) }
        }
        val freeRideCard = freeRideCardView as LinearLayout
        val freeIcon = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            background = keyBg(Color.parseColor("#182028"), FormTheme.LINE, radiusDp = 20)
            addView(
                PlayTriangleView(this@HeadUnitActivity, FormTheme.INK).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER)
                }
            )
        }
        val freeTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, dp(10), 0)
        }
        freeRideTitleText = TextView(this).apply {
            text = "Free ride"
            setTextColor(FormTheme.INK)
            textSize = 15.5f
            letterSpacing = -0.01f
            typeface = FormTheme.fontSemiBold
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        freeTextCol.addView(freeRideTitleText)
        freeRideSubtitleText = TextView(this).apply {
            text = "GPS · Radar · ClimbPro"
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontRegular
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        freeTextCol.addView(freeRideSubtitleText)

        val freeStartPill = TextView(this).apply {
            text = "Start"
            setTextColor(FormTheme.BLACK)
            textSize = 13.5f
            typeface = FormTheme.fontSemiBold
            gravity = Gravity.CENTER
            background = keyBg(FormTheme.WHITE, FormTheme.WHITE, radiusDp = 999)
            setPadding(dp(20), dp(9), dp(20), dp(9))
        }
        freeRideCard.addView(freeIcon)
        freeRideCard.addView(freeTextCol)
        freeRideCard.addView(freeStartPill)

        // 4. Compact GPX Route + Data Profile quick pills
        val quickChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        routesChipText = TextView(this).apply {
            text = "Routes"
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontMedium
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 999)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { openRoutes() }
        }
        profileChipText = TextView(this).apply {
            text = "Screens · ${activeComputerProfile().name}"
            setTextColor(FormTheme.INK)
            textSize = 12f
            typeface = FormTheme.fontMedium
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 999)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener {
                if (computerProfiles.size > 1) {
                    activeProfileIndex = (activeProfileIndex + 1) % computerProfiles.size
                    editingPageIndex = 0
                    rebuildDynamicRidePages()
                    updateProfileChip()
                } else {
                    selectMainTab(MainTab.SCREENS)
                }
            }
            setOnLongClickListener {
                selectMainTab(MainTab.SCREENS)
                true
            }
        }
        quickChipRow.addView(routesChipText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        quickChipRow.addView(spacer(dp(10)))
        quickChipRow.addView(profileChipText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 5. "This week" summary card (taps to Activities.)
        val weekCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 20)
            setPadding(dp(18), dp(16), dp(18), dp(18))
            setOnClickListener { selectMainTab(MainTab.ACTIVITIES) }
        }
        val weekTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        weekTop.addView(
            TextView(this).apply {
                text = "This week"
                setTextColor(FormTheme.INK)
                textSize = 17.5f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        weekTop.addView(
            TextView(this).apply {
                text = "›"
                setTextColor(FormTheme.MUTED)
                textSize = 22f
                typeface = FormTheme.fontRegular
            }
        )
        val weekNums = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        weekDoneText = TextView(this).apply {
            text = "0h 00m"
            setTextColor(FormTheme.INK)
            textSize = 26f
            letterSpacing = -0.03f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        weekRightText = TextView(this).apply {
            text = "0 sessions"
            setTextColor(FormTheme.MUTED)
            textSize = 20f
            letterSpacing = -0.02f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
        }
        weekNums.addView(weekDoneText)
        weekNums.addView(weekRightText)

        val weekSubRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(12))
        }
        weekSubRow.addView(
            TextView(this).apply {
                text = "done"
                setTextColor(FormTheme.MUTED)
                textSize = 12f
                typeface = FormTheme.fontRegular
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        weekRightLabel = TextView(this).apply {
            text = "this week"
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontRegular
        }
        weekSubRow.addView(weekRightLabel)

        val barTrack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6))
            background = keyBg(Color.parseColor("#232C35"), Color.parseColor("#232C35"), radiusDp = 999)
        }
        weekProgressFill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(6))
            background = keyBg(FormTheme.WHITE, FormTheme.WHITE, radiusDp = 999)
        }
        barTrack.addView(weekProgressFill)

        weekCard.addView(weekTop)
        weekCard.addView(weekNums)
        weekCard.addView(weekSubRow)
        weekCard.addView(barTrack)

        homeRideTypeCards = RideTypeCardsView(this).apply {
            setSelected(store.selectedRideType)
            onSelect = { sub ->
                store.selectedRideType = sub.key
                refreshHomeWorkout()
            }
        }

        scrollContent.addView(headerRow)
        scrollContent.addView(heroSessionCard)
        scrollContent.addView(spacer(dp(12)))
        freeRideSpacer = spacer(dp(12))
        scrollContent.addView(freeRideCard)
        scrollContent.addView(freeRideSpacer)
        scrollContent.addView(homeRideTypeCards)
        scrollContent.addView(spacer(dp(12)))
        scrollContent.addView(quickChipRow)
        scrollContent.addView(spacer(dp(10)))
        scrollContent.addView(weekCard)

        val homeScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
            addView(scrollContent)
        }
        homeView.addView(homeScroll)
    }

    // ── Live Ride HUD (Edge-to-Edge OLED, Swipe + Tap + Vol±, Minimal Bar) ───

    private fun buildRideView() {
        rideView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.OLED_BLACK)
        }

        pageHost = SwipeFrameLayout(
            context = this,
            onSwipeLeft = { cycleRidePage(+1) },
            onSwipeRight = { cycleRidePage(-1) },
            onTap = { if (!quickDrawerOpen) cycleRidePage(+1) }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // ── Page 0: Pro Arc Gauge + Structured Workout Player ────────────────
        page0Workout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(4))
        }
        val stepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stepLabelText = TextView(this).apply {
            text = "FREE RIDE"
            setTextColor(FormTheme.INK)
            textSize = 17f
            letterSpacing = -0.01f
            typeface = FormTheme.fontSemiBold
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        stepTimerText = TextView(this).apply {
            text = "00:00"
            setTextColor(FormTheme.ACCENT)
            textSize = 24f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
        }
        stepRow.addView(stepLabelText)
        stepRow.addView(stepTimerText)

        nextStepText = TextView(this).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 12.5f
            typeface = FormTheme.fontRegular
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(4))
        }
        powerArcGauge = PowerArcGaugeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.5f)
        }
        rideGraphView = WorkoutGraphView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(68))
        }
        miniFooterText = TextView(this).apply {
            text = "0.0 km/h  ·  — bpm  ·  — rpm"
            setTextColor(FormTheme.INK)
            textSize = 15.5f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        page0Workout.addView(stepRow)
        page0Workout.addView(nextStepText)
        page0Workout.addView(powerArcGauge)
        page0Workout.addView(rideGraphView)
        page0Workout.addView(miniFooterText)

        // ── Map Page & Last Page (Laps) ──────────────────────────────────────
        page3Track = TrackMapView(this)
        page4Laps = LiveLapsPageView(this)

        rideView.addView(pageHost)
        rebuildDynamicRidePages()

        // Crisp 14dp pill page indicator row (zero verbose instruction text)
        pageIndicatorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18))
            setBackgroundColor(FormTheme.OLED_BLACK)
        }
        rideView.addView(pageIndicatorRow)

        // Minimal Gloved Bottom Ride Bar (#0E1217, 1dp #29323A top hairline, 52dp keys)
        val ridePad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E1217"))
        }
        ridePad.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                setBackgroundColor(FormTheme.LINE)
            }
        )
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }

        rideLeftBtn = makeRideKey("Lap", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            if (currentSnap.isPaused) {
                showPostRideSummary()
            } else {
                recorder?.markManualLap()
            }
        }

        rideMoreBtnWrap = FrameLayout(this)
        rideMoreBtn = makeRideKey("More", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            setQuickDrawerOpen(!quickDrawerOpen)
        }
        rideMoreDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(6), dp(6), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(8)
                marginEnd = dp(8)
            }
            background = FormTheme.surfaceDrawable(this@HeadUnitActivity, FormTheme.ACCENT, null, 999f, 0f)
        }
        rideMoreBtnWrap.addView(
            rideMoreBtn,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        rideMoreBtnWrap.addView(rideMoreDot)

        rideRightBtn = makeRideKey("Pause", FormTheme.WHITE, FormTheme.BLACK, FormTheme.WHITE) {
            recorder?.togglePause()
        }

        controls.addView(rideLeftBtn, LinearLayout.LayoutParams(0, dp(52), 0.9f))
        controls.addView(spacer(dp(6)))
        controls.addView(rideMoreBtnWrap, LinearLayout.LayoutParams(0, dp(52), 0.9f))
        controls.addView(spacer(dp(6)))
        controls.addView(rideRightBtn, LinearLayout.LayoutParams(0, dp(52), 1.3f))
        ridePad.addView(controls)
        rideView.addView(ridePad)

        rebuildPageIndicatorPills()
    }

    /**
     * Rebuilds pages 1..N inside [pageHost] from [activeComputerProfile] with razor-sharp
     * edge-to-edge 1dp #29323A hairlines, Hero numeric/graph slot, and 1–2 col × 2–4 row grid.
     */
    private fun rebuildDynamicRidePages() {
        if (!::pageHost.isInitialized) return
        pageHost.removeAllViews()
        dynamicPageViews.clear()
        dynamicBindings.clear()
        dynamicBindingsByPage.clear()

        pageHost.addView(
            page0Workout,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val profile = activeComputerProfile()
        for (rawPage in profile.pages) {
            val spec = rawPage.normalized()
            val bindingsBefore = dynamicBindings.size
            val pageView = buildDynamicPageView(spec)
            dynamicBindingsByPage += dynamicBindings.subList(bindingsBefore, dynamicBindings.size).toList()
            dynamicPageViews += pageView
            pageHost.addView(
                pageView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )
        }

        pageHost.addView(
            page3Track,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        pageHost.addView(
            page4Laps,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val total = totalRidePages().coerceAtLeast(1)
        if (ridePage >= total) ridePage = total - 1
        rebuildPageIndicatorPills()
        updateRidePageVisibility()
    }

    private fun buildDynamicPageView(spec: ComputerPageSpec): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.OLED_BLACK)
        }

        // Optional Hero Slot at top (edge-to-edge, 1dp bottom hairline)
        if (spec.showHero) {
            val heroSlot = buildDynamicCellView(
                fieldId = spec.hero,
                isHero = true,
                columns = 1,
                rows = spec.rows
            )
            val heroHeight = if (FieldCatalog.isGraphField(spec.hero)) dp(132) else LinearLayout.LayoutParams.WRAP_CONTENT
            page.addView(
                heroSlot,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, heroHeight)
            )
            page.addView(horizontalHairline())
        }

        // Dynamic 1–2 cols × 2–4 rows Grid with crisp 1dp hairlines
        val cols = spec.columns.coerceIn(1, 2)
        val rows = spec.rows.coerceIn(2, 4)
        var slotIdx = 0
        for (r in 0 until rows) {
            if (r > 0) page.addView(horizontalHairline())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for (c in 0 until cols) {
                if (c > 0) row.addView(verticalHairline())
                val fieldId = spec.grid.getOrElse(slotIdx++) { "speed" }
                val cell = buildDynamicCellView(
                    fieldId = fieldId,
                    isHero = false,
                    columns = cols,
                    rows = rows
                )
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            }
            page.addView(row)
        }
        return page
    }

    private fun buildDynamicCellView(
        fieldId: String,
        isHero: Boolean,
        columns: Int,
        rows: Int
    ): View {
        // 1. Live 60s Rolling Graph cell (Power / HR / Elevation)
        if (fieldId == "powerGraph" || fieldId == "hrGraph" || fieldId == "elevationGraph") {
            val kind = LiveMetricGraphView.MetricKind.fromFieldId(fieldId)
            val graph = LiveMetricGraphView(this, kind).apply {
                setFillBackground(false)
                setCompactHeader(false)
            }
            dynamicBindings += DynamicCellBinding.LiveGraph(fieldId, kind, graph)
            return FrameLayout(this).apply {
                setBackgroundColor(FormTheme.OLED_BLACK)
                addView(
                    graph,
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                )
            }
        }

        // 2. Workout Profile Graph cell
        if (fieldId == "workoutGraph") {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(FormTheme.OLED_BLACK)
                setPadding(dp(10), dp(6), dp(10), dp(8))
            }
            val titleView = TextView(this).apply {
                text = "WORKOUT"
                setTextColor(FormTheme.MUTED)
                textSize = 9.5f
                letterSpacing = 0.11f
                typeface = FormTheme.fontBold
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val graph = WorkoutGraphView(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(4)
                }
            }
            box.addView(titleView)
            box.addView(graph)
            dynamicBindings += DynamicCellBinding.WorkoutMiniGraph(fieldId, titleView, graph)
            return box
        }

        // 3. Numeric Metric cell (Hero or Grid)
        val fieldSpec = FieldCatalog.byId(fieldId)
        val labelText = if (!isHero && fieldSpec.unit.isNotEmpty()) {
            "${fieldSpec.label.uppercase(Locale.US)} · ${fieldSpec.unit.uppercase(Locale.US)}"
        } else {
            fieldSpec.label.uppercase(Locale.US)
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(FormTheme.OLED_BLACK)
            if (isHero) {
                setPadding(dp(12), dp(10), dp(12), dp(10))
            } else {
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }
        }

        val lbl = TextView(this).apply {
            text = labelText
            setTextColor(FormTheme.MUTED)
            textSize = if (isHero) 10f else 9.5f
            letterSpacing = 0.10f
            typeface = FormTheme.fontBold
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }

        val targetSp = when {
            isHero -> 70
            columns == 1 && rows <= 2 -> 62
            columns == 1 && rows == 3 -> 52
            columns == 1 -> 44
            rows <= 2 -> 46
            rows == 3 -> 38
            else -> 32
        }

        if (isHero && fieldSpec.unit.isNotEmpty()) {
            val valRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                setPadding(0, dp(2), 0, 0)
            }
            val valView = TextView(this).apply {
                text = "—"
                setTextColor(FormTheme.DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, targetSp.toFloat())
                letterSpacing = -0.04f
                typeface = FormTheme.fontSemiBold
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
            }
            val unitView = TextView(this).apply {
                text = fieldSpec.unit
                setTextColor(FormTheme.MUTED)
                textSize = 18f
                typeface = FormTheme.fontMedium
                includeFontPadding = false
                setPadding(dp(5), 0, 0, dp(8))
                visibility = View.GONE
            }
            valRow.addView(valView)
            valRow.addView(unitView)
            box.addView(lbl)
            box.addView(valRow)
            dynamicBindings += DynamicCellBinding.Metric(fieldId, lbl, valView, unitView)
        } else {
            val valView = TextView(this).apply {
                text = "—"
                setTextColor(FormTheme.DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, targetSp.toFloat())
                letterSpacing = if (isHero) -0.04f else -0.03f
                typeface = FormTheme.fontSemiBold
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp((targetSp * 1.28f).toInt())
                ).apply { topMargin = dp(4) }
            }
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                valView,
                if (isHero) 32 else 18,
                targetSp,
                2,
                TypedValue.COMPLEX_UNIT_SP
            )
            box.addView(lbl)
            box.addView(valView)
            dynamicBindings += DynamicCellBinding.Metric(fieldId, lbl, valView, null)
        }
        return box
    }

    private fun horizontalHairline(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        setBackgroundColor(FormTheme.LINE)
    }

    private fun verticalHairline(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT)
        setBackgroundColor(FormTheme.LINE)
    }

    private fun rebuildPageIndicatorPills() {
        if (!::pageIndicatorRow.isInitialized) return
        pageIndicatorRow.removeAllViews()
        val total = totalRidePages().coerceAtLeast(1)
        for (i in 0 until total) {
            val active = i == ridePage
            val pill = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    if (active) dp(18) else dp(4),
                    dp(4)
                ).apply {
                    if (i > 0) marginStart = dp(6)
                }
                background = FormTheme.surfaceDrawable(
                    this@HeadUnitActivity,
                    if (active) FormTheme.INK else FormTheme.DOT_OFF,
                    null,
                    2f,
                    0f
                )
            }
            pageIndicatorRow.addView(pill)
        }
    }

    // ── Collapsible Quick Drawer Sheet (Bell, Edit Fields, Live, Light, DJI, Music) ──

    private fun buildQuickDrawerOverlay() {
        quickDrawerScrim = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#A6000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { setQuickDrawerOpen(false) }
        }

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(FormTheme.PANEL)
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(1), FormTheme.LINE)
            }
            setPadding(dp(16), dp(10), dp(16), dp(18))
            isClickable = true
            isFocusable = true
            setOnClickListener { resetDrawerAutoDismiss() }
        }

        // Top drag pill
        val handle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            background = FormTheme.surfaceDrawable(this@HeadUnitActivity, FormTheme.LINE, null, 999f, 0f)
        }
        sheet.addView(handle)

        // Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        headerRow.addView(
            TextView(this).apply {
                text = "QUICK ACTIONS"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        headerRow.addView(
            TextView(this).apply {
                text = "Close"
                setTextColor(FormTheme.INK)
                textSize = 12f
                typeface = FormTheme.fontSemiBold
                background = keyBg(FormTheme.BTN_BG, FormTheme.LINE, radiusDp = 999)
                setPadding(dp(12), dp(5), dp(12), dp(5))
                setOnClickListener { setQuickDrawerOpen(false) }
            }
        )
        sheet.addView(headerRow)

        // Row 1: Bike Bell | Edit Fields
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        drawerBellBtn = makeDrawerTile("Bike Bell", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.audioCues?.bikeBell()
            drawerBellBtn.text = "Bell Rung"
            drawerBellBtn.setTextColor(FormTheme.ACCENT)
            resetDrawerAutoDismiss()
            uiHandler.postDelayed({
                if (::drawerBellBtn.isInitialized) {
                    drawerBellBtn.text = "Bike Bell"
                    drawerBellBtn.setTextColor(FormTheme.INK)
                }
            }, 900L)
        }
        drawerFieldsBtn = makeDrawerTile("Edit Fields", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            setQuickDrawerOpen(false)
            val pages = activeComputerProfile().pages
            editingPageIndex = (ridePage - 1).coerceIn(0, pages.lastIndex.coerceAtLeast(0))
            show(Screen.EditFieldsMidRide)
        }
        row1.addView(drawerBellBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        row1.addView(spacer(dp(8)))
        row1.addView(drawerFieldsBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        sheet.addView(row1)
        sheet.addView(spacer(dp(8)))

        // Row 2: Live Track | DJI Cam
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        drawerLiveBtn = makeDrawerTile("Live ON", FormTheme.SUCCESS_BG, FormTheme.SUCCESS_TEXT, FormTheme.SUCCESS_BORDER) {
            liveTrackEnabled = !liveTrackEnabled
            if (!liveTrackEnabled) companionServer.sendLiveTrackEvent(JSONObject().put("type", "LIVE_END"))
            updateDrawerState()
            resetDrawerAutoDismiss()
        }
        drawerDjiBtn = makeDrawerTile("DJI Cam", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            setQuickDrawerOpen(false)
            toggleDjiSheet(true)
        }
        row2.addView(drawerLiveBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        row2.addView(spacer(dp(8)))
        row2.addView(drawerDjiBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        sheet.addView(row2)
        sheet.addView(spacer(dp(8)))

        // Row 3: Route. Load one, switch, or stop following, without ending the ride.
        drawerRouteBtn = makeDrawerTile("Route", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            setQuickDrawerOpen(false)
            openRoutes()
        }
        sheet.addView(
            drawerRouteBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
        )

        // Row 4: Discard Ride (only visible when Paused, 2-tap gloved confirmation)
        drawerDiscardBtn = makeSteelButton(
            "Discard ride",
            FormTheme.DANGER_BG,
            FormTheme.DANGER_TEXT,
            FormTheme.DANGER_BORDER,
            radiusDp = 12
        ) {
            val open = drawer as? Drawer.Open
            if (open != null && !open.discardArmed) {
                drawer = open.copy(discardArmed = true)
                drawerDiscardBtn.text = "Tap again to discard"
                resetDrawerAutoDismiss()
            } else if (open != null) {
                setQuickDrawerOpen(false)
                if (liveTrackEnabled) companionServer.sendLiveTrackEvent(JSONObject().put("type", "LIVE_END"))
                recorder?.discardRide()
                showHomeScreen()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(10)
            }
            visibility = View.GONE
        }
        sheet.addView(drawerDiscardBtn)

        quickDrawerScrim.addView(
            sheet,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
    }

    private fun setQuickDrawerOpen(open: Boolean) {
        // Opening always starts un-armed, so a half-confirmed discard never survives a close.
        drawer = if (open) Drawer.Open() else Drawer.Closed
        uiHandler.removeCallbacks(autoDismissDrawerRunnable)
        if (!::quickDrawerScrim.isInitialized) return
        if (open) {
            drawerDiscardBtn.text = "Discard ride"
            updateDrawerState()
            quickDrawerScrim.visibility = View.VISIBLE
            resetDrawerAutoDismiss()
        } else {
            quickDrawerScrim.visibility = View.GONE
        }
    }

    private fun resetDrawerAutoDismiss() {
        uiHandler.removeCallbacks(autoDismissDrawerRunnable)
        if (quickDrawerOpen) uiHandler.postDelayed(autoDismissDrawerRunnable, 8_000L)
    }

    private fun updateDrawerState() {
        if (!::drawerLiveBtn.isInitialized) return
        val s = currentSnap
        when {
            liveTrackEnabled && companionServer.isPhoneConnected -> {
                drawerLiveBtn.text = "Live · Relay ON"
                drawerLiveBtn.setTextColor(FormTheme.SUCCESS_TEXT)
                drawerLiveBtn.background = keyBg(FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, radiusDp = 12)
            }
            liveTrackEnabled -> {
                drawerLiveBtn.text = "Live · No Phone"
                drawerLiveBtn.setTextColor(FormTheme.INK)
                drawerLiveBtn.background = keyBg(FormTheme.BTN_BG, FormTheme.LINE, radiusDp = 12)
            }
            else -> {
                drawerLiveBtn.text = "Live OFF"
                drawerLiveBtn.setTextColor(FormTheme.MUTED)
                drawerLiveBtn.background = keyBg(FormTheme.BTN_BG, FormTheme.BTN_BORDER, radiusDp = 12)
            }
        }

        val dji = s.djiState
        when {
            dji.recording -> {
                drawerDjiBtn.text = "REC ${formatSec(dji.recordingSec)}"
                drawerDjiBtn.setTextColor(FormTheme.WHITE)
                drawerDjiBtn.background = keyBg(FormTheme.ALERT_RED, FormTheme.ALERT_RED, radiusDp = 12)
            }
            dji.connected -> {
                val batt = dji.batteryPercent?.let { " $it%" } ?: ""
                drawerDjiBtn.text = "DJI$batt"
                drawerDjiBtn.setTextColor(FormTheme.SUCCESS_TEXT)
                drawerDjiBtn.background = keyBg(FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, radiusDp = 12)
            }
            else -> {
                drawerDjiBtn.text = "DJI Cam"
                drawerDjiBtn.setTextColor(FormTheme.INK)
                drawerDjiBtn.background = keyBg(FormTheme.BTN_BG, FormTheme.BTN_BORDER, radiusDp = 12)
            }
        }

        val route = s.route
        if (route == null) {
            drawerRouteBtn.text = "Route · Follow one"
            drawerRouteBtn.setTextColor(FormTheme.INK)
        } else {
            drawerRouteBtn.text = if (route.finished) {
                "Route · ${route.name} · complete"
            } else {
                String.format(Locale.US, "Route · %s · %.1f km to go", route.name, route.remainingM / 1000.0)
            }
            drawerRouteBtn.setTextColor(FormTheme.SUCCESS_TEXT)
        }

        drawerDiscardBtn.visibility = if (s.isPaused) View.VISIBLE else View.GONE

        // Update subtle indicator dot on More button
        if (::rideMoreDot.isInitialized) {
            when {
                dji.recording -> {
                    rideMoreDot.visibility = View.VISIBLE
                    rideMoreDot.background = FormTheme.surfaceDrawable(this, FormTheme.ALERT_RED, null, 999f, 0f)
                }
                liveTrackEnabled -> {
                    rideMoreDot.visibility = View.VISIBLE
                    rideMoreDot.background = FormTheme.surfaceDrawable(this, FormTheme.ACCENT, null, 999f, 0f)
                }
                else -> {
                    rideMoreDot.visibility = View.GONE
                }
            }
        }
    }

    // ── DJI Sheet & Trainer Remote ────────────────────────────────────────────

    private fun buildDjiSheetView() {
        djiSheetView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.HOME_GROUND)
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
        }
        val kicker = TextView(this).apply {
            text = "DJI OSMO ACTION · BLE REMOTE"
            setTextColor(FormTheme.MUTED)
            textSize = 10f
            letterSpacing = 0.12f
            typeface = FormTheme.fontBold
        }
        djiSheetStatus = TextView(this).apply {
            text = "Connect DJI in Sensors."
            setTextColor(FormTheme.INK)
            textSize = 22f
            letterSpacing = -0.03f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(14))
        }
        djiRecBigBtn = makeSteelButton("Start recording", FormTheme.WHITE, FormTheme.BLACK, FormTheme.WHITE, radiusDp = 28) {
            if (!currentSnap.djiState.connected) {
                // Pairing happens in Sensors, which is not reachable in the middle of a ride.
                if (currentSnap.isRecording) toggleDjiSheet(false) else selectMainTab(MainTab.SENSORS)
            } else {
                recorder?.toggleDjiRecording()
                toggleDjiSheet(false)
            }
        }

        val modeRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val videoBtn = makeSteelButton("Video", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.VIDEO)
            recorder?.audioCues?.intervalCountdown()
        }
        val slowMoBtn = makeSteelButton("Slow-Mo", FormTheme.BTN_BG, FormTheme.ACCENT, FormTheme.ACCENT) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.SLOW_MO)
            recorder?.audioCues?.intervalCountdown()
        }
        modeRow1.addView(videoBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        modeRow1.addView(spacer(dp(8)))
        modeRow1.addView(slowMoBtn, LinearLayout.LayoutParams(0, dp(52), 1f))

        val modeRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val photoBtn = makeSteelButton("Photo", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.PHOTO)
            recorder?.audioCues?.intervalCountdown()
        }
        val hyperBtn = makeSteelButton("Hyperlapse", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.HYPERLAPSE)
            recorder?.audioCues?.intervalCountdown()
        }
        modeRow2.addView(photoBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        modeRow2.addView(spacer(dp(8)))
        modeRow2.addView(hyperBtn, LinearLayout.LayoutParams(0, dp(52), 1f))

        val powerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val qsBtn = makeSteelButton("QuickSwitch", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.quickSwitch()
        }
        val tagBtn = makeSteelButton("Highlight", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.highlightTag()
            recorder?.audioCues?.lapMarked()
        }
        val sleepBtn = makeSteelButton("Sleep Cam", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.sleepCamera()
            toggleDjiSheet(false)
        }
        powerRow.addView(qsBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        powerRow.addView(spacer(dp(8)))
        powerRow.addView(tagBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        powerRow.addView(spacer(dp(8)))
        powerRow.addView(sleepBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        val closeBtn = makeSteelButton("Done", FormTheme.PANEL, FormTheme.INK, FormTheme.LINE) {
            toggleDjiSheet(false)
        }

        djiSheetView.addView(kicker)
        djiSheetView.addView(djiSheetStatus)
        djiSheetView.addView(djiRecBigBtn)
        djiSheetView.addView(spacer(dp(12)))
        djiSheetView.addView(modeRow1)
        djiSheetView.addView(spacer(dp(8)))
        djiSheetView.addView(modeRow2)
        djiSheetView.addView(spacer(dp(8)))
        djiSheetView.addView(powerRow)
        djiSheetView.addView(spacer(dp(14)))
        djiSheetView.addView(closeBtn)
    }

    private fun updateDjiSheetUi() {
        if (!::djiSheetStatus.isInitialized || screen !is Screen.DjiSheet) return
        val dji = currentSnap.djiState
        if (!dji.connected) {
            djiSheetStatus.text = dji.statusText ?: "Not connected"
            djiRecBigBtn.text = "Connect DJI in Sensors."
            return
        }
        val batt = dji.batteryPercent?.let { " · $it%" } ?: ""
        val recSuffix = if (dji.recording) " · REC ${formatSec(dji.recordingSec)}" else " · GPS Linked"
        djiSheetStatus.text = "${dji.mode}$batt$recSuffix"
        djiRecBigBtn.text = if (dji.recording) "Stop recording (${formatSec(dji.recordingSec)})" else "Start recording"
    }

    private fun toggleDjiSheet(open: Boolean) {
        val current = screen
        if (open) {
            if (current !is Screen.DjiSheet) show(Screen.DjiSheet(returnTo = current))
        } else if (current is Screen.DjiSheet) {
            show(current.returnTo)
        }
    }

    private fun buildTrainerRemoteView() {
        trainerView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(10))
        }

        trainerStatusText = TextView(this).apply {
            text = "TRAINER REMOTE · SCAN QR ON FORM MOBILE"
            setTextColor(FormTheme.MUTED)
            textSize = 10.5f
            letterSpacing = 0.12f
            typeface = FormTheme.fontBold
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(6))
        }
        trainerGauge = PowerArcGaugeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.3f)
        }
        trainerMetricsText = TextView(this).apply {
            text = "— bpm  ·  — rpm  ·  0.0 km/h  ·  0.0%"
            setTextColor(FormTheme.INK)
            textSize = 15.5f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(10))
        }

        val ergRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val easierBtn = makeRideKey("− Easier", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            trainerRemote.easier()
            recorder?.audioCues?.intervalCountdown()
        }
        val harderBtn = makeRideKey("+ Harder", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            trainerRemote.harder()
            recorder?.audioCues?.intervalCountdown()
        }
        ergRow.addView(easierBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        ergRow.addView(spacer(dp(6)))
        ergRow.addView(harderBtn, LinearLayout.LayoutParams(0, dp(52), 1f))

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val simBtn = makeRideKey("SIM", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.setControlMode("simulation") }
        val ergBtn = makeRideKey("ERG", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.setControlMode("power") }
        val offBtn = makeRideKey("OFF", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) { trainerRemote.setControlMode("off") }
        modeRow.addView(simBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        modeRow.addView(spacer(dp(6)))
        modeRow.addView(ergBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        modeRow.addView(spacer(dp(6)))
        modeRow.addView(offBtn, LinearLayout.LayoutParams(0, dp(42), 1f))

        val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        trainerPauseBtn = makeRideKey("Pause", FormTheme.WHITE, FormTheme.BLACK, FormTheme.WHITE) { trainerRemote.pause() }
        val lapBtn = makeRideKey("Lap", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.lap(); recorder?.audioCues?.lapMarked() }
        val saveBtn = makeRideKey("Save", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.save() }
        val exitBtn = makeRideKey("Exit", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) { closeTrainerRemote() }
        ctrlRow.addView(trainerPauseBtn, LinearLayout.LayoutParams(0, dp(50), 1.15f))
        ctrlRow.addView(spacer(dp(6)))
        ctrlRow.addView(lapBtn, LinearLayout.LayoutParams(0, dp(50), 0.9f))
        ctrlRow.addView(spacer(dp(6)))
        ctrlRow.addView(saveBtn, LinearLayout.LayoutParams(0, dp(50), 0.9f))
        ctrlRow.addView(spacer(dp(6)))
        ctrlRow.addView(exitBtn, LinearLayout.LayoutParams(0, dp(50), 0.9f))

        trainerView.addView(trainerStatusText)
        trainerView.addView(trainerGauge)
        trainerView.addView(trainerMetricsText)
        trainerView.addView(ergRow)
        trainerView.addView(modeRow)
        trainerView.addView(ctrlRow)
    }

    /**
     * Read by the updater's background thread: an update may restart the app while the screen is
     * on only from Overview (a ride in progress is blocked separately by its journal).
     */
    @Volatile private var onOverviewForUpdate = false

    /** A trainer session is running on this screen (not just the screen waiting for one). */
    private var trainerLinked = false
    /** Wi-Fi was off and the remote turned it on; it goes off again when the remote closes. */
    private var wifiOnForTrainer = false
    private val trainerLookupTimeout = Runnable { onNoTrainerRide(phoneSilent = true) }

    /**
     * Trainer tab: the phone knows whether a trainer ride is open on the web (it has the
     * sign-in), so the unit asks it and opens the remote the moment it answers. No QR, no
     * stale link from last week.
     */
    private fun openTrainerTab() {
        if (currentSnap.isRecording) return
        if (screen is Screen.TrainerRemote && trainerLinked) return
        show(Screen.TrainerRemote)
        askPhoneForTrainerRide()
    }

    private fun askPhoneForTrainerRide() {
        uiHandler.removeCallbacks(trainerLookupTimeout)
        if (companionServer.requestTrainerLookup()) {
            trainerStatusText.text = "TRAINER · Looking for your trainer ride…"
            uiHandler.postDelayed(trainerLookupTimeout, 8_000L)
        } else {
            trainerStatusText.text = "TRAINER · Open Form on your phone to find your trainer ride"
        }
    }

    private fun onNoTrainerRide(phoneSilent: Boolean = false) {
        uiHandler.removeCallbacks(trainerLookupTimeout)
        if (screen !is Screen.TrainerRemote || trainerLinked) return
        trainerStatusText.text = if (phoneSilent) {
            "TRAINER · Your phone didn't answer. Open Form on it, then tap Trainer again"
        } else {
            "TRAINER · No trainer ride open. Start one on the web and it opens here"
        }
    }

    private fun openTrainerRemote(origin: String, code: String, secret: String) {
        // A trainer hand-off can arrive from the phone at any moment. It must not pull the
        // rider off a ride that is being recorded.
        if (currentSnap.isRecording) return
        uiHandler.removeCallbacks(trainerLookupTimeout)
        show(Screen.TrainerRemote)
        if (code.isNotEmpty() && secret.isNotEmpty()) {
            trainerLinked = true
            trainerStatusText.text = "TRAINER · Connecting ($code)…"
            // The remote talks to the web: Wi-Fi on for as long as it is open, if it was off.
            if (!WifiController.hasInternet(this) && !WifiController.isWifiEnabled(this)) {
                wifiOnForTrainer = WifiController.setWifiEnabled(this, true)
                if (wifiOnForTrainer) trainerStatusText.text = "TRAINER · Turning on Wi-Fi…"
            }
            trainerRemote.start(origin, code, secret)
            // A hand-off that arrives with the screen off must not start fetching until it is on again.
            if (windowState == WindowState.Hidden) trainerRemote.suspendPolling()
        } else {
            trainerStatusText.text = "TRAINER · Scan trainer QR in Form Mobile to hand off"
        }
    }

    private fun closeTrainerRemote() = showHomeScreen()

    private fun renderTrainerSnapshot(s: TrainerRemoteSnapshot) {
        lastTrainerSnap = s
        val profile = store.loadProfile()
        val conn = if (s.laptopConnected) "LIVE" else "WAITING"
        val title = s.workoutName ?: s.stepLabel ?: s.controlMode.uppercase(Locale.US)
        trainerStatusText.text = "TRAINER $conn · $title · ${formatSec(s.elapsedSec)}"
        val tMin = s.targetWatts?.let { it - 10 }
        val tMax = s.targetWatts?.let { it + 10 }
        trainerGauge.update(s.powerWatts, profile.ftpWatts, tMin, tMax, s.powerWatts?.let { p -> cachedProfile.weightKg?.let { kg -> p / kg } })
        trainerMetricsText.text = String.format(
            Locale.US,
            "%s bpm  ·  %s rpm  ·  %.1f km/h  ·  %+.1f%%",
            s.heartRateBpm?.toString() ?: "—",
            s.cadenceRpm?.toString() ?: "—",
            s.speedKmh ?: 0.0,
            s.gradePercent ?: 0.0
        )
        trainerPauseBtn.text = if (s.paused) "Resume" else "Pause"
    }

    // ── Home Data & Screen Transitions ────────────────────────────────────────

    private fun pickTodaysWorkout(): SyncedWorkout? {
        val list = store.loadWorkouts()
        if (list.isEmpty()) return null
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return list.firstOrNull { w ->
            w.source != "library" &&
                w.date.length >= 10 &&
                w.date.substring(0, 10) == todayStr
        }
    }

    private fun pickNextUpcomingWorkout(): SyncedWorkout? {
        val list = store.loadWorkouts()
        if (list.isEmpty()) return null
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return list
            .filter { w ->
                w.source != "library" &&
                    w.date.length >= 10 &&
                    w.date.substring(0, 10) > todayStr
            }
            .minByOrNull { it.date.substring(0, 10) }
    }

    private fun workoutDayLabel(dateIso: String): String {
        val key = dateIso.take(10)
        val isoFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val today = Date()
        val todayStr = isoFmt.format(today)
        if (key == todayStr) return "Today"
        val tomorrowStr = isoFmt.format(Calendar.getInstance().apply {
            time = today
            add(Calendar.DAY_OF_YEAR, 1)
        }.time)
        if (key == tomorrowStr) return "Tomorrow"
        val parsed = runCatching { isoFmt.parse(key) }.getOrNull() ?: return key
        return SimpleDateFormat("EEE, d MMM", Locale.US).format(parsed)
    }

    /** The route chosen for the next ride. Null when none is, or when a sync has removed it. */
    private fun selectedCourse(): com.formendurance.headunit.model.SyncedCourse? {
        val id = store.selectedCourseId ?: return null
        return store.loadCourses().firstOrNull { it.id == id }
    }

    private fun updateCourseButtonLabel() {
        val courses = store.loadCourses()
        val c = store.selectedCourseId?.let { id -> courses.firstOrNull { it.id == id } }
        if (c == null) {
            routesChipText.text = when (courses.size) {
                0 -> "Routes · None yet"
                else -> "Routes · Choose from ${courses.size}"
            }
            routesChipText.setTextColor(if (courses.isEmpty()) FormTheme.MUTED else FormTheme.INK)
            freeRideTitleText.text = "Free ride"
            freeRideSubtitleText.text = "GPS · Radar · ClimbPro"
        } else {
            routesChipText.text = "Route · ${c.name}"
            routesChipText.setTextColor(FormTheme.ACCENT)
            // Start now says what it will follow, in the place the rider is about to press.
            freeRideTitleText.text = c.name
            freeRideSubtitleText.text = String.format(Locale.US, "Route · %.1f km · tap Routes to change", c.distanceKm)
        }
        updateProfileChip()
    }

    private fun refreshHomeWorkout() {
        cachedProfile = store.loadProfile()
        recorder?.reloadProfileCache()
        homeDateText.text = SimpleDateFormat("EEE, d MMM", Locale.US).format(Date())
        updateCourseButtonLabel()
        val w = pickTodaysWorkout()
        val profile = cachedProfile
        if (w != null) {
            val h = w.durationMinutes / 60
            val m = w.durationMinutes % 60
            val durStr = if (h > 0) "${h}h ${String.format(Locale.US, "%02d", m)}m" else "${m}m"
            val sportLabel = if (w.isBrick) "Brick · Bike leg" else "Ride"
            val subText = when {
                w.isBrick && (w.brickRunMinutes ?: 0) > 0 ->
                    "$durStr bike · then ${w.brickRunMinutes}m run · FTP ${profile.ftpWatts} W"
                w.isBrick ->
                    "$durStr bike leg · FTP ${profile.ftpWatts} W"
                else ->
                    "$durStr · FTP ${profile.ftpWatts} W"
            }
            heroSessionCard.update(
                eyebrow = "Your next session · Today",
                sport = sportLabel,
                title = w.name,
                duration = subText,
                artAsset = if (w.isBrick) "art/brick.jpg" else "art/cycling.jpg"
            )
            freeRideCardView.visibility = View.VISIBLE
            freeRideSpacer.visibility = View.VISIBLE
        } else {
            val sub = RideSubtype.fromKey(store.selectedRideType)
            val next = pickNextUpcomingWorkout()
            val course = selectedCourse()
            val eyebrow = if (next != null) {
                "No workout today · Next ${workoutDayLabel(next.date)}"
            } else {
                "No workout planned"
            }
            val subText = if (course != null) {
                String.format(Locale.US, "Route · %s · %.1f km", course.name, course.distanceKm)
            } else {
                "Tap to start · FTP ${profile.ftpWatts} W"
            }
            heroSessionCard.update(
                eyebrow = eyebrow,
                sport = "${sub.label} ride",
                title = "Start a ride",
                duration = subText,
                artAsset = sub.assetPath
            )
            freeRideCardView.visibility = View.GONE
            freeRideSpacer.visibility = View.GONE
        }

        val weekAgoMs = System.currentTimeMillis() - 7L * 24L * 3600L * 1000L
        val allHistory = store.loadRideHistory()
        val weekEntries = allHistory.filter { it.optLong("startedAtMs", 0L) >= weekAgoMs }
        val weekSec = weekEntries.sumOf { it.optInt("movingSec", 0) }
        val wh = weekSec / 3600
        val wm = (weekSec % 3600) / 60
        weekDoneText.text = "${wh}h ${String.format(Locale.US, "%02d", wm)}m"
        val pending = store.listPendingFits().size
        if (pending > 0) {
            weekRightText.text = "$pending pending"
            weekRightLabel.text = "BLE sync"
        } else {
            weekRightText.text = "${weekEntries.size} ${if (weekEntries.size == 1) "session" else "sessions"}"
            weekRightLabel.text = "this week"
        }
        val targetSec = 6 * 3600f
        if (weekSec <= 0) {
            weekProgressFill.visibility = View.GONE
        } else {
            weekProgressFill.visibility = View.VISIBLE
            val frac = (weekSec / targetSec).coerceIn(0.04f, 1f)
            weekProgressFill.post {
                val parentW = (weekProgressFill.parent as? View)?.width ?: return@post
                weekProgressFill.layoutParams = FrameLayout.LayoutParams((parentW * frac).toInt().coerceAtLeast(dp(10)), dp(6))
            }
        }
    }

    private fun setScreenGround(color: Int) {
        // The window itself too: it is what shows behind a camera cut-out, and until now it
        // stayed on the launch frame's colour whatever screen was up.
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(color))
        outerFrame.setBackgroundColor(color)
        mainCol.setBackgroundColor(color)
    }

    /** Starts a ride and opens the HUD. Does nothing until the recorder service is bound. */
    /** Shows or withdraws "Forgot to start?" from the snapshot; the recorder decides when. */
    private fun renderStartPrompt(s: LiveRideSnapshot) {
        val offered = s.startPrompt as? StartPrompt.Offered
        val canAsk = offered != null && !s.isRecording && screen !is Screen.PostRideSummary &&
            screen !is Screen.TrainerRemote
        if (canAsk && !startPromptView.isAsking) {
            val minutes = ((System.currentTimeMillis() - offered!!.bufferedFromMs) / 60_000L).coerceAtLeast(1L)
            startPromptView.ask(
                PhoneApprovalView.Question(
                    eyebrow = "RIDING?",
                    title = "Forgot to start?",
                    subject = "You've been riding for about $minutes min",
                    detail = "Start now and the ride keeps those minutes.",
                    yes = "Start ride",
                    no = "Not now"
                )
            ) { start ->
                if (start) {
                    if (recorder?.acceptForgottenStart() == true) {
                        ridePage = 1
                        show(Screen.Ride)
                    }
                } else {
                    recorder?.dismissForgottenStart()
                }
            }
        } else if (!canAsk && startPromptView.isAsking) {
            startPromptView.dismiss()
        }
    }

    private fun startRideAndShow(workout: SyncedWorkout?, landingPage: Int) {
        val rec = recorder ?: return
        // If a ride is somehow already running, go back to it; never start over the top of it.
        if (!currentSnap.isRecording) {
            ridePage = landingPage
            rec.startRide(workout, selectedCourse(), store.selectedRideType)
        }
        show(Screen.Ride)
    }

    private fun showPostRideSummary() {
        val preview = recorder?.buildFinishPreview() ?: return
        postRideSummaryView.bind(preview)
        show(Screen.PostRideSummary)
    }

    private fun showHomeScreen() = selectMainTab(MainTab.OVERVIEW)

    private fun updateRidePageVisibility() {
        val total = totalRidePages().coerceAtLeast(1)
        ridePage = ridePage.coerceIn(0, total - 1)
        page0Workout.visibility = if (ridePage == 0) View.VISIBLE else View.GONE
        for (i in dynamicPageViews.indices) {
            dynamicPageViews[i].visibility = if (ridePage == i + 1) View.VISIBLE else View.GONE
        }
        page3Track.visibility = if (ridePage == total - 2) View.VISIBLE else View.GONE
        page4Laps.visibility = if (ridePage == total - 1) View.VISIBLE else View.GONE
        rebuildPageIndicatorPills()
        // A page that has just come on show is filled in full now; later ticks only keep it fresh.
        if (currentSnap.isRecording && screen is Screen.Ride) bindVisibleRidePage(currentSnap)
    }

    // ── Live Telemetry Rendering ──────────────────────────────────────────────

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)

    /** Sets the text only when it differs, so a steady value costs no layout pass. */
    private fun setTextIfChanged(view: TextView, text: CharSequence) {
        if (!view.text.contentEquals(text)) view.text = text
    }

    private fun renderStatusBar() {
        val s = currentSnap
        val clock = clockFormat.format(Date())
        val gpsTag = if (s.gpsLocked) "GPS" else "gps"
        val pwrTag = if (s.powerConnected) "PWR" else null
        val hrTag = if (s.hrConnected) "HR" else null
        val radTag = if (s.radarConnected) "RDR" else null
        val tokens = listOfNotNull(gpsTag, pwrTag, hrTag, radTag, "${s.batteryPercent}%").joinToString(" · ")

        if (s.isRecording && screen is Screen.Ride) {
            val leftText: String
            val leftColor: Int
            when {
                s.isPaused -> { leftText = "PAUSED"; leftColor = FormTheme.WARN_AMBER }
                s.autoPaused -> { leftText = "AUTO-PAUSED"; leftColor = FormTheme.WARN_AMBER }
                else -> { leftText = "RECORDING"; leftColor = FormTheme.INK }
            }
            setTextIfChanged(topBarLeftText, leftText)
            topBarLeftText.setTextColor(leftColor)
            if (statusBarLook != StatusBarLook.Ride) {
                statusBarLook = StatusBarLook.Ride
                topBarLeftText.textSize = 10.5f
                topBarLeftText.letterSpacing = 0.12f
                topBarLeftText.typeface = FormTheme.fontBold
            }
            setTextIfChanged(topBarRightText, tokens)
            topBarRightText.setTextColor(if (!s.gpsLocked) FormTheme.WARN_AMBER else FormTheme.MUTED)
        } else {
            setTextIfChanged(topBarLeftText, "$clock · $tokens")
            topBarLeftText.setTextColor(FormTheme.MUTED)
            if (statusBarLook != StatusBarLook.Shell) {
                statusBarLook = StatusBarLook.Shell
                topBarLeftText.textSize = 11f
                topBarLeftText.letterSpacing = 0.0f
                topBarLeftText.typeface = FormTheme.fontMedium
            }
            setTextIfChanged(topBarRightText, syncStatus)
            topBarRightText.setTextColor(
                if (syncStatus.contains("Connected", true) || syncStatus.contains("Synced", true)) {
                    FormTheme.ACCENT
                } else {
                    FormTheme.DIM
                }
            )
        }

        val dji = s.djiState
        if (dji.recording) {
            djiRecBadge.visibility = View.VISIBLE
            setTextIfChanged(djiRecBadge, "REC ${formatSec(dji.recordingSec)}")
        } else {
            djiRecBadge.visibility = View.GONE
        }
    }

    /**
     * Priority alert banner: Crash SOS > Turn-by-Turn > Eat/Drink Fuel > Live Climb.
     * A crash alert shows on every screen. The rest belong to the ride HUD only, so they no
     * longer pop up over the finish sheet, the camera remote or the fields editor.
     */
    private fun renderAlertBanner(s: LiveRideSnapshot) {
        if (!::climbBannerText.isInitialized) return
        val onRide = screen is Screen.Ride && s.isRecording
        climbProView.update(if (onRide) s.climbPro else null)

        val crash = s.crash
        when {
            crash !is CrashAlert.None -> {
                val who = cachedProfile.emergencyContactName ?: "EMERGENCY CONTACT"
                climbBannerText.visibility = View.VISIBLE
                setTextIfChanged(climbBannerText, when (crash) {
                    is CrashAlert.Countdown -> "CRASH · CALLING $who IN ${crash.secondsLeft}s · TAP CANCEL"
                    is CrashAlert.SosWaitingForPhone -> "SOS NOT SENT · NO PHONE LINKED · RETRYING · TAP TO STOP"
                    is CrashAlert.SosSent -> "SOS SENT TO $who · TAP TO DISMISS"
                    is CrashAlert.None -> ""
                })
                climbBannerText.setTextColor(FormTheme.WHITE)
                climbBannerText.background = keyBg(FormTheme.ALERT_RED, FormTheme.ALERT_RED)
                climbBannerText.setOnClickListener { recorder?.dismissAlerts() }
            }
            !onRide -> {
                climbBannerText.visibility = View.GONE
            }
            s.upcomingTurnText != null -> {
                climbBannerText.visibility = View.VISIBLE
                setTextIfChanged(climbBannerText, "TURN · ${s.upcomingTurnText}")
                climbBannerText.setTextColor(FormTheme.BLACK)
                climbBannerText.background = keyBg(FormTheme.WHITE, FormTheme.WHITE)
                climbBannerText.setOnClickListener(null)
            }
            s.fuelAlertMessage != null -> {
                climbBannerText.visibility = View.VISIBLE
                setTextIfChanged(climbBannerText, "${s.fuelAlertMessage}  (TAP OK)")
                climbBannerText.setTextColor(FormTheme.ACCENT)
                climbBannerText.background = keyBg(FormTheme.BTN_BG, FormTheme.ACCENT)
                climbBannerText.setOnClickListener { recorder?.dismissAlerts() }
            }
            s.sensorBatteryWarning != null -> {
                climbBannerText.visibility = View.VISIBLE
                setTextIfChanged(climbBannerText, "LOW BATTERY · ${s.sensorBatteryWarning}  (TAP OK)")
                climbBannerText.setTextColor(FormTheme.ACCENT)
                climbBannerText.background = keyBg(FormTheme.BTN_BG, FormTheme.ACCENT)
                climbBannerText.setOnClickListener { recorder?.dismissAlerts() }
            }
            s.climbPro == null && s.isClimbing -> {
                climbBannerText.visibility = View.VISIBLE
                val gStr = s.gradePercent?.let { String.format(Locale.US, "%.1f%%", it) } ?: ""
                setTextIfChanged(climbBannerText, "CLIMB  +$gStr  ·  +${s.climbAscentM.toInt()} m  ·  VAM ${s.liveVamMph}")
                climbBannerText.setTextColor(FormTheme.ACCENT)
                climbBannerText.background = keyBg(FormTheme.BTN_BG, FormTheme.ACCENT)
                climbBannerText.setOnClickListener(null)
            }
            else -> {
                climbBannerText.visibility = View.GONE
            }
        }
    }

    private fun renderSnapshot(s: LiveRideSnapshot) {
        val prev = currentSnap
        val wasRecording = prev.isRecording
        currentSnap = s
        // A ride is running but the shell is showing: the activity was rebuilt under a live
        // recording. Go back to the HUD rather than offer "Start" on top of it.
        if (s.isRecording && !wasRecording && (screen is Screen.Tab || screen is Screen.Routes || screen is Screen.Wifi)) show(Screen.Ride)
        // The ride ended somewhere other than this screen's own buttons (for example the
        // service restarted and saved it as a recovered ride): leave the dead HUD.
        if (!s.isRecording && wasRecording &&
            (screen is Screen.Ride || screen is Screen.EditFieldsMidRide || screen is Screen.PostRideSummary ||
                screen is Screen.Routes)
        ) show(Screen.Tab(MainTab.OVERVIEW))

        // Screen off or another app on top: nothing here can be seen, so only what has to go
        // out regardless runs. onStart draws the latest snapshot in full.
        if (windowState == WindowState.Hidden) {
            if (s.isRecording) relayLiveTrack(s)
            return
        }

        stepScreenPower(s, prev, riderInput = false)
        if (wasRecording != s.isRecording) updateKeepScreenOn()
        renderStatusBar()
        radarOverlay.update(s.radarTargets, linked = s.radarConnected, riding = s.isRecording)
        renderAlertBanner(s)
        renderStartPrompt(s)
        // Moving without recording: keep the screen on so "Forgot to start?" can be seen.
        if ((prev.startPrompt is StartPrompt.Offered) != (s.startPrompt is StartPrompt.Offered) ||
            (prev.speedKmh >= RIDING_KMH) != (s.speedKmh >= RIDING_KMH)
        ) updateKeepScreenOn()

        if (isOnTab(MainTab.SENSORS)) renderSensorsView()
        if (screen is Screen.DjiSheet) updateDjiSheetUi()
        if (!s.isRecording) return

        relayLiveTrack(s)
        // The HUD views are GONE on every other screen: nothing to update there. Entering the
        // HUD draws it in full.
        if (screen is Screen.Ride) renderRideHud(s)
    }

    /** Everything on the ride HUD that follows the snapshot. Only called while the HUD is showing. */
    private fun renderRideHud(s: LiveRideSnapshot) {
        val profile = cachedProfile
        // 3dp Restrained Semantic Power Zone Bar
        val pwr = s.power3sWatts ?: s.powerWatts
        val cur = s.workoutProgress?.current
        rideZoneBar.setBackgroundColor(zoneBarColor(pwr, profile.ftpWatts, cur?.targetMinWatts, cur?.targetMaxWatts))

        bindVisibleRidePage(s)

        // Update minimal gloved bottom bar for Recording vs Paused state
        // The left key's look follows its label, so it is rebuilt only when the label changes.
        if (s.isPaused) {
            if (!rideLeftBtn.text.contentEquals("Finish")) {
                rideLeftBtn.text = "Finish"
                rideLeftBtn.setTextColor(FormTheme.SUCCESS_TEXT)
                rideLeftBtn.background = keyBg(FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, radiusDp = 10)
            }
            setTextIfChanged(rideRightBtn, "Resume")
        } else {
            if (!rideLeftBtn.text.contentEquals("Lap")) {
                rideLeftBtn.text = "Lap"
                rideLeftBtn.setTextColor(FormTheme.INK)
                rideLeftBtn.background = keyBg(FormTheme.BTN_BG, FormTheme.BTN_BORDER, radiusDp = 10)
            }
            setTextIfChanged(rideRightBtn, "Pause")
        }
        refreshDrawerIfChanged(s)
    }

    /** The drawer and the "More" dot only change with these inputs; redraw them only then. */
    private fun refreshDrawerIfChanged(s: LiveRideSnapshot) {
        val key = DrawerKey(
            live = liveTrackEnabled,
            phone = companionServer.isPhoneConnected,
            dji = s.djiState,
            route = s.route,
            paused = s.isPaused
        )
        if (key == lastDrawerKey) return
        lastDrawerKey = key
        updateDrawerState()
    }

    /** Fills in the one ride page the rider can see; the others are GONE and are bound when they appear. */
    private fun bindVisibleRidePage(s: LiveRideSnapshot) {
        val profile = cachedProfile
        val totalPages = totalRidePages()
        when {
            ridePage == 0 -> bindWorkoutPage(s)
            ridePage == totalPages - 2 -> page3Track.update(
                s.trackPreview,
                s.powerSparkline,
                profile.ftpWatts,
                s.courseTrack,
                s.offCourseMeters ?: 0.0,
                powerLive = s.powerConnected,
                route = s.route
            )
            ridePage == totalPages - 1 -> page4Laps.update(recorder?.getLiveLapItems().orEmpty(), profile.ftpWatts)
            else -> bindDynamicCells(s)
        }
    }

    /** Page 0: arc gauge and workout. */
    private fun bindWorkoutPage(s: LiveRideSnapshot) {
        val profile = cachedProfile
        val pwr = s.power3sWatts ?: s.powerWatts
        val wp = s.workoutProgress
        val cur = wp?.current

        setTextIfChanged(stepLabelText, cur?.label ?: if (s.autoPaused) "AUTO-PAUSED" else "FREE RIDE")
        setTextIfChanged(stepTimerText, formatSec(wp?.stepRemainingSec ?: s.movingSec))
        val next = wp?.next?.let { "NEXT: ${it.label} (${formatSec(it.durationSec)} @ ${it.targetLabel})" }
            ?: if (s.autoPaused) "Auto-paused — resume pedaling" else "Lap ${s.lapCount}"
        setTextIfChanged(nextStepText, next)

        powerArcGauge.update(pwr, profile.ftpWatts, cur?.targetMinWatts, cur?.targetMaxWatts, s.wPerKg)
        if (wp != null) {
            rideGraphView.visibility = View.VISIBLE
            rideGraphView.update(wp.intervals, wp.totalElapsedSec, profile.ftpWatts, emptyList())
        } else {
            rideGraphView.visibility = View.GONE
        }
        setTextIfChanged(
            miniFooterText,
            String.format(
                Locale.US,
                "%.1f km/h  ·  %s bpm  ·  %s rpm  ·  %.1f km",
                s.speedKmh,
                s.heartRateBpm?.toString() ?: "—",
                s.cadenceRpm?.toString() ?: "—",
                s.distanceM / 1000.0
            )
        )
    }

    /** Relays Form Live Track telemetry over BLE every 5 s when a phone is connected. Runs even with the screen off. */
    private fun relayLiveTrack(s: LiveRideSnapshot) {
        if (liveTrackEnabled && companionServer.isPhoneConnected && s.movingSec != lastLiveRelaySec && s.movingSec % 5 == 0) {
            lastLiveRelaySec = s.movingSec
            val lastPt = s.trackPreview.lastOrNull()
            companionServer.sendLiveTrackEvent(
                JSONObject().apply {
                    put("type", "LIVE_TICK")
                    put("lat", lastPt?.first ?: JSONObject.NULL)
                    put("lon", lastPt?.second ?: JSONObject.NULL)
                    put("alt", s.altitudeM ?: JSONObject.NULL)
                    put("speedMps", s.speedKmh / 3.6)
                    put("distanceM", s.distanceM)
                    put("movingS", s.movingSec)
                    put("powerWatts", s.powerWatts ?: JSONObject.NULL)
                    put("heartRateBpm", s.heartRateBpm ?: JSONObject.NULL)
                    put("cadenceRpm", s.cadenceRpm ?: JSONObject.NULL)
                    put("ascentM", s.ascentM)
                    put("gradePercent", s.gradePercent ?: JSONObject.NULL)
                    put("paused", s.isPaused || s.autoPaused)
                }
            )
        }
    }

    private fun bindDynamicCells(s: LiveRideSnapshot) {
        val wp = s.workoutProgress
        val ftp = cachedProfile.ftpWatts
        // Ride pages 1..N are the custom pages; only the one on show is touched.
        val bindings = dynamicBindingsByPage.getOrNull(ridePage - 1) ?: return
        for (binding in bindings) {
            when (binding) {
                is DynamicCellBinding.Metric -> {
                    val value = formatRichFieldValue(binding.fieldId, s)
                    val missing = value == "—"
                    setTextIfChanged(binding.valueView, value)
                    val unitVis = if (missing) View.GONE else View.VISIBLE
                    if (binding.unitView?.visibility != unitVis) binding.unitView?.visibility = unitVis
                    binding.valueView.setTextColor(
                        when {
                            missing -> FormTheme.DIM
                            binding.fieldId == "wbal" -> when {
                                s.wBalPercent < 25 -> FormTheme.ALERT_RED
                                s.wBalPercent < 55 -> FormTheme.INK
                                else -> FormTheme.ACCENT
                            }
                            else -> FormTheme.INK
                        }
                    )
                }
                is DynamicCellBinding.LiveGraph -> {
                    when (binding.kind) {
                        LiveMetricGraphView.MetricKind.POWER ->
                            binding.graphView.update(
                                s.powerSparkline, s.power3sWatts ?: s.powerWatts,
                                LiveMetricGraphView.MetricKind.POWER, sensorConnected = s.powerConnected
                            )
                        LiveMetricGraphView.MetricKind.HR ->
                            binding.graphView.update(
                                s.hrSparkline, s.heartRateBpm,
                                LiveMetricGraphView.MetricKind.HR, sensorConnected = s.hrConnected
                            )
                        LiveMetricGraphView.MetricKind.ELEVATION ->
                            binding.graphView.update(s.elevationSparkline, s.altitudeM?.toFloat(), LiveMetricGraphView.MetricKind.ELEVATION)
                    }
                }
                is DynamicCellBinding.WorkoutMiniGraph -> {
                    setTextIfChanged(binding.titleView, wp?.current?.label?.uppercase(Locale.US) ?: "WORKOUT · FREE RIDE")
                    binding.graphView.update(
                        wp?.intervals ?: emptyList(),
                        wp?.totalElapsedSec ?: 0,
                        ftp,
                        emptyList()
                    )
                }
            }
        }
    }

    /** Formats field value using live snapshot fields (including avg/max HR, max power, L/R balance, FTP). */
    private fun formatRichFieldValue(fieldId: String, s: LiveRideSnapshot): String = when (fieldId) {
        "maxPower" -> s.maxPowerWatts?.toString() ?: "—"
        "ftp" -> s.ftpWatts.toString()
        "lr" -> s.leftBalancePct?.let { "$it/${100 - it}" } ?: "—"
        "avgHr" -> s.avgHrBpm?.toString() ?: "—"
        "maxHr" -> s.maxHrBpm?.toString() ?: "—"
        "avgCadence" -> s.avgCadenceRpm?.toString() ?: "—"
        "avgSpeed" -> if (s.movingSec > 0) String.format(Locale.US, "%.1f", s.avgSpeedKmh) else "0.0"
        else -> FieldFormatter.format(fieldId, s).second
    }

    private fun zoneBarColor(powerWatts: Int?, ftpWatts: Int, targetMin: Int?, targetMax: Int?): Int {
        val p = powerWatts ?: return FormTheme.BAR_TRACK
        if (targetMin != null && targetMax != null) {
            return when {
                p in targetMin..targetMax -> FormTheme.ACCENT
                p < targetMin -> FormTheme.BAND_LOW
                else -> FormTheme.BAND_HIGH
            }
        }
        val ratio = p.toFloat() / ftpWatts.coerceAtLeast(100)
        return when {
            ratio < 0.56f -> FormTheme.BAND_LOW
            ratio < 0.76f -> FormTheme.ACCENT
            ratio < 1.06f -> FormTheme.BAND_HIGH
            else -> FormTheme.BAND_STRAIN
        }
    }

    // ── Shared Steel View Helpers ─────────────────────────────────────────────

    private fun makeRideKey(text: String, bgColor: Int, fgColor: Int, borderColor: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            stateListAnimator = null
            setTextColor(fgColor)
            textSize = 14f
            letterSpacing = -0.01f
            typeface = FormTheme.fontSemiBold
            background = keyBg(bgColor, borderColor, radiusDp = 10)
            setOnClickListener { onClick() }
        }

    private fun makeDrawerTile(text: String, bgColor: Int, fgColor: Int, borderColor: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            stateListAnimator = null
            setTextColor(fgColor)
            textSize = 13f
            letterSpacing = -0.01f
            typeface = FormTheme.fontSemiBold
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = keyBg(bgColor, borderColor, radiusDp = 12)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { onClick() }
        }

    private fun makeSteelButton(
        text: String,
        bgColor: Int,
        fgColor: Int,
        borderColor: Int,
        radiusDp: Int = 14,
        onClick: () -> Unit
    ): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            stateListAnimator = null
            setTextColor(fgColor)
            textSize = 14f
            letterSpacing = -0.01f
            typeface = FormTheme.fontSemiBold
            background = keyBg(bgColor, borderColor, radiusDp)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
            setOnClickListener { onClick() }
        }

    private fun keyBg(bgColor: Int, borderColor: Int, radiusDp: Int = 10) = GradientDrawable().apply {
        setColor(bgColor)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), borderColor)
    }

    private fun spacer(px: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(px, px) }
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun formatSec(totalSec: Int): String {
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** Crisp monochrome play triangle glyph (zero system emojis). */
    private class PlayTriangleView(context: Context, color: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            path.reset()
            path.moveTo(w * 0.22f, h * 0.14f)
            path.lineTo(w * 0.86f, h * 0.50f)
            path.lineTo(w * 0.22f, h * 0.86f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    /**
     * FrameLayout with gloved horizontal swipe (left/right page flip) + single-tap page flip.
     * Intercepts clean horizontal drags (>48dp and 1.25x steeper than vertical) without
     * interfering with vertical motion.
     */
    private class SwipeFrameLayout(
        context: Context,
        private val onSwipeLeft: () -> Unit,
        private val onSwipeRight: () -> Unit,
        private val onTap: () -> Unit
    ) : FrameLayout(context) {
        private val swipeThresholdPx = 48f * context.resources.displayMetrics.density
        private var downX = 0f
        private var downY = 0f
        private var handledSwipe = false

        private val detector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    onTap()
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    val start = e1 ?: return false
                    val dx = e2.x - start.x
                    val dy = e2.y - start.y
                    if (abs(dx) > swipeThresholdPx && abs(dx) > abs(dy) * 1.25f) {
                        handledSwipe = true
                        if (dx < 0f) onSwipeLeft() else onSwipeRight()
                        return true
                    }
                    return false
                }
            }
        )

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    handledSwipe = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dx) > swipeThresholdPx * 0.6f && abs(dx) > abs(dy) * 1.25f) {
                        return true
                    }
                }
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val handled = detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP && !handledSwipe) {
                val dx = event.x - downX
                val dy = event.y - downY
                if (abs(dx) > swipeThresholdPx && abs(dx) > abs(dy) * 1.25f) {
                    handledSwipe = true
                    if (dx < 0f) onSwipeLeft() else onSwipeRight()
                    return true
                }
            }
            return handled || true
        }
    }
}

/** Speed above which the rider counts as moving, in metres per second. */
private const val MOVING_SPEED_MPS = 1.5
/** Stopped on a ride that is still recording: dim after this long. */
private const val DIM_AFTER_STILL_MS = 90_000L
/** Paused by the rider or by auto-pause: dim after this long. */
private const val DIM_AFTER_PAUSED_MS = 30_000L
/** Dimmed for this long, then let the system turn the screen off. */
private const val RELEASE_AFTER_DIMMED_MS = 180_000L
/** Window brightness while dimmed: close to black on OLED, still faintly readable. */
private const val DIM_BRIGHTNESS = 0.05f
/** Moving this fast without recording looks like riding (the recorder's own threshold, 4 m/s). */
private const val RIDING_KMH = 14.4
