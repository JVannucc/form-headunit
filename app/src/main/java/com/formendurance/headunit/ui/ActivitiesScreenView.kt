package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Flagship Activities Log & in-place Ride Detail screen for Form Head Unit.
 * Displays synced & pending rides in crisp Form Steel 20dp cards with 4-col tabular metrics,
 * and opens a rich Ride Detail breakdown with Hero Summary, 2x3 Steel Stat Grid, Effort Bar,
 * and 2-tap gloved Delete Ride confirmation.
 */
class ActivitiesScreenView(
    context: Context,
    private val onDeleteRide: (rideId: String) -> Unit
) : FrameLayout(context) {

    private var allEntries: List<JSONObject> = emptyList()
    private var pendingRideIds: Set<String> = emptySet()
    private var selectedRide: JSONObject? = null
    private var armedDeleteId: String? = null

    private val listScroll: ScrollView
    private val listSummaryText: TextView
    private val listContainer: LinearLayout

    private val detailScroll: ScrollView
    private val detailBody: LinearLayout

    private val cardDateFmt = SimpleDateFormat("EEE, dd MMM · HH:mm", Locale.US)
    private val detailDateFmt = SimpleDateFormat("EEEE, dd MMM yyyy · HH:mm", Locale.US)

    init {
        setBackgroundColor(FormTheme.GROUND)

        // ── LIST VIEW ──
        listScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val listRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(24))
        }
        listRoot.addView(
            TextView(context).apply {
                text = "ACTIVITY LOG"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
                setPadding(0, dp(4), 0, 0)
            }
        )
        listRoot.addView(
            TextView(context).apply {
                text = FormTheme.editorialHeadline("Activities")
                setTextColor(FormTheme.INK)
                textSize = 32f
                letterSpacing = -0.04f
                typeface = FormTheme.fontSemiBold
                includeFontPadding = false
                setPadding(0, dp(2), 0, dp(4))
            }
        )
        listSummaryText = TextView(context).apply {
            text = "0 rides"
            setTextColor(FormTheme.MUTED)
            textSize = 12.5f
            typeface = FormTheme.fontMedium
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(14))
        }
        listRoot.addView(listSummaryText)

        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        listRoot.addView(listContainer)
        listScroll.addView(listRoot)
        addView(listScroll)

        // ── DETAIL VIEW (in-place) ──
        detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        detailBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(24))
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

    /** Returns from Ride Detail back to the Activities list; returns true if handled. */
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

    private fun renderList() {
        listContainer.removeAllViews()

        val count = allEntries.size
        val totalKm = allEntries.sumOf { it.optDouble("distanceKm", 0.0) }
        val pendingCount = allEntries.count { it.optString("id") in pendingRideIds }
        val countLabel = if (count == 1) "1 ride" else "$count rides"
        val kmLabel = String.format(Locale.US, "%.0f km", totalKm)
        listSummaryText.text = if (pendingCount > 0) {
            "$countLabel · $kmLabel · $pendingCount pending sync"
        } else {
            "$countLabel · $kmLabel"
        }

        if (allEntries.isEmpty()) {
            val emptyCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
                setPadding(dp(22), dp(28), dp(22), dp(28))
                addView(
                    TextView(context).apply {
                        text = "No rides yet"
                        setTextColor(FormTheme.INK)
                        textSize = 16f
                        typeface = FormTheme.fontSemiBold
                        gravity = Gravity.CENTER
                    }
                )
                addView(
                    TextView(context).apply {
                        text = "Sync with Form Mobile or start a free ride to build your activity log."
                        setTextColor(FormTheme.MUTED)
                        textSize = 13f
                        typeface = FormTheme.fontRegular
                        gravity = Gravity.CENTER
                        setPadding(0, dp(6), 0, 0)
                    }
                )
            }
            listContainer.addView(emptyCard)
            return
        }

        for (entry in allEntries) {
            listContainer.addView(buildActivityCard(entry))
            listContainer.addView(spacer(dp(10)))
        }
    }

    private fun buildActivityCard(e: JSONObject): LinearLayout {
        val id = e.optString("id")
        val isPending = id in pendingRideIds
        val name = e.optString("name", "Ride").ifBlank { "Ride" }
        val startedMs = e.optLong("startedAtMs", 0L)
        val dateStr = if (startedMs > 0L) cardDateFmt.format(Date(startedMs)) else "Recent ride"
        val distKm = e.optDouble("distanceKm", 0.0)
        val movingSec = e.optInt("movingSec", 0)
        val npVal = e.optInt("np", 0).takeIf { it > 0 }
        val tssVal = e.optInt("tss", 0).takeIf { it > 0 }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            setPadding(dp(16), dp(14), dp(14), dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener { openDetail(e) }
        }

        // Row 1: Title + Sync badge
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            TextView(context).apply {
                text = name
                setTextColor(FormTheme.INK)
                textSize = 16f
                letterSpacing = -0.01f
                typeface = FormTheme.fontSemiBold
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
        )
        topRow.addView(buildSyncBadge(isPending, compact = true))
        card.addView(topRow)

        // Row 2: Date
        card.addView(
            TextView(context).apply {
                text = dateStr
                setTextColor(FormTheme.MUTED)
                textSize = 12f
                typeface = FormTheme.fontRegular
                fontFeatureSettings = "tnum"
                maxLines = 1
                setPadding(0, dp(3), 0, dp(10))
            }
        )

        // Row 3: 4-col tabular metrics + right chevron
        val statsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statsRow.addView(buildCardMiniStat("DIST", String.format(Locale.US, "%.1f km", distKm)))
        statsRow.addView(buildCardMiniStat("TIME", formatShortDuration(movingSec)))
        statsRow.addView(buildCardMiniStat("NP", npVal?.let { "${it}W" } ?: "—"))
        statsRow.addView(buildCardMiniStat("TSS", tssVal?.toString() ?: "—"))
        statsRow.addView(
            TextView(context).apply {
                text = "›"
                setTextColor(FormTheme.DIM)
                textSize = 22f
                typeface = FormTheme.fontRegular
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                setPadding(dp(4), 0, 0, 0)
            }
        )
        card.addView(statsRow)

        return card
    }

    private fun buildCardMiniStat(label: String, value: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(
                TextView(context).apply {
                    text = label
                    setTextColor(FormTheme.DIM)
                    textSize = 9f
                    letterSpacing = 0.10f
                    typeface = FormTheme.fontBold
                    maxLines = 1
                }
            )
            addView(
                TextView(context).apply {
                    text = value
                    setTextColor(FormTheme.INK)
                    textSize = 14.5f
                    letterSpacing = -0.02f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
            )
        }
    }

    private fun renderDetail(e: JSONObject) {
        detailBody.removeAllViews()

        val id = e.optString("id")
        val isPending = id in pendingRideIds
        val name = e.optString("name", "Ride").ifBlank { "Ride" }
        val startedMs = e.optLong("startedAtMs", 0L)
        val fullDate = if (startedMs > 0L) detailDateFmt.format(Date(startedMs)) else "Recent ride"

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

        // Top Bar: ‹ ALL ACTIVITIES + sync badge
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        val backBtn = TextView(context).apply {
            text = "‹  ALL ACTIVITIES"
            setTextColor(FormTheme.MUTED)
            textSize = 10.5f
            letterSpacing = 0.11f
            typeface = FormTheme.fontBold
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(44)
            setPadding(0, 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { backToList() }
        }
        navRow.addView(backBtn)
        navRow.addView(buildSyncBadge(isPending, compact = false))
        detailBody.addView(navRow)

        // Ride Title + Full Date
        detailBody.addView(
            TextView(context).apply {
                text = name
                setTextColor(FormTheme.INK)
                textSize = 24f
                letterSpacing = -0.03f
                typeface = FormTheme.fontSemiBold
                setPadding(0, dp(4), 0, dp(4))
            }
        )
        detailBody.addView(
            TextView(context).apply {
                text = fullDate
                setTextColor(FormTheme.MUTED)
                textSize = 12.5f
                typeface = FormTheme.fontRegular
                fontFeatureSettings = "tnum"
                setPadding(0, 0, 0, dp(14))
            }
        )

        // ── Hero Summary Banner (Distance + Moving Time + Avg Speed) ──
        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            setPadding(dp(4), dp(14), dp(4), dp(14))
        }
        heroCard.addView(buildHeroStat("DISTANCE", String.format(Locale.US, "%.2f", distKm), "km"))
        heroCard.addView(verticalHairline())
        heroCard.addView(buildHeroStat("MOVING TIME", formatFullClock(movingSec), ""))
        heroCard.addView(verticalHairline())
        heroCard.addView(buildHeroStat("AVG SPEED", String.format(Locale.US, "%.1f", avgKmh), "km/h"))
        detailBody.addView(heroCard)

        detailBody.addView(spacer(dp(12)))

        // ── 2x3 Steel Stat Grid Card ──
        val gridCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            clipToOutline = true
        }
        val elevStr = if (ascentM > 0) "+${ascentM} m" else "—"
        val npStr = npVal?.let { "$it W" } ?: "—"
        val tssStr = tssVal?.toString() ?: "—"
        val hrStr = avgHrVal?.let { "$it bpm" } ?: "—"
        val ifStr = intensityPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—"
        val workStr = computedWorkKj?.let { String.format(Locale.US, "%,d kJ", it) } ?: "—"

        gridCard.addView(buildGridRow("ELEVATION", elevStr, "NORM POWER", npStr))
        gridCard.addView(hairline())
        gridCard.addView(buildGridRow("LOAD / TSS", tssStr, "AVG HR", hrStr))
        gridCard.addView(hairline())
        gridCard.addView(buildGridRow("INTENSITY", ifStr, "WORK", workStr))
        detailBody.addView(gridCard)

        detailBody.addView(spacer(dp(12)))

        // ── Restrained Steel Effort Bar Card ──
        val effortFraction = when {
            tssVal != null -> (tssVal / 150f).coerceIn(0.08f, 1.0f)
            intensityPct != null -> ((intensityPct - 40.0) / 65.0).toFloat().coerceIn(0.10f, 1.0f)
            movingSec > 0 -> (movingSec / 7200f).coerceIn(0.10f, 1.0f)
            else -> 0.08f
        }
        val (effortLabel, effortColor) = when {
            tssVal != null && tssVal >= 130 -> "High Strain" to FormTheme.BAND_STRAIN
            tssVal != null && tssVal >= 85 -> "Threshold" to FormTheme.BAND_HIGH
            tssVal != null && tssVal >= 45 -> "Endurance" to FormTheme.ACCENT
            intensityPct != null && intensityPct >= 88.0 -> "Threshold" to FormTheme.BAND_HIGH
            intensityPct != null && intensityPct >= 72.0 -> "Tempo" to FormTheme.ACCENT
            else -> "Steady" to FormTheme.BAND_LOW
        }

        val effortCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        val effHead = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        effHead.addView(
            TextView(context).apply {
                text = "SESSION EFFORT"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.11f
                typeface = FormTheme.fontBold
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        effHead.addView(
            TextView(context).apply {
                text = effortLabel
                setTextColor(FormTheme.INK)
                textSize = 12.5f
                typeface = FormTheme.fontSemiBold
            }
        )
        effortCard.addView(effHead)

        // 6dp rounded Steel effort bar
        val barTrack = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, Color.parseColor("#232C35"), null, 999f, 0f)
            clipToOutline = true
        }
        barTrack.addView(
            View(context).apply {
                background = FormTheme.surfaceDrawable(context, effortColor, null, 999f, 0f)
                layoutParams = LinearLayout.LayoutParams(0, dp(6), effortFraction)
            }
        )
        barTrack.addView(
            View(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(6), (1f - effortFraction).coerceAtLeast(0.001f))
            }
        )
        effortCard.addView(barTrack, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)))
        detailBody.addView(effortCard)

        detailBody.addView(spacer(dp(18)))

        // ── 2-Tap Gloved Delete Ride Danger Button ──
        val isArmed = armedDeleteId == id
        val deleteBtn = Button(context).apply {
            text = if (isArmed) "Tap again to delete ride" else "Delete ride"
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

    private fun buildHeroStat(label: String, value: String, unit: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(
                TextView(context).apply {
                    text = label
                    setTextColor(FormTheme.MUTED)
                    textSize = 9f
                    letterSpacing = 0.10f
                    typeface = FormTheme.fontBold
                    maxLines = 1
                }
            )
            addView(
                TextView(context).apply {
                    text = value
                    setTextColor(FormTheme.INK)
                    textSize = 20f
                    letterSpacing = -0.03f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                }
            )
            if (unit.isNotEmpty()) {
                addView(
                    TextView(context).apply {
                        text = unit
                        setTextColor(FormTheme.MUTED)
                        textSize = 10.5f
                        typeface = FormTheme.fontMedium
                        maxLines = 1
                    }
                )
            }
        }
    }

    private fun buildGridRow(l1: String, v1: String, l2: String, v2: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(buildGridCell(l1, v1), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(verticalHairline())
            addView(buildGridCell(l2, v2), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun buildGridCell(label: String, value: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
            addView(
                TextView(context).apply {
                    text = label
                    setTextColor(FormTheme.MUTED)
                    textSize = 9.5f
                    letterSpacing = 0.10f
                    typeface = FormTheme.fontBold
                    maxLines = 1
                }
            )
            addView(
                TextView(context).apply {
                    text = value
                    setTextColor(FormTheme.INK)
                    textSize = 20f
                    letterSpacing = -0.03f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                }
            )
        }
    }

    private fun buildSyncBadge(isPending: Boolean, compact: Boolean): TextView = TextView(context).apply {
        text = when {
            isPending && compact -> "PENDING"
            isPending -> "PENDING SYNC"
            else -> "SYNCED"
        }
        setTextColor(if (isPending) FormTheme.WARN_AMBER else FormTheme.SUCCESS_TEXT)
        textSize = 9f
        letterSpacing = 0.09f
        typeface = FormTheme.fontBold
        background = FormTheme.surfaceDrawable(
            context,
            fillColor = if (isPending) FormTheme.ELEVATED else FormTheme.SUCCESS_BG,
            strokeColor = if (isPending) FormTheme.LINE else FormTheme.SUCCESS_BORDER,
            radiusDp = 999f,
            strokeWidthDp = 1f
        )
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    private fun formatShortDuration(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }

    private fun formatFullClock(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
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
}
