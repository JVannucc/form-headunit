package com.formendurance.headunit.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.KeyEvent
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
import com.formendurance.headunit.model.LiveRideSnapshot
import com.formendurance.headunit.model.SyncedWorkout
import com.formendurance.headunit.sensors.ScannedBleDevice
import com.formendurance.headunit.service.RideRecorderService
import com.formendurance.headunit.sync.BleCompanionServer
import com.formendurance.headunit.sync.LocalStore
import com.formendurance.headunit.trainer.TrainerRemoteClient
import com.formendurance.headunit.trainer.TrainerRemoteSnapshot
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pro-grade 4-page pure-black (#000000) AMOLED Bike Computer Activity:
 *  - Boots directly into Today's Workout (Kiosk Home Launcher)
 *  - Page 0: Power Arc Target Gauge + Step Countdown + Next Step + Interval Graph
 *  - Page 1: 8-field Pro Metrics Grid (Speed, 3s Power, HR, Cadence, Dist, Time, Elev, Grade)
 *  - Page 2: Deep Analytics & Live Climb (NP, IF, TSS, kJ, W'bal %, VAM, W/kg, Avg Power)
 *  - Page 3: GPS Breadcrumb Track + 60s Live Power Sparkline
 *  - Full-height right-edge RadarOverlayView over all 4 pages
 *
 * Physical Buttons:
 *  - Volume Up / Down      : Switch pages
 *  - Long Vol Up           : Manual Lap
 *  - Long Vol Down         : Toggle DJI Osmo Action 4 recording
 */
class HeadUnitActivity : AppCompatActivity() {

    private lateinit var store: LocalStore
    private lateinit var offlineMaps: com.formendurance.headunit.map.OfflineMapManager
    private lateinit var djiPreview: com.formendurance.headunit.sensors.DjiLivePreviewClient
    private lateinit var companionServer: BleCompanionServer
    private lateinit var trainerRemote: TrainerRemoteClient
    private var recorder: RideRecorderService? = null

    private var currentSnap = LiveRideSnapshot()
    private var cachedProfile = com.formendurance.headunit.model.AthleteProfile()
    private var syncStatus = "BLE Ready"
    private var ridePage = 0 // 0..3
    private var showingSettings = false
    private var showingTrainerRemote = false
    private var lastTrainerSnap = TrainerRemoteSnapshot()

    // Trainer remote widgets
    private lateinit var trainerView: LinearLayout
    private lateinit var trainerStatusText: TextView
    private lateinit var trainerGauge: PowerArcGaugeView
    private lateinit var trainerMetricsText: TextView
    private lateinit var trainerPauseBtn: Button

    private lateinit var statusBarText: TextView
    private lateinit var lightModeButton: TextView
    private lateinit var djiButton: TextView
    private lateinit var pageDotsText: TextView
    private lateinit var climbBannerText: TextView
    private lateinit var climbProView: ClimbProView
    private lateinit var courseBtn: Button
    private lateinit var radarOverlay: RadarOverlayView
    private lateinit var splashOverlay: FormSplashOverlayView
    private var selectedCourseIndex = -1 // -1 = no GPX course loaded
    private var liveTrackEnabled = true
    private var lastLiveRelaySec = -1

    // Screens
    private lateinit var outerFrame: FrameLayout
    private lateinit var mainCol: LinearLayout
    private lateinit var homeView: LinearLayout
    private lateinit var rideView: LinearLayout
    private lateinit var settingsView: LinearLayout
    private lateinit var djiSheetView: LinearLayout
    private lateinit var djiSheetStatus: TextView
    private lateinit var djiRecBigBtn: Button
    private lateinit var djiPreviewSurface: android.view.SurfaceView
    private lateinit var djiPreviewBtn: Button
    private lateinit var historyView: LinearLayout
    private lateinit var historyListContainer: LinearLayout
    private lateinit var historyDetailContainer: LinearLayout
    private lateinit var historyHeaderEyebrow: TextView
    private lateinit var historyHeaderTitle: TextView
    private lateinit var historyBackBtn: Button
    private var showingRideDetail = false

    // Home widgets (Editorial Form Overview 1:1)
    private lateinit var homeDateText: TextView
    private lateinit var heroSessionCard: EditorialHeroCardView
    private lateinit var freeRideSubtitleText: TextView
    private lateinit var weekDoneText: TextView
    private lateinit var weekRightText: TextView
    private lateinit var weekRightLabel: TextView
    private lateinit var weekProgressFill: View
    private lateinit var navRoutesLabel: TextView

    // 4 Ride Pages
    private lateinit var page0Workout: LinearLayout
    private lateinit var page1Metrics: LinearLayout
    private lateinit var page2Analytics: LinearLayout
    private lateinit var page3Track: TrackMapView

    // Page 0 widgets
    private lateinit var stepLabelText: TextView
    private lateinit var stepTimerText: TextView
    private lateinit var nextStepText: TextView
    private lateinit var powerArcGauge: PowerArcGaugeView
    private lateinit var rideGraphView: WorkoutGraphView
    private lateinit var miniFooterText: TextView

    // Page 1 cells
    private lateinit var cellSpeed: TextView
    private lateinit var cellPower: TextView
    private lateinit var cellHr: TextView
    private lateinit var cellCadence: TextView
    private lateinit var cellDistance: TextView
    private lateinit var cellTime: TextView
    private lateinit var cellElevation: TextView
    private lateinit var cellGrade: TextView

    // Page 2 analytics cells
    private lateinit var cellNp: TextView
    private lateinit var cellIf: TextView
    private lateinit var cellTss: TextView
    private lateinit var cellKj: TextView
    private lateinit var cellWbal: TextView
    private lateinit var cellVam: TextView
    private lateinit var cellWkg: TextView
    private lateinit var cellAvgPwr: TextView

    private lateinit var pauseBtn: Button
    private lateinit var liveBtn: Button

    // Settings
    private lateinit var scanListContainer: LinearLayout
    private lateinit var radarHexText: TextView

    private var volDownHandledLong = false
    private var volUpHandledLong = false

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as RideRecorderService.LocalBinder).service
            recorder = svc
            svc.onSnapshot = { snap -> runOnUiThread { renderSnapshot(snap) } }
            svc.onCrashSosFire = { lat, lon ->
                val p = cachedProfile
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
        }
        override fun onServiceDisconnected(name: ComponentName?) { recorder = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FormTheme.initFonts(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        store = LocalStore(this)
        offlineMaps = com.formendurance.headunit.map.OfflineMapManager(this)
        djiPreview = com.formendurance.headunit.sensors.DjiLivePreviewClient(this) { status ->
            runOnUiThread { djiSheetStatus.text = status }
        }
        buildUi()
        hideSystemBars()
        page3Track.offlineMaps = offlineMaps
        requestRuntimePermissions()

        val svcIntent = Intent(this, RideRecorderService::class.java)
        startForegroundService(svcIntent)
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE)

        trainerRemote = TrainerRemoteClient(
            onState = { snap -> renderTrainerSnapshot(snap) },
            onError = { err -> trainerStatusText.text = "TRAINER • $err" }
        )

        companionServer = BleCompanionServer(
            context = this,
            store = store,
            onWorkoutsUpdated = { refreshHomeWorkout() },
            onStatusChanged = { s -> runOnUiThread { syncStatus = s; renderStatusBar() } },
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
        companionServer.start()
        refreshHomeWorkout()
        maybeEnterKioskMode()
    }

    override fun onStart() {
        super.onStart()
        recorder?.wakeFromStandby()
        companionServer.start()
        if (currentSnap.isRecording || showingTrainerRemote) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            splashOverlay.playWake(currentSnap.batteryPercent)
        }
    }

    override fun onStop() {
        super.onStop()
        if (!currentSnap.isRecording && !showingTrainerRemote) {
            // Instant-wake Deep Sleep: stops GPS/Barometer/BLE sensors when screen is off & idle
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            recorder?.enterStandbyIfIdle()
        }
    }

    override fun onDestroy() {
        djiPreview.stopPreview()
        offlineMaps.closeAll()
        trainerRemote.stop()
        companionServer.stop()
        runCatching { unbindService(serviceConn) }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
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
            dpm.setLockTaskPackages(admin, arrayOf(packageName))
            runCatching { startLockTask() }
        }
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_ADVERTISE
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            companionServer.start()
        }
    }

    // ── Physical Side-Button Controls ─────────────────────────────────────────

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (currentSnap.isRecording || showingTrainerRemote) {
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
        if (showingTrainerRemote) {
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
        if (showingTrainerRemote) {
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

    private fun cycleRidePage(delta: Int) {
        ridePage = (ridePage + delta + 4) % 4
        updateRidePageVisibility()
    }

    // ── UI Construction ───────────────────────────────────────────────────────

    private fun buildUi() {
        outerFrame = FrameLayout(this).apply { setBackgroundColor(FormTheme.GROUND) }

        mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.GROUND)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        statusBarText = TextView(this).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 11.5f
            typeface = FormTheme.fontMedium
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnLongClickListener { toggleSettings(true); true }
        }
        lightModeButton = TextView(this).apply {
            text = "LIGHT DAY"
            textSize = 10f
            typeface = FormTheme.fontBold
            letterSpacing = 0.08f
            setTextColor(FormTheme.MUTED)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = keyBg(FormTheme.BTN_BG, FormTheme.BTN_BORDER, radiusDp = 8)
            setOnClickListener {
                val next = recorder?.bleSensors?.cycleRadarLightMode()
                if (next != null) {
                    lightModeButton.text = "LIGHT ${next.label}"
                    recorder?.audioCues?.intervalCountdown()
                }
            }
        }
        djiButton = TextView(this).apply {
            text = "DJI --"
            textSize = 10f
            typeface = FormTheme.fontBold
            letterSpacing = 0.08f
            setTextColor(FormTheme.MUTED)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = keyBg(FormTheme.BTN_BG, FormTheme.BTN_BORDER, radiusDp = 8)
            setOnClickListener { recorder?.toggleDjiRecording() }
            setOnLongClickListener { toggleDjiSheet(true); true }
        }
        topBar.addView(statusBarText)
        topBar.addView(lightModeButton)
        topBar.addView(spacer(dp(6)))
        topBar.addView(djiButton)
        mainCol.addView(topBar)

        // Live ClimbPro-style banner (hidden unless climbing!)
        climbBannerText = TextView(this).apply {
            text = ""
            setTextColor(FormTheme.ACCENT)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = keyBg(FormTheme.PAD_BG, FormTheme.ACCENT)
            visibility = View.GONE
        }
        mainCol.addView(climbBannerText)

        // Garmin ClimbPro-style hill profile (auto-appears when approaching/on a GPX climb)
        climbProView = ClimbProView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148))
            visibility = View.GONE
        }
        mainCol.addView(climbProView)

        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        mainCol.addView(contentHost)

        buildHomeView()
        buildRideView()
        buildSettingsView()
        buildTrainerRemoteView()
        buildDjiSheetView()
        buildHistoryView()

        contentHost.addView(homeView)
        contentHost.addView(rideView)
        contentHost.addView(settingsView)
        contentHost.addView(trainerView)
        contentHost.addView(djiSheetView)
        contentHost.addView(historyView)
        rideView.visibility = View.GONE
        settingsView.visibility = View.GONE
        trainerView.visibility = View.GONE
        djiSheetView.visibility = View.GONE
        historyView.visibility = View.GONE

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
        outerFrame.addView(radarOverlay)
        outerFrame.addView(splashOverlay)
        setContentView(outerFrame)
    }

    private fun buildHomeView() {
        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.HOME_GROUND)
        }

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }

        // 1. Editorial header: "Sun, 6 Dec" + "Overview." + circular FormMark button
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(2), dp(2), dp(2), dp(16))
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
            val sp = android.text.SpannableString("Overview.")
            sp.setSpan(
                android.text.style.ForegroundColorSpan(Color.parseColor("#8FA8BE")),
                sp.length - 1, sp.length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            text = sp
            setTextColor(FormTheme.INK)
            textSize = 34f
            letterSpacing = -0.04f
            typeface = FormTheme.fontSemiBold
        }
        titleCol.addView(homeDateText)
        titleCol.addView(overviewTitle)

        val markBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 21)
            setOnClickListener { toggleSettings(true) }
            addView(
                FormMarkView(this@HeadUnitActivity, FormTheme.INK).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
        }
        headerRow.addView(titleCol)
        headerRow.addView(markBtn)

        // 2. Full-bleed photography "Your next session · Today" Hero Card (1:1 with Form Mobile)
        heroSessionCard = EditorialHeroCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(256))
            setOnClickListener {
                recorder?.startRide(pickTodaysWorkout(), selectedCourse())
                ridePage = 0
                showRideScreen()
            }
        }

        // 3. Horizontal action banner card ("Free ride" + crisp white [ Start ] pill, matching Morning HRV check)
        val freeRideCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 20)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setOnClickListener {
                recorder?.startRide(null, selectedCourse())
                ridePage = 0
                showRideScreen()
            }
        }
        val freeIcon = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            background = keyBg(Color.parseColor("#182028"), FormTheme.LINE, radiusDp = 20)
            addView(
                TextView(this@HeadUnitActivity).apply {
                    text = "▶"
                    setTextColor(FormTheme.INK)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
            )
        }
        val freeTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, dp(10), 0)
        }
        freeTextCol.addView(
            TextView(this).apply {
                text = "Free ride"
                setTextColor(FormTheme.INK)
                textSize = 15.5f
                letterSpacing = -0.01f
                typeface = FormTheme.fontSemiBold
            }
        )
        freeRideSubtitleText = TextView(this).apply {
            text = "GPS · Power · Radar · ClimbPro"
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontRegular
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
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

        // 4. "This week" summary card (1:1 with Form Mobile Overview)
        val weekCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 22)
            setPadding(dp(18), dp(16), dp(18), dp(18))
            setOnClickListener { toggleHistory(true) }
        }
        val weekTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        weekTop.addView(
            TextView(this).apply {
                text = "This week"
                setTextColor(FormTheme.INK)
                textSize = 18f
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
            text = "0 rides"
            setTextColor(FormTheme.MUTED)
            textSize = 22f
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
            text = "logged"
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

        scrollContent.addView(headerRow)
        scrollContent.addView(heroSessionCard)
        scrollContent.addView(spacer(dp(12)))
        scrollContent.addView(freeRideCard)
        scrollContent.addView(spacer(dp(12)))
        scrollContent.addView(weekCard)

        val homeScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
            addView(scrollContent)
        }

        // 5. Sleek bottom navigation bar (exact match to form-mobile tab bar)
        val navDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(FormTheme.LINE)
        }
        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        fun makeNavTab(kind: NavIconView.Kind, label: String, active: Boolean, onTap: () -> Unit): Pair<LinearLayout, TextView> {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { onTap() }
            }
            val iconPill = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(30))
                if (active) background = keyBg(FormTheme.ELEVATED, FormTheme.LINE, radiusDp = 999)
                addView(
                    NavIconView(this@HeadUnitActivity, kind, if (active) FormTheme.INK else FormTheme.MUTED).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                    }
                )
            }
            val lbl = TextView(this).apply {
                text = label
                setTextColor(if (active) FormTheme.INK else FormTheme.MUTED)
                textSize = 10.5f
                typeface = if (active) FormTheme.fontSemiBold else FormTheme.fontRegular
                setPadding(0, dp(4), 0, 0)
                maxLines = 1
            }
            col.addView(iconPill)
            col.addView(lbl)
            return Pair(col, lbl)
        }

        val tabOverview = makeNavTab(NavIconView.Kind.OVERVIEW, "Overview", true) {}
        val tabActivities = makeNavTab(NavIconView.Kind.ACTIVITIES, "Activities", false) { toggleHistory(true) }
        val tabRoutes = makeNavTab(NavIconView.Kind.ROUTES, "Routes", false) {
            val courses = store.loadCourses()
            if (courses.isNotEmpty()) {
                selectedCourseIndex = if (selectedCourseIndex >= courses.lastIndex) -1 else selectedCourseIndex + 1
                updateCourseButtonLabel()
            }
        }
        navRoutesLabel = tabRoutes.second
        val tabTrainer = makeNavTab(NavIconView.Kind.TRAINER, "Trainer", false) {
            val saved = store.loadTrainerLink()
            if (saved != null) openTrainerRemote(saved.first, saved.second, saved.third)
            else openTrainerRemote("https://app.formendurance.com", "", "")
        }
        val tabSensors = makeNavTab(NavIconView.Kind.SENSORS, "Sensors", false) { toggleSettings(true) }

        bottomNav.addView(tabOverview.first)
        bottomNav.addView(tabActivities.first)
        bottomNav.addView(tabRoutes.first)
        bottomNav.addView(tabTrainer.first)
        bottomNav.addView(tabSensors.first)

        // Keep courseBtn initialized for any legacy references
        courseBtn = Button(this).apply { visibility = View.GONE }

        homeView.addView(homeScroll)
        homeView.addView(navDivider)
        homeView.addView(bottomNav)
    }

    private fun buildRideView() {
        rideView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val pageHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnClickListener { cycleRidePage(+1) }
        }

        // ── Page 0: Pro Arc Gauge + Workout Player ───────────────────────────
        page0Workout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val stepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stepLabelText = TextView(this).apply {
            text = "FREE RIDE"
            setTextColor(FormTheme.INK)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        stepTimerText = TextView(this).apply {
            text = "00:00"
            setTextColor(FormTheme.ACCENT)
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        stepRow.addView(stepLabelText)
        stepRow.addView(stepTimerText)

        nextStepText = TextView(this).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 13f
            setPadding(0, 0, 0, dp(4))
        }
        powerArcGauge = PowerArcGaugeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.5f)
        }
        rideGraphView = WorkoutGraphView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(68))
        }
        miniFooterText = TextView(this).apply {
            text = "0.0 km/h  •  -- bpm  •  -- rpm"
            setTextColor(FormTheme.INK)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        page0Workout.addView(stepRow)
        page0Workout.addView(nextStepText)
        page0Workout.addView(powerArcGauge)
        page0Workout.addView(rideGraphView)
        page0Workout.addView(miniFooterText)

        // ── Page 1: 8-field Pro Metrics Grid ─────────────────────────────────
        page1Metrics = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val r1 = addMetricRow(page1Metrics, "SPEED KM/H", "3S POWER W"); cellSpeed = r1.first; cellPower = r1.second
        val r2 = addMetricRow(page1Metrics, "HEART RATE", "CADENCE RPM"); cellHr = r2.first; cellCadence = r2.second
        val r3 = addMetricRow(page1Metrics, "DISTANCE KM", "MOVING TIME"); cellDistance = r3.first; cellTime = r3.second
        val r4 = addMetricRow(page1Metrics, "ELEVATION M", "GRADE %"); cellElevation = r4.first; cellGrade = r4.second

        // ── Page 2: Deep Analytics (NP, IF, TSS, W'bal, VAM, W/kg) ───────────
        page2Analytics = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val a1 = addMetricRow(page2Analytics, "NORM POWER W", "INTENSITY IF"); cellNp = a1.first; cellIf = a1.second
        val a2 = addMetricRow(page2Analytics, "LIVE TSS", "WORK KJ"); cellTss = a2.first; cellKj = a2.second
        val a3 = addMetricRow(page2Analytics, "W'BAL TANK %", "CLIMB VAM"); cellWbal = a3.first; cellVam = a3.second
        val a4 = addMetricRow(page2Analytics, "LIVE W/KG", "AVG POWER W"); cellWkg = a4.first; cellAvgPwr = a4.second

        // ── Page 3: GPS Track & 60s Power Sparkline ──────────────────────────
        page3Track = TrackMapView(this)

        pageHost.addView(page0Workout)
        pageHost.addView(page1Metrics)
        pageHost.addView(page2Analytics)
        pageHost.addView(page3Track)
        rideView.addView(pageHost)

        // Page indicator dots
        pageDotsText = TextView(this).apply {
            text = "● ○ ○ ○   (Vol± pages • Hold Vol- DJI)"
            setTextColor(FormTheme.MUTED)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }
        rideView.addView(pageDotsText)

        // Music + LiveTrack + Digital Bike Bell quick strip
        val mediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        val prevBtn = makeSmallButton("⏮", FormTheme.PAD_BG, FormTheme.MUTED) { companionServer.sendMediaCommand("PREV") }
        val playBtn = makeSmallButton("⏯", FormTheme.PAD_BG, FormTheme.INK) { companionServer.sendMediaCommand("PLAY_PAUSE") }
        val nextBtn = makeSmallButton("⏭", FormTheme.PAD_BG, FormTheme.MUTED) { companionServer.sendMediaCommand("NEXT") }
        val bellBtn = makeSmallButton("BELL", FormTheme.PAD_BG, FormTheme.INK) { recorder?.audioCues?.bikeBell() }
        liveBtn = makeSmallButton("LIVE ON", FormTheme.PAD_BG, FormTheme.ACCENT) {
            liveTrackEnabled = !liveTrackEnabled
            liveBtn.text = if (liveTrackEnabled) "LIVE ON" else "LIVE OFF"
            liveBtn.setTextColor(if (liveTrackEnabled) FormTheme.ACCENT else FormTheme.MUTED)
            if (!liveTrackEnabled) companionServer.sendLiveTrackEvent(JSONObject().put("type", "LIVE_END"))
        }
        mediaRow.addView(prevBtn, LinearLayout.LayoutParams(0, dp(36), 0.6f))
        mediaRow.addView(spacer(dp(4)))
        mediaRow.addView(playBtn, LinearLayout.LayoutParams(0, dp(36), 0.7f))
        mediaRow.addView(spacer(dp(4)))
        mediaRow.addView(nextBtn, LinearLayout.LayoutParams(0, dp(36), 0.6f))
        mediaRow.addView(spacer(dp(4)))
        mediaRow.addView(bellBtn, LinearLayout.LayoutParams(0, dp(36), 0.9f))
        mediaRow.addView(spacer(dp(4)))
        mediaRow.addView(liveBtn, LinearLayout.LayoutParams(0, dp(36), 1.0f))
        rideView.addView(mediaRow)

        // Bottom controls
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pauseBtn = makeSteelButton("PAUSE", FormTheme.CTA_BG, FormTheme.BLACK, FormTheme.CTA_BG) { recorder?.togglePause() }
        val lapBtn = makeSteelButton("LAP", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { recorder?.markManualLap() }
        val finishBtn = makeSteelButton("SAVE", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            if (liveTrackEnabled) companionServer.sendLiveTrackEvent(JSONObject().put("type", "LIVE_END"))
            recorder?.finishAndSaveRide()
            showHomeScreen()
        }
        controls.addView(lapBtn, LinearLayout.LayoutParams(0, dp(48), 0.8f))
        controls.addView(spacer(dp(6)))
        controls.addView(finishBtn, LinearLayout.LayoutParams(0, dp(48), 0.8f))
        controls.addView(spacer(dp(6)))
        controls.addView(pauseBtn, LinearLayout.LayoutParams(0, dp(48), 1.3f))
        rideView.addView(controls)
    }

    private fun buildSettingsView() {
        settingsView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "PAIR BLE SENSORS • RADAR • DJI ACTION 4"
            setTextColor(FormTheme.INK)
            textSize = 14f
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        }
        radarHexText = TextView(this).apply {
            text = "Radar Inspector: idle"
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, dp(8))
        }
        scanListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scanListContainer)
        }
        val doneBtn = makeSteelButton("BACK", FormTheme.CTA_BG, FormTheme.BLACK, FormTheme.CTA_BG) { toggleSettings(false) }

        settingsView.addView(title)
        settingsView.addView(radarHexText)
        settingsView.addView(scroll)
        settingsView.addView(spacer(dp(8)))
        settingsView.addView(doneBtn)
    }

    private fun buildDjiSheetView() {
        djiSheetView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.HOME_GROUND)
            setPadding(dp(8), dp(10), dp(8), dp(8))
        }
        val kicker = TextView(this).apply {
            text = "DJI OSMO ACTION 4 · BLE REMOTE"
            setTextColor(FormTheme.MUTED)
            textSize = 11f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
        }
        djiSheetStatus = TextView(this).apply {
            text = "VIDEO · 88% BATTERY"
            setTextColor(FormTheme.INK)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(14))
        }
        djiRecBigBtn = makeSteelButton("● START RECORDING", FormTheme.WHITE, FormTheme.BLACK, FormTheme.WHITE, radiusDp = 28) {
            recorder?.toggleDjiRecording()
            toggleDjiSheet(false)
        }
        djiPreviewSurface = android.view.SurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(170))
            visibility = View.GONE
        }
        djiPreviewBtn = makeSteelButton("LIVE VIEWFINDER (WI-FI)", FormTheme.BTN_BG, FormTheme.ACCENT, FormTheme.ACCENT) {
            if (djiPreview.active) {
                djiPreview.stopPreview()
                recorder?.djiRemote?.setWifiEnabled(false)
                djiPreviewSurface.visibility = View.GONE
                djiPreviewBtn.text = "LIVE VIEWFINDER (WI-FI)"
            } else {
                djiPreviewSurface.visibility = View.VISIBLE
                djiPreviewBtn.text = "CLOSE VIEWFINDER"
                recorder?.djiRemote?.setWifiEnabled(true)
                djiPreview.startPreview(djiPreviewSurface.holder)
            }
        }

        val modeRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val videoBtn = makeSteelButton("VIDEO", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.VIDEO)
            recorder?.audioCues?.intervalCountdown()
        }
        val slowMoBtn = makeSteelButton("SLOW-MO", FormTheme.BTN_BG, FormTheme.ACCENT, FormTheme.ACCENT) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.SLOW_MO)
            recorder?.audioCues?.intervalCountdown()
        }
        modeRow1.addView(videoBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        modeRow1.addView(spacer(dp(8)))
        modeRow1.addView(slowMoBtn, LinearLayout.LayoutParams(0, dp(52), 1f))

        val modeRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val photoBtn = makeSteelButton("PHOTO", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.PHOTO)
            recorder?.audioCues?.intervalCountdown()
        }
        val hyperBtn = makeSteelButton("HYPERLAPSE", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.setMode(com.formendurance.headunit.sensors.DjiActionRemote.DjiMode.HYPERLAPSE)
            recorder?.audioCues?.intervalCountdown()
        }
        modeRow2.addView(photoBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        modeRow2.addView(spacer(dp(8)))
        modeRow2.addView(hyperBtn, LinearLayout.LayoutParams(0, dp(52), 1f))

        val powerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val qsBtn = makeSteelButton("QUICKSWITCH", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.quickSwitch()
        }
        val sleepBtn = makeSteelButton("SLEEP CAM", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) {
            recorder?.djiRemote?.sleepCamera()
            toggleDjiSheet(false)
        }
        powerRow.addView(qsBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        powerRow.addView(spacer(dp(8)))
        powerRow.addView(sleepBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        val closeBtn = makeSteelButton("BACK TO RIDE", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) {
            toggleDjiSheet(false)
        }

        djiSheetView.addView(kicker)
        djiSheetView.addView(djiSheetStatus)
        djiSheetView.addView(djiPreviewSurface)
        djiSheetView.addView(spacer(dp(8)))
        djiSheetView.addView(djiRecBigBtn)
        djiSheetView.addView(spacer(dp(8)))
        djiSheetView.addView(djiPreviewBtn)
        djiSheetView.addView(spacer(dp(10)))
        djiSheetView.addView(modeRow1)
        djiSheetView.addView(spacer(dp(8)))
        djiSheetView.addView(modeRow2)
        djiSheetView.addView(spacer(dp(8)))
        djiSheetView.addView(powerRow)
        djiSheetView.addView(spacer(dp(14)))
        djiSheetView.addView(closeBtn)
    }

    private fun toggleDjiSheet(show: Boolean) {
        if (!show && djiPreview.active) {
            djiPreview.stopPreview()
            recorder?.djiRemote?.setWifiEnabled(false)
            djiPreviewSurface.visibility = View.GONE
            djiPreviewBtn.text = "LIVE VIEWFINDER (WI-FI)"
        }
        val dji = currentSnap.djiState
        val batt = dji.batteryPercent?.let { "$it% BATTERY" } ?: "BLE"
        djiSheetStatus.text = "${dji.mode} · $batt"
        djiRecBigBtn.text = if (dji.recording) "■ STOP RECORDING (${formatSec(dji.recordingSec)})" else "● START RECORDING"
        djiSheetView.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun buildHistoryView() {
        historyView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.HOME_GROUND)
            setPadding(0, dp(4), 0, dp(8))
        }
        historyHeaderEyebrow = TextView(this).apply {
            text = "‹  MENU"
            setTextColor(FormTheme.MUTED)
            textSize = 11f
            letterSpacing = 0.11f
            typeface = FormTheme.fontBold
            setPadding(0, dp(8), dp(16), dp(8))
            setOnClickListener {
                if (showingRideDetail) showRideList() else toggleHistory(false)
            }
        }
        historyHeaderTitle = TextView(this).apply {
            text = "Recent rides"
            setTextColor(FormTheme.INK)
            textSize = 28f
            letterSpacing = -0.04f
            typeface = FormTheme.fontSemiBold
            setPadding(0, dp(2), 0, dp(16))
        }
        historyListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        historyDetailContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val bodyStack = FrameLayout(this).apply {
            addView(historyListContainer)
            addView(historyDetailContainer)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(bodyStack)
        }
        historyBackBtn = makeSteelButton("Back", FormTheme.PANEL, FormTheme.INK, FormTheme.LINE, radiusDp = 999) {
            if (showingRideDetail) {
                showRideList()
            } else {
                toggleHistory(false)
            }
        }
        historyView.addView(historyHeaderEyebrow)
        historyView.addView(historyHeaderTitle)
        historyView.addView(scroll)
        historyView.addView(spacer(dp(10)))
        historyView.addView(historyBackBtn)
    }

    private fun showRideList() {
        showingRideDetail = false
        historyHeaderEyebrow.text = "‹  MENU"
        historyHeaderTitle.text = "Recent rides"
        historyListContainer.visibility = View.VISIBLE
        historyDetailContainer.visibility = View.GONE
        historyBackBtn.text = "Back"
    }

    private fun showRideDetail(e: JSONObject, isPending: Boolean) {
        showingRideDetail = true
        val id = e.optString("id")
        val name = e.optString("name", "Ride")
        val fullDate = SimpleDateFormat("EEE, dd MMM · HH:mm", Locale.US).format(Date(e.optLong("startedAtMs", 0L)))
        val distKm = e.optDouble("distanceKm", 0.0)
        val movingSec = e.optInt("movingSec", 0)
        val ascentM = e.optInt("ascentM", 0)
        val avgKmh = if (movingSec > 0) distKm / (movingSec / 3600.0) else 0.0
        val np = if (e.has("np") && e.optInt("np", 0) > 0) "${e.optInt("np")} W" else "—"
        val tss = if (e.has("tss") && e.optInt("tss", 0) > 0) "${e.optInt("tss")}" else "—"
        val avgHr = if (e.has("avgHr") && e.optInt("avgHr", 0) > 0) "${e.optInt("avgHr")} bpm" else "—"
        val intensity = if (e.has("intensity") && e.optDouble("intensity", 0.0) > 0.0) {
            String.format(Locale.US, "%.0f%%", e.optDouble("intensity", 0.0))
        } else "—"

        historyHeaderEyebrow.text = "‹  ALL RIDES"
        historyHeaderTitle.text = name
        historyListContainer.visibility = View.GONE
        historyDetailContainer.visibility = View.VISIBLE
        historyDetailContainer.removeAllViews()
        historyBackBtn.text = "All rides"

        // Date + sync pill row
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        metaRow.addView(
            TextView(this).apply {
                text = fullDate
                setTextColor(FormTheme.MUTED)
                textSize = 13f
                typeface = FormTheme.fontRegular
                fontFeatureSettings = "tnum"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        metaRow.addView(
            TextView(this).apply {
                text = if (isPending) "PENDING SYNC" else "SYNCED"
                setTextColor(if (isPending) FormTheme.MUTED else FormTheme.SUCCESS_TEXT)
                textSize = 9.5f
                letterSpacing = 0.11f
                typeface = FormTheme.fontBold
                background = keyBg(
                    if (isPending) FormTheme.BTN_BG else FormTheme.SUCCESS_BG,
                    if (isPending) FormTheme.LINE else FormTheme.SUCCESS_BORDER,
                    radiusDp = 999
                )
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
        )
        historyDetailContainer.addView(metaRow)

        fun statCell(label: String, value: String): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(
                TextView(this@HeadUnitActivity).apply {
                    text = label
                    setTextColor(FormTheme.MUTED)
                    textSize = 10f
                    letterSpacing = 0.11f
                    typeface = FormTheme.fontBold
                }
            )
            addView(
                TextView(this@HeadUnitActivity).apply {
                    text = value
                    setTextColor(FormTheme.INK)
                    textSize = 24f
                    letterSpacing = -0.03f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(6), 0, 0)
                }
            )
        }

        fun statRow(l1: String, v1: String, l2: String, v2: String): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(statCell(l1, v1), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(spacer(dp(10)))
            addView(statCell(l2, v2), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        historyDetailContainer.addView(
            statRow("DISTANCE", String.format(Locale.US, "%.2f km", distKm), "MOVING TIME", formatSec(movingSec))
        )
        historyDetailContainer.addView(spacer(dp(10)))
        historyDetailContainer.addView(
            statRow("AVG SPEED", String.format(Locale.US, "%.1f km/h", avgKmh), "ELEVATION", "+${ascentM} m")
        )
        historyDetailContainer.addView(spacer(dp(10)))
        historyDetailContainer.addView(
            statRow("NORM POWER", np, "LOAD / TSS", tss)
        )
        historyDetailContainer.addView(spacer(dp(10)))
        historyDetailContainer.addView(
            statRow("AVG HR", avgHr, "INTENSITY", intensity)
        )
        historyDetailContainer.addView(spacer(dp(20)))
        historyDetailContainer.addView(
            makeSteelButton("Delete ride", FormTheme.DANGER_BG, FormTheme.DANGER_TEXT, FormTheme.DANGER_BORDER, radiusDp = 14) {
                store.deleteRideHistory(id)
                refreshHomeWorkout()
                toggleHistory(true)
            }
        )
    }

    private fun toggleHistory(show: Boolean) {
        historyView.visibility = if (show) View.VISIBLE else View.GONE
        homeView.visibility = if (!show && !currentSnap.isRecording) View.VISIBLE else View.GONE
        if (!show) return

        showRideList()
        historyListContainer.removeAllViews()
        val entries = store.loadRideHistory()
        val pendingIds = store.listPendingFits().map { it.nameWithoutExtension }.toSet()
        if (entries.isEmpty()) {
            historyListContainer.addView(
                TextView(this).apply {
                    text = "No rides recorded yet."
                    setTextColor(FormTheme.MUTED)
                    textSize = 14f
                    typeface = FormTheme.fontRegular
                    setPadding(0, dp(12), 0, dp(12))
                }
            )
            return
        }
        val dateFmt = SimpleDateFormat("dd MMM · HH:mm", Locale.US)
        for (e in entries) {
            val id = e.optString("id")
            val name = e.optString("name", "Ride")
            val whenStr = dateFmt.format(Date(e.optLong("startedAtMs", 0L)))
            val dist = String.format(Locale.US, "%.1f km", e.optDouble("distanceKm", 0.0))
            val time = formatSec(e.optInt("movingSec", 0))
            val asc = "+${e.optInt("ascentM", 0)}m"
            val npStr = if (e.has("np") && e.optInt("np", 0) > 0) " · NP ${e.optInt("np")}W" else ""
            val tssStr = if (e.has("tss") && e.optInt("tss", 0) > 0) " · TSS ${e.optInt("tss")}" else ""
            val isPending = id in pendingIds

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = keyBg(FormTheme.PANEL, FormTheme.LINE, radiusDp = 20)
                setPadding(dp(18), dp(16), dp(16), dp(16))
                isClickable = true
                isFocusable = true
                setOnClickListener { showRideDetail(e, isPending) }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(
                TextView(this).apply {
                    text = "$name · $whenStr"
                    setTextColor(FormTheme.INK)
                    textSize = 15.5f
                    letterSpacing = -0.01f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                }
            )
            textCol.addView(
                TextView(this).apply {
                    text = "$dist · $time · $asc$npStr$tssStr"
                    setTextColor(FormTheme.MUTED)
                    textSize = 13f
                    typeface = FormTheme.fontRegular
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(4), 0, dp(6))
                }
            )
            textCol.addView(
                TextView(this).apply {
                    text = if (isPending) "PENDING BLE SYNC" else "SYNCED TO FORM"
                    setTextColor(if (isPending) FormTheme.MUTED else FormTheme.ACCENT)
                    textSize = 9.5f
                    letterSpacing = 0.11f
                    typeface = FormTheme.fontBold
                }
            )
            val chevron = TextView(this).apply {
                text = "›"
                setTextColor(FormTheme.MUTED)
                textSize = 22f
                typeface = FormTheme.fontRegular
                setPadding(dp(10), 0, 0, 0)
            }
            card.addView(textCol)
            card.addView(chevron)
            historyListContainer.addView(card)
            historyListContainer.addView(spacer(dp(10)))
        }
    }

    private fun buildTrainerRemoteView() {
        trainerView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        trainerStatusText = TextView(this).apply {
            text = "TRAINER REMOTE • SCAN QR ON FORM MOBILE"
            setTextColor(FormTheme.MUTED)
            textSize = 11f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        }
        trainerGauge = PowerArcGaugeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.3f)
        }
        trainerMetricsText = TextView(this).apply {
            text = "-- bpm  •  -- rpm  •  0.0 km/h  •  0.0%"
            setTextColor(FormTheme.INK)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(10))
        }

        val ergRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val easierBtn = makeSteelButton("− EASIER", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
            trainerRemote.easier()
            recorder?.audioCues?.intervalCountdown()
        }
        val harderBtn = makeSteelButton("+ HARDER", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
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
        val simBtn = makeSteelButton("SIM", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.setControlMode("simulation") }
        val ergBtn = makeSteelButton("ERG", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.setControlMode("power") }
        val offBtn = makeSteelButton("OFF", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) { trainerRemote.setControlMode("off") }
        modeRow.addView(simBtn, LinearLayout.LayoutParams(0, dp(38), 1f))
        modeRow.addView(spacer(dp(6)))
        modeRow.addView(ergBtn, LinearLayout.LayoutParams(0, dp(38), 1f))
        modeRow.addView(spacer(dp(6)))
        modeRow.addView(offBtn, LinearLayout.LayoutParams(0, dp(38), 1f))

        val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        trainerPauseBtn = makeSteelButton("PAUSE", FormTheme.CTA_BG, FormTheme.BLACK, FormTheme.CTA_BG) { trainerRemote.pause() }
        val lapBtn = makeSteelButton("LAP", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.lap(); recorder?.audioCues?.lapMarked() }
        val saveBtn = makeSteelButton("SAVE", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) { trainerRemote.save() }
        val exitBtn = makeSteelButton("EXIT", FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.BTN_BORDER) { closeTrainerRemote() }
        ctrlRow.addView(trainerPauseBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        ctrlRow.addView(spacer(dp(6)))
        ctrlRow.addView(lapBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        ctrlRow.addView(spacer(dp(6)))
        ctrlRow.addView(saveBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        ctrlRow.addView(spacer(dp(6)))
        ctrlRow.addView(exitBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        trainerView.addView(trainerStatusText)
        trainerView.addView(trainerGauge)
        trainerView.addView(trainerMetricsText)
        trainerView.addView(ergRow)
        trainerView.addView(modeRow)
        trainerView.addView(ctrlRow)
    }

    private fun openTrainerRemote(origin: String, code: String, secret: String) {
        showingTrainerRemote = true
        showingSettings = false
        setScreenGround(FormTheme.OLED_BLACK)
        homeView.visibility = View.GONE
        rideView.visibility = View.GONE
        settingsView.visibility = View.GONE
        trainerView.visibility = View.VISIBLE
        if (code.isNotEmpty() && secret.isNotEmpty()) {
            trainerStatusText.text = "TRAINER • Connecting ($code)…"
            trainerRemote.start(origin, code, secret)
        } else {
            trainerStatusText.text = "TRAINER • Scan trainer QR in Form Mobile to hand off"
        }
    }

    private fun closeTrainerRemote() {
        showingTrainerRemote = false
        trainerRemote.stop()
        trainerView.visibility = View.GONE
        showHomeScreen()
    }

    private fun renderTrainerSnapshot(s: TrainerRemoteSnapshot) {
        lastTrainerSnap = s
        val profile = store.loadProfile()
        val conn = if (s.laptopConnected) "LIVE" else "WAITING"
        val title = s.workoutName ?: s.stepLabel ?: s.controlMode.uppercase()
        trainerStatusText.text = "TRAINER $conn • $title • ${formatSec(s.elapsedSec)}"
        val tMin = s.targetWatts?.let { it - 10 }
        val tMax = s.targetWatts?.let { it + 10 }
        trainerGauge.update(s.powerWatts, profile.ftpWatts, tMin, tMax, s.powerWatts?.let { it / 72.0 })
        trainerMetricsText.text = String.format(
            Locale.US,
            "%s bpm  •  %s rpm  •  %.1f km/h  •  %+.1f%%",
            s.heartRateBpm?.toString() ?: "--",
            s.cadenceRpm?.toString() ?: "--",
            s.speedKmh ?: 0.0,
            s.gradePercent ?: 0.0
        )
        trainerPauseBtn.text = if (s.paused) "RESUME" else "PAUSE"
    }

    private fun toggleSettings(show: Boolean) {
        showingSettings = show
        settingsView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            setScreenGround(FormTheme.GROUND)
            homeView.visibility = View.GONE
            rideView.visibility = View.GONE
            trainerView.visibility = View.GONE
            scanListContainer.removeAllViews()
            recorder?.bleSensors?.startScan { devices -> renderScanList(devices) }
        } else {
            recorder?.bleSensors?.stopScan()
            when {
                showingTrainerRemote -> {
                    setScreenGround(FormTheme.OLED_BLACK)
                    trainerView.visibility = View.VISIBLE
                }
                currentSnap.isRecording -> {
                    setScreenGround(FormTheme.OLED_BLACK)
                    rideView.visibility = View.VISIBLE
                }
                else -> {
                    setScreenGround(FormTheme.GROUND)
                    homeView.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun renderScanList(devices: List<ScannedBleDevice>) {
        scanListContainer.removeAllViews()
        for (d in devices) {
            val btn = makeSteelButton("[${d.kind}] ${d.name} (${d.rssi} dBm)", FormTheme.BTN_BG, FormTheme.INK, FormTheme.BTN_BORDER) {
                val canonicalRole = when (d.kind) {
                    "DJI" -> "dji"
                    "RADAR" -> "radar"
                    "HR" -> "heartRate"
                    "PWR" -> "power"
                    else -> "speedCadence"
                }
                store.addOrUpdateDevice(
                    com.formendurance.headunit.sync.SavedBleDevice(
                        id = d.address,
                        name = d.name,
                        role = canonicalRole,
                        macAddress = d.address
                    )
                )
                when (d.kind) {
                    "DJI" -> recorder?.djiRemote?.connect(d.address)
                    "RADAR" -> recorder?.bleSensors?.connectSensor("radar", d.address)
                    "HR" -> recorder?.bleSensors?.connectSensor("hr", d.address)
                    "PWR" -> recorder?.bleSensors?.connectSensor("pwr", d.address)
                    else -> recorder?.bleSensors?.connectSensor("csc", d.address)
                }
                toggleSettings(false)
            }
            scanListContainer.addView(btn)
            scanListContainer.addView(spacer(dp(6)))
        }
    }

    private fun pickTodaysWorkout(): SyncedWorkout? {
        val list = store.loadWorkouts()
        if (list.isEmpty()) return null
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return list.firstOrNull { it.date == todayStr } ?: list.first()
    }

    private fun selectedCourse(): com.formendurance.headunit.model.SyncedCourse? =
        store.loadCourses().getOrNull(selectedCourseIndex)

    private fun updateCourseButtonLabel() {
        val c = selectedCourse()
        val count = store.loadCourses().size
        if (c == null) {
            navRoutesLabel.text = if (count > 0) "Routes ($count)" else "Routes"
            navRoutesLabel.setTextColor(FormTheme.MUTED)
            freeRideSubtitleText.text = "FTP ${cachedProfile.ftpWatts} W · GPS · Radar · ClimbPro"
        } else {
            navRoutesLabel.text = "Route ON"
            navRoutesLabel.setTextColor(FormTheme.ACCENT)
            freeRideSubtitleText.text = "Route: ${c.name} (${String.format(Locale.US, "%.0f", c.distanceKm)} km)"
        }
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
            heroSessionCard.update(
                eyebrow = "Your next session · Today",
                sport = "Ride",
                title = w.name,
                duration = "$durStr · FTP ${profile.ftpWatts} W"
            )
        } else {
            heroSessionCard.update(
                eyebrow = "Form Bike Computer",
                sport = "Ride",
                title = "Ready to ride",
                duration = "FTP ${profile.ftpWatts} W · Start"
            )
        }

        // Compute real "This week" totals from synced Form Endurance activity history (last 7 days)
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
        val targetSec = 6 * 3600f // 6h baseline weekly bar scale
        val frac = (weekSec / targetSec).coerceIn(0.06f, 1f)
        weekProgressFill.post {
            val parentW = (weekProgressFill.parent as? View)?.width ?: return@post
            weekProgressFill.layoutParams = FrameLayout.LayoutParams((parentW * frac).toInt().coerceAtLeast(dp(12)), dp(6))
        }
    }

    private fun setScreenGround(color: Int) {
        outerFrame.setBackgroundColor(color)
        mainCol.setBackgroundColor(color)
    }

    private fun showRideScreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showingSettings = false
        showingTrainerRemote = false
        setScreenGround(FormTheme.OLED_BLACK)
        homeView.visibility = View.GONE
        settingsView.visibility = View.GONE
        trainerView.visibility = View.GONE
        rideView.visibility = View.VISIBLE
        updateRidePageVisibility()
    }

    private fun showHomeScreen() {
        showingSettings = false
        showingTrainerRemote = false
        setScreenGround(FormTheme.GROUND)
        rideView.visibility = View.GONE
        settingsView.visibility = View.GONE
        trainerView.visibility = View.GONE
        climbBannerText.visibility = View.GONE
        homeView.visibility = View.VISIBLE
        refreshHomeWorkout()
    }

    private fun updateRidePageVisibility() {
        page0Workout.visibility = if (ridePage == 0) View.VISIBLE else View.GONE
        page1Metrics.visibility = if (ridePage == 1) View.VISIBLE else View.GONE
        page2Analytics.visibility = if (ridePage == 2) View.VISIBLE else View.GONE
        page3Track.visibility = if (ridePage == 3) View.VISIBLE else View.GONE
        val dots = (0..3).joinToString(" ") { if (it == ridePage) "●" else "○" }
        pageDotsText.text = "$dots   (Tap/Vol± page • Hold Vol- DJI)"
    }

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)

    private fun renderStatusBar() {
        val s = currentSnap
        val clock = clockFormat.format(Date())
        val gpsTag = if (s.gpsLocked) "GPS" else "gps"
        val hrTag = if (s.hrConnected) "HR" else "--"
        val pwrTag = if (s.powerConnected) "PWR" else "---"
        val radTag = if (s.radarConnected) " RAD" else ""
        statusBarText.text = "$clock · ${s.batteryPercent}% · $gpsTag $hrTag $pwrTag$radTag"

        val dji = s.djiState
        when {
            !dji.connected -> {
                djiButton.text = "DJI --"
                djiButton.setTextColor(FormTheme.MUTED)
                djiButton.background = keyBg(FormTheme.BTN_BG, FormTheme.BTN_BORDER)
            }
            dji.recording -> {
                djiButton.text = "● REC ${formatSec(dji.recordingSec)}"
                djiButton.setTextColor(FormTheme.INK)
                djiButton.background = keyBg(FormTheme.ALERT_RED, FormTheme.ALERT_RED)
            }
            else -> {
                val b = dji.batteryPercent?.let { " $it%" } ?: ""
                djiButton.text = "DJI$b"
                djiButton.setTextColor(FormTheme.ACCENT)
                djiButton.background = keyBg(FormTheme.PAD_BG, FormTheme.ACCENT)
            }
        }
    }

    private fun renderSnapshot(s: LiveRideSnapshot) {
        currentSnap = s
        renderStatusBar()
        radarOverlay.update(s.radarTargets)

        if (showingSettings) {
            recorder?.bleSensors?.lastRadarPacketHex?.let { radarHexText.text = "Radar raw: $it" }
            return
        }
        if (!s.isRecording) return

        val profile = cachedProfile

        // Priority alert banner: Crash SOS > Turn-by-Turn > Eat/Drink Fuel > Live Climb Banner
        climbProView.update(s.climbPro)
        when {
            s.crashDetected -> {
                climbBannerText.visibility = View.VISIBLE
                val who = cachedProfile.emergencyContactName ?: "EMERGENCY CONTACT"
                climbBannerText.text = if (s.crashSosDispatched) {
                    "SOS SENT TO $who · TAP TO DISMISS"
                } else {
                    "CRASH · CALLING $who IN ${s.crashCountdownSec}s · TAP CANCEL"
                }
                climbBannerText.setTextColor(FormTheme.WHITE)
                climbBannerText.background = keyBg(FormTheme.ALERT_RED, FormTheme.ALERT_RED)
                climbBannerText.setOnClickListener { recorder?.dismissAlerts() }
            }
            s.upcomingTurnText != null -> {
                climbBannerText.visibility = View.VISIBLE
                climbBannerText.text = "TURN · ${s.upcomingTurnText}"
                climbBannerText.setTextColor(FormTheme.BLACK)
                climbBannerText.background = keyBg(FormTheme.WHITE, FormTheme.WHITE)
                climbBannerText.setOnClickListener(null)
            }
            s.fuelAlertMessage != null -> {
                climbBannerText.visibility = View.VISIBLE
                climbBannerText.text = "${s.fuelAlertMessage}  (TAP OK)"
                climbBannerText.setTextColor(FormTheme.ACCENT)
                climbBannerText.background = keyBg(FormTheme.BTN_BG, FormTheme.ACCENT)
                climbBannerText.setOnClickListener { recorder?.dismissAlerts() }
            }
            s.climbPro == null && s.isClimbing -> {
                climbBannerText.visibility = View.VISIBLE
                val gStr = s.gradePercent?.let { String.format(Locale.US, "%.1f%%", it) } ?: ""
                climbBannerText.text = "CLIMB  +$gStr  •  +${s.climbAscentM.toInt()} m  •  VAM ${s.liveVamMph}"
                climbBannerText.setTextColor(FormTheme.ACCENT)
                climbBannerText.background = keyBg(FormTheme.BTN_BG, FormTheme.ACCENT)
                climbBannerText.setOnClickListener(null)
            }
            else -> {
                climbBannerText.visibility = View.GONE
            }
        }

        // Page 0: Arc Gauge + Workout
        val wp = s.workoutProgress
        val cur = wp?.current
        stepLabelText.text = cur?.label ?: if (s.autoPaused) "AUTO-PAUSED" else "FREE RIDE"
        stepTimerText.text = formatSec(wp?.stepRemainingSec ?: s.movingSec)
        nextStepText.text = wp?.next?.let { "NEXT: ${it.label} (${formatSec(it.durationSec)} @ ${it.targetLabel})" }
            ?: if (s.autoPaused) "Auto-paused — resume pedaling" else "Lap ${s.lapCount}"

        powerArcGauge.update(s.power3sWatts ?: s.powerWatts, profile.ftpWatts, cur?.targetMinWatts, cur?.targetMaxWatts, s.wPerKg)
        if (wp != null) {
            rideGraphView.visibility = View.VISIBLE
            rideGraphView.update(wp.intervals, wp.totalElapsedSec, profile.ftpWatts, emptyList())
        } else {
            rideGraphView.visibility = View.GONE
        }
        miniFooterText.text = String.format(
            Locale.US,
            "%.1f km/h  •  %s bpm  •  %s rpm  •  %.1f km",
            s.speedKmh,
            s.heartRateBpm?.toString() ?: "--",
            s.cadenceRpm?.toString() ?: "--",
            s.distanceM / 1000.0
        )

        // Page 1: Metrics
        cellSpeed.text = String.format(Locale.US, "%.1f", s.speedKmh)
        cellPower.text = (s.power3sWatts ?: s.powerWatts)?.toString() ?: "--"
        cellHr.text = s.heartRateBpm?.toString() ?: "--"
        cellCadence.text = s.cadenceRpm?.toString() ?: "--"
        cellDistance.text = String.format(Locale.US, "%.2f", s.distanceM / 1000.0)
        cellTime.text = formatSec(s.movingSec)
        cellElevation.text = s.altitudeM?.toInt()?.toString() ?: "--"
        cellGrade.text = s.gradePercent?.let { String.format(Locale.US, "%+.1f", it) } ?: "--"

        // Page 2: Deep Analytics
        cellNp.text = s.normalizedPowerWatts?.toString() ?: "--"
        cellIf.text = s.intensityFactor?.let { String.format(Locale.US, "%.2f", it) } ?: "--"
        cellTss.text = s.tss?.toInt()?.toString() ?: "--"
        cellKj.text = s.workKj.toString()
        cellWbal.text = "${s.wBalPercent}%"
        cellWbal.setTextColor(
            when {
                s.wBalPercent < 25 -> FormTheme.ALERT_RED
                s.wBalPercent < 55 -> FormTheme.INK
                else -> FormTheme.ACCENT
            }
        )
        cellVam.text = if (s.liveVamMph > 0) s.liveVamMph.toString() else "--"
        cellWkg.text = s.wPerKg?.let { String.format(Locale.US, "%.2f", it) } ?: "--"
        cellAvgPwr.text = s.avgPowerWatts?.toString() ?: "--"

        // Relay Form Live Track telemetry over BLE every 5s when phone is connected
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

        // Page 3: GPS Track, Loaded GPX Course & Sparkline
        if (ridePage == 3) {
            page3Track.update(
                s.trackPreview,
                s.powerSparkline,
                profile.ftpWatts,
                s.courseTrack,
                s.climbPro?.offCourseMeters ?: 0.0
            )
        }

        pauseBtn.text = if (s.isPaused) "RESUME" else "PAUSE"
    }

    private fun addMetricRow(parent: LinearLayout, labelLeft: String, labelRight: String): Pair<TextView, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val left = buildMetricCell(labelLeft)
        val right = buildMetricCell(labelRight)
        row.addView(left.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        row.addView(right.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        parent.addView(row)
        return Pair(left.second, right.second)
    }

    private fun buildMetricCell(label: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(FormTheme.GROUND)
                setStroke(dp(1), FormTheme.LINE)
            }
        }
        val lbl = TextView(this).apply {
            text = label
            setTextColor(FormTheme.MUTED)
            textSize = 10f
            letterSpacing = 0.11f
            typeface = FormTheme.fontBold
        }
        val valView = TextView(this).apply {
            text = "—"
            setTextColor(FormTheme.INK)
            textSize = 40f
            letterSpacing = -0.03f
            typeface = FormTheme.fontSemiBold
            fontFeatureSettings = "tnum"
        }
        box.addView(lbl)
        box.addView(valView)
        return Pair(box, valView)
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

    private fun makeSmallButton(text: String, bgColor: Int, fgColor: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            stateListAnimator = null
            setTextColor(fgColor)
            textSize = 12f
            typeface = FormTheme.fontSemiBold
            background = keyBg(bgColor, FormTheme.LINE, 10)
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
}
