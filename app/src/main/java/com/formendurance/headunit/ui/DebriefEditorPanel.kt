package com.formendurance.headunit.ui

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.formendurance.headunit.model.RideDebrief

/**
 * Shared Form Endurance Steel subjective feedback panel used in both PostRideSummaryView
 * and ActivitiesScreenView (matching form-mobile GymScreen RPE 1–10 + FitnessFeedbackScreen Debrief):
 *  - Effort 1..10 pills
 *  - What happened? 6 FitnessOutcome pills
 *  - Discomfort 3-way selector (No discomfort / Discomfort / Not set)
 *  - Optional note
 */
class DebriefEditorPanel(context: Context) : LinearLayout(context) {

    companion object {
        val OUTCOMES: List<Pair<String, String>> = listOf(
            "completed" to "Completed as planned",
            "too_hard" to "Too hard",
            "time_limited" to "Ran out of time",
            "changed" to "Changed deliberately",
            "device_issue" to "Device issue",
            "stopped" to "Stopped"
        )

        /**
         * Label for a saved outcome. No outcome reads "Not recorded"; a key this build does not
         * know (set from a newer phone app) is shown as written instead of as "Completed".
         */
        fun outcomeLabel(key: String?): String =
            OUTCOMES.firstOrNull { it.first == key }?.second
                ?: key?.takeIf { it.isNotBlank() }?.replace('_', ' ')?.replaceFirstChar { it.uppercase() }
                ?: "Not recorded"
    }

    private var effort: Int? = null
    private var outcome: String? = null
    /** The three-way discomfort choice; [saved] is what RideDebrief stores (null = not set). */
    private enum class Discomfort(val label: String, val saved: Boolean?) {
        NONE("No discomfort", false),
        SOME("Discomfort", true),
        NOT_SET("Not set", null);

        companion object {
            fun fromSaved(value: Boolean?): Discomfort = values().first { it.saved == value }
        }
    }

    private var discomfort: Discomfort = Discomfort.NOT_SET

    private val effortBtns = linkedMapOf<Int, TextView>()
    private val outcomeBtns = linkedMapOf<String, TextView>()
    private val discomfortBtns = linkedMapOf<Discomfort, TextView>()
    private val noteInput: EditText

    init {
        orientation = VERTICAL
        background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f, 1f)
        setPadding(dp(14), dp(14), dp(14), dp(14))

        addView(sectionTitle("HOW DID IT FEEL?"))
        addView(spacer(dp(8)))

        // 1. Effort (1..10) in 2 rows of 5 large gloved pills
        addView(subLabel("EFFORT · 1 EASY TO 10 MAXIMAL"))
        addView(spacer(dp(6)))
        for (rowStart in listOf(1, 6)) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
            }
            for (v in rowStart until rowStart + 5) {
                if (v > rowStart) row.addView(spacer(dp(6)))
                val btn = makePill(v.toString(), minH = 42, center = true) {
                    effort = if (effort == v) null else v
                    refreshSelections()
                }
                effortBtns[v] = btn
                row.addView(btn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(row)
            if (rowStart == 1) addView(spacer(dp(6)))
        }

        addView(spacer(dp(14)))

        // 2. Outcome (2-col grid of Form's 6 outcomes)
        addView(subLabel("WHAT HAPPENED?"))
        addView(spacer(dp(6)))
        for (i in OUTCOMES.indices step 2) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (col in 0..1) {
                if (col > 0) row.addView(spacer(dp(8)))
                val (key, label) = OUTCOMES[i + col]
                val btn = makePill(label, minH = 42, center = true) {
                    outcome = if (outcome == key) null else key
                    refreshSelections()
                }
                outcomeBtns[key] = btn
                row.addView(btn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(row)
            if (i + 2 < OUTCOMES.size) addView(spacer(dp(6)))
        }

        addView(spacer(dp(14)))

        // 3. Discomfort (3-way row)
        addView(subLabel("DISCOMFORT"))
        addView(spacer(dp(6)))
        val discRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        Discomfort.values().forEachIndexed { idx, choice ->
            if (idx > 0) discRow.addView(spacer(dp(6)))
            val btn = makePill(choice.label, minH = 40, center = true) {
                discomfort = choice
                refreshSelections()
            }
            discomfortBtns[choice] = btn
            discRow.addView(btn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(discRow)

        addView(spacer(dp(14)))

        // 4. Optional note
        addView(subLabel("NOTE (OPTIONAL)"))
        addView(spacer(dp(6)))
        noteInput = EditText(context).apply {
            hint = "How did the legs feel? Any notes…"
            setHintTextColor(FormTheme.DIM)
            setTextColor(FormTheme.INK)
            textSize = 13.5f
            typeface = FormTheme.fontRegular
            background = FormTheme.surfaceDrawable(context, FormTheme.BTN_BG, FormTheme.LINE, 12f, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(InputFilter.LengthFilter(1000))
            FormTheme.styleInput(this)
        }
        addView(noteInput, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        refreshSelections()
    }

    fun setDebrief(debrief: RideDebrief?) {
        effort = debrief?.effort
        outcome = debrief?.outcome
        discomfort = Discomfort.fromSaved(debrief?.discomfort)
        noteInput.setText(debrief?.note ?: "")
        refreshSelections()
    }

    fun readDebrief(): RideDebrief {
        val rawNote = noteInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.take(1000)
        // The outcome is only what the rider picked. It is never filled in for them.
        return RideDebrief(
            effort = effort,
            outcome = outcome,
            discomfort = discomfort.saved,
            note = rawNote
        )
    }

    private fun refreshSelections() {
        for ((v, btn) in effortBtns) {
            stylePill(btn, selected = effort == v)
        }
        for ((key, btn) in outcomeBtns) {
            stylePill(btn, selected = outcome == key)
        }
        for ((choice, btn) in discomfortBtns) {
            stylePill(btn, selected = discomfort == choice, warnAccent = choice == Discomfort.SOME)
        }
    }

    private fun stylePill(btn: TextView, selected: Boolean, warnAccent: Boolean = false) {
        if (selected) {
            val fill = if (warnAccent) FormTheme.DANGER_BG else FormTheme.WHITE
            val stroke = if (warnAccent) FormTheme.DANGER_TEXT else FormTheme.WHITE
            val fg = if (warnAccent) FormTheme.DANGER_TEXT else FormTheme.BLACK
            btn.setTextColor(fg)
            btn.typeface = FormTheme.fontBold
            btn.background = FormTheme.pressableSurface(context, fill, stroke, 12f, 1f)
        } else {
            btn.setTextColor(FormTheme.INK)
            btn.typeface = FormTheme.fontSemiBold
            btn.background = FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 12f, 1f)
        }
    }

    private fun makePill(text: String, minH: Int, center: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 12f
            minHeight = dp(minH)
            gravity = if (center) Gravity.CENTER else Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun sectionTitle(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(FormTheme.MUTED)
        textSize = 10f
        letterSpacing = 0.12f
        typeface = FormTheme.fontBold
    }

    private fun subLabel(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(FormTheme.DIM)
        textSize = 9.5f
        letterSpacing = 0.09f
        typeface = FormTheme.fontBold
    }

    private fun spacer(px: Int): View = View(context).apply {
        layoutParams = LayoutParams(px, px)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
