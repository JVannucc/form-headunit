package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.model.RideDebrief
import com.formendurance.headunit.model.RideSubtype
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * 1:1 native Steel replica of Form Mobile's Activities list (TrainingScreen.tsx)
 * and Activity Detail view (ActivityDetailView in App.tsx):
 *  - Clean "Activities" headline (no eyebrow, no dot, no stats subtitle)
 *  - Pill search box + horizontal sport filter chips (All, Ride, Run, Swim, Gym, Walk, Other)
 *  - Single unified #0E141A grouped card (20dp outer corners, 1dp hairlines between rows)
 *  - 44dp sport icon tile + Type · Date label + Title + Distance · Duration + Forward chevron
 *  - Detail view with cycling hero banner, Summary | Graphs | Splits segmented tabs,
 *    LOAD/TIME/AVG HR cards, How it felt debrief view/editor, Route Map, Power/HR Zones,
 *    interactive touch-scrubbed Activity Traces, Splits effort bars, & 2-tap delete
 */
class ActivitiesScreenView(
    context: Context,
    private val onDeleteRide: (rideId: String) -> Unit,
    private val loadActivityDetail: (rideId: String) -> JSONObject?,
    private val onUpdateDebrief: (rideId: String, debrief: RideDebrief) -> Unit
) : FrameLayout(context) {

    private enum class SportFilter(val key: String, val label: String) {
        ALL("all", "All"),
        RIDE("ride", "Ride"),
        RUN("run", "Run"),
        SWIM("swim", "Swim"),
        GYM("gym", "Gym"),
        WALK("walk", "Walk"),
        OTHER("other", "Other")
    }

    private enum class DetailTab(val label: String) {
        SUMMARY("Summary"),
        GRAPHS("Graphs"),
        SPLITS("Splits")
    }

    private enum class GlyphKind { RIDER, RUN, SWIM, BARBELL, WALK, HEART, SEARCH, CHEVRON, BACK }

    private var allEntries: List<JSONObject> = emptyList()
    private var pendingRideIds: Set<String> = emptySet()
    private var selectedRide: JSONObject? = null
    private var activeDetailTab: DetailTab = DetailTab.SUMMARY
    private var editingDebrief = false
    private var armedDeleteId: String? = null
    private var activeFilter: SportFilter = SportFilter.ALL
    private var searchQuery: String = ""

    private val listScroll: ScrollView
    private val searchClearBtn: TextView
    private val filterChipViews = linkedMapOf<SportFilter, TextView>()
    private val groupedCard: LinearLayout
    private val emptyText: TextView

    private val detailScroll: ScrollView
    private val detailBody: LinearLayout

    private val rowDateFmt = SimpleDateFormat("EEE d MMM", Locale.US)
    private val heroDateFmt = SimpleDateFormat("d MMM", Locale.US)

    init {
        setBackgroundColor(FormTheme.GROUND)

        // ── LIST SURFACE (matching TrainingScreen.tsx) ──
        listScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val listRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(24))
        }

        // Clean "Activities" headline (no eyebrow, no period dot, matching Headline size="lg")
        listRoot.addView(
            TextView(context).apply {
                text = "Activities"
                setTextColor(FormTheme.INK)
                textSize = 28f
                letterSpacing = -0.05f
                typeface = FormTheme.fontSemiBold
                includeFontPadding = false
                setPadding(0, dp(2), 0, dp(12))
            }
        )

        // Search input container (minHeight 48dp, #0E141A, 1dp #29323A border, 14dp radius)
        val searchBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 14f, 1f)
            setPadding(dp(12), 0, dp(12), 0)
        }
        searchBox.addView(
            SportGlyphView(context, GlyphKind.SEARCH, FormTheme.MUTED).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                    marginEnd = dp(8)
                }
            }
        )
        val searchInput = EditText(context).apply {
            hint = "Search activities"
            setHintTextColor(FormTheme.MUTED)
            setTextColor(FormTheme.INK)
            textSize = 15.5f
            typeface = FormTheme.fontRegular
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(0, dp(10), 0, dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchClearBtn = TextView(context).apply {
            text = "×"
            setTextColor(FormTheme.MUTED)
            textSize = 20f
            typeface = FormTheme.fontMedium
            gravity = Gravity.CENTER
            visibility = View.GONE
            minWidth = dp(32)
            minHeight = dp(36)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                searchInput.setText("")
            }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                searchClearBtn.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                renderList()
            }
        })
        searchBox.addView(searchInput)
        searchBox.addView(searchClearBtn)
        listRoot.addView(searchBox)
        listRoot.addView(spacer(dp(12)))

        // Horizontal sport filter pills (All, Ride, Run, Swim, Gym, Walk, Other)
        val filterScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val chipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, dp(8), 0)
        }
        SportFilter.values().forEachIndexed { idx, filter ->
            val chip = TextView(context).apply {
                text = filter.label
                textSize = 14f
                typeface = FormTheme.fontMedium
                gravity = Gravity.CENTER
                minHeight = dp(40)
                setPadding(dp(16), 0, dp(16), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (activeFilter != filter) {
                        activeFilter = filter
                        updateFilterChips()
                        renderList()
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(40)
            ).apply {
                if (idx > 0) marginStart = dp(8)
            }
            chipRow.addView(chip, lp)
            filterChipViews[filter] = chip
        }
        filterScroll.addView(chipRow)
        listRoot.addView(filterScroll)
        listRoot.addView(spacer(dp(14)))
        updateFilterChips()

        // Single unified grouped Steel card for all activity rows (20dp corners, 1dp hairlines)
        groupedCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            clipToOutline = true
        }
        listRoot.addView(groupedCard)

        emptyText = TextView(context).apply {
            text = "No activities yet"
            setTextColor(FormTheme.MUTED)
            textSize = 13f
            typeface = FormTheme.fontRegular
            setPadding(dp(4), dp(16), dp(4), dp(16))
            visibility = View.GONE
        }
        listRoot.addView(emptyText)

        listScroll.addView(listRoot)
        addView(listScroll)

        // ── DETAIL SURFACE (matching ActivityDetailView in App.tsx) ──
        detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        detailBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(28))
        }
        detailScroll.addView(detailBody)
        addView(detailScroll)
    }

    /** Renders the latest ride history entries and pending sync IDs, preserving detail view if open. */
    fun render(entries: List<JSONObject>, pendingIds: Set<String>) {
        allEntries = entries
        pendingRideIds = pendingIds

        val currentId = selectedRide?.optString("id")
        if (currentId != null) {
            val match = entries.firstOrNull { it.optString("id") == currentId }
            if (match != null) {
                selectedRide = match
                renderDetail(match)
            } else {
                selectedRide = null
                showListSurface()
            }
        }
        renderList()
    }

    fun isShowingDetail(): Boolean = selectedRide != null

    /** Returns from Activity Detail back to the Activities list; returns true if handled. */
    fun backToList(): Boolean {
        if (selectedRide == null) return false
        selectedRide = null
        armedDeleteId = null
        showListSurface()
        return true
    }

    private fun showListSurface() {
        detailScroll.visibility = View.GONE
        listScroll.visibility = View.VISIBLE
    }

    private fun openDetail(entry: JSONObject) {
        selectedRide = entry
        activeDetailTab = DetailTab.SUMMARY
        editingDebrief = false
        armedDeleteId = null
        renderDetail(entry)
        listScroll.visibility = View.GONE
        detailScroll.visibility = View.VISIBLE
        detailScroll.scrollTo(0, 0)
    }

    private fun updateFilterChips() {
        filterChipViews.forEach { (filter, view) ->
            val active = filter == activeFilter
            view.setTextColor(if (active) FormTheme.INK else FormTheme.MUTED)
            view.background = FormTheme.surfaceDrawable(
                context,
                fillColor = if (active) FormTheme.ELEVATED else Color.TRANSPARENT,
                strokeColor = if (active) Color.parseColor("#2EFFFFFF") else FormTheme.LINE,
                radiusDp = 999f,
                strokeWidthDp = 1f
            )
        }
    }

    private fun matchesSportFilter(type: String, filter: SportFilter): Boolean {
        if (filter == SportFilter.ALL) return true
        val t = type.lowercase(Locale.US)
        val isRide = t.contains("ride") || t.contains("bike") || t.contains("cycl")
        val isRun = t.contains("run")
        val isSwim = t.contains("swim")
        val isGym = t.contains("weight") || t.contains("strength") || t.contains("gym")
        val isWalk = t.contains("walk") || t.contains("hike")
        return when (filter) {
            SportFilter.ALL -> true
            SportFilter.RIDE -> isRide
            SportFilter.RUN -> isRun
            SportFilter.SWIM -> isSwim
            SportFilter.GYM -> isGym
            SportFilter.WALK -> isWalk
            SportFilter.OTHER -> !isRide && !isRun && !isSwim && !isGym && !isWalk
        }
    }

    private fun renderList() {
        groupedCard.removeAllViews()

        val q = searchQuery.lowercase(Locale.US)
        val filtered = allEntries.filter { e ->
            val type = e.optString("type", "Ride").ifBlank { "Ride" }
            val name = e.optString("name", "Ride").ifBlank { "Ride" }
            matchesSportFilter(type, activeFilter) &&
                (q.isEmpty() || "$name $type".lowercase(Locale.US).contains(q))
        }

        if (filtered.isEmpty()) {
            groupedCard.visibility = View.GONE
            emptyText.visibility = View.VISIBLE
            emptyText.text = if (q.isNotEmpty() || activeFilter != SportFilter.ALL) {
                "No matching activities"
            } else {
                "No activities yet"
            }
            return
        }

        emptyText.visibility = View.GONE
        groupedCard.visibility = View.VISIBLE

        filtered.forEachIndexed { idx, entry ->
            if (idx > 0) groupedCard.addView(hairline())
            groupedCard.addView(buildActivityRow(entry))
        }
    }

    private fun buildActivityRow(e: JSONObject): LinearLayout {
        val id = e.optString("id")
        val isPending = id in pendingRideIds
        val type = e.optString("type", "Ride").ifBlank { "Ride" }
        val name = e.optString("name", "Ride").ifBlank { "Ride" }
        val dateLabel = formatActivityDate(e, rowDateFmt)
        val distKm = e.optDouble("distanceKm", 0.0)
        val movingSec = e.optInt("movingSec", 0)

        val metaParts = mutableListOf<String>()
        if (distKm > 0.05) metaParts += String.format(Locale.US, "%.1f km", distKm)
        if (movingSec > 0) metaParts += formatAppDuration(movingSec)
        val metaText = metaParts.joinToString(" · ")

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(76)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener { openDetail(e) }
        }

        // Left 44dp sport glyph tile (#161E26, #12FFFFFF 1dp border, 12dp radius)
        val thumb = FrameLayout(context).apply {
            background = FormTheme.surfaceDrawable(
                context,
                fillColor = Color.parseColor("#161E26"),
                strokeColor = Color.parseColor("#12FFFFFF"),
                radiusDp = 12f,
                strokeWidthDp = 1f
            )
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            addView(
                SportGlyphView(context, sportGlyphFor(type), Color.parseColor("#C5D2DC")).apply {
                    layoutParams = LayoutParams(dp(24), dp(24), Gravity.CENTER)
                }
            )
        }
        row.addView(thumb)

        // Middle column (label / title / distance · duration)
        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
                marginEnd = dp(8)
            }
        }
        val pendingSuffix = if (isPending) " · Pending" else ""
        mainCol.addView(
            TextView(context).apply {
                text = "${type.uppercase(Locale.US)} · ${dateLabel.uppercase(Locale.US)}${pendingSuffix.uppercase(Locale.US)}"
                setTextColor(if (isPending) FormTheme.WARN_AMBER else FormTheme.MUTED)
                textSize = 9.5f
                letterSpacing = 0.10f
                typeface = FormTheme.fontBold
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        mainCol.addView(
            TextView(context).apply {
                text = name
                setTextColor(FormTheme.INK)
                textSize = 17f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }
        )
        if (metaText.isNotEmpty()) {
            mainCol.addView(
                TextView(context).apply {
                    text = metaText
                    setTextColor(FormTheme.MUTED)
                    textSize = 12f
                    typeface = FormTheme.fontMedium
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
            )
        }
        row.addView(mainCol)

        // Right monochrome chevron (20dp)
        row.addView(
            SportGlyphView(context, GlyphKind.CHEVRON, FormTheme.MUTED).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            }
        )

        return row
    }

    // ── DETAIL VIEW (matching ActivityDetailView in form-mobile/App.tsx) ──

    private fun renderDetail(e: JSONObject) {
        detailBody.removeAllViews()

        val id = e.optString("id")
        val isPending = id in pendingRideIds
        val isLocalRide = id.startsWith("ride_") || isPending
        val detail = loadActivityDetail(id)

        val type = e.optString("type", "Ride").ifBlank { "Ride" }
        val name = e.optString("name", "Ride").ifBlank { "Ride" }
        val heroDay = formatActivityDate(e, heroDateFmt)

        val distKm = e.optDouble("distanceKm", 0.0)
        val movingSec = e.optInt("movingSec", 0)
        val ascentM = e.optInt("ascentM", 0).takeIf { it > 0 } ?: detail?.optInt("ascentM", 0)?.takeIf { it > 0 } ?: 0
        val avgKmh = if (movingSec > 0 && distKm > 0.0) distKm / (movingSec / 3600.0) else 0.0
        val npVal = e.optInt("np", 0).takeIf { it > 0 }
        val avgPwrVal = e.optInt("avgPower", 0).takeIf { it > 0 }
        val tssVal = e.optInt("tss", 0).takeIf { it > 0 }
        val avgHrVal = e.optInt("avgHr", 0).takeIf { it > 0 }
        val intensityRaw = e.optDouble("intensity", 0.0).takeIf { it > 0.0 }
        val intensityPct = intensityRaw?.let { if (it <= 2.5) it * 100.0 else it }
        val explicitWorkKj = e.optInt("workKj", 0).takeIf { it > 0 }
        val computedWorkKj = explicitWorkKj ?: ((avgPwrVal ?: npVal)?.let { p ->
            if (movingSec > 0) ((p.toLong() * movingSec) / 1000L).toInt() else null
        })

        // Top back row (matching ActivityRouteHeader back button)
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        val backRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            isClickable = true
            isFocusable = true
            setPadding(0, 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { backToList() }
        }
        backRow.addView(
            SportGlyphView(context, GlyphKind.BACK, FormTheme.INK).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) }
            }
        )
        backRow.addView(
            TextView(context).apply {
                text = "Activities"
                setTextColor(FormTheme.INK)
                textSize = 13f
                typeface = FormTheme.fontSemiBold
            }
        )
        navRow.addView(backRow)
        if (isPending) {
            navRow.addView(
                TextView(context).apply {
                    text = "PENDING SYNC"
                    setTextColor(FormTheme.WARN_AMBER)
                    textSize = 9f
                    letterSpacing = 0.09f
                    typeface = FormTheme.fontBold
                    background = FormTheme.surfaceDrawable(
                        context, FormTheme.ELEVATED, FormTheme.LINE, 999f, 1f
                    )
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                }
            )
        }
        detailBody.addView(navRow)
        detailBody.addView(spacer(dp(6)))

        // Full-bleed Sport Hero Card (matching ActivityHero in form-mobile/App.tsx)
        val subtypeKey = e.optString("subtype", "").trim().ifBlank { detail?.optString("subtype", "")?.trim().orEmpty() }
        val subtypeLabel = if (type.equals("Ride", true) || type.contains("ride", true) || type.contains("cycl", true)) {
            val sub = RideSubtype.fromKey(subtypeKey)
            if (subtypeKey.isNotBlank()) "${sub.label} Ride" else type
        } else type
        val distHeroStr = if (distKm > 0.05) String.format(Locale.US, "%.1f", distKm) else "—"
        val heroBanner = ActivityHeroBannerView(context).apply {
            update(
                sport = subtypeLabel,
                title = name,
                meta = "$heroDay  ·  $distHeroStr km",
                subtype = subtypeKey.takeIf { it.isNotBlank() }
            )
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(172))
        }
        detailBody.addView(heroBanner)
        detailBody.addView(spacer(dp(12)))

        // Segmented Control: Summary | Graphs | Splits (exact mirror of ActivityDetailView)
        detailBody.addView(buildDetailSegmentedControl(e))
        detailBody.addView(spacer(dp(14)))

        when (activeDetailTab) {
            DetailTab.SUMMARY -> renderDetailSummaryTab(
                e = e,
                id = id,
                isLocalRide = isLocalRide,
                detail = detail,
                movingSec = movingSec,
                ascentM = ascentM,
                avgKmh = avgKmh,
                npVal = npVal,
                avgPwrVal = avgPwrVal,
                tssVal = tssVal,
                avgHrVal = avgHrVal,
                intensityPct = intensityPct,
                computedWorkKj = computedWorkKj
            )
            DetailTab.GRAPHS -> renderDetailGraphsTab(type, detail)
            DetailTab.SPLITS -> renderDetailSplitsTab(type, detail)
        }
    }

    private fun buildDetailSegmentedControl(e: JSONObject): LinearLayout {
        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 999f, 1f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        DetailTab.values().forEach { tab ->
            val selected = tab == activeDetailTab
            val btn = TextView(context).apply {
                text = tab.label
                textSize = 12.5f
                typeface = if (selected) FormTheme.fontBold else FormTheme.fontSemiBold
                setTextColor(if (selected) FormTheme.BLACK else FormTheme.MUTED)
                gravity = Gravity.CENTER
                minimumHeight = dp(38)
                background = if (selected) {
                    FormTheme.surfaceDrawable(context, FormTheme.WHITE, null, 999f, 0f)
                } else null
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (activeDetailTab != tab) {
                        activeDetailTab = tab
                        renderDetail(e)
                    }
                }
            }
            track.addView(btn, LinearLayout.LayoutParams(0, dp(38), 1f))
        }
        return track
    }

    private fun renderDetailSummaryTab(
        e: JSONObject,
        id: String,
        isLocalRide: Boolean,
        detail: JSONObject?,
        movingSec: Int,
        ascentM: Int,
        avgKmh: Double,
        npVal: Int?,
        avgPwrVal: Int?,
        tssVal: Int?,
        avgHrVal: Int?,
        intensityPct: Double?,
        computedWorkKj: Int?
    ) {
        // Primary 3-column metrics card (LOAD / TIME / AVG HR — exact match to App.tsx line 3229)
        detailBody.addView(
            buildThreeMetricCard(
                listOf(
                    Triple("LOAD", tssVal?.toString() ?: "—", ""),
                    Triple("TIME", formatDurationClock(movingSec), ""),
                    Triple("AVG HR", avgHrVal?.toString() ?: "—", if (avgHrVal != null) "bpm" else "")
                )
            )
        )

        // Secondary metric card (WEIGHTED POWER / INTENSITY / AVG SPEED — omitted if none)
        val secondary = mutableListOf<Triple<String, String, String>>()
        if (npVal != null) secondary += Triple("WEIGHTED POWER", npVal.toString(), "W")
        if (intensityPct != null) secondary += Triple("INTENSITY", String.format(Locale.US, "%.0f", intensityPct), "%")
        if (avgKmh > 0.5) secondary += Triple("AVG SPEED", String.format(Locale.US, "%.1f", avgKmh), "km/h")
        if (secondary.isNotEmpty()) {
            detailBody.addView(spacer(dp(12)))
            detailBody.addView(buildThreeMetricCard(secondary))
        }

        // Extra metrics card (ELEVATION / AVG POWER / WORK — only populated fields)
        val extra = mutableListOf<Triple<String, String, String>>()
        if (ascentM > 0) extra += Triple("ELEVATION", "+$ascentM", "m")
        if (avgPwrVal != null) extra += Triple("AVG POWER", avgPwrVal.toString(), "W")
        if (computedWorkKj != null) extra += Triple("WORK", String.format(Locale.US, "%,d", computedWorkKj), "kJ")
        if (extra.isNotEmpty()) {
            detailBody.addView(spacer(dp(12)))
            detailBody.addView(buildThreeMetricCard(extra))
        }

        // How it felt / Debrief card
        val existingDebrief = RideDebrief.fromJson(detail?.optJSONObject("debrief") ?: e.optJSONObject("debrief"))
        if (existingDebrief != null || isLocalRide) {
            detailBody.addView(spacer(dp(12)))
            detailBody.addView(buildDebriefSummaryCard(e, id, isLocalRide, existingDebrief))
        }

        // Route map card
        val routePts = parseRoutePoints(detail?.optJSONArray("route"))
        if (routePts.size >= 2) {
            detailBody.addView(spacer(dp(12)))
            detailBody.addView(buildRouteCard(routePts))
        }

        // Zones cards (matching ActivityMetrics.tsx)
        val zonesArr = detail?.optJSONArray("zones")
        if (zonesArr != null && zonesArr.length() > 0) {
            for (zi in 0 until zonesArr.length()) {
                val zObj = zonesArr.optJSONObject(zi) ?: continue
                val rows = zObj.optJSONArray("zones") ?: continue
                if (rows.length() == 0) continue
                detailBody.addView(spacer(dp(12)))
                detailBody.addView(buildZoneCard(zObj, rows))
            }
        }

        detailBody.addView(spacer(dp(18)))

        // 2-Tap Gloved Delete Activity button
        val isArmed = armedDeleteId == id
        val deleteBtn = Button(context).apply {
            text = if (isArmed) "Tap again to delete activity" else "Delete activity"
            isAllCaps = false
            stateListAnimator = null
            textSize = 14f
            typeface = FormTheme.fontSemiBold
            setTextColor(FormTheme.DANGER_TEXT)
            background = FormTheme.surfaceDrawable(
                context,
                fillColor = FormTheme.DANGER_BG,
                strokeColor = if (isArmed) FormTheme.DANGER_TEXT else FormTheme.DANGER_BORDER,
                radiusDp = 14f,
                strokeWidthDp = 1f
            )
            minHeight = dp(48)
            minimumHeight = dp(48)
            setOnClickListener {
                if (armedDeleteId == id) {
                    armedDeleteId = null
                    selectedRide = null
                    showListSurface()
                    onDeleteRide(id)
                } else {
                    armedDeleteId = id
                    renderDetail(e)
                }
            }
        }
        detailBody.addView(deleteBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
    }

    private fun buildDebriefSummaryCard(
        e: JSONObject,
        id: String,
        isLocalRide: Boolean,
        debrief: RideDebrief?
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        if (editingDebrief) {
            val editor = DebriefEditorPanel(context).apply {
                background = null
                setPadding(0, 0, 0, 0)
                setDebrief(debrief)
            }
            card.addView(editor)
            card.addView(spacer(dp(12)))
            val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val cancelBtn = Button(context).apply {
                text = "Cancel"
                isAllCaps = false
                stateListAnimator = null
                textSize = 13.5f
                typeface = FormTheme.fontSemiBold
                setTextColor(FormTheme.INK)
                background = FormTheme.surfaceDrawable(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 12f, 1f)
                minHeight = dp(44)
                minimumHeight = dp(44)
                setOnClickListener {
                    editingDebrief = false
                    renderDetail(e)
                }
            }
            val saveBtn = Button(context).apply {
                text = "Save"
                isAllCaps = false
                stateListAnimator = null
                textSize = 13.5f
                typeface = FormTheme.fontBold
                setTextColor(FormTheme.BLACK)
                background = FormTheme.surfaceDrawable(context, FormTheme.WHITE, FormTheme.WHITE, 12f, 0f)
                minHeight = dp(44)
                minimumHeight = dp(44)
                setOnClickListener {
                    editingDebrief = false
                    onUpdateDebrief(id, editor.readDebrief())
                }
            }
            btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, dp(44), 1f))
            btnRow.addView(spacer(dp(8)))
            btnRow.addView(saveBtn, LinearLayout.LayoutParams(0, dp(44), 1f))
            card.addView(btnRow)
            return card
        }

        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(
            TextView(context).apply {
                text = "HOW IT FELT"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        if (isLocalRide) {
            headRow.addView(
                TextView(context).apply {
                    text = if (debrief == null) "Add" else "Edit"
                    setTextColor(FormTheme.DOT_ACCENT)
                    textSize = 12.5f
                    typeface = FormTheme.fontSemiBold
                    setPadding(dp(8), dp(2), dp(2), dp(2))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        editingDebrief = true
                        renderDetail(e)
                    }
                }
            )
        }
        card.addView(headRow)

        if (debrief == null) {
            card.addView(spacer(dp(6)))
            card.addView(
                TextView(context).apply {
                    text = "No rating recorded yet. Tap Add to log effort and notes."
                    setTextColor(FormTheme.DIM)
                    textSize = 12.5f
                    typeface = FormTheme.fontRegular
                }
            )
            return card
        }

        card.addView(spacer(dp(8)))
        val badges = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        debrief.effort?.let { eff ->
            badges.addView(
                TextView(context).apply {
                    text = "EFFORT $eff/10"
                    setTextColor(FormTheme.BLACK)
                    textSize = 10.5f
                    letterSpacing = 0.06f
                    typeface = FormTheme.fontBold
                    background = FormTheme.surfaceDrawable(context, FormTheme.WHITE, null, 999f, 0f)
                    setPadding(dp(9), dp(4), dp(9), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                }
            )
        }
        debrief.outcome?.let { out ->
            badges.addView(
                TextView(context).apply {
                    text = DebriefEditorPanel.outcomeLabel(out)
                    setTextColor(FormTheme.INK)
                    textSize = 13f
                    typeface = FormTheme.fontSemiBold
                }
            )
        }
        card.addView(badges)

        debrief.discomfort?.let { hasDisc ->
            card.addView(spacer(dp(6)))
            card.addView(
                TextView(context).apply {
                    text = if (hasDisc) "Discomfort reported" else "No discomfort"
                    setTextColor(if (hasDisc) FormTheme.DANGER_TEXT else FormTheme.SUCCESS_TEXT)
                    textSize = 12f
                    typeface = FormTheme.fontMedium
                }
            )
        }

        debrief.note?.let { n ->
            card.addView(spacer(dp(6)))
            card.addView(
                TextView(context).apply {
                    text = n
                    setTextColor(FormTheme.MUTED)
                    textSize = 13f
                    typeface = FormTheme.fontRegular
                }
            )
        }

        return card
    }

    private fun buildRouteCard(points: List<Pair<Double, Double>>): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            addView(
                TextView(context).apply {
                    text = "ROUTE"
                    setTextColor(FormTheme.MUTED)
                    textSize = 10f
                    letterSpacing = 0.12f
                    typeface = FormTheme.fontBold
                }
            )
            addView(spacer(dp(10)))
            addView(
                RoutePreviewView(context, points).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(164))
                }
            )
        }
    }

    private fun buildZoneCard(zoneObj: JSONObject, rows: JSONArray): LinearLayout {
        val zoneColors = intArrayOf(
            Color.parseColor("#42B77D"),
            Color.parseColor("#9AC460"),
            Color.parseColor("#E4BC58"),
            Color.parseColor("#EC8B50"),
            Color.parseColor("#E45E60")
        )
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val title = zoneObj.optString("name", "Zones")
        val source = zoneObj.optString("source", "")
        val unit = zoneObj.optString("unit", "")

        card.addView(
            TextView(context).apply {
                text = "$title zones"
                setTextColor(FormTheme.INK)
                textSize = 16f
                letterSpacing = -0.02f
                typeface = FormTheme.fontBold
            }
        )
        if (source.isNotEmpty()) {
            card.addView(
                TextView(context).apply {
                    text = source
                    setTextColor(FormTheme.MUTED)
                    textSize = 11f
                    typeface = FormTheme.fontRegular
                    setPadding(0, dp(2), 0, 0)
                }
            )
        }
        card.addView(spacer(dp(12)))

        val count = rows.length()
        val parsed = (0 until count).mapNotNull { idx ->
            val r = rows.optJSONObject(idx) ?: return@mapNotNull null
            Triple(
                r.optString("name", "Z${idx + 1}"),
                if (r.has("upper") && !r.isNull("upper")) r.optInt("upper") else null,
                r.optInt("seconds", 0) to r.optInt("percent", 0)
            )
        }

        // Exact mirror of ActivityMetrics.tsx: highest zone first (Z5 down to Z1)
        for (idx in parsed.indices.reversed()) {
            val (zName, upper, statsPair) = parsed[idx]
            val (secs, pct) = statsPair
            val colorIdx = if (count <= 1) 0 else ((idx * (zoneColors.size - 1).toDouble()) / (count - 1)).roundToInt()
            val barColor = zoneColors[colorIdx.coerceIn(0, zoneColors.lastIndex)]

            val boundsText = when {
                upper != null && idx == 0 -> "≤ $upper $unit".trim()
                upper == null && idx > 0 && parsed[idx - 1].second != null -> "> ${parsed[idx - 1].second} $unit".trim()
                upper != null && idx > 0 && parsed[idx - 1].second != null -> {
                    val prev = parsed[idx - 1].second!!
                    if (unit == "% FTP") ">$prev–$upper $unit" else "${prev + 1}–$upper $unit"
                }
                upper != null -> "≤ $upper $unit".trim()
                else -> ""
            }

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val leftCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(dp(84), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            leftCol.addView(
                TextView(context).apply {
                    text = zName
                    setTextColor(FormTheme.INK)
                    textSize = 12f
                    typeface = FormTheme.fontBold
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            if (boundsText.isNotEmpty()) {
                leftCol.addView(
                    TextView(context).apply {
                        text = boundsText
                        setTextColor(FormTheme.MUTED)
                        textSize = 9.5f
                        typeface = FormTheme.fontRegular
                        maxLines = 1
                    }
                )
            }
            row.addView(leftCol)

            val track = FrameLayout(context).apply {
                background = FormTheme.surfaceDrawable(context, FormTheme.ELEVATED, null, 999f, 0f)
                layoutParams = LinearLayout.LayoutParams(0, dp(8), 1f).apply {
                    marginStart = dp(8)
                    marginEnd = dp(8)
                }
            }
            val fillFrac = (pct.coerceIn(0, 100) / 100f)
            if (fillFrac > 0f) {
                val fillView = View(context).apply {
                    background = FormTheme.surfaceDrawable(context, barColor, null, 999f, 0f)
                }
                track.addView(fillView)
                track.post {
                    val w = track.width
                    if (w > 0) {
                        fillView.layoutParams = FrameLayout.LayoutParams((w * fillFrac).toInt().coerceAtLeast(dp(6)), dp(8))
                    }
                }
            }
            row.addView(track)

            row.addView(
                TextView(context).apply {
                    text = "${formatClockShort(secs)}  ${pct}%"
                    setTextColor(FormTheme.INK)
                    textSize = 11.5f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT)
                }
            )
            card.addView(row)
        }
        return card
    }

    // ── GRAPHS TAB (matching ActivityTraces.tsx in form-mobile) ──

    private data class TraceChartSpec(
        val key: String,
        val label: String,
        val unit: String,
        val color: Int,
        val precision: Int,
        val inverted: Boolean,
        val format: String? = null
    )

    private fun renderDetailGraphsTab(type: String, detail: JSONObject?) {
        val streamsObj = detail?.optJSONObject("streams")
        val paceMode = detail?.optString("paceMode")?.takeIf { it.isNotBlank() }
            ?: if (type.lowercase(Locale.US).contains("swim")) "swim"
            else if (type.lowercase(Locale.US).contains("run") || type.lowercase(Locale.US).contains("walk")) "run"
            else "speed"

        val candidates = listOf(
            TraceChartSpec("heartRate", "Heart rate", "bpm", Color.parseColor("#F58E67"), 0, false),
            TraceChartSpec("power", "Power", "W", Color.parseColor("#6E95E7"), 0, false),
            TraceChartSpec(
                "pace",
                if (paceMode == "speed") "Speed" else "Pace",
                if (paceMode == "speed") "km/h" else if (paceMode == "swim") "/100m" else "/km",
                Color.parseColor("#63B6AA"),
                if (paceMode == "speed") 1 else 0,
                paceMode != "speed",
                paceMode
            ),
            TraceChartSpec("altitude", "Elevation", "m", Color.parseColor("#A78BD7"), 0, false),
            TraceChartSpec("cadence", "Cadence", if (paceMode == "run") "spm" else "rpm", Color.parseColor("#C28B55"), 0, false),
            TraceChartSpec("grade", "Grade", "%", Color.parseColor("#D98AAF"), 1, false)
        )

        val populated = candidates.mapNotNull { spec ->
            val pts = parseStreamSeries(streamsObj?.optJSONArray(spec.key))
            if (pts.size >= 2) spec to pts else null
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        if (populated.isEmpty()) {
            card.addView(
                TextView(context).apply {
                    text = "ACTIVITY ANALYSIS"
                    setTextColor(FormTheme.MUTED)
                    textSize = 10f
                    letterSpacing = 0.12f
                    typeface = FormTheme.fontBold
                }
            )
            card.addView(spacer(dp(8)))
            card.addView(
                TextView(context).apply {
                    text = "No high-resolution chart data is cached for this session yet. Sync with Form on your phone to load traces."
                    setTextColor(FormTheme.DIM)
                    textSize = 13f
                    typeface = FormTheme.fontRegular
                }
            )
            detailBody.addView(card)
            return
        }

        val timelineDuration = populated.maxOf { (_, pts) -> pts.last().first }.coerceAtLeast(1)

        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            TextView(context).apply {
                text = "ACTIVITY ANALYSIS"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
            }
        )
        titleCol.addView(
            TextView(context).apply {
                text = "${populated.size} ${if (populated.size == 1) "trace" else "traces"} · Drag chart to scrub"
                setTextColor(FormTheme.DIM)
                textSize = 11.5f
                typeface = FormTheme.fontRegular
                setPadding(0, dp(2), 0, 0)
            }
        )
        headRow.addView(titleCol)
        card.addView(headRow)
        card.addView(spacer(dp(12)))

        val traceViews = mutableListOf<ActivityTraceCard>()
        val broadcastScrub: (Float?) -> Unit = { ratio ->
            traceViews.forEach { it.setScrubRatio(ratio, timelineDuration) }
        }

        populated.forEachIndexed { idx, (spec, pts) ->
            if (idx > 0) card.addView(spacer(dp(12)))
            val view = ActivityTraceCard(context, spec, pts, timelineDuration, broadcastScrub)
            traceViews += view
            card.addView(view)
        }
        detailBody.addView(card)
    }

    // ── SPLITS TAB (matching SplitsCard in form-mobile/App.tsx) ──

    private fun renderDetailSplitsTab(type: String, detail: JSONObject?) {
        val splitsArr = detail?.optJSONArray("splits")
        val paceMode = detail?.optString("paceMode")?.takeIf { it.isNotBlank() }
            ?: if (type.lowercase(Locale.US).contains("swim")) "swim"
            else if (type.lowercase(Locale.US).contains("run")) "run"
            else "speed"

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val splits = (0 until (splitsArr?.length() ?: 0)).mapNotNull { splitsArr?.optJSONObject(it) }
        if (splits.isEmpty()) {
            card.addView(
                TextView(context).apply {
                    text = "SPLITS"
                    setTextColor(FormTheme.MUTED)
                    textSize = 10f
                    letterSpacing = 0.12f
                    typeface = FormTheme.fontBold
                }
            )
            card.addView(spacer(dp(8)))
            card.addView(
                TextView(context).apply {
                    text = "No split detail cached for this session."
                    setTextColor(FormTheme.DIM)
                    textSize = 13f
                    typeface = FormTheme.fontRegular
                }
            )
            detailBody.addView(card)
            return
        }

        val poweredCount = splits.count { it.has("averagePower") && !it.isNull("averagePower") && it.optDouble("averagePower", 0.0) > 0 }
        val powered = poweredCount >= 2

        fun effortOf(sp: JSONObject): Double? {
            if (powered) {
                val w = sp.optDouble("averagePower", -1.0)
                return if (w > 0) w else null
            }
            val km = sp.optDouble("distanceKm", 0.0)
            val secs = sp.optDouble("seconds", 0.0)
            return if (km > 0 && secs > 0) (km * 1000.0) / secs else null
        }

        val peak = splits.mapNotNull { effortOf(it) }.maxOrNull() ?: 0.0

        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(
            TextView(context).apply {
                text = "SPLITS"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        headRow.addView(
            TextView(context).apply {
                text = "${splits.size} ${if (powered) "ON POWER" else "ON PACE"}"
                setTextColor(FormTheme.DIM)
                textSize = 10f
                letterSpacing = 0.08f
                typeface = FormTheme.fontBold
            }
        )
        card.addView(headRow)
        card.addView(spacer(dp(10)))

        splits.forEachIndexed { idx, sp ->
            if (idx > 0) card.addView(spacer(dp(8)))
            val num = sp.optString("number").ifBlank { (idx + 1).toString() }
            val secs = sp.optDouble("seconds", 0.0).roundToInt()
            val km = sp.optDouble("distanceKm", 0.0)
            val pwr = if (sp.has("averagePower") && !sp.isNull("averagePower")) sp.optInt("averagePower", 0).takeIf { it > 0 } else null
            val hr = if (sp.has("averageHr") && !sp.isNull("averageHr")) sp.optInt("averageHr", 0).takeIf { it > 0 } else null

            val primary = when {
                pwr != null -> "$pwr W"
                km > 0 && secs > 0 && paceMode == "speed" -> String.format(Locale.US, "%.1f km/h", (km / (secs / 3600.0)))
                km > 0 && secs > 0 -> {
                    val paceSec = if (paceMode == "swim") secs / (km * 10.0) else secs / km
                    "${formatClockShort(paceSec.roundToInt())}${if (paceMode == "swim") "/100m" else "/km"}"
                }
                else -> "—"
            }
            val secParts = mutableListOf<String>()
            if (secs > 0) secParts += formatClockShort(secs)
            if (km > 0.01) secParts += String.format(Locale.US, "%.2f km", km)
            if (hr != null) secParts += "$hr bpm"

            val rowBlock = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val topLine = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topLine.addView(
                TextView(context).apply {
                    text = num
                    setTextColor(FormTheme.DIM)
                    textSize = 12f
                    typeface = FormTheme.fontBold
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(dp(28), LinearLayout.LayoutParams.WRAP_CONTENT)
                }
            )
            topLine.addView(
                TextView(context).apply {
                    text = primary
                    setTextColor(FormTheme.INK)
                    textSize = 14f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            topLine.addView(
                TextView(context).apply {
                    text = secParts.joinToString(" · ")
                    setTextColor(FormTheme.MUTED)
                    textSize = 11.5f
                    typeface = FormTheme.fontMedium
                    fontFeatureSettings = "tnum"
                }
            )
            rowBlock.addView(topLine)
            rowBlock.addView(spacer(dp(5)))

            val effort = effortOf(sp)
            val frac = if (peak > 0.0 && effort != null) (effort / peak).toFloat().coerceIn(0.06f, 1f) else 0f
            val track = FrameLayout(context).apply {
                background = FormTheme.surfaceDrawable(context, FormTheme.ELEVATED, null, 999f, 0f)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6))
            }
            if (frac > 0f) {
                val fill = View(context).apply {
                    background = FormTheme.surfaceDrawable(
                        context,
                        if (powered) Color.parseColor("#6E95E7") else Color.parseColor("#63B6AA"),
                        null,
                        999f,
                        0f
                    )
                }
                track.addView(fill)
                track.post {
                    val w = track.width
                    if (w > 0) fill.layoutParams = FrameLayout.LayoutParams((w * frac).toInt().coerceAtLeast(dp(6)), dp(6))
                }
            }
            rowBlock.addView(track)
            card.addView(rowBlock)
        }
        detailBody.addView(card)
    }

    private fun parseRoutePoints(arr: JSONArray?): List<Pair<Double, Double>> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<Pair<Double, Double>>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i)
            if (pair != null && pair.length() >= 2) {
                val lat = pair.optDouble(0, Double.NaN)
                val lon = pair.optDouble(1, Double.NaN)
                if (!lat.isNaN() && !lon.isNaN()) out += Pair(lat, lon)
            } else {
                val obj = arr.optJSONObject(i)
                if (obj != null) {
                    val lat = obj.optDouble("lat", Double.NaN)
                    val lon = obj.optDouble("lon", Double.NaN)
                    if (!lat.isNaN() && !lon.isNaN()) out += Pair(lat, lon)
                }
            }
        }
        return out
    }

    private fun parseStreamSeries(arr: JSONArray?): List<Pair<Int, Double>> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<Pair<Int, Double>>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i)
            if (pair != null && pair.length() >= 2) {
                val t = pair.optInt(0, -1)
                val v = pair.optDouble(1, Double.NaN)
                if (t >= 0 && !v.isNaN()) out += Pair(t, v)
            } else {
                val obj = arr.optJSONObject(i)
                if (obj != null) {
                    val t = obj.optInt("t", -1)
                    val v = obj.optDouble("v", Double.NaN)
                    if (t >= 0 && !v.isNaN()) out += Pair(t, v)
                }
            }
        }
        return out
    }

    private fun formatClockShort(sec: Int): String {
        val s = sec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val rem = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, rem)
        else String.format(Locale.US, "%d:%02d", m, rem)
    }

    private class RoutePreviewView(
        context: Context,
        private val points: List<Pair<Double, Double>>
    ) : View(context) {
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.LINE
            strokeWidth = 1f
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#3375C69B")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.INK
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.ACCENT }
        private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.WHITE }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || points.size < 2) return
            val dp = resources.displayMetrics.density

            canvas.drawColor(Color.parseColor("#0A1016"))
            canvas.drawLine(0f, h * 0.33f, w, h * 0.33f, gridPaint)
            canvas.drawLine(0f, h * 0.67f, w, h * 0.67f, gridPaint)
            canvas.drawLine(w * 0.33f, 0f, w * 0.33f, h, gridPaint)
            canvas.drawLine(w * 0.67f, 0f, w * 0.67f, h, gridPaint)

            val pad = 16f * dp
            val minLat = points.minOf { it.first }
            val maxLat = points.maxOf { it.first }
            val minLon = points.minOf { it.second }
            val maxLon = points.maxOf { it.second }
            val midLatRad = Math.toRadians((minLat + maxLat) * 0.5)
            val cosLat = cos(midLatRad).coerceAtLeast(0.2)
            val spanX = ((maxLon - minLon) * cosLat).coerceAtLeast(1e-5)
            val spanY = (maxLat - minLat).coerceAtLeast(1e-5)
            val availW = (w - pad * 2f).coerceAtLeast(1f)
            val availH = (h - pad * 2f).coerceAtLeast(1f)
            val scale = minOf(availW / spanX.toFloat(), availH / spanY.toFloat())
            val offsetX = (w - spanX.toFloat() * scale) * 0.5f
            val offsetY = (h - spanY.toFloat() * scale) * 0.5f

            fun mapX(lon: Double): Float = offsetX + ((lon - minLon) * cosLat).toFloat() * scale
            fun mapY(lat: Double): Float = h - (offsetY + (lat - minLat).toFloat() * scale)

            path.reset()
            points.forEachIndexed { idx, (lat, lon) ->
                val px = mapX(lon)
                val py = mapY(lat)
                if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }

            glowPaint.strokeWidth = 6f * dp
            routePaint.strokeWidth = 2.4f * dp
            canvas.drawPath(path, glowPaint)
            canvas.drawPath(path, routePaint)

            val (sLat, sLon) = points.first()
            val (eLat, eLon) = points.last()
            canvas.drawCircle(mapX(sLon), mapY(sLat), 4.5f * dp, startPaint)
            canvas.drawCircle(mapX(eLon), mapY(eLat), 4.5f * dp, endPaint)
        }
    }

    private inner class ActivityTraceCard(
        context: Context,
        private val spec: TraceChartSpec,
        private val points: List<Pair<Int, Double>>,
        private val timelineDuration: Int,
        private val onScrub: (Float?) -> Unit
    ) : LinearLayout(context) {

        private val readoutView: TextView
        private val canvasView: TraceCanvasView
        private val avgVal = points.map { it.second }.average()
        private val minVal = points.minOf { it.second }
        private val maxVal = points.maxOf { it.second }

        init {
            orientation = VERTICAL
            background = FormTheme.surfaceDrawable(context, Color.parseColor("#0A1016"), FormTheme.LINE, 12f, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))

            val header = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                View(context).apply {
                    background = FormTheme.surfaceDrawable(context, spec.color, null, 999f, 0f)
                    layoutParams = LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) }
                }
            )
            header.addView(
                TextView(context).apply {
                    text = spec.label
                    setTextColor(FormTheme.INK)
                    textSize = 13f
                    typeface = FormTheme.fontSemiBold
                    layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            readoutView = TextView(context).apply {
                textSize = 11.5f
                typeface = FormTheme.fontSemiBold
                fontFeatureSettings = "tnum"
            }
            header.addView(readoutView)
            addView(header)
            addView(spacer(dp(6)))

            canvasView = TraceCanvasView(context).apply {
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(86))
            }
            addView(canvasView)
            setScrubRatio(null, timelineDuration)
        }

        fun setScrubRatio(ratio: Float?, duration: Int) {
            canvasView.scrubRatio = ratio
            canvasView.invalidate()
            if (ratio == null) {
                readoutView.setTextColor(FormTheme.MUTED)
                readoutView.text = if (spec.inverted) {
                    "Avg ${formatVal(avgVal)} · Best ${formatVal(minVal)}"
                } else {
                    "Avg ${formatVal(avgVal)} · Max ${formatVal(maxVal)}"
                }
            } else {
                val targetT = (ratio * duration).roundToInt()
                val nearest = points.minByOrNull { kotlin.math.abs(it.first - targetT) } ?: points.first()
                readoutView.setTextColor(FormTheme.INK)
                readoutView.text = "@ ${formatClockShort(nearest.first)}  ${formatVal(nearest.second)}"
            }
        }

        private fun formatVal(v: Double): String {
            if (spec.format == "run" || spec.format == "swim") {
                return "${formatClockShort(v.roundToInt())}${if (spec.format == "swim") "/100m" else "/km"}"
            }
            val fmt = if (spec.precision > 0) "%.${spec.precision}f" else "%.0f"
            return "${String.format(Locale.US, fmt, v)} ${spec.unit}".trim()
        }

        private inner class TraceCanvasView(context: Context) : View(context) {
            var scrubRatio: Float? = null

            private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = FormTheme.LINE
                strokeWidth = 1f
                pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
            }
            private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = FormTheme.DIM
                typeface = FormTheme.fontMedium
            }
            private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = spec.color
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            private val scrubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.WHITE }
            private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = spec.color }
            private val linePath = Path()
            private val fillPath = Path()

            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (h > 0) {
                    val topColor = (spec.color and 0x00FFFFFF) or 0x55000000
                    val botColor = (spec.color and 0x00FFFFFF) or 0x06000000
                    fillPaint.shader = LinearGradient(
                        0f, 0f, 0f, h.toFloat(),
                        intArrayOf(topColor, botColor),
                        null,
                        Shader.TileMode.CLAMP
                    )
                }
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                val w = width.toFloat().coerceAtLeast(1f)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        onScrub((event.x / w).coerceIn(0f, 1f))
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        onScrub((event.x / w).coerceIn(0f, 1f))
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        onScrub(null)
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f || points.size < 2) return
                val dp = resources.displayMetrics.density

                val topPad = 8f * dp
                val botPad = 6f * dp
                val plotH = (h - topPad - botPad).coerceAtLeast(1f)
                val span = (maxVal - minVal).coerceAtLeast(1e-3)

                canvas.drawLine(0f, topPad, w, topPad, guidePaint)
                canvas.drawLine(0f, h - botPad, w, h - botPad, guidePaint)

                fun xFor(tSec: Int): Float = ((tSec.toFloat() / timelineDuration.toFloat()) * w).coerceIn(0f, w)
                fun yFor(v: Double): Float {
                    val norm = ((v - minVal) / span).toFloat().coerceIn(0f, 1f)
                    val directed = if (spec.inverted) 1f - norm else norm
                    return topPad + plotH * (1f - directed)
                }

                linePath.reset()
                fillPath.reset()
                var firstX = 0f
                var lastX = 0f
                points.forEachIndexed { idx, (t, v) ->
                    val px = xFor(t)
                    val py = yFor(v)
                    if (idx == 0) {
                        firstX = px
                        linePath.moveTo(px, py)
                        fillPath.moveTo(px, h - botPad)
                        fillPath.lineTo(px, py)
                    } else {
                        linePath.lineTo(px, py)
                        fillPath.lineTo(px, py)
                    }
                    lastX = px
                }
                fillPath.lineTo(lastX, h - botPad)
                fillPath.lineTo(firstX, h - botPad)
                fillPath.close()

                canvas.drawPath(fillPath, fillPaint)
                linePaint.strokeWidth = 1.9f * dp
                canvas.drawPath(linePath, linePaint)

                labelPaint.textSize = 9.5f * dp
                val topLabel = if (spec.inverted) formatVal(minVal) else formatVal(maxVal)
                canvas.drawText(topLabel, 2f * dp, topPad + 10f * dp, labelPaint)

                scrubRatio?.let { r ->
                    val sx = (r * w).coerceIn(0f, w)
                    val targetT = (r * timelineDuration).roundToInt()
                    val nearest = points.minByOrNull { kotlin.math.abs(it.first - targetT) } ?: points.first()
                    val sy = yFor(nearest.second)
                    scrubPaint.strokeWidth = 1.3f * dp
                    canvas.drawLine(sx, 0f, sx, h, scrubPaint)
                    canvas.drawCircle(sx, sy, 4.5f * dp, scrubPaint)
                    canvas.drawCircle(sx, sy, 2.5f * dp, dotPaint)
                }
            }
        }
    }

    private fun buildThreeMetricCard(items: List<Triple<String, String, String>>): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(4), dp(14), dp(4), dp(14))
            items.forEachIndexed { idx, (label, value, unit) ->
                if (idx > 0) addView(verticalHairline())
                addView(buildMetricColumn(label, value, unit))
            }
        }
    }

    private fun buildMetricColumn(label: String, value: String, unit: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(2), dp(10), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(
                TextView(context).apply {
                    text = label
                    setTextColor(FormTheme.MUTED)
                    textSize = 9.5f
                    letterSpacing = 0.10f
                    typeface = FormTheme.fontBold
                    maxLines = 2
                }
            )
            val valRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                setPadding(0, dp(4), 0, 0)
            }
            val size = if (value.length > 6) 17f else 22f
            valRow.addView(
                TextView(context).apply {
                    text = value
                    setTextColor(FormTheme.INK)
                    textSize = size
                    letterSpacing = -0.03f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            if (unit.isNotEmpty()) {
                valRow.addView(
                    TextView(context).apply {
                        text = " $unit"
                        setTextColor(FormTheme.MUTED)
                        textSize = 11f
                        typeface = FormTheme.fontMedium
                        maxLines = 1
                        setPadding(0, 0, 0, dp(2))
                    }
                )
            }
            addView(valRow)
        }
    }

    /** Formats local calendar day from `date` (YYYY-MM-DD...) without timezone roll, or startedAtMs. */
    private fun formatActivityDate(e: JSONObject, fmt: SimpleDateFormat): String {
        val rawDate = e.optString("date", "").trim()
        if (rawDate.length >= 10 && rawDate[4] == '-' && rawDate[7] == '-') {
            val y = rawDate.substring(0, 4).toIntOrNull()
            val m = rawDate.substring(5, 7).toIntOrNull()
            val d = rawDate.substring(8, 10).toIntOrNull()
            if (y != null && m != null && d != null) {
                val cal = Calendar.getInstance().apply {
                    set(Calendar.YEAR, y)
                    set(Calendar.MONTH, (m - 1).coerceIn(0, 11))
                    set(Calendar.DAY_OF_MONTH, d.coerceIn(1, 31))
                    set(Calendar.HOUR_OF_DAY, 12)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                }
                return fmt.format(cal.time)
            }
        }
        val ms = e.optLong("startedAtMs", 0L)
        return if (ms > 0L) fmt.format(Date(ms)) else "Recent"
    }

    private fun formatAppDuration(sec: Int): String {
        if (sec <= 0) return ""
        val minutes = sec / 60.0
        return if (minutes >= 60.0) {
            val h = (minutes / 60.0).toInt()
            val m = (minutes % 60.0).toInt()
            "${h}h ${m}m"
        } else {
            val m = minutes.toInt().coerceAtLeast(1)
            "$m min"
        }
    }

    private fun formatDurationClock(sec: Int): String {
        if (sec <= 0) return "—"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }

    private fun sportGlyphFor(type: String): GlyphKind {
        val t = type.lowercase(Locale.US)
        return when {
            t.contains("ride") || t.contains("bike") || t.contains("cycl") -> GlyphKind.RIDER
            t.contains("swim") -> GlyphKind.SWIM
            t.contains("gym") || t.contains("strength") || t.contains("weight") -> GlyphKind.BARBELL
            t.contains("walk") || t.contains("hike") -> GlyphKind.WALK
            t.contains("run") -> GlyphKind.RUN
            else -> GlyphKind.HEART
        }
    }

    private fun hairline(): View = View(context).apply {
        setBackgroundColor(FormTheme.LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun verticalHairline(): View = View(context).apply {
        setBackgroundColor(FormTheme.LINE)
        layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT)
    }

    private fun spacer(px: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(px, px)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ── Monochrome Vector Glyphs (matching form-mobile Phosphor icons, zero emojis) ──

    private class SportGlyphView(
        context: Context,
        private val kind: GlyphKind,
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
            stroke.strokeWidth = 1.85f * u
            canvas.save()
            canvas.translate((width - s) * 0.5f, (height - s) * 0.5f)
            when (kind) {
                GlyphKind.RIDER -> {
                    canvas.drawCircle(6.2f * u, 16.5f * u, 3.6f * u, stroke)
                    canvas.drawCircle(17.8f * u, 16.5f * u, 3.6f * u, stroke)
                    path.reset()
                    path.moveTo(6.2f * u, 16.5f * u)
                    path.lineTo(10.8f * u, 10.5f * u)
                    path.lineTo(15.6f * u, 10.5f * u)
                    path.lineTo(17.8f * u, 16.5f * u)
                    path.moveTo(10.8f * u, 10.5f * u)
                    path.lineTo(12.2f * u, 16.5f * u)
                    path.lineTo(6.2f * u, 16.5f * u)
                    path.moveTo(15.6f * u, 10.5f * u)
                    path.lineTo(16.8f * u, 7.6f * u)
                    path.lineTo(18.8f * u, 7.6f * u)
                    canvas.drawPath(path, stroke)
                }
                GlyphKind.RUN -> {
                    canvas.drawCircle(14.5f * u, 5.2f * u, 1.8f * u, fill)
                    path.reset()
                    path.moveTo(8.5f * u, 9.8f * u)
                    path.lineTo(12.2f * u, 8.6f * u)
                    path.lineTo(16.2f * u, 10.8f * u)
                    path.moveTo(12.2f * u, 8.6f * u)
                    path.lineTo(10.6f * u, 14.2f * u)
                    path.lineTo(15.2f * u, 16.4f * u)
                    path.lineTo(16.8f * u, 20.5f * u)
                    path.moveTo(10.6f * u, 14.2f * u)
                    path.lineTo(7.0f * u, 18.8f * u)
                    canvas.drawPath(path, stroke)
                }
                GlyphKind.SWIM -> {
                    canvas.drawCircle(15.8f * u, 7.2f * u, 1.8f * u, fill)
                    path.reset()
                    path.moveTo(5.5f * u, 12.2f * u)
                    path.lineTo(11.0f * u, 9.5f * u)
                    path.lineTo(14.8f * u, 12.2f * u)
                    path.moveTo(3.5f * u, 16.0f * u)
                    path.quadTo(7.5f * u, 13.8f * u, 12.0f * u, 16.0f * u)
                    path.quadTo(16.5f * u, 18.2f * u, 20.5f * u, 16.0f * u)
                    path.moveTo(3.5f * u, 19.8f * u)
                    path.quadTo(7.5f * u, 17.6f * u, 12.0f * u, 19.8f * u)
                    path.quadTo(16.5f * u, 22.0f * u, 20.5f * u, 19.8f * u)
                    canvas.drawPath(path, stroke)
                }
                GlyphKind.BARBELL -> {
                    canvas.drawLine(3.5f * u, 12f * u, 20.5f * u, 12f * u, stroke)
                    canvas.drawLine(6.5f * u, 7.5f * u, 6.5f * u, 16.5f * u, stroke)
                    canvas.drawLine(17.5f * u, 7.5f * u, 17.5f * u, 16.5f * u, stroke)
                    canvas.drawLine(4.2f * u, 9.2f * u, 4.2f * u, 14.8f * u, stroke)
                    canvas.drawLine(19.8f * u, 9.2f * u, 19.8f * u, 14.8f * u, stroke)
                }
                GlyphKind.WALK -> {
                    canvas.drawCircle(12.5f * u, 5.2f * u, 1.8f * u, fill)
                    path.reset()
                    path.moveTo(12.2f * u, 8.2f * u)
                    path.lineTo(11.5f * u, 14.0f * u)
                    path.lineTo(8.5f * u, 20.2f * u)
                    path.moveTo(11.5f * u, 14.0f * u)
                    path.lineTo(15.2f * u, 20.2f * u)
                    path.moveTo(8.6f * u, 12.5f * u)
                    path.lineTo(15.6f * u, 11.4f * u)
                    canvas.drawPath(path, stroke)
                }
                GlyphKind.HEART -> {
                    path.reset()
                    path.moveTo(12f * u, 19.5f * u)
                    path.cubicTo(4.2f * u, 14.6f * u, 3.6f * u, 8.2f * u, 7.8f * u, 5.8f * u)
                    path.cubicTo(10.0f * u, 4.6f * u, 11.4f * u, 6.2f * u, 12f * u, 7.5f * u)
                    path.cubicTo(12.6f * u, 6.2f * u, 14.0f * u, 4.6f * u, 16.2f * u, 5.8f * u)
                    path.cubicTo(20.4f * u, 8.2f * u, 19.8f * u, 14.6f * u, 12f * u, 19.5f * u)
                    canvas.drawPath(path, stroke)
                }
                GlyphKind.SEARCH -> {
                    canvas.drawCircle(10.5f * u, 10.5f * u, 5.8f * u, stroke)
                    canvas.drawLine(14.8f * u, 14.8f * u, 19.5f * u, 19.5f * u, stroke)
                }
                GlyphKind.CHEVRON -> {
                    path.reset()
                    path.moveTo(9.0f * u, 6.0f * u)
                    path.lineTo(15.0f * u, 12.0f * u)
                    path.lineTo(9.0f * u, 18.0f * u)
                    canvas.drawPath(path, stroke)
                }
                GlyphKind.BACK -> {
                    path.reset()
                    path.moveTo(15.0f * u, 6.0f * u)
                    path.lineTo(9.0f * u, 12.0f * u)
                    path.lineTo(15.0f * u, 18.0f * u)
                    canvas.drawPath(path, stroke)
                }
            }
            canvas.restore()
        }
    }

    /** Full-bleed sport hero card matching ActivityHero in form-mobile/App.tsx. */
    private class ActivityHeroBannerView(context: Context) : View(context) {
        private var sportText = "Ride"
        private var titleText = "Ride"
        private var metaText = ""
        private var photoBitmap: Bitmap? = RideTypeCardsView.loadArtwork(context, "art/cycling.jpg")

        private val clipPath = Path()
        private val rect = RectF()
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = FormTheme.LINE
        }
        private val sportPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D2DCE2")
            typeface = FormTheme.fontMedium
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = FormTheme.fontSemiBold
            letterSpacing = -0.03f
        }
        private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D2DCE2")
            typeface = FormTheme.fontRegular
        }

        fun update(sport: String, title: String, meta: String, subtype: String? = null) {
            sportText = sport
            titleText = title
            metaText = meta
            val assetPath = RideSubtype.fromKey(subtype).assetPath
            photoBitmap = RideTypeCardsView.loadArtwork(context, assetPath)
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            scrimPaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.parseColor("#660B1015"),
                    Color.parseColor("#990B1015"),
                    Color.parseColor("#F006090C")
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dp = resources.displayMetrics.density
            val r = 16f * dp
            val pad = 18f * dp

            rect.set(0.5f * dp, 0.5f * dp, w - 0.5f * dp, h - 0.5f * dp)
            clipPath.reset()
            clipPath.addRoundRect(rect, r, r, Path.Direction.CW)

            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawColor(Color.parseColor("#101820"))

            photoBitmap?.let { bmp ->
                val scale = maxOf(w / bmp.width.toFloat(), h / bmp.height.toFloat())
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                val dx = (w - dw) * 0.65f
                val dy = (h - dh) * 0.30f
                canvas.drawBitmap(bmp, null, RectF(dx, dy, dx + dw, dy + dh), bmpPaint)
            }

            canvas.drawRect(rect, scrimPaint)

            sportPaint.textSize = 12f * dp
            canvas.drawText(sportText.uppercase(Locale.US), pad, pad + 12f * dp, sportPaint)

            metaPaint.textSize = 13f * dp
            val metaY = h - pad
            canvas.drawText(metaText, pad, metaY, metaPaint)

            titlePaint.textSize = 24f * dp
            val titleY = metaY - 24f * dp
            canvas.drawText(clipText(titleText, titlePaint, w - pad * 2f), pad, titleY, titlePaint)

            canvas.restore()

            borderPaint.strokeWidth = 1f * dp
            canvas.drawRoundRect(rect, r, r, borderPaint)
        }

        private fun clipText(text: String, paint: Paint, maxW: Float): String {
            if (paint.measureText(text) <= maxW) return text
            var end = text.length
            while (end > 3 && paint.measureText(text.substring(0, end) + "…") > maxW) end--
            return text.substring(0, end) + "…"
        }
    }
}
