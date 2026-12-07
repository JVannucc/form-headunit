package com.formendurance.headunit.ui

import android.content.Context
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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

    private val scroll: ScrollView
    private val body: LinearLayout
    private var nameInput: EditText? = null
    private var typeCards: RideTypeCardsView? = null
    private var debriefPanel: DebriefEditorPanel? = null
    private var discardTrigger: View? = null
    private var discardConfirmBox: View? = null

    /** The ride the views were last built for; null once it has been saved or discarded. */
    private var boundSummary: PendingRideSummary? = null

    /**
     * What the rider has entered for a ride that is not saved yet. "Keep riding" and the next
     * [bind] for the same ride (same start time) carry it over instead of starting blank.
     * [name] is null while the rider has left the suggested name alone.
     */
    private data class Draft(
        val rideStartMs: Long,
        val name: String?,
        val subtype: String,
        val debrief: RideDebrief
    )
    private var draft: Draft? = null

    /** Inline two-step discard. [setDiscardStep] is the only place this changes. */
    private enum class DiscardStep { IDLE, CONFIRMING }
    private var discardStep = DiscardStep.IDLE

    init {
        setBackgroundColor(FormTheme.GROUND)
        scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            FormTheme.noOverscroll(this)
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
        // Keep whatever the rider already entered for this same ride before the views are rebuilt.
        captureDraft()
        val carried = draft?.takeIf { it.rideStartMs == summary.startedAtMs }
        draft = carried
        boundSummary = summary

        body.removeAllViews()
        scroll.scrollTo(0, 0)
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
            background = FormTheme.pressable(context, null, 8f)
            setOnClickListener {
                captureDraft()
                hideKeyboard()
                onKeepRiding()
            }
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

        if (summary.brickRunMinutes != null || summary.brickRunName != null) {
            val nextRun = when {
                summary.brickRunMinutes != null && !summary.brickRunName.isNullOrBlank() ->
                    "Next: ${summary.brickRunMinutes}m run · ${summary.brickRunName} on Form Mobile"
                summary.brickRunMinutes != null ->
                    "Next: ${summary.brickRunMinutes}m off-the-bike run on Form Mobile"
                else ->
                    "Next: ${summary.brickRunName} on Form Mobile"
            }
            val brickBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = FormTheme.surfaceDrawable(context, FormTheme.ELEVATED, FormTheme.LINE, 12f)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(TextView(context).apply {
                    text = "BRICK · BIKE LEG COMPLETE"
                    setTextColor(FormTheme.ACCENT)
                    textSize = 10f
                    letterSpacing = 0.14f
                    typeface = FormTheme.fontBold
                })
                addView(TextView(context).apply {
                    text = nextRun
                    setTextColor(FormTheme.INK_SOFT)
                    textSize = 12.5f
                    typeface = FormTheme.fontMedium
                    setPadding(0, dp(3), 0, 0)
                })
            }
            body.addView(brickBox)
            body.addView(spacer(dp(12)))
        }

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
            setText(carried?.name ?: summary.defaultName)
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
            FormTheme.styleInput(this)
        }
        nameInput = editName
        body.addView(editName, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        body.addView(spacer(dp(14)))

        // 5b. Ride type selector (Road / Gravel / Mountain / Time trial / Indoor)
        val typeCards = RideTypeCardsView(context).apply {
            setSelected(carried?.subtype ?: summary.subtype)
        }
        this.typeCards = typeCards
        body.addView(typeCards)

        body.addView(spacer(dp(14)))

        // 6. How did it feel? (Effort 1–10 + Outcome + Discomfort + Note)
        val panel = DebriefEditorPanel(context)
        if (carried != null) panel.setDebrief(carried.debrief)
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
            background = FormTheme.pressableSurface(context, FormTheme.WHITE, FormTheme.WHITE, 14f, 0f)
            minHeight = dp(56)
            minimumHeight = dp(56)
            setOnClickListener {
                val chosenName = editName.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: summary.defaultName
                val chosenType = typeCards.getSelected().key
                val debrief = panel.readDebrief()
                hideKeyboard()
                forgetRide()
                onSaveRide(chosenName, chosenType, debrief)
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
            background = FormTheme.pressableSurface(context, FormTheme.DANGER_BG, FormTheme.DANGER_BORDER, 14f, 1f)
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
            background = FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 12f, 1f)
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener { setDiscardStep(DiscardStep.IDLE) }
        }
        val confirmDiscardBtn = Button(context).apply {
            text = "Discard"
            isAllCaps = false
            stateListAnimator = null
            textSize = 14f
            typeface = FormTheme.fontBold
            setTextColor(FormTheme.WHITE)
            background = FormTheme.pressableSurface(context, FormTheme.ALERT_RED, FormTheme.ALERT_RED, 12f, 0f)
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener {
                hideKeyboard()
                forgetRide()
                setDiscardStep(DiscardStep.IDLE)
                onDiscardRide()
            }
        }
        btnRow.addView(keepBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        btnRow.addView(spacer(dp(8)))
        btnRow.addView(confirmDiscardBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        confirmBox.addView(btnRow)

        discardTrigger.setOnClickListener { setDiscardStep(DiscardStep.CONFIRMING) }

        body.addView(discardTrigger, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        body.addView(confirmBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        this.discardTrigger = discardTrigger
        this.discardConfirmBox = confirmBox
        setDiscardStep(DiscardStep.IDLE)
    }

    private fun setDiscardStep(step: DiscardStep) {
        discardStep = step
        discardTrigger?.visibility = if (step == DiscardStep.IDLE) View.VISIBLE else View.GONE
        discardConfirmBox?.visibility = if (step == DiscardStep.CONFIRMING) View.VISIBLE else View.GONE
    }

    /** Reads the rider's entries out of the live views into [draft], for the ride they belong to. */
    private fun captureDraft() {
        val summary = boundSummary ?: return
        val cards = typeCards ?: return
        val panel = debriefPanel ?: return
        val typedName = nameInput?.text?.toString()
        draft = Draft(
            rideStartMs = summary.startedAtMs,
            name = typedName?.takeIf { it != summary.defaultName },
            subtype = cards.getSelected().key,
            debrief = panel.readDebrief()
        )
    }

    /** The ride is saved or discarded: nothing of it may leak into the next summary. */
    private fun forgetRide() {
        draft = null
        boundSummary = null
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        // Whichever field has focus (name or the debrief note) lets go, so the keyboard does not
        // come back when this view is shown again.
        findFocus()?.clearFocus()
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
