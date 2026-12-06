package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.model.PendingRideSummary
import com.formendurance.headunit.model.RideDebrief
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 1:1 Form Steel Post-Ride Summary, Debrief & Discard view matching form-mobile RideScreen.tsx (`Summary`)
 * + FitnessFeedbackScreen (`Debrief`):
 *  - `← Keep riding` back row (never ends ride until user explicitly chooses Save or Discard)
 *  - `RIDE COMPLETE` + distance & clock headline + stopped / elevation hints
 *  - 2-column summary grid (Avg Speed, Max Speed, Avg Power, Weighted Power, Load, Intensity, Avg HR, Avg Cadence, Work, Max Power, Elevation)
 *  - Optional laps table if > 1 lap
 *  - Editable ride name + "How did it feel?" (1–10 effort, outcome, discomfort, note)
 *  - Short-ride warning (< 60s or < 100m)
 *  - Prominent `Save to Form` primary CTA and inline-confirmed `Discard ride` button
 */
class PostRideSummaryView(
    context: Context,
    private val onKeepRiding: () -> Unit,
    private val onSaveRide: (name: String, subtype: String, debrief: RideDebrief) -> Unit,
    private val onDiscardRide: () -> Unit
) : FrameLayout(context) {

    private val body: LinearLayout
    private var nameInput: EditText? = null
    private var debriefPanel: DebriefEditorPanel? = null

    init {
        setBackgroundColor(FormTheme.GROUND)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(28))
        }
        scroll.addView(body)
        addView(scroll)
    }

    fun bind(summary: PendingRideSummary) {
        body.removeAllViews()
        val totals = summary.totals
        val movingS = totals.movingSec.roundToInt()
        val elapsedS = totals.elapsedSec.roundToInt()
        val stoppedS = (elapsedS - movingS).coerceAtLeast(0)
        val tooShort = movingS < 60 || totals.distanceM < 100.0

        // 1. Back / Keep riding row
        val backRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            isClickable = true
            isFocusable = true
            setOnClickListener { onKeepRiding() }
        }
        backRow.addView(
            TextView(context).apply {
                text = "‹  Keep riding"
                setTextColor(FormTheme.MUTED)
                textSize = 14f
                typeface = FormTheme.fontSemiBold
            }
        )
        body.addView(backRow)
        body.addView(spacer(dp(6)))

        // 2. Eyebrow & headline
        body.addView(
            TextView(context).apply {
                text = "RIDE COMPLETE"
                setTextColor(FormTheme.DIM)
                textSize = 10.5f
                letterSpacing = 0.14f
                typeface = FormTheme.fontBold
            }
        )
        body.addView(
            TextView(context).apply {
                text = String.format(
                    Locale.US,
                    "%.1f km in %s",
                    totals.distanceM / 1000.0,
                    formatClock(movingS)
                )
                setTextColor(FormTheme.INK)
                textSize = 27f
                letterSpacing = -0.04f
                typeface = FormTheme.fontBold
                fontFeatureSettings = "tnum"
                setPadding(0, dp(4), 0, dp(2))
            }
        )

        val hints = mutableListOf<String>()
        if (stoppedS >= 60) hints += "${formatClock(stoppedS)} stopped, not counted"
        if (totals.ascentM >= 1.0) hints += "${totals.ascentM.roundToInt()} m climbed"
        if (hints.isNotEmpty()) {
            body.addView(
                TextView(context).apply {
                    text = hints.joinToString(" · ")
                    setTextColor(FormTheme.MUTED)
                    textSize = 12.5f
                    typeface = FormTheme.fontRegular
                    setPadding(0, dp(2), 0, dp(4))
                }
            )
        }

        body.addView(spacer(dp(12)))

        // 3. 2-column summary stat grid (exact mirror of RideScreen.tsx Summary)
        val stats = listOf(
            "AVG SPEED" to formatSpeed(totals.avgSpeedMps),
            "MAX SPEED" to formatSpeed(totals.maxSpeedMps),
            "AVG POWER" to (totals.avgPower?.let { "$it W" } ?: "—"),
            "WEIGHTED POWER" to (totals.normalizedPower?.let { "$it W" } ?: "—"),
            "LOAD" to (totals.trainingStress?.let { it.roundToInt().toString() } ?: "—"),
            "INTENSITY" to (totals.intensityFactor?.let { String.format(Locale.US, "%.2f", it) } ?: "—"),
            "AVG HR" to (totals.avgHr?.let { "$it bpm" } ?: "—"),
            "AVG CADENCE" to (totals.avgCadence?.let { "$it rpm" } ?: "—"),
            "WORK" to (totals.workJoules?.let { "${(it / 1000.0).roundToInt()} kJ" } ?: "—"),
            "MAX POWER" to (totals.maxPower?.let { "$it W" } ?: "—")
        )
        val gridCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        for (i in stats.indices step 2) {
            if (i > 0) gridCard.addView(hairline())
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(makeStatCell(stats[i].first, stats[i].second), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(verticalHairline())
            row.addView(makeStatCell(stats[i + 1].first, stats[i + 1].second), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            gridCard.addView(row)
        }
        body.addView(gridCard)

        // 4. Laps panel if > 1 lap
        if (summary.laps.size > 1) {
            body.addView(spacer(dp(12)))
            val lapPanel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            lapPanel.addView(makeLapRow("LAP", "TIME", "KM", "KM/H", "W", "HR", isHeader = true))
            summary.laps.forEachIndexed { idx, lap ->
                lapPanel.addView(hairline())
                lapPanel.addView(
                    makeLapRow(
                        (idx + 1).toString(),
                        formatClock(lap.movingSec.roundToInt()),
                        String.format(Locale.US, "%.2f", lap.distanceM / 1000.0),
                        lap.avgSpeedMps?.let { String.format(Locale.US, "%.1f", it * 3.6) } ?: "—",
                        lap.avgPower?.toString() ?: "—",
                        lap.avgHr?.toString() ?: "—",
                        isHeader = false
                    )
                )
            }
            body.addView(lapPanel)
        }

        body.addView(spacer(dp(14)))

        // 5. Name input
        body.addView(
            TextView(context).apply {
                text = "NAME"
                setTextColor(FormTheme.DIM)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
                setPadding(0, 0, 0, dp(6))
            }
        )
        val editName = EditText(context).apply {
            setText(summary.defaultName)
            hint = summary.defaultName
            setHintTextColor(FormTheme.DIM)
            setTextColor(FormTheme.INK)
            textSize = 15f
            typeface = FormTheme.fontMedium
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 12f, 1f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(InputFilter.LengthFilter(120))
        }
        nameInput = editName
        body.addView(editName, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        body.addView(spacer(dp(14)))

        // 5b. Ride type selector (Road / Gravel / Mountain / Time trial / Indoor)
        val typeCards = RideTypeCardsView(context).apply {
            setSelected(summary.subtype)
        }
        body.addView(typeCards)

        body.addView(spacer(dp(14)))

        // 6. How did it feel? (Effort 1–10 + Outcome + Discomfort + Note)
        val panel = DebriefEditorPanel(context)
        debriefPanel = panel
        body.addView(panel)

        if (tooShort) {
            body.addView(spacer(dp(12)))
            body.addView(
                TextView(context).apply {
                    text = "This ride is under a minute or 100 m. Discard it unless you meant to record it."
                    setTextColor(FormTheme.WARN_AMBER)
                    textSize = 12.5f
                    typeface = FormTheme.fontMedium
                }
            )
        }

        body.addView(spacer(dp(16)))

        // 7. Primary Save button (White pill)
        val saveBtn = Button(context).apply {
            text = "Save to Form"
            isAllCaps = false
            stateListAnimator = null
            textSize = 16.5f
            typeface = FormTheme.fontBold
            setTextColor(FormTheme.BLACK)
            background = FormTheme.surfaceDrawable(context, FormTheme.WHITE, FormTheme.WHITE, 14f, 0f)
            minHeight = dp(56)
            minimumHeight = dp(56)
            setOnClickListener {
                val chosenName = editName.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: summary.defaultName
                onSaveRide(chosenName, typeCards.getSelected().key, panel.readDebrief())
            }
        }
        body.addView(saveBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)))

        body.addView(spacer(dp(12)))

        // 8. Prominent Discard section with inline 2-step confirmation (matching RideScreen.tsx)
        val discardTrigger = Button(context).apply {
            text = "Discard ride"
            isAllCaps = false
            stateListAnimator = null
            textSize = 14.5f
            typeface = FormTheme.fontSemiBold
            setTextColor(FormTheme.DANGER_TEXT)
            background = FormTheme.surfaceDrawable(context, FormTheme.DANGER_BG, FormTheme.DANGER_BORDER, 14f, 1f)
            minHeight = dp(48)
            minimumHeight = dp(48)
        }

        val confirmBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.DANGER_BG, FormTheme.DANGER_BORDER, 14f, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        confirmBox.addView(
            TextView(context).apply {
                text = "Discard this ride? It can’t be recovered."
                setTextColor(FormTheme.DANGER_TEXT)
                textSize = 13.5f
                typeface = FormTheme.fontSemiBold
            }
        )
        confirmBox.addView(spacer(dp(10)))
        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val keepBtn = Button(context).apply {
            text = "Keep it"
            isAllCaps = false
            stateListAnimator = null
            textSize = 14f
            typeface = FormTheme.fontSemiBold
            setTextColor(FormTheme.INK)
            background = FormTheme.surfaceDrawable(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 12f, 1f)
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener {
                confirmBox.visibility = View.GONE
                discardTrigger.visibility = View.VISIBLE
            }
        }
        val confirmDiscardBtn = Button(context).apply {
            text = "Discard"
            isAllCaps = false
            stateListAnimator = null
            textSize = 14f
            typeface = FormTheme.fontBold
            setTextColor(Color.WHITE)
            background = FormTheme.surfaceDrawable(context, FormTheme.ALERT_RED, FormTheme.ALERT_RED, 12f, 0f)
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener {
                confirmBox.visibility = View.GONE
                onDiscardRide()
            }
        }
        btnRow.addView(keepBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        btnRow.addView(spacer(dp(8)))
        btnRow.addView(confirmDiscardBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        confirmBox.addView(btnRow)

        discardTrigger.setOnClickListener {
            discardTrigger.visibility = View.GONE
            confirmBox.visibility = View.VISIBLE
        }

        body.addView(discardTrigger, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        body.addView(confirmBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun makeStatCell(label: String, value: String): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(
            TextView(context).apply {
                text = label
                setTextColor(FormTheme.DIM)
                textSize = 9.5f
                letterSpacing = 0.09f
                typeface = FormTheme.fontBold
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        addView(
            TextView(context).apply {
                text = value
                setTextColor(FormTheme.INK)
                textSize = 17.5f
                typeface = FormTheme.fontSemiBold
                fontFeatureSettings = "tnum"
                setPadding(0, dp(3), 0, 0)
            }
        )
    }

    private fun makeLapRow(
        c1: String, c2: String, c3: String, c4: String, c5: String, c6: String,
        isHeader: Boolean
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val color = if (isHeader) FormTheme.DIM else FormTheme.INK
        val tf = if (isHeader) FormTheme.fontBold else FormTheme.fontMedium
        val sz = if (isHeader) 9.5f else 12.5f
        for (cellText in listOf(c1, c2, c3, c4, c5, c6)) {
            row.addView(
                TextView(context).apply {
                    text = cellText
                    setTextColor(color)
                    textSize = sz
                    typeface = tf
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        return row
    }

    private fun formatSpeed(mps: Double?): String =
        if (mps == null || mps <= 0.0) "—" else String.format(Locale.US, "%.1f km/h", mps * 3.6)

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
