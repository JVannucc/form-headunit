package com.formendurance.headunit.ui

import android.content.Context
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The on-screen keyboard, drawn in the Form look so the stock one never has to appear on the
 * kiosk. It knows nothing about text fields: it only reports what was pressed through [Listener].
 *
 * What it shows is one value, [layout], changed in [setLayout]; every key label and key colour is
 * derived from it in [render].
 */
class FormKeyboardView(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onText(text: String)
        fun onBackspace()
        fun onAction()
    }

    /** OFF: lower case. ONCE: the next letter only. LOCKED: caps lock. */
    enum class Shift { OFF, ONCE, LOCKED }

    /** What the bottom-right key does: finish a single-line field, or start a new line. */
    enum class ActionKind { DONE, NEW_LINE }

    sealed class Layout {
        data class Letters(val shift: Shift) : Layout()
        object Symbols : Layout()
    }

    var listener: Listener? = null

    private var layout: Layout = Layout.Letters(Shift.OFF)
    private var actionKind: ActionKind = ActionKind.DONE

    /** The cursor sits where a sentence starts, so the next letter should be a capital. */
    private var sentenceStart = false

    /** When shift was last tapped; a second tap within [DOUBLE_TAP_MS] locks caps. */
    private var lastShiftTapAt = 0L

    private enum class Look { NORMAL, ACTIVE, PRIMARY }

    private class Key(val view: TextView) {
        var onPress: () -> Unit = {}
        var look: Look? = null
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).roundToInt()

    private val letterKeys1 = List(10) { makeKey(1f) }
    private val letterKeys2 = List(9) { makeKey(1f) }
    private val leftKey = makeKey(1.5f)
    private val letterKeys3 = List(7) { makeKey(1f) }
    private val backspaceKey = makeKey(1.5f)
    private val pageKey = makeKey(1.5f)
    private val commaKey = makeKey(1f)
    private val spaceKey = makeKey(4f)
    private val periodKey = makeKey(1f)
    private val actionKey = makeKey(2f)

    /** Total height, so a host can reserve exactly this much room before it is measured. */
    val panelHeightPx: Int = dp(HAIRLINE_DP + TOP_PAD_DP + ROWS * ROW_DP + BOTTOM_PAD_DP)

    private val repeatBackspace = object : Runnable {
        override fun run() {
            listener?.onBackspace()
            postDelayed(this, REPEAT_MS)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(FormTheme.PANEL)
        // Taps on the gaps between keys must not fall through to the screen underneath.
        isClickable = true
        isFocusable = false

        addView(
            View(context).apply { setBackgroundColor(FormTheme.LINE) },
            LayoutParams(LayoutParams.MATCH_PARENT, dp(HAIRLINE_DP))
        )
        addView(View(context), LayoutParams(LayoutParams.MATCH_PARENT, dp(TOP_PAD_DP)))
        addView(row(letterKeys1))
        addView(row(letterKeys2, edgeSpacer = true))
        addView(row(listOf(leftKey) + letterKeys3 + backspaceKey))
        addView(row(listOf(pageKey, commaKey, spaceKey, periodKey, actionKey)))
        addView(View(context), LayoutParams(LayoutParams.MATCH_PARENT, dp(BOTTOM_PAD_DP)))

        backspaceKey.view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    listener?.onBackspace()
                    removeCallbacks(repeatBackspace)
                    postDelayed(repeatBackspace, REPEAT_DELAY_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> removeCallbacks(repeatBackspace)
            }
            // Not consumed: the key still needs its normal pressed highlight.
            false
        }
        backspaceKey.view.isClickable = true

        render()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(repeatBackspace)
        super.onDetachedFromWindow()
    }

    /** Starts a fresh page for a field: symbols for number and phone fields, letters otherwise. */
    fun configure(startOnSymbols: Boolean, action: ActionKind) {
        actionKind = action
        sentenceStart = false
        setLayout(if (startOnSymbols) Layout.Symbols else Layout.Letters(Shift.OFF))
    }

    /** Tells the keyboard whether the next letter starts a sentence. Caps lock is never undone. */
    fun setSentenceStart(atStart: Boolean) {
        sentenceStart = atStart
        val current = layout
        if (current is Layout.Letters && current.shift != Shift.LOCKED) {
            setLayout(Layout.Letters(if (atStart) Shift.ONCE else Shift.OFF))
        }
    }

    /** The only place the layout changes. */
    private fun setLayout(next: Layout) {
        layout = next
        render()
    }

    private fun lettersAfterSymbols() = Layout.Letters(if (sentenceStart) Shift.ONCE else Shift.OFF)

    private fun onShiftTap() {
        val current = layout as? Layout.Letters ?: return
        val now = SystemClock.uptimeMillis()
        val next = when (current.shift) {
            Shift.OFF -> Shift.ONCE
            Shift.ONCE -> if (now - lastShiftTapAt <= DOUBLE_TAP_MS) Shift.LOCKED else Shift.OFF
            Shift.LOCKED -> Shift.OFF
        }
        lastShiftTapAt = now
        setLayout(Layout.Letters(next))
    }

    /** A character key: a single capital uses up "once" shift before the text goes out. */
    private fun type(text: String) {
        val current = layout
        if (current is Layout.Letters && current.shift == Shift.ONCE) {
            setLayout(Layout.Letters(Shift.OFF))
        }
        listener?.onText(text)
    }

    private fun render() {
        val current = layout
        val letters = current as? Layout.Letters
        val upper = letters != null && letters.shift != Shift.OFF

        val rows1: String
        val rows2: String
        val rows3: String
        if (letters != null) {
            rows1 = "qwertyuiop"; rows2 = "asdfghjkl"; rows3 = "zxcvbnm"
        } else {
            rows1 = "1234567890"; rows2 = "@#$%&-+()"; rows3 = "*\"':!?_"
        }
        bindChars(letterKeys1, rows1, upper)
        bindChars(letterKeys2, rows2, upper)
        bindChars(letterKeys3, rows3, upper)

        // The left slot of the third row is shift on letters and a plain symbol on the symbol page.
        if (letters != null) {
            bind(
                leftKey, "⇧",
                when (letters.shift) {
                    Shift.OFF -> Look.NORMAL
                    Shift.ONCE -> Look.ACTIVE
                    Shift.LOCKED -> Look.PRIMARY
                }
            ) { onShiftTap() }
        } else {
            bind(leftKey, "/", Look.NORMAL) { type("/") }
        }

        bind(backspaceKey, "⌫", Look.NORMAL) { /* handled by the touch listener */ }
        bind(pageKey, if (letters != null) "123" else "ABC", Look.NORMAL) {
            setLayout(if (layout is Layout.Letters) Layout.Symbols else lettersAfterSymbols())
        }
        bind(commaKey, ",", Look.NORMAL) { type(",") }
        bind(spaceKey, "", Look.NORMAL) { type(" ") }
        bind(periodKey, ".", Look.NORMAL) { type(".") }
        bind(
            actionKey,
            if (actionKind == ActionKind.DONE) "Done" else "New line",
            Look.PRIMARY
        ) { listener?.onAction() }
    }

    private fun bindChars(keys: List<Key>, chars: String, upper: Boolean) {
        keys.forEachIndexed { i, key ->
            val c = chars[i].toString().let { if (upper) it.uppercase() else it }
            bind(key, c, Look.NORMAL) { type(c) }
        }
    }

    private fun bind(key: Key, label: String, look: Look, onPress: () -> Unit) {
        key.view.text = label
        key.onPress = onPress
        if (key.look != look) {
            key.look = look
            style(key.view, look)
        }
    }

    private fun style(view: TextView, look: Look) {
        val primary = look == Look.PRIMARY
        view.background = when (look) {
            Look.NORMAL -> FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, KEY_RADIUS_DP)
            Look.ACTIVE -> FormTheme.pressableSurface(context, FormTheme.ELEVATED, FormTheme.BTN_BORDER, KEY_RADIUS_DP)
            Look.PRIMARY -> FormTheme.pressableSurface(context, FormTheme.CTA_BG, null, KEY_RADIUS_DP)
        }
        view.setTextColor(if (primary) FormTheme.BLACK else FormTheme.INK)
        view.typeface = if (primary) FormTheme.fontSemiBold else FormTheme.fontMedium
    }

    private fun makeKey(weight: Float): Key {
        val view = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 18f
            includeFontPadding = false
            isClickable = true
            // A key must never take focus from the field being typed into.
            isFocusable = false
            isFocusableInTouchMode = false
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(KEY_GAP_DP), dp(KEY_GAP_DP), dp(KEY_GAP_DP), dp(KEY_GAP_DP))
            }
        }
        val key = Key(view)
        view.setOnClickListener { key.onPress() }
        return key
    }

    private fun row(keys: List<Key>, edgeSpacer: Boolean = false): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(ROW_DP))
            // The second letter row is one key narrower, so it is inset by half a key each side.
            if (edgeSpacer) addView(View(context), LayoutParams(0, LayoutParams.MATCH_PARENT, 0.5f))
            keys.forEach { addView(it.view) }
            if (edgeSpacer) addView(View(context), LayoutParams(0, LayoutParams.MATCH_PARENT, 0.5f))
        }

    private companion object {
        const val ROWS = 4
        const val ROW_DP = 56
        const val HAIRLINE_DP = 1
        const val TOP_PAD_DP = 6
        const val BOTTOM_PAD_DP = 8
        const val KEY_GAP_DP = 3
        const val KEY_RADIUS_DP = 10f
        const val DOUBLE_TAP_MS = 400L
        const val REPEAT_DELAY_MS = 400L
        const val REPEAT_MS = 50L
    }
}
