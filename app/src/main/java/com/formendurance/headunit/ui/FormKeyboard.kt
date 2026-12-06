package com.formendurance.headunit.ui

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout

/**
 * Puts the Form keyboard in place of the stock one for every text field in the activity.
 * Installed once; it watches focus, so no view has to know it exists.
 *
 * Whether it is up, and which field it types into, is [state]. [transition] is the only place
 * that changes it and the only place that touches the screen as a result.
 */
class FormKeyboard private constructor(
    private val activity: Activity,
    private val host: FrameLayout,
    private val content: View
) : ViewTreeObserver.OnGlobalFocusChangeListener, FormKeyboardView.Listener {

    private sealed class State {
        object Hidden : State()
        /** [contentBottomPadding] is the content's own bottom padding, put back when the keyboard goes. */
        data class Shown(val field: EditText, val contentBottomPadding: Int) : State()
        object Uninstalled : State()
    }

    private var state: State = State.Hidden

    private val decor: View = activity.window.decorView
    private val keyboardView = FormKeyboardView(activity)

    /**
     * Where focus goes when the keyboard closes. Clearing focus alone makes Android hand it
     * straight to the first text field, which would bring the keyboard back.
     */
    private val focusSink = View(activity).apply {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    val isShowing: Boolean get() = state is State.Shown

    private val fieldDetachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            val current = state
            if (current is State.Shown && current.field === v) transition(State.Hidden)
        }
    }

    init {
        keyboardView.listener = this
        keyboardView.visibility = View.GONE
        host.addView(
            keyboardView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                keyboardView.panelHeightPx,
                Gravity.BOTTOM
            )
        )
        host.addView(focusSink, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        decor.viewTreeObserver.addOnGlobalFocusChangeListener(this)
    }

    /** Closes the keyboard and takes focus off the field, so Back behaves as "close the keyboard". */
    fun hide() {
        if (state !is State.Shown) return
        // State first: the focus change below then finds nothing left to do.
        transition(State.Hidden)
        focusSink.requestFocus()
    }

    /** Removes everything this installed. Call from onDestroy. */
    fun uninstall() {
        if (state is State.Uninstalled) return
        transition(State.Uninstalled)
    }

    override fun onGlobalFocusChanged(oldFocus: View?, newFocus: View?) {
        if (state is State.Uninstalled) return
        if (newFocus is EditText && newFocus.onCheckIsTextEditor() && newFocus.isAttachedToWindow) {
            newFocus.setShowSoftInputOnFocus(false)
            hideStockKeyboard(newFocus)
            val base = (state as? State.Shown)?.contentBottomPadding ?: content.paddingBottom
            transition(State.Shown(newFocus, base))
        } else if (state is State.Shown) {
            transition(State.Hidden)
        }
    }

    private fun transition(next: State) {
        val previous = state
        state = next

        if (previous is State.Shown && (next !is State.Shown || next.field !== previous.field)) {
            previous.field.removeOnAttachStateChangeListener(fieldDetachListener)
        }

        when (next) {
            is State.Shown -> show(previous, next)
            State.Hidden -> {
                keyboardView.visibility = View.GONE
                if (previous is State.Shown) setContentBottomPadding(previous.contentBottomPadding)
            }
            State.Uninstalled -> {
                keyboardView.visibility = View.GONE
                if (previous is State.Shown) setContentBottomPadding(previous.contentBottomPadding)
                keyboardView.listener = null
                val vto = decor.viewTreeObserver
                if (vto.isAlive) vto.removeOnGlobalFocusChangeListener(this)
                host.removeView(keyboardView)
                host.removeView(focusSink)
            }
        }
    }

    private fun show(previous: State, next: State.Shown) {
        val field = next.field
        val sameField = previous is State.Shown && previous.field === field
        field.removeOnAttachStateChangeListener(fieldDetachListener)
        field.addOnAttachStateChangeListener(fieldDetachListener)

        if (!sameField) {
            val type = field.inputType
            val cls = type and InputType.TYPE_MASK_CLASS
            val numeric = cls == InputType.TYPE_CLASS_NUMBER ||
                cls == InputType.TYPE_CLASS_PHONE ||
                cls == InputType.TYPE_CLASS_DATETIME
            keyboardView.configure(
                numeric,
                if (isMultiLine(field)) FormKeyboardView.ActionKind.NEW_LINE else FormKeyboardView.ActionKind.DONE
            )
            syncSentenceStart(field)
        }

        keyboardView.visibility = View.VISIBLE
        val newPadding = next.contentBottomPadding + keyboardView.panelHeightPx
        val padded = content.paddingBottom != newPadding
        setContentBottomPadding(newPadding)
        if (padded) revealAfterLayout(field) else revealNow(field)
    }

    private fun setContentBottomPadding(bottom: Int) {
        if (content.paddingBottom == bottom) return
        content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, bottom)
    }

    /** The padding only takes effect on the next layout, so scroll the field into view after it. */
    private fun revealAfterLayout(field: EditText) {
        val vto = content.viewTreeObserver
        if (!vto.isAlive) return
        vto.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val observer = content.viewTreeObserver
                if (observer.isAlive) observer.removeOnGlobalLayoutListener(this)
                revealNow(field)
            }
        })
        content.requestLayout()
    }

    private fun revealNow(field: EditText) {
        val current = state
        if (current !is State.Shown || current.field !== field || !field.isAttachedToWindow) return
        field.requestRectangleOnScreen(Rect(0, 0, field.width, field.height), false)
    }

    private fun hideStockKeyboard(field: View) {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(field.windowToken, 0)
        // The stock keyboard can be requested a moment after focus lands; hide it again then.
        field.post { imm.hideSoftInputFromWindow(field.windowToken, 0) }
    }

    // ── Typing: edits go through the field's Editable so length filters and watchers still run ──

    override fun onText(text: String) {
        val field = (state as? State.Shown)?.field ?: return
        val editable = field.text ?: return
        val a = field.selectionStart
        val b = field.selectionEnd
        val start = (if (a < 0) editable.length else minOf(a, b)).coerceIn(0, editable.length)
        val end = (if (b < 0) editable.length else maxOf(a, b)).coerceIn(start, editable.length)
        val lengthBefore = editable.length
        editable.replace(start, end, text)
        // A length filter may have cut the text short, so measure what actually went in.
        val inserted = (editable.length - (lengthBefore - (end - start))).coerceAtLeast(0)
        field.setSelection((start + inserted).coerceIn(0, editable.length))
        syncSentenceStart(field)
    }

    override fun onBackspace() {
        val field = (state as? State.Shown)?.field ?: return
        val editable = field.text ?: return
        val a = field.selectionStart
        val b = field.selectionEnd
        val start = (if (a < 0) editable.length else minOf(a, b)).coerceIn(0, editable.length)
        val end = (if (b < 0) editable.length else maxOf(a, b)).coerceIn(start, editable.length)
        val from = if (end > start) {
            start
        } else if (start == 0) {
            return
        } else if (start >= 2 && Character.isLowSurrogate(editable[start - 1]) &&
            Character.isHighSurrogate(editable[start - 2])
        ) {
            start - 2
        } else {
            start - 1
        }
        editable.delete(from, end)
        field.setSelection(from.coerceIn(0, editable.length))
        syncSentenceStart(field)
    }

    override fun onAction() {
        val field = (state as? State.Shown)?.field ?: return
        if (isMultiLine(field)) {
            onText("\n")
        } else {
            field.onEditorAction(EditorInfo.IME_ACTION_DONE)
            hide()
        }
    }

    private fun isMultiLine(field: EditText): Boolean =
        field.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0

    // ── Capital letters at the start of a sentence ──

    /**
     * Names, notes and the like start with a capital. Search, passwords, addresses and the like
     * do not, so the choice follows the field's input type and its action.
     */
    private fun wantsAutoCapital(field: EditText): Boolean {
        val type = field.inputType
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
        if (field.imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEARCH) return false
        return (type and InputType.TYPE_MASK_VARIATION) in AUTO_CAPITAL_VARIATIONS
    }

    private fun syncSentenceStart(field: EditText) {
        val before = field.text?.let { t ->
            val cursor = field.selectionStart.let { if (it < 0) t.length else it.coerceAtMost(t.length) }
            t.subSequence(0, cursor)
        } ?: ""
        keyboardView.setSentenceStart(wantsAutoCapital(field) && atSentenceStart(before))
    }

    /** True at the very start, after a new line, or after ". " / "! " / "? ". */
    private fun atSentenceStart(before: CharSequence): Boolean {
        if (before.isEmpty()) return true
        if (before.last() == '\n') return true
        val trimmed = before.trimEnd()
        if (trimmed.isEmpty()) return true
        return trimmed.length < before.length && trimmed.last() in SENTENCE_ENDS
    }

    companion object {
        private val AUTO_CAPITAL_VARIATIONS = setOf(
            InputType.TYPE_TEXT_VARIATION_NORMAL,
            InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
            InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT
        )
        private val SENTENCE_ENDS = charArrayOf('.', '!', '?')

        /**
         * Adds the keyboard (hidden) to the bottom of [host], and watches focus in [activity].
         * [content] is the view the keyboard sits over: its bottom padding grows by the keyboard's
         * height while it is up, so nothing ends up hidden behind it.
         */
        fun install(activity: Activity, host: FrameLayout, content: View): FormKeyboard =
            FormKeyboard(activity, host, content)
    }
}
