package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen yes/no question: a dim scrim with a bottom card and two big buttons. Used when a
 * phone the unit has not met asks to connect ("Allow this phone?") and when the rider seems to be
 * riding without recording ("Forgot to start?"). Add it on top
 * of the other overlays; it takes every touch while it is open so nothing behind it is pressed
 * by accident, and it only closes when the rider chooses (or [dismiss] is called because the
 * phone went away).
 */
class PhoneApprovalView(context: Context) : FrameLayout(context) {

    /** What the overlay is doing. The one value everything on screen is drawn from. */
    private sealed class State {
        object Hidden : State()
        class Asking(val question: Question, val decide: (Boolean) -> Unit) : State()
    }

    /** The words on the card. */
    data class Question(
        val eyebrow: String,
        val title: String,
        val subject: String,
        val detail: String,
        val yes: String,
        val no: String
    )

    private var state: State = State.Hidden

    /** A question is on screen. */
    val isAsking: Boolean get() = state is State.Asking

    private val eyebrowText: TextView
    private val titleText: TextView
    private val detailText: TextView
    private val nameText: TextView
    private val allowButton: Button
    private val refuseButton: Button

    init {
        setBackgroundColor(FormTheme.SHEET_SCRIM)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        isClickable = true
        isFocusable = true

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(FormTheme.PANEL)
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(1), FormTheme.LINE)
            }
            setPadding(dp(20), dp(22), dp(20), dp(20))
            isClickable = true
            isFocusable = true
        }

        eyebrowText = TextView(context).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 10f
            letterSpacing = 0.12f
            typeface = FormTheme.fontBold
        }
        card.addView(eyebrowText)
        titleText = TextView(context).apply {
            setTextColor(FormTheme.INK)
            textSize = 24f
            typeface = FormTheme.fontBold
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(titleText)
        nameText = TextView(context).apply {
            setTextColor(FormTheme.INK)
            textSize = 18f
            typeface = FormTheme.fontSemiBold
            maxLines = 2
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(nameText)
        detailText = TextView(context).apply {
            setTextColor(FormTheme.MUTED)
            textSize = 14f
            typeface = FormTheme.fontRegular
            setPadding(0, dp(6), 0, dp(18))
        }
        card.addView(detailText)

        allowButton = Button(context).apply {
            isAllCaps = false
            setTextColor(FormTheme.BLACK)
            textSize = 17f
            typeface = FormTheme.fontBold
            stateListAnimator = null
            background = FormTheme.pressableSurface(context, FormTheme.CTA_BG, null, 14f, 0f)
            minHeight = dp(54)
            minimumHeight = dp(54)
            setOnClickListener { choose(true) }
        }
        refuseButton = Button(context).apply {
            isAllCaps = false
            setTextColor(FormTheme.INK)
            textSize = 16f
            typeface = FormTheme.fontSemiBold
            stateListAnimator = null
            background = FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 14f, 1f)
            minHeight = dp(54)
            minimumHeight = dp(54)
            setOnClickListener { choose(false) }
        }
        card.addView(allowButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)))
        card.addView(
            refuseButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(10) }
        )

        addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        render()
    }

    /** Opens the phone question. [decide] is called once, with the rider's answer, then the card closes. */
    fun show(phoneName: String, decide: (Boolean) -> Unit) = ask(
        Question(
            eyebrow = "PHONE REQUEST",
            title = "Allow this phone?",
            subject = phoneName,
            detail = "It will be able to read your rides and change your settings.",
            yes = "Allow",
            no = "Not this phone"
        ),
        decide
    )

    /** Opens any question. [decide] is called once, with the rider's answer, then the card closes. */
    fun ask(question: Question, decide: (Boolean) -> Unit) {
        state = State.Asking(question, decide)
        render()
    }

    /** Closes the card without answering, for when the phone has already gone. */
    fun dismiss() {
        state = State.Hidden
        render()
    }

    private fun choose(allow: Boolean) {
        val asking = state as? State.Asking ?: return
        // Close first: a second tap on the same card must not answer twice.
        state = State.Hidden
        render()
        asking.decide(allow)
    }

    /** Draws [state]; the only place the card's contents and visibility are set. */
    private fun render() {
        when (val s = state) {
            is State.Hidden -> visibility = View.GONE
            is State.Asking -> {
                val q = s.question
                eyebrowText.text = q.eyebrow
                titleText.text = q.title
                nameText.text = q.subject
                detailText.text = q.detail
                allowButton.text = q.yes
                refuseButton.text = q.no
                visibility = View.VISIBLE
                bringToFront()
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
