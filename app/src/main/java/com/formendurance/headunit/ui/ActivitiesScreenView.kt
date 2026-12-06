package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 1:1 native Steel replica of Form Mobile's Activities list (TrainingScreen.tsx)
 * and Activity Detail view (ActivityDetailView in App.tsx):
 *  - Clean "Activities" headline (no eyebrow, no dot, no stats subtitle)
 *  - Pill search box + horizontal sport filter chips (All, Ride, Run, Swim, Gym, Walk, Other)
 *  - Single unified #0E141A grouped card (20dp outer corners, 1dp hairlines between rows)
 *  - 44dp sport icon tile + Type · Date label + Title + Distance · Duration + Forward chevron
 *  - Detail view with cycling hero banner, primary LOAD/TIME/AVG HR card, secondary metrics, & 2-tap delete
 */
class ActivitiesScreenView(
    context: Context,
    private val onDeleteRide: (rideId: String) -> Unit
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

    private enum class GlyphKind { RIDER, RUN, SWIM, BARBELL, WALK, HEART, SEARCH, CHEVRON, BACK }

    private var allEntries: List<JSONObject> = emptyList()
    private var pendingRideIds: Set<String> = emptySet()
    private var selectedRide: JSONObject? = null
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
        val type = e.optString("type", "Ride").ifBlank { "Ride" }
        val name = e.optString("name", "Ride").ifBlank { "Ride" }
        val heroDay = formatActivityDate(e, heroDateFmt)

        val distKm = e.optDouble("distanceKm", 0.0)
        val movingSec = e.optInt("movingSec", 0)
        val ascentM = e.optInt("ascentM", 0)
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
        val distHeroStr = if (distKm > 0.05) String.format(Locale.US, "%.1f", distKm) else "—"
        val heroBanner = ActivityHeroBannerView(context).apply {
            update(
                sport = type,
                title = name,
                meta = "$heroDay  ·  $distHeroStr km"
            )
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(172))
        }
        detailBody.addView(heroBanner)
        detailBody.addView(spacer(dp(12)))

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

        private val photoBitmap: Bitmap? = runCatching {
            context.assets.open("art/cycling.jpg").use { BitmapFactory.decodeStream(it) }
        }.getOrNull()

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

        fun update(sport: String, title: String, meta: String) {
            sportText = sport
            titleText = title
            metaText = meta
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
