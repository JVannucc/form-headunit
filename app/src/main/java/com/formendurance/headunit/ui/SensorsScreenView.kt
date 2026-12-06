package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.model.DjiCameraState
import com.formendurance.headunit.sensors.RadarLightMode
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
    val radarLightMode: RadarLightMode = RadarLightMode.DAY_FLASH,
    val radarTargetCount: Int = 0,
    val wifiEnabled: Boolean = false,
    val wifiConnected: Boolean = false,
    val wifiSsid: String? = null
)

/**
 * Flagship Sensors, Radar & DJI Action 4 Manager matching form-mobile's DevicesScreen.
 * Grouped Form Steel cards, monochrome vector glyphs (zero emojis), live telemetry pills,
 * 4-mode Rear Radar tail-light segmented bar, DJI remote launcher, and inline BLE scan list.
 */
class SensorsScreenView(
    context: Context,
    private val onToggleScan: (start: Boolean) -> Unit,
    private val onPairDevice: (ScannedBleDevice) -> Unit,
    private val onForgetDevice: (SavedBleDevice) -> Unit,
    private val onSelectRadarLightMode: (RadarLightMode) -> Unit,
    private val onOpenDjiRemote: () -> Unit,
    private val onToggleWifi: (enable: Boolean) -> Unit,
    private val onOpenWifiNetworks: () -> Unit
) : FrameLayout(context) {

    private val scanToggleBtn: Button
    private val groupsHost: LinearLayout

    private var lastState: SensorsViewState? = null
    private var armedForgetKey: String? = null

    init {
        setBackgroundColor(FormTheme.GROUND)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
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
            text = "Scan"
            isAllCaps = false
            stateListAnimator = null
            textSize = 13f
            typeface = FormTheme.fontSemiBold
            setTextColor(FormTheme.BLACK)
            background = FormTheme.surfaceDrawable(context, FormTheme.CTA_BG, null, 999f, 0f)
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
        headerRow.addView(titleCol)
        headerRow.addView(scanToggleBtn)
        body.addView(headerRow)

        groupsHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(groupsHost)
        scroll.addView(body)
        addView(scroll)
    }

    /** Renders the complete sensor roster, radar light mode, DJI status, and nearby scan results. */
    fun render(state: SensorsViewState, force: Boolean = false) {
        if (!force && state == lastState) return
        lastState = state

        // Update Scan toggle pill styling
        if (state.isScanning) {
            scanToggleBtn.text = "Scanning…"
            scanToggleBtn.setTextColor(FormTheme.SUCCESS_TEXT)
            scanToggleBtn.background = FormTheme.surfaceDrawable(
                context, FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, 999f, 1f
            )
        } else {
            scanToggleBtn.text = "Scan"
            scanToggleBtn.setTextColor(FormTheme.BLACK)
            scanToggleBtn.background = FormTheme.surfaceDrawable(
                context, FormTheme.CTA_BG, null, 999f, 0f
            )
        }

        groupsHost.removeAllViews()

        // 1. Power Meters
        addSensorGroupCard(
            eyebrow = "POWER METERS",
            glyph = SensorGlyph.POWER,
            devices = state.savedDevices.filter { it.role == "power" },
            isRoleConnected = state.powerConnected,
            liveReading = state.livePowerWatts?.let { "$it W" },
            emptyText = "No power meter saved"
        )

        // 2. Heart Rate
        addSensorGroupCard(
            eyebrow = "HEART RATE",
            glyph = SensorGlyph.HEART,
            devices = state.savedDevices.filter { it.role == "heartRate" },
            isRoleConnected = state.hrConnected,
            liveReading = state.liveHrBpm?.let { "$it bpm" },
            emptyText = "No heart rate monitor saved"
        )

        // 3. Speed & Cadence
        val cadenceConnected = state.liveCadenceRpm != null
        addSensorGroupCard(
            eyebrow = "SPEED & CADENCE",
            glyph = SensorGlyph.CADENCE,
            devices = state.savedDevices.filter { it.role == "speedCadence" },
            isRoleConnected = cadenceConnected,
            liveReading = state.liveCadenceRpm?.let { "$it rpm" },
            emptyText = "No speed or cadence sensor saved"
        )

        // 4. Rear Radar & Tail Light
        addRadarGroupCard(state)

        // 5. DJI Osmo Action 4
        addDjiGroupCard(state)

        // 6. Wi-Fi & OTA Updates
        addWifiGroupCard(state)

        // 7. Nearby Bluetooth Scan Results
        addNearbyDevicesCard(state)
    }

    private fun addSensorGroupCard(
        eyebrow: String,
        glyph: SensorGlyph,
        devices: List<SavedBleDevice>,
        isRoleConnected: Boolean,
        liveReading: String?,
        emptyText: String
    ) {
        groupsHost.addView(buildEyebrow(eyebrow))
        val card = buildGroupCard()

        if (devices.isEmpty()) {
            card.addView(buildEmptyRow(glyph, emptyText))
        } else {
            devices.forEachIndexed { idx, dev ->
                if (idx > 0) card.addView(hairline())
                card.addView(
                    buildSavedDeviceRow(
                        device = dev,
                        glyph = glyph,
                        connected = isRoleConnected,
                        liveReading = if (isRoleConnected) liveReading else null
                    )
                )
            }
        }
        groupsHost.addView(card)
        groupsHost.addView(spacer(dp(16)))
    }

    private fun addRadarGroupCard(state: SensorsViewState) {
        groupsHost.addView(buildEyebrow("REAR RADAR & LIGHT"))
        val card = buildGroupCard()

        val radars = state.savedDevices.filter { it.role == "radar" }
        val radarSub = when {
            !state.radarConnected -> null
            state.radarTargetCount > 0 -> "${state.radarTargetCount} approaching"
            else -> "Clear behind"
        }

        if (radars.isEmpty()) {
            card.addView(buildEmptyRow(SensorGlyph.RADAR, "No rear radar saved"))
        } else {
            radars.forEachIndexed { idx, dev ->
                if (idx > 0) card.addView(hairline())
                card.addView(
                    buildSavedDeviceRow(
                        device = dev,
                        glyph = SensorGlyph.RADAR,
                        connected = state.radarConnected,
                        liveReading = radarSub
                    )
                )
            }
        }

        card.addView(hairline())

        // 4-option segmented Tail Light mode selector (DAY / PELOTON / SOLID / OFF)
        val lightSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(10))
        }
        val labelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        labelRow.addView(
            TextView(context).apply {
                text = "TAIL LIGHT MODE"
                setTextColor(FormTheme.MUTED)
                textSize = 9.5f
                letterSpacing = 0.11f
                typeface = FormTheme.fontBold
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        labelRow.addView(
            TextView(context).apply {
                text = displayLightLabel(state.radarLightMode)
                setTextColor(if (state.radarLightMode != RadarLightMode.OFF) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                textSize = 11f
                typeface = FormTheme.fontSemiBold
            }
        )
        lightSection.addView(labelRow)

        val segBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, FormTheme.GROUND, FormTheme.LINE, 12f, 1f)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        RadarLightMode.values().forEachIndexed { idx, mode ->
            val selected = state.radarLightMode == mode
            val btn = Button(context).apply {
                text = shortLightLabel(mode)
                isAllCaps = false
                stateListAnimator = null
                textSize = 11f
                letterSpacing = 0.05f
                typeface = if (selected) FormTheme.fontBold else FormTheme.fontMedium
                setTextColor(if (selected) FormTheme.BLACK else FormTheme.MUTED)
                background = if (selected) {
                    FormTheme.surfaceDrawable(context, FormTheme.CTA_BG, null, 9f, 0f)
                } else {
                    null
                }
                minHeight = dp(34)
                minimumHeight = dp(34)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(2), 0, dp(2), 0)
                maxLines = 1
                setOnClickListener { onSelectRadarLightMode(mode) }
            }
            val lp = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (idx > 0) marginStart = dp(3)
            }
            segBar.addView(btn, lp)
        }
        lightSection.addView(segBar)
        card.addView(lightSection)

        groupsHost.addView(card)
        groupsHost.addView(spacer(dp(16)))
    }

    private fun addDjiGroupCard(state: SensorsViewState) {
        groupsHost.addView(buildEyebrow("ACTION CAMERA"))
        val card = buildGroupCard()

        val djiDevices = state.savedDevices.filter { it.role == "dji" }
        val dji = state.djiState
        val liveInfo = if (dji.connected) {
            val parts = mutableListOf(dji.mode)
            dji.batteryPercent?.let { parts.add("$it%") }
            if (dji.recording) parts.add("REC")
            parts.joinToString(" · ")
        } else {
            dji.statusText
        }

        if (djiDevices.isEmpty()) {
            card.addView(buildEmptyRow(SensorGlyph.CAMERA, "No DJI Osmo Action 4 saved"))
        } else {
            djiDevices.forEachIndexed { idx, dev ->
                if (idx > 0) card.addView(hairline())
                card.addView(
                    buildSavedDeviceRow(
                        device = dev,
                        glyph = SensorGlyph.CAMERA,
                        connected = dji.connected,
                        liveReading = liveInfo
                    )
                )
            }
        }

        card.addView(hairline())

        val btnWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val djiBtn = Button(context).apply {
            text = if (dji.recording) {
                "DJI Recording · Open Remote"
            } else {
                "Open DJI Remote"
            }
            isAllCaps = false
            stateListAnimator = null
            textSize = 13.5f
            typeface = FormTheme.fontSemiBold
            setTextColor(if (dji.recording) FormTheme.DANGER_TEXT else FormTheme.INK)
            background = FormTheme.surfaceDrawable(
                context,
                fillColor = if (dji.recording) FormTheme.DANGER_BG else FormTheme.BTN_BG,
                strokeColor = if (dji.recording) FormTheme.DANGER_BORDER else FormTheme.LINE,
                radiusDp = 999f,
                strokeWidthDp = 1f
            )
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(16), 0, dp(16), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { onOpenDjiRemote() }
        }
        btnWrap.addView(djiBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)))
        card.addView(btnWrap)

        groupsHost.addView(card)
        groupsHost.addView(spacer(dp(16)))
    }

    private fun addWifiGroupCard(state: SensorsViewState) {
        groupsHost.addView(buildEyebrow("WI-FI & OTA UPDATES"))
        val card = buildGroupCard()

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(0, dp(10), 0, dp(10))
        }
        row.addView(buildIconTile(SensorGlyph.WIFI, active = state.wifiConnected))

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
        topLine.addView(
            TextView(context).apply {
                text = badgeText
                setTextColor(if (state.wifiConnected) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                textSize = 8.5f
                letterSpacing = 0.09f
                typeface = FormTheme.fontBold
                background = FormTheme.surfaceDrawable(
                    context,
                    fillColor = if (state.wifiConnected) FormTheme.SUCCESS_BG else FormTheme.ELEVATED,
                    strokeColor = if (state.wifiConnected) FormTheme.SUCCESS_BORDER else FormTheme.LINE,
                    radiusDp = 999f,
                    strokeWidthDp = 1f
                )
                setPadding(dp(7), dp(2), dp(7), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
            }
        )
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

        row.addView(
            Button(context).apply {
                text = if (state.wifiEnabled) "Turn Off" else "Turn On"
                isAllCaps = false
                stateListAnimator = null
                textSize = 12f
                typeface = FormTheme.fontSemiBold
                setTextColor(if (state.wifiEnabled) FormTheme.INK else FormTheme.BLACK)
                background = FormTheme.surfaceDrawable(
                    context,
                    fillColor = if (state.wifiEnabled) FormTheme.BTN_BG else FormTheme.CTA_BG,
                    strokeColor = if (state.wifiEnabled) FormTheme.LINE else null,
                    radiusDp = 999f,
                    strokeWidthDp = if (state.wifiEnabled) 1f else 0f
                )
                minHeight = dp(36)
                minimumHeight = dp(36)
                minWidth = dp(76)
                minimumWidth = dp(76)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { onToggleWifi(!state.wifiEnabled) }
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
            background = FormTheme.surfaceDrawable(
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
        card.addView(btnWrap)

        groupsHost.addView(card)
        groupsHost.addView(spacer(dp(16)))
    }

    private fun addNearbyDevicesCard(state: SensorsViewState) {
        groupsHost.addView(buildEyebrow("NEARBY BLUETOOTH DEVICES"))
        val card = buildGroupCard()

        val savedAddrs = state.savedDevices.flatMap { listOfNotNull(it.id, it.macAddress) }
            .map { it.uppercase(Locale.US) }.toSet()
        val nearby = state.scannedDevices.filter { it.address.uppercase(Locale.US) !in savedAddrs }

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
                card.addView(buildNearbyDeviceRow(dev))
            }
        }
        groupsHost.addView(card)
    }

    private fun buildSavedDeviceRow(
        device: SavedBleDevice,
        glyph: SensorGlyph,
        connected: Boolean,
        liveReading: String?
    ): LinearLayout {
        val key = "${device.role}:${device.id}"
        val armed = armedForgetKey == key

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(0, dp(10), 0, dp(10))

            // 36dp monochrome icon tile
            addView(buildIconTile(glyph, connected))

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
            topLine.addView(
                TextView(context).apply {
                    text = if (connected) "CONNECTED" else "SAVED"
                    setTextColor(if (connected) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                    textSize = 8.5f
                    letterSpacing = 0.09f
                    typeface = FormTheme.fontBold
                    background = FormTheme.surfaceDrawable(
                        context,
                        fillColor = if (connected) FormTheme.SUCCESS_BG else FormTheme.ELEVATED,
                        strokeColor = if (connected) FormTheme.SUCCESS_BORDER else FormTheme.LINE,
                        radiusDp = 999f,
                        strokeWidthDp = 1f
                    )
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                }
            )
            textCol.addView(topLine)

            textCol.addView(
                TextView(context).apply {
                    text = liveReading ?: if (connected) "Live telemetry active" else "Auto-connects when nearby"
                    setTextColor(if (liveReading != null) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                    textSize = 12f
                    typeface = if (liveReading != null) FormTheme.fontMedium else FormTheme.fontRegular
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
            )
            addView(textCol)

            // 2-tap gloved Forget action (44dp minimum hit height)
            addView(
                TextView(context).apply {
                    text = if (armed) "Sure?" else "Forget"
                    setTextColor(if (armed) FormTheme.DANGER_TEXT else FormTheme.MUTED)
                    textSize = 12f
                    typeface = if (armed) FormTheme.fontSemiBold else FormTheme.fontMedium
                    gravity = Gravity.CENTER
                    minHeight = dp(44)
                    setPadding(dp(8), 0, dp(4), 0)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (armedForgetKey == key) {
                            armedForgetKey = null
                            onForgetDevice(device)
                        } else {
                            armedForgetKey = key
                            lastState?.let { render(it, force = true) }
                        }
                    }
                }
            )
        }
    }

    private fun buildNearbyDeviceRow(dev: ScannedBleDevice): LinearLayout {
        val glyph = when (dev.kind) {
            "PWR" -> SensorGlyph.POWER
            "HR" -> SensorGlyph.HEART
            "CSC" -> SensorGlyph.CADENCE
            "RADAR" -> SensorGlyph.RADAR
            "DJI" -> SensorGlyph.CAMERA
            else -> SensorGlyph.BLUETOOTH
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(10), 0, dp(10))

            addView(buildIconTile(glyph, active = false, accentIcon = true))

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
            col.addView(
                TextView(context).apply {
                    text = "${dev.kind} · ${dev.rssi} dBm"
                    setTextColor(FormTheme.MUTED)
                    textSize = 12f
                    typeface = FormTheme.fontRegular
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                }
            )
            addView(col)

            addView(
                Button(context).apply {
                    text = "Save"
                    isAllCaps = false
                    stateListAnimator = null
                    textSize = 12f
                    typeface = FormTheme.fontSemiBold
                    setTextColor(FormTheme.BLACK)
                    background = FormTheme.surfaceDrawable(context, FormTheme.CTA_BG, null, 999f, 0f)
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
            addView(buildIconTile(glyph, active = false))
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

    private fun buildIconTile(glyph: SensorGlyph, active: Boolean, accentIcon: Boolean = false): FrameLayout {
        val iconColor = when {
            active || accentIcon -> FormTheme.ACCENT
            else -> FormTheme.MUTED
        }
        return FrameLayout(context).apply {
            background = FormTheme.surfaceDrawable(
                context,
                fillColor = if (active) FormTheme.SUCCESS_BG else FormTheme.ELEVATED,
                strokeColor = if (active) FormTheme.SUCCESS_BORDER else FormTheme.LINE,
                radiusDp = 10f,
                strokeWidthDp = 1f
            )
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            addView(
                SensorGlyphView(context, glyph, iconColor).apply {
                    layoutParams = LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
        }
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

    private fun shortLightLabel(mode: RadarLightMode): String = when (mode) {
        RadarLightMode.DAY_FLASH -> "DAY"
        RadarLightMode.PELOTON -> "PELOTON"
        RadarLightMode.SOLID -> "SOLID"
        RadarLightMode.OFF -> "OFF"
    }

    private fun displayLightLabel(mode: RadarLightMode): String = when (mode) {
        RadarLightMode.DAY_FLASH -> "Day Flash"
        RadarLightMode.PELOTON -> "Peloton"
        RadarLightMode.SOLID -> "Solid"
        RadarLightMode.OFF -> "Off"
    }

    private fun hairline(): View = View(context).apply {
        setBackgroundColor(FormTheme.LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun spacer(px: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(px, px)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ── Monochrome Vector Sensor Glyphs (zero system emojis) ──

    private enum class SensorGlyph { POWER, HEART, CADENCE, RADAR, CAMERA, WIFI, BLUETOOTH }

    private class SensorGlyphView(
        context: Context,
        private val glyph: SensorGlyph,
        color: Int
    ) : View(context) {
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
