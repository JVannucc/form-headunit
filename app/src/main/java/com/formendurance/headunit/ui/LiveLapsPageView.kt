package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.model.LiveLapItem
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Last live ride screen page: Form Bike Computer Laps page (`RideScreen.tsx` -> `LapsPage`)
 * plus tap-into per-lap detailed breakdown (AVG Power, Normalized/Weighted Power, Max Power,
 * % FTP, IF, Work kJ, Time, Speed, HR, Cadence, Ascent/Descent).
 *
 * Updates in-place at 1 Hz without resetting scroll position or causing flicker.
 */
class LiveLapsPageView(context: Context) : FrameLayout(context) {

    private var latestItems: List<LiveLapItem> = emptyList()
    private var ftpWatts: Int = 250

    /** What the page is showing. [setMode] is the only place this changes. */
    private sealed class Mode {
        object List : Mode()
        data class Detail(val lapNumber: Int) : Mode()
    }
    private var mode: Mode = Mode.List

    private val listContainer: LinearLayout
    private val listTitleCount: TextView
    private val listScroll: ScrollView
    private val listRowsHost: LinearLayout
    private val emptyText: TextView

    private val detailContainer: LinearLayout
    private val detailScroll: ScrollView
    private val detailBadgeText: TextView
    private val heroLeftLabel: TextView
    private val heroLeftValue: TextView
    private val heroLeftSub: TextView
    private val heroRightLabel: TextView
    private val heroRightValue: TextView
    private val heroRightSub: TextView
    private val detailStatValues = linkedMapOf<String, TextView>()
    private val navBar: LinearLayout
    private val prevLapBtn: Button
    private val nextLapBtn: Button

    private class ListRowHolder(
        val container: LinearLayout,
        val numView: TextView,
        val timeView: TextView,
        val kmView: TextView,
        val pwrView: TextView,
        val hrView: TextView,
        val subView: TextView
    ) {
        var lapNumber: Int = -1
        /** Which row surface is applied (current lap or not); null until first bind. */
        var styledAsCurrent: Boolean? = null
    }
    private val rowHolders = mutableListOf<ListRowHolder>()

    init {
        setBackgroundColor(FormTheme.OLED_BLACK)
        isClickable = true

        // ── LIST SURFACE ──
        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        headRow.addView(
            TextView(context).apply {
                text = "Laps"
                setTextColor(FormTheme.INK)
                textSize = 22f
                letterSpacing = -0.03f
                typeface = FormTheme.fontMedium
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        listTitleCount = TextView(context).apply {
            text = "TAP FOR DETAIL"
            setTextColor(FormTheme.DIM)
            textSize = 9.5f
            letterSpacing = 0.11f
            typeface = FormTheme.fontBold
        }
        headRow.addView(listTitleCount)
        listContainer.addView(headRow)

        // Column header row (#, TIME, KM, W, HR) matching RideScreen.tsx
        val colHead = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(2), dp(28), dp(6))
        }
        val cols = listOf("#" to 0.7f, "TIME" to 1.0f, "KM" to 0.9f, "W" to 0.9f, "HR" to 0.9f)
        cols.forEach { (label, weight) ->
            colHead.addView(
                TextView(context).apply {
                    text = label
                    setTextColor(FormTheme.DIM)
                    textSize = 9.5f
                    letterSpacing = 0.11f
                    typeface = FormTheme.fontBold
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            )
        }
        listContainer.addView(colHead)
        listContainer.addView(hairline())

        listScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            FormTheme.noOverscroll(this)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scrollInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        listRowsHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        emptyText = TextView(context).apply {
            text = "Laps appear as you ride.\nPress LAP to mark an interval or climb."
            setTextColor(FormTheme.DIM)
            textSize = 13.5f
            typeface = FormTheme.fontRegular
            setPadding(dp(16), dp(28), dp(16), dp(20))
            visibility = View.GONE
        }
        scrollInner.addView(listRowsHost)
        scrollInner.addView(emptyText)
        listScroll.addView(scrollInner)
        listContainer.addView(listScroll)

        // ── DETAIL SURFACE ──
        detailContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        val detailTopBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val backRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            isClickable = true
            isFocusable = true
            setPadding(0, 0, dp(12), 0)
            background = FormTheme.pressable(context, null, 8f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { backToList() }
        }
        backRow.addView(
            TextView(context).apply {
                text = "‹  All Laps"
                setTextColor(FormTheme.INK)
                textSize = 14f
                typeface = FormTheme.fontSemiBold
            }
        )
        detailBadgeText = TextView(context).apply {
            text = "LAP 1"
            setTextColor(FormTheme.INK)
            textSize = 10f
            letterSpacing = 0.10f
            typeface = FormTheme.fontBold
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 999f, 1f)
        }
        detailTopBar.addView(backRow)
        detailTopBar.addView(detailBadgeText)
        detailContainer.addView(detailTopBar)
        detailContainer.addView(hairline())

        detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            FormTheme.noOverscroll(this)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val detailBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
        }

        // Hero 2-col card (AVG POWER | WEIGHTED POWER)
        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 14f, 1f)
            setPadding(dp(4), dp(12), dp(4), dp(12))
        }
        heroLeftLabel = makeDetailLabel("AVG POWER")
        heroLeftValue = makeHeroValue("—")
        heroLeftSub = makeDetailSub("")
        heroRightLabel = makeDetailLabel("WEIGHTED POWER")
        heroRightValue = makeHeroValue("—")
        heroRightSub = makeDetailSub("")

        heroCard.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(2), dp(10), dp(2))
                addView(heroLeftLabel)
                addView(heroLeftValue)
                addView(heroLeftSub)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        heroCard.addView(verticalHairline())
        heroCard.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(2), dp(10), dp(2))
                addView(heroRightLabel)
                addView(heroRightValue)
                addView(heroRightSub)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        detailBody.addView(heroCard)
        detailBody.addView(spacer(dp(10)))

        // Full 2-col breakdown grid
        val statRows = listOf(
            listOf("moving" to "MOVING TIME", "elapsed" to "ELAPSED TIME"),
            listOf("distance" to "DISTANCE", "avgSpeed" to "AVG SPEED"),
            listOf("maxSpeed" to "MAX SPEED", "maxPower" to "MAX POWER"),
            listOf("avgHr" to "AVG HR", "maxHr" to "MAX HR"),
            listOf("avgCadence" to "AVG CADENCE", "maxCadence" to "MAX CADENCE"),
            listOf("ascent" to "ASCENT", "descent" to "DESCENT"),
            listOf("work" to "WORK", "intensity" to "INTENSITY")
        )
        val gridCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 14f, 1f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        statRows.forEachIndexed { rIdx, pair ->
            if (rIdx > 0) gridCard.addView(hairline())
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { cIdx, (key, label) ->
                if (cIdx > 0) row.addView(verticalHairline())
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(9), dp(10), dp(9))
                }
                val valView = TextView(context).apply {
                    text = "—"
                    setTextColor(FormTheme.INK)
                    textSize = 16.5f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(2), 0, 0)
                }
                detailStatValues[key] = valView
                cell.addView(makeDetailLabel(label))
                cell.addView(valView)
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            gridCard.addView(row)
        }
        detailBody.addView(gridCard)

        detailScroll.addView(detailBody)
        detailContainer.addView(detailScroll)

        // Prev / Next lap bar
        navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(8), dp(14), dp(10))
            setBackgroundColor(FormTheme.OLED_BLACK)
        }
        prevLapBtn = Button(context).apply {
            text = "‹  Prev Lap"
            isAllCaps = false
            stateListAnimator = null
            textSize = 13f
            typeface = FormTheme.fontSemiBold
            setTextColor(FormTheme.INK)
            background = FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 10f, 1f)
            minHeight = dp(42)
            minimumHeight = dp(42)
            setOnClickListener { stepSelectedLap(-1) }
        }
        nextLapBtn = Button(context).apply {
            text = "Next Lap  ›"
            isAllCaps = false
            stateListAnimator = null
            textSize = 13f
            typeface = FormTheme.fontSemiBold
            setTextColor(FormTheme.INK)
            background = FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 10f, 1f)
            minHeight = dp(42)
            minimumHeight = dp(42)
            setOnClickListener { stepSelectedLap(+1) }
        }
        navBar.addView(prevLapBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        navBar.addView(spacer(dp(8)))
        navBar.addView(nextLapBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        detailContainer.addView(navBar)

        addView(listContainer)
        addView(detailContainer)
    }

    fun update(items: List<LiveLapItem>, ftpWatts: Int) {
        // While paused or stopped the laps do not change: leave the rows as they are.
        if (items == latestItems && ftpWatts == this.ftpWatts) return
        latestItems = items
        this.ftpWatts = ftpWatts
        // Re-enter the current mode against the new data: a detail whose lap is gone becomes the list.
        setMode(mode)
    }

    fun isShowingDetail(): Boolean = mode is Mode.Detail

    fun backToList(): Boolean {
        if (mode !is Mode.Detail) return false
        setMode(Mode.List)
        return true
    }

    /** Forgets the previous ride entirely: back to an empty list, no lap selected. */
    fun resetSelection() {
        latestItems = emptyList()
        rowHolders.clear()
        listRowsHost.removeAllViews()
        listScroll.scrollTo(0, 0)
        setMode(Mode.List)
    }

    /**
     * The single transition. A detail is only entered for a lap that exists in [latestItems];
     * anything else lands on the list, so the mode and what is on screen cannot disagree.
     */
    private fun setMode(requested: Mode) {
        val previous = mode
        val detailItem = (requested as? Mode.Detail)?.let { want ->
            latestItems.firstOrNull { it.number == want.lapNumber }
        }
        val next = if (detailItem != null) requested else Mode.List
        mode = next

        if (detailItem != null) {
            listContainer.visibility = View.GONE
            detailContainer.visibility = View.VISIBLE
            if (previous != next) detailScroll.scrollTo(0, 0)
            bindDetail(detailItem)
        } else {
            detailContainer.visibility = View.GONE
            listContainer.visibility = View.VISIBLE
            bindList(latestItems)
        }
    }

    private fun stepSelectedLap(delta: Int) {
        val current = mode as? Mode.Detail ?: return
        val idx = latestItems.indexOfFirst { it.number == current.lapNumber }
        if (idx < 0) return
        val nextIdx = (idx + delta).coerceIn(0, latestItems.lastIndex)
        if (nextIdx != idx) setMode(Mode.Detail(latestItems[nextIdx].number))
    }

    private fun bindList(items: List<LiveLapItem>) {
        if (items.isEmpty()) {
            listTitleCount.text = "0 LAPS"
            listRowsHost.visibility = View.GONE
            emptyText.visibility = View.VISIBLE
            return
        }
        emptyText.visibility = View.GONE
        listRowsHost.visibility = View.VISIBLE
        listTitleCount.text = "${items.size} ${if (items.size == 1) "LAP" else "LAPS"} · TAP"

        // Reverse order so current live lap ("Now") is always pinned at the top
        val display = items.asReversed()
        if (rowHolders.size != display.size) {
            rowHolders.clear()
            listRowsHost.removeAllViews()
            display.forEachIndexed { idx, _ ->
                if (idx > 0) listRowsHost.addView(hairline())
                val holder = createRowHolder()
                rowHolders += holder
                listRowsHost.addView(holder.container)
            }
        }

        display.forEachIndexed { idx, item ->
            val holder = rowHolders[idx]
            val lap = item.lap
            if (holder.styledAsCurrent != item.isCurrent) {
                holder.styledAsCurrent = item.isCurrent
                holder.container.background = FormTheme.pressable(
                    context,
                    ColorDrawable(if (item.isCurrent) FormTheme.BTN_BG else FormTheme.OLED_BLACK)
                )
            }
            holder.lapNumber = item.number

            holder.numView.text = if (item.isCurrent) "Now" else item.number.toString()
            holder.numView.setTextColor(if (item.isCurrent) FormTheme.ACCENT else FormTheme.INK)
            holder.timeView.text = formatClock(lap.movingSec.roundToInt())
            holder.kmView.text = String.format(Locale.US, "%.2f", lap.distanceM / 1000.0)
            holder.pwrView.text = lap.avgPower?.toString() ?: "—"
            holder.hrView.text = lap.avgHr?.toString() ?: "—"

            val parts = mutableListOf<String>()
            parts += lap.avgCadence?.let { "$it rpm" } ?: "— rpm"
            parts += lap.avgSpeedMps?.let { String.format(Locale.US, "%.1f km/h", it * 3.6) } ?: "— km/h"
            parts += "+${lap.ascentM.roundToInt()} m"
            lap.normalizedPower?.let { parts += "NP $it W" }
            holder.subView.text = parts.joinToString(" · ")
        }
    }

    private fun createRowHolder(): ListRowHolder {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(11), dp(14), dp(11))
            isClickable = true
            isFocusable = true
        }
        val leftCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val topLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val numView = makeRowCell(0.7f, FormTheme.fontBold)
        val timeView = makeRowCell(1.0f, FormTheme.fontMedium)
        val kmView = makeRowCell(0.9f, FormTheme.fontMedium)
        val pwrView = makeRowCell(0.9f, FormTheme.fontMedium)
        val hrView = makeRowCell(0.9f, FormTheme.fontMedium)
        topLine.addView(numView)
        topLine.addView(timeView)
        topLine.addView(kmView)
        topLine.addView(pwrView)
        topLine.addView(hrView)

        val subView = TextView(context).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 11.5f
            typeface = FormTheme.fontRegular
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        leftCol.addView(topLine)
        leftCol.addView(subView)
        row.addView(leftCol)

        row.addView(
            TextView(context).apply {
                text = "›"
                setTextColor(FormTheme.DIM)
                textSize = 18f
                typeface = FormTheme.fontRegular
                setPadding(dp(6), 0, 0, 0)
            }
        )

        val holder = ListRowHolder(row, numView, timeView, kmView, pwrView, hrView, subView)
        row.setOnClickListener { setMode(Mode.Detail(holder.lapNumber)) }
        return holder
    }

    private fun bindDetail(item: LiveLapItem) {
        val lap = item.lap
        if (item.isCurrent) {
            detailBadgeText.text = "CURRENT · LAP ${item.number}"
            detailBadgeText.setTextColor(FormTheme.ACCENT)
            detailBadgeText.background = FormTheme.surfaceDrawable(
                context, FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, 999f, 1f
            )
        } else {
            detailBadgeText.text = "LAP ${item.number}"
            detailBadgeText.setTextColor(FormTheme.INK)
            detailBadgeText.background = FormTheme.surfaceDrawable(
                context, FormTheme.PANEL, FormTheme.LINE, 999f, 1f
            )
        }

        // Hero slot: emphasize AVG POWER + WEIGHTED POWER when power exists, otherwise AVG SPEED + MOVING TIME
        if (lap.avgPower != null || lap.normalizedPower != null) {
            heroLeftLabel.text = "AVG POWER"
            heroLeftValue.text = lap.avgPower?.let { "$it W" } ?: "—"
            heroLeftSub.text = if (lap.avgPower != null && ftpWatts > 0) {
                "${((lap.avgPower * 100.0) / ftpWatts).roundToInt()}% FTP"
            } else ""

            heroRightLabel.text = "WEIGHTED POWER"
            heroRightValue.text = lap.normalizedPower?.let { "$it W" } ?: "—"
            heroRightSub.text = if (lap.normalizedPower != null && ftpWatts > 0) {
                String.format(Locale.US, "IF %.2f", lap.normalizedPower.toDouble() / ftpWatts)
            } else ""
        } else {
            heroLeftLabel.text = "AVG SPEED"
            heroLeftValue.text = lap.avgSpeedMps?.let { String.format(Locale.US, "%.1f km/h", it * 3.6) } ?: "—"
            heroLeftSub.text = String.format(Locale.US, "%.2f km", lap.distanceM / 1000.0)

            heroRightLabel.text = "MOVING TIME"
            heroRightValue.text = formatClock(lap.movingSec.roundToInt())
            heroRightSub.text = lap.avgHr?.let { "$it bpm avg" } ?: ""
        }

        detailStatValues["moving"]?.text = formatClock(lap.movingSec.roundToInt())
        detailStatValues["elapsed"]?.text = formatClock(lap.elapsedSec.roundToInt())
        detailStatValues["distance"]?.text = String.format(Locale.US, "%.2f km", lap.distanceM / 1000.0)
        detailStatValues["avgSpeed"]?.text = lap.avgSpeedMps?.let { String.format(Locale.US, "%.1f km/h", it * 3.6) } ?: "—"
        detailStatValues["maxSpeed"]?.text = lap.maxSpeedMps?.let { String.format(Locale.US, "%.1f km/h", it * 3.6) } ?: "—"
        detailStatValues["maxPower"]?.text = lap.maxPower?.let { "$it W" } ?: "—"
        detailStatValues["avgHr"]?.text = lap.avgHr?.let { "$it bpm" } ?: "—"
        detailStatValues["maxHr"]?.text = lap.maxHr?.let { "$it bpm" } ?: "—"
        detailStatValues["avgCadence"]?.text = lap.avgCadence?.let { "$it rpm" } ?: "—"
        detailStatValues["maxCadence"]?.text = lap.maxCadence?.let { "$it rpm" } ?: "—"
        detailStatValues["ascent"]?.text = "+${lap.ascentM.roundToInt()} m"
        val descent = lap.descentM.roundToInt()
        detailStatValues["descent"]?.text = if (descent > 0) "-$descent m" else "0 m"
        detailStatValues["work"]?.text = lap.workJoules?.let { "${(it / 1000.0).roundToInt()} kJ" } ?: "—"
        detailStatValues["intensity"]?.text = if (lap.normalizedPower != null && ftpWatts > 0) {
            String.format(Locale.US, "%.2f", lap.normalizedPower.toDouble() / ftpWatts)
        } else "—"

        val idx = latestItems.indexOfFirst { it.number == item.number }
        val hasMulti = latestItems.size > 1 && idx >= 0
        navBar.visibility = if (hasMulti) View.VISIBLE else View.GONE
        if (hasMulti) {
            val hasPrev = idx > 0
            val hasNext = idx < latestItems.lastIndex
            prevLapBtn.isEnabled = hasPrev
            prevLapBtn.alpha = if (hasPrev) 1f else 0.35f
            nextLapBtn.isEnabled = hasNext
            nextLapBtn.alpha = if (hasNext) 1f else 0.35f
        }
    }

    private fun makeRowCell(weight: Float, tf: android.graphics.Typeface): TextView = TextView(context).apply {
        setTextColor(FormTheme.INK)
        textSize = 15.5f
        typeface = tf
        fontFeatureSettings = "tnum"
        maxLines = 1
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
    }

    private fun makeDetailLabel(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(FormTheme.DIM)
        textSize = 9.5f
        letterSpacing = 0.09f
        typeface = FormTheme.fontBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun makeHeroValue(initial: String): TextView = TextView(context).apply {
        text = initial
        setTextColor(FormTheme.INK)
        textSize = 24f
        letterSpacing = -0.02f
        typeface = FormTheme.fontBold
        fontFeatureSettings = "tnum"
        setPadding(0, dp(3), 0, 0)
    }

    private fun makeDetailSub(initial: String): TextView = TextView(context).apply {
        text = initial
        setTextColor(FormTheme.ACCENT)
        textSize = 11.5f
        typeface = FormTheme.fontSemiBold
        fontFeatureSettings = "tnum"
        setPadding(0, dp(2), 0, 0)
    }

    private fun formatClock(sec: Int): String {
        val s = sec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val rem = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, rem)
        else String.format(Locale.US, "%d:%02d", m, rem)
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
