package com.formendurance.headunit.ui

import com.formendurance.headunit.model.SensorRole
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.model.DjiCameraState
import com.formendurance.headunit.sensors.ScannedBleDevice
import com.formendurance.headunit.sync.SavedBleDevice
import java.util.Locale

data class SensorsViewState(
    val savedDevices: List<SavedBleDevice>,
    val scannedDevices: List<ScannedBleDevice>,
    val isScanning: Boolean,
    val powerConnected: Boolean,
    val hrConnected: Boolean,
    val radarConnected: Boolean,
    val djiState: DjiCameraState,
    val livePowerWatts: Int? = null,
    val liveHrBpm: Int? = null,
    val liveCadenceRpm: Int? = null,
    val radarTargetCount: Int = 0,
    val wifiEnabled: Boolean = false,
    val wifiConnected: Boolean = false,
    val wifiSsid: String? = null,
    /**
     * BLE addresses of the power, heart-rate and radar sensors connected right now. With it, only
     * the saved device that is actually connected shows CONNECTED. Null (the default) means the
     * caller only knows per role, so every saved device of a connected role shows CONNECTED.
     */
    val connectedAddresses: Set<String>? = null,
    /**
     * Whether a speed/cadence sensor is connected right now. Null (the default) means the caller
     * does not know, so a cadence reading is taken to mean it is.
     */
    val cadenceConnected: Boolean? = null,
    /** Battery % by role, for sensors that report it. */
    val batteries: Map<SensorRole, Int> = emptyMap(),
    /** Auto-lap distance in km; 0 is off. */
    val autoLapKm: Int = 0,
    /** "Checked for updates 2 h ago · up to date". */
    val updateLine: String? = null
)

/**
 * Flagship Sensors, Radar & DJI Action 4 Manager matching form-mobile's DevicesScreen.
 * Grouped Form Steel cards, monochrome vector glyphs (zero emojis), live telemetry pills,
 * Rear Radar status/pairing, DJI remote launcher, and inline BLE scan list.
 *
 * Each card is rebuilt only when what it lists changes (a device saved, forgotten, found).
 * Live values (watts, bpm, signal strength, connected badges) are written into the existing
 * views, so a tap that is in progress is never cancelled by a telemetry or scan update.
 */
class SensorsScreenView(
    context: Context,
    private val onToggleScan: (start: Boolean) -> Unit,
    private val onPairDevice: (ScannedBleDevice) -> Unit,
    private val onForgetDevice: (SavedBleDevice) -> Unit,
    private val onOpenDjiRemote: () -> Unit,
    private val onToggleWifi: (enable: Boolean) -> Unit,
    private val onOpenWifiNetworks: () -> Unit,
    /** Moves auto-lap to its next choice (off, 1, 5, 10 km). */
    private val onCycleAutoLap: () -> Unit
) : FrameLayout(context) {

    private val scanToggleBtn: Button
    private var scanButtonShowsScanning: Boolean? = null

    private var lastState: SensorsViewState? = null

    private enum class SectionId { POWER, HEART_RATE, CADENCE, RADAR, CAMERA, RIDE, WIFI, NEARBY }

    /** One card (with its eyebrow). [structure] is what it was last built from. */
    private class Section(val host: LinearLayout) {
        var structure: Any? = null
        /** Write the live parts of a state into the views this section already has. */
        val liveBinders = mutableListOf<(SensorsViewState) -> Unit>()
        /** "Forget" controls in this section, by `role:id`. */
        val forgetButtons = HashMap<String, TextView>()
    }
    private val sections = linkedMapOf<SectionId, Section>()

    /** Connection of a whole role (any power meter, any strap) and the reading to show for it. */
    private class RoleStatus(val connected: Boolean, val detail: String?)

    /**
     * The saved device (`role:id`) whose "Forget" is waiting for its confirming second tap, or
     * null. [setArmedForget] is the only place this changes: it disarms on a timeout, on a touch
     * anywhere else, and when the screen is left.
     */
    private var armedForgetKey: String? = null
    private val disarmForget = Runnable { setArmedForget(null) }

    init {
        setBackgroundColor(FormTheme.GROUND)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            FormTheme.noOverscroll(this)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(24))
        }

        // ── Editorial Header Row (SENSORS & GEAR / Sensors. + Scan toggle pill) ──
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(4), 0, dp(16))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            TextView(context).apply {
                text = "SENSORS & GEAR"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
            }
        )
        titleCol.addView(
            TextView(context).apply {
                text = FormTheme.editorialHeadline("Sensors")
                setTextColor(FormTheme.INK)
                textSize = 32f
                letterSpacing = -0.04f
                typeface = FormTheme.fontSemiBold
                includeFontPadding = false
                setPadding(0, dp(2), 0, 0)
            }
        )
        scanToggleBtn = Button(context).apply {
            isAllCaps = false
            stateListAnimator = null
            textSize = 13f
            typeface = FormTheme.fontSemiBold
            minHeight = dp(36)
            minimumHeight = dp(36)
            minWidth = dp(76)
            minimumWidth = dp(76)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener {
                val currentlyScanning = lastState?.isScanning == true
                onToggleScan(!currentlyScanning)
            }
        }
        renderScanButton(scanning = false)
        headerRow.addView(titleCol)
        headerRow.addView(scanToggleBtn)
        body.addView(headerRow)

        for (id in SectionId.values()) {
            val host = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            sections[id] = Section(host)
            body.addView(host)
        }
        scroll.addView(body)
        addView(scroll)
    }

    /**
     * Renders the complete sensor roster, radar light mode, DJI status, and nearby scan results.
     * [force] re-applies a state equal to the last one; it never rebuilds a card whose contents
     * have not changed.
     */
    fun render(state: SensorsViewState, force: Boolean = false) {
        if (!force && state == lastState) return
        lastState = state

        // A device that has gone (forgotten from the phone) cannot stay armed.
        armedForgetKey?.let { key ->
            if (state.savedDevices.none { forgetKey(it) == key }) setArmedForget(null)
        }

        renderScanButton(state.isScanning)

        renderSavedSection(
            SectionId.POWER, "POWER METERS", SensorGlyph.POWER, "power", "No power meter saved", state
        ) { s -> RoleStatus(s.powerConnected, withBattery(s.livePowerWatts?.let { "$it W" }, s, SensorRole.POWER)) }

        renderSavedSection(
            SectionId.HEART_RATE, "HEART RATE", SensorGlyph.HEART, "heartRate", "No heart rate monitor saved", state
        ) { s -> RoleStatus(s.hrConnected, withBattery(s.liveHrBpm?.let { "$it bpm" }, s, SensorRole.HEART_RATE)) }

        renderSavedSection(
            SectionId.CADENCE, "SPEED & CADENCE", SensorGlyph.CADENCE, "speedCadence",
            "No speed or cadence sensor saved", state
        ) { s ->
            RoleStatus(
                s.cadenceConnected ?: (s.liveCadenceRpm != null),
                withBattery(s.liveCadenceRpm?.let { "$it rpm" }, s, SensorRole.SPEED_CADENCE)
            )
        }

        renderSavedSection(
            SectionId.RADAR, "REAR RADAR & LIGHT", SensorGlyph.RADAR, "radar", "No rear radar saved", state
        ) { s ->
            RoleStatus(
                s.radarConnected,
                when {
                    !s.radarConnected -> null
                    s.radarTargetCount > 0 -> "${s.radarTargetCount} approaching"
                    else -> "Clear behind"
                }
            )
        }

        renderSavedSection(
            SectionId.CAMERA, "ACTION CAMERA", SensorGlyph.CAMERA, "dji", "No DJI Osmo Action 4 saved", state,
            footer = { section, card -> addDjiRemoteButton(section, card) }
        ) { s ->
            val dji = s.djiState
            if (dji.connected) {
                val parts = mutableListOf(dji.mode)
                dji.batteryPercent?.let { parts.add("$it%") }
                if (dji.recording) parts.add("REC")
                RoleStatus(true, parts.joinToString(" · "))
            } else {
                // Not connected: the camera's status line is information, not live telemetry.
                RoleStatus(false, dji.statusText)
            }
        }

        renderRideSection(state)
        renderWifiSection(state)
        renderNearbySection(state)
    }

    /** "182 W · 64 %": the reading, then the sensor's battery when it reports one. */
    private fun withBattery(reading: String?, s: SensorsViewState, role: SensorRole): String? {
        val pct = s.batteries[role] ?: return reading
        return listOfNotNull(reading, "$pct %").joinToString(" · ")
    }

    private fun renderRideSection(state: SensorsViewState) {
        renderSection(SectionId.RIDE, state.autoLapKm, state) { section ->
            section.host.addView(buildEyebrow("RIDE"))
            val card = buildGroupCard()
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(58)
                setPadding(0, dp(10), 0, dp(10))
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            textCol.addView(
                TextView(context).apply {
                    text = "Auto lap"
                    setTextColor(FormTheme.INK)
                    textSize = 14.5f
                    typeface = FormTheme.fontSemiBold
                    maxLines = 1
                }
            )
            textCol.addView(
                TextView(context).apply {
                    // A workout's steps are its laps; auto-lap would cut across them.
                    text = "Free rides · workouts lap on each step"
                    setTextColor(FormTheme.MUTED)
                    textSize = 12f
                    typeface = FormTheme.fontRegular
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
            )
            row.addView(textCol)
            val on = state.autoLapKm > 0
            row.addView(
                Button(context).apply {
                    text = if (on) "Every ${state.autoLapKm} km" else "Off"
                    isAllCaps = false
                    stateListAnimator = null
                    textSize = 12f
                    typeface = FormTheme.fontSemiBold
                    setTextColor(FormTheme.INK)
                    background = FormTheme.pressableSurface(
                        context,
                        fillColor = FormTheme.BTN_BG,
                        strokeColor = if (on) FormTheme.ACCENT else FormTheme.LINE,
                        radiusDp = 999f,
                        strokeWidthDp = 1f
                    )
                    minHeight = dp(36)
                    minimumHeight = dp(36)
                    minWidth = dp(96)
                    minimumWidth = dp(96)
                    setPadding(dp(14), 0, dp(14), 0)
                    setOnClickListener { onCycleAutoLap() }
                }
            )
            card.addView(row)
            section.host.addView(card)
            section.host.addView(spacer(dp(16)))
        }
    }

    /** Rebuilds [id]'s views only when [structure] differs from last time, then writes live values. */
    private fun renderSection(
        id: SectionId,
        structure: Any,
        state: SensorsViewState,
        build: (Section) -> Unit
    ) {
        val section = sections.getValue(id)
        if (section.structure != structure) {
            section.structure = structure
            section.liveBinders.clear()
            section.forgetButtons.clear()
            section.host.removeAllViews()
            build(section)
        }
        section.liveBinders.forEach { it(state) }
    }

    private fun renderScanButton(scanning: Boolean) {
        if (scanButtonShowsScanning == scanning) return
        scanButtonShowsScanning = scanning
        if (scanning) {
            scanToggleBtn.text = "Scanning…"
            scanToggleBtn.setTextColor(FormTheme.SUCCESS_TEXT)
            scanToggleBtn.background = FormTheme.pressableSurface(
                context, FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, 999f, 1f
            )
        } else {
            scanToggleBtn.text = "Scan"
            scanToggleBtn.setTextColor(FormTheme.BLACK)
            scanToggleBtn.background = FormTheme.pressableSurface(
                context, FormTheme.CTA_BG, null, 999f, 0f
            )
        }
    }

    private fun renderSavedSection(
        id: SectionId,
        eyebrow: String,
        glyph: SensorGlyph,
        role: String,
        emptyText: String,
        state: SensorsViewState,
        footer: ((Section, LinearLayout) -> Unit)? = null,
        status: (SensorsViewState) -> RoleStatus
    ) {
        val devices = state.savedDevices.filter { it.role == role }
        val structure = devices.map { Triple(it.id, it.name, it.macAddress) }
        renderSection(id, structure, state) { section ->
            section.host.addView(buildEyebrow(eyebrow))
            val card = buildGroupCard()
            if (devices.isEmpty()) {
                card.addView(buildEmptyRow(glyph, emptyText))
            } else {
                devices.forEachIndexed { idx, dev ->
                    if (idx > 0) card.addView(hairline())
                    card.addView(buildSavedDeviceRow(section, dev, glyph, status))
                }
            }
            footer?.invoke(section, card)
            section.host.addView(card)
            section.host.addView(spacer(dp(16)))
        }
    }

    private fun addDjiRemoteButton(section: Section, card: LinearLayout) {
        card.addView(hairline())
        val btnWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val djiBtn = Button(context).apply {
            isAllCaps = false
            stateListAnimator = null
            textSize = 13.5f
            typeface = FormTheme.fontSemiBold
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(16), 0, dp(16), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { onOpenDjiRemote() }
        }
        var shownRecording: Boolean? = null
        section.liveBinders += { s ->
            val recording = s.djiState.recording
            if (shownRecording != recording) {
                shownRecording = recording
                djiBtn.text = if (recording) "DJI Recording · Open Remote" else "Open DJI Remote"
                djiBtn.setTextColor(if (recording) FormTheme.DANGER_TEXT else FormTheme.INK)
                djiBtn.background = FormTheme.pressableSurface(
                    context,
                    fillColor = if (recording) FormTheme.DANGER_BG else FormTheme.BTN_BG,
                    strokeColor = if (recording) FormTheme.DANGER_BORDER else FormTheme.LINE,
                    radiusDp = 999f,
                    strokeWidthDp = 1f
                )
            }
        }
        btnWrap.addView(djiBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)))
        card.addView(btnWrap)
    }

    private fun renderWifiSection(state: SensorsViewState) {
        val structure = listOf(state.wifiEnabled, state.wifiConnected, state.wifiSsid, state.updateLine)
        renderSection(SectionId.WIFI, structure, state) { section ->
            section.host.addView(buildEyebrow("WI-FI & OTA UPDATES"))
            val card = buildGroupCard()

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(58)
                setPadding(0, dp(10), 0, dp(10))
            }
            row.addView(buildIconTile(SensorGlyph.WIFI).apply { setActive(state.wifiConnected) }.view)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                    marginEnd = dp(8)
                }
            }
            val topLine = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topLine.addView(
                TextView(context).apply {
                    text = "Wi-Fi"
                    setTextColor(FormTheme.INK)
                    textSize = 14.5f
                    typeface = FormTheme.fontSemiBold
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            val badgeText = when {
                state.wifiConnected -> "CONNECTED"
                state.wifiEnabled -> "ON"
                else -> "OFF"
            }
            topLine.addView(buildBadge().apply { styleBadge(this, badgeText, positive = state.wifiConnected) })
            textCol.addView(topLine)

            val subText = when {
                state.wifiConnected -> "${state.wifiSsid ?: "Connected"} · Fast 3s OTA ready"
                state.wifiEnabled -> "Connecting to saved Wi-Fi…"
                else -> "Off for battery · auto-wakes for OTA"
            }
            textCol.addView(
                TextView(context).apply {
                    text = subText
                    setTextColor(if (state.wifiConnected) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                    textSize = 12f
                    typeface = if (state.wifiConnected) FormTheme.fontMedium else FormTheme.fontRegular
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
            )
            row.addView(textCol)

            val wifiOn = state.wifiEnabled
            row.addView(
                Button(context).apply {
                    text = if (wifiOn) "Turn Off" else "Turn On"
                    isAllCaps = false
                    stateListAnimator = null
                    textSize = 12f
                    typeface = FormTheme.fontSemiBold
                    setTextColor(if (wifiOn) FormTheme.INK else FormTheme.BLACK)
                    background = FormTheme.pressableSurface(
                        context,
                        fillColor = if (wifiOn) FormTheme.BTN_BG else FormTheme.CTA_BG,
                        strokeColor = if (wifiOn) FormTheme.LINE else null,
                        radiusDp = 999f,
                        strokeWidthDp = if (wifiOn) 1f else 0f
                    )
                    minHeight = dp(36)
                    minimumHeight = dp(36)
                    minWidth = dp(76)
                    minimumWidth = dp(76)
                    setPadding(dp(14), 0, dp(14), 0)
                    setOnClickListener { onToggleWifi(!wifiOn) }
                }
            )
            card.addView(row)
            card.addView(hairline())

            val btnWrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            val netBtn = Button(context).apply {
                text = "Choose Wi-Fi Network"
                isAllCaps = false
                stateListAnimator = null
                textSize = 13.5f
                typeface = FormTheme.fontSemiBold
                setTextColor(FormTheme.INK)
                background = FormTheme.pressableSurface(
                    context,
                    fillColor = FormTheme.BTN_BG,
                    strokeColor = FormTheme.LINE,
                    radiusDp = 999f,
                    strokeWidthDp = 1f
                )
                minHeight = dp(44)
                minimumHeight = dp(44)
                setPadding(dp(16), 0, dp(16), 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setOnClickListener { onOpenWifiNetworks() }
            }
            btnWrap.addView(netBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)))
            state.updateLine?.let { line ->
                btnWrap.addView(
                    TextView(context).apply {
                        text = "$line · updates itself while charging"
                        setTextColor(FormTheme.MUTED)
                        textSize = 12f
                        typeface = FormTheme.fontRegular
                        maxLines = 2
                        setPadding(0, dp(8), 0, 0)
                    }
                )
            }
            card.addView(btnWrap)

            section.host.addView(card)
            section.host.addView(spacer(dp(16)))
        }
    }

    private fun renderNearbySection(state: SensorsViewState) {
        val savedAddrs = state.savedDevices.flatMap { listOfNotNull(it.id, it.macAddress) }
            .map { it.uppercase(Locale.US) }.toSet()
        val nearby = state.scannedDevices.filter { it.address.uppercase(Locale.US) !in savedAddrs }

        // Signal strength is deliberately not part of the structure: it changes on every scan
        // result and is written into the existing row instead.
        val structure = Pair(
            nearby.map { Triple(it.address, it.name, it.kind) },
            nearby.isEmpty() && state.isScanning
        )
        renderSection(SectionId.NEARBY, structure, state) { section ->
            section.host.addView(buildEyebrow("NEARBY BLUETOOTH DEVICES"))
            val card = buildGroupCard()
            if (nearby.isEmpty()) {
                val hint = if (state.isScanning) {
                    "Looking nearby… wake your sensor by spinning the crank or putting on the strap."
                } else {
                    "Tap Scan above to discover nearby BLE sensors, rear radar, or DJI Action 4."
                }
                card.addView(buildEmptyRow(SensorGlyph.BLUETOOTH, hint))
            } else {
                nearby.forEachIndexed { idx, dev ->
                    if (idx > 0) card.addView(hairline())
                    card.addView(buildNearbyDeviceRow(section, dev))
                }
            }
            section.host.addView(card)
        }
    }

    private fun forgetKey(device: SavedBleDevice): String = "${device.role}:${device.id}"

    /** Whether [device] itself is the connected one, when the caller told us which addresses are. */
    private fun isDeviceConnected(device: SavedBleDevice, state: SensorsViewState): Boolean {
        val addresses = state.connectedAddresses ?: return true
        if (device.role != "power" && device.role != "heartRate" && device.role != "radar") return true
        return addresses.any { addr ->
            addr.equals(device.id, ignoreCase = true) || addr.equals(device.macAddress, ignoreCase = true)
        }
    }

    private fun buildSavedDeviceRow(
        section: Section,
        device: SavedBleDevice,
        glyph: SensorGlyph,
        status: (SensorsViewState) -> RoleStatus
    ): LinearLayout {
        val key = forgetKey(device)
        val tile = buildIconTile(glyph)
        val badge = buildBadge()
        val detailText = TextView(context).apply {
            textSize = 12f
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }

        var shownConnected: Boolean? = null
        var shownLive: Boolean? = null
        section.liveBinders += { s ->
            val role = status(s)
            val connected = role.connected && isDeviceConnected(device, s)
            // A second saved device of a connected role has no reading of its own.
            val detail = if (role.connected && !connected) null else role.detail
            val live = connected && detail != null

            if (shownConnected != connected) {
                shownConnected = connected
                tile.setActive(connected)
                styleBadge(badge, if (connected) "CONNECTED" else "SAVED", positive = connected)
            }
            setTextIfChanged(
                detailText,
                detail ?: if (connected) "Live telemetry active" else "Auto-connects when nearby"
            )
            if (shownLive != live) {
                shownLive = live
                detailText.setTextColor(if (live) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                detailText.typeface = if (live) FormTheme.fontMedium else FormTheme.fontRegular
            }
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(0, dp(10), 0, dp(10))

            // 36dp monochrome icon tile
            addView(tile.view)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                    marginEnd = dp(8)
                }
            }
            val topLine = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topLine.addView(
                TextView(context).apply {
                    text = device.name
                    setTextColor(FormTheme.INK)
                    textSize = 14.5f
                    typeface = FormTheme.fontSemiBold
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            topLine.addView(badge)
            textCol.addView(topLine)
            textCol.addView(detailText)
            addView(textCol)

            // 2-tap gloved Forget action (44dp minimum hit height)
            val forget = TextView(context).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                minHeight = dp(44)
                minWidth = dp(56)
                setPadding(dp(8), 0, dp(8), 0)
                isClickable = true
                isFocusable = true
                background = FormTheme.pressable(context, null, 10f)
                setOnClickListener {
                    if (armedForgetKey == key) {
                        setArmedForget(null)
                        onForgetDevice(device)
                    } else {
                        setArmedForget(key)
                    }
                }
            }
            section.forgetButtons[key] = forget
            styleForgetButton(forget, armed = armedForgetKey == key)
            addView(forget)
        }
    }

    // ── Two-tap "Forget" arming ──

    private fun setArmedForget(key: String?) {
        removeCallbacks(disarmForget)
        val previous = armedForgetKey
        armedForgetKey = key
        if (previous != key) {
            previous?.let { old -> findForgetButton(old)?.let { styleForgetButton(it, armed = false) } }
            key?.let { now -> findForgetButton(now)?.let { styleForgetButton(it, armed = true) } }
        }
        if (key != null) postDelayed(disarmForget, FORGET_ARM_TIMEOUT_MS)
    }

    private fun findForgetButton(key: String): TextView? {
        for (section in sections.values) section.forgetButtons[key]?.let { return it }
        return null
    }

    private fun styleForgetButton(button: TextView, armed: Boolean) {
        button.text = if (armed) "Sure?" else "Forget"
        button.setTextColor(if (armed) FormTheme.DANGER_TEXT else FormTheme.MUTED)
        button.typeface = if (armed) FormTheme.fontSemiBold else FormTheme.fontMedium
    }

    /** A touch anywhere but the armed "Sure?" cancels it; the touch itself still goes through. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val key = armedForgetKey
            if (key != null && !isTouchInside(findForgetButton(key), ev)) setArmedForget(null)
        }
        return super.dispatchTouchEvent(ev)
    }

    private val touchProbe = IntArray(2)

    private fun isTouchInside(target: View?, ev: MotionEvent): Boolean {
        if (target == null || !target.isShown) return false
        target.getLocationOnScreen(touchProbe)
        val x = ev.rawX
        val y = ev.rawY
        return x >= touchProbe[0] && x < touchProbe[0] + target.width &&
            y >= touchProbe[1] && y < touchProbe[1] + target.height
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!isShown) setArmedForget(null)
    }

    override fun onDetachedFromWindow() {
        setArmedForget(null)
        super.onDetachedFromWindow()
    }

    private fun buildNearbyDeviceRow(section: Section, dev: ScannedBleDevice): LinearLayout {
        val glyph = when (dev.kind) {
            "PWR" -> SensorGlyph.POWER
            "HR" -> SensorGlyph.HEART
            "CSC" -> SensorGlyph.CADENCE
            "RADAR" -> SensorGlyph.RADAR
            "DJI" -> SensorGlyph.CAMERA
            else -> SensorGlyph.BLUETOOTH
        }
        val signalText = TextView(context).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontRegular
            fontFeatureSettings = "tnum"
            maxLines = 1
        }
        section.liveBinders += { s ->
            val rssi = s.scannedDevices.firstOrNull { it.address == dev.address }?.rssi ?: dev.rssi
            setTextIfChanged(signalText, "${dev.kind} · $rssi dBm")
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(10), 0, dp(10))

            addView(buildIconTile(glyph, accentIcon = true).view)

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                    marginEnd = dp(8)
                }
            }
            col.addView(
                TextView(context).apply {
                    text = dev.name
                    setTextColor(FormTheme.INK)
                    textSize = 14.5f
                    typeface = FormTheme.fontSemiBold
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            col.addView(signalText)
            addView(col)

            addView(
                Button(context).apply {
                    text = "Save"
                    isAllCaps = false
                    stateListAnimator = null
                    textSize = 12f
                    typeface = FormTheme.fontSemiBold
                    setTextColor(FormTheme.BLACK)
                    background = FormTheme.pressableSurface(context, FormTheme.CTA_BG, null, 999f, 0f)
                    minHeight = dp(32)
                    minimumHeight = dp(32)
                    minWidth = dp(58)
                    minimumWidth = dp(58)
                    setPadding(dp(14), 0, dp(14), 0)
                    setOnClickListener { onPairDevice(dev) }
                }
            )
        }
    }

    private fun buildEmptyRow(glyph: SensorGlyph, message: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            addView(buildIconTile(glyph).view)
            addView(
                TextView(context).apply {
                    text = message
                    setTextColor(FormTheme.MUTED)
                    textSize = 13f
                    typeface = FormTheme.fontRegular
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12)
                    }
                }
            )
        }
    }

    /** 36dp icon tile whose "active" look can be switched without rebuilding the row. */
    private class IconTile(
        val view: FrameLayout,
        private val glyphView: SensorGlyphView,
        private val accentIcon: Boolean
    ) {
        private var active: Boolean? = null

        fun setActive(next: Boolean) {
            if (active == next) return
            active = next
            view.background = FormTheme.surfaceDrawable(
                view.context,
                fillColor = if (next) FormTheme.SUCCESS_BG else FormTheme.ELEVATED,
                strokeColor = if (next) FormTheme.SUCCESS_BORDER else FormTheme.LINE,
                radiusDp = 10f,
                strokeWidthDp = 1f
            )
            glyphView.setColor(if (next || accentIcon) FormTheme.ACCENT else FormTheme.MUTED)
        }
    }

    private fun buildIconTile(glyph: SensorGlyph, accentIcon: Boolean = false): IconTile {
        val glyphView = SensorGlyphView(context, glyph, FormTheme.MUTED).apply {
            layoutParams = LayoutParams(dp(18), dp(18), Gravity.CENTER)
        }
        val frame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            addView(glyphView)
        }
        return IconTile(frame, glyphView, accentIcon).apply { setActive(false) }
    }

    private fun buildBadge(): TextView = TextView(context).apply {
        textSize = 8.5f
        letterSpacing = 0.09f
        typeface = FormTheme.fontBold
        setPadding(dp(7), dp(2), dp(7), dp(2))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) }
    }

    private fun styleBadge(badge: TextView, label: String, positive: Boolean) {
        badge.text = label
        badge.setTextColor(if (positive) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
        badge.background = FormTheme.surfaceDrawable(
            context,
            fillColor = if (positive) FormTheme.SUCCESS_BG else FormTheme.ELEVATED,
            strokeColor = if (positive) FormTheme.SUCCESS_BORDER else FormTheme.LINE,
            radiusDp = 999f,
            strokeWidthDp = 1f
        )
    }

    private fun setTextIfChanged(view: TextView, text: String) {
        if (view.text?.toString() != text) view.text = text
    }

    private fun buildEyebrow(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(FormTheme.MUTED)
        textSize = 10f
        letterSpacing = 0.12f
        typeface = FormTheme.fontBold
        setPadding(dp(2), 0, 0, dp(7))
    }

    private fun buildGroupCard(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
        setPadding(dp(14), dp(4), dp(14), dp(4))
    }

    private fun hairline(): View = View(context).apply {
        setBackgroundColor(FormTheme.LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun spacer(px: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(px, px)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** How long "Sure?" stays armed before it goes back to "Forget". */
        const val FORGET_ARM_TIMEOUT_MS = 4000L
    }

    // ── Monochrome Vector Sensor Glyphs (zero system emojis) ──

    private enum class SensorGlyph { POWER, HEART, CADENCE, RADAR, CAMERA, WIFI, BLUETOOTH }

    private class SensorGlyphView(
        context: Context,
        private val glyph: SensorGlyph,
        color: Int
    ) : View(context) {
        fun setColor(color: Int) {
            if (stroke.color == color) return
            stroke.color = color
            fill.color = color
            invalidate()
        }

        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        private val path = Path()
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val s = minOf(width, height).toFloat()
            if (s <= 0f) return
            val u = s / 24f
            stroke.strokeWidth = 2f * u
            canvas.save()
            canvas.translate((width - s) * 0.5f, (height - s) * 0.5f)
            when (glyph) {
                SensorGlyph.POWER -> {
                    path.reset()
                    path.moveTo(13.2f * u, 2.8f * u)
                    path.lineTo(5.8f * u, 13.2f * u)
                    path.lineTo(11.6f * u, 13.2f * u)
                    path.lineTo(10.8f * u, 21.2f * u)
                    path.lineTo(18.2f * u, 10.8f * u)
                    path.lineTo(12.4f * u, 10.8f * u)
                    path.close()
                    canvas.drawPath(path, stroke)
                }
                SensorGlyph.HEART -> {
                    path.reset()
                    path.moveTo(3f * u, 12.5f * u)
                    path.lineTo(7.2f * u, 12.5f * u)
                    path.lineTo(9.8f * u, 6.2f * u)
                    path.lineTo(13.6f * u, 17.8f * u)
                    path.lineTo(16.2f * u, 12.5f * u)
                    path.lineTo(21f * u, 12.5f * u)
                    canvas.drawPath(path, stroke)
                }
                SensorGlyph.CADENCE -> {
                    rect.set(3.5f * u, 5f * u, 20.5f * u, 22f * u)
                    canvas.drawArc(rect, 180f, 180f, false, stroke)
                    canvas.drawLine(12f * u, 16.5f * u, 16.2f * u, 10.2f * u, stroke)
                    canvas.drawCircle(12f * u, 16.5f * u, 1.7f * u, fill)
                }
                SensorGlyph.RADAR -> {
                    canvas.drawCircle(12f * u, 18f * u, 2f * u, fill)
                    rect.set(7.5f * u, 13.5f * u, 16.5f * u, 22.5f * u)
                    canvas.drawArc(rect, 215f, 110f, false, stroke)
                    rect.set(4f * u, 9.5f * u, 20f * u, 25.5f * u)
                    canvas.drawArc(rect, 220f, 100f, false, stroke)
                }
                SensorGlyph.CAMERA -> {
                    rect.set(3.5f * u, 6.5f * u, 20.5f * u, 18.5f * u)
                    canvas.drawRoundRect(rect, 2.8f * u, 2.8f * u, stroke)
                    canvas.drawCircle(12f * u, 12.5f * u, 3.2f * u, stroke)
                    canvas.drawCircle(17.2f * u, 9.5f * u, 1f * u, fill)
                }
                SensorGlyph.WIFI -> {
                    canvas.drawCircle(12f * u, 18.5f * u, 1.5f * u, fill)
                    rect.set(7.5f * u, 13.5f * u, 16.5f * u, 22.5f * u)
                    canvas.drawArc(rect, 222f, 96f, false, stroke)
                    rect.set(4f * u, 9.5f * u, 20f * u, 25.5f * u)
                    canvas.drawArc(rect, 225f, 90f, false, stroke)
                    rect.set(0.8f * u, 5.5f * u, 23.2f * u, 27.9f * u)
                    canvas.drawArc(rect, 230f, 80f, false, stroke)
                }
                SensorGlyph.BLUETOOTH -> {
                    path.reset()
                    path.moveTo(7.5f * u, 7.5f * u)
                    path.lineTo(16.5f * u, 16.5f * u)
                    path.lineTo(12f * u, 20.5f * u)
                    path.lineTo(12f * u, 3.5f * u)
                    path.lineTo(16.5f * u, 7.5f * u)
                    path.lineTo(7.5f * u, 16.5f * u)
                    canvas.drawPath(path, stroke)
                }
            }
            canvas.restore()
        }
    }
}
