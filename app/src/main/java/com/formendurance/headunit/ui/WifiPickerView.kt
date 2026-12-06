package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.sync.ConnectFailure
import com.formendurance.headunit.sync.ConnectOutcome
import com.formendurance.headunit.sync.ScanOutcome
import com.formendurance.headunit.sync.WifiController
import com.formendurance.headunit.sync.WifiNetwork
import com.formendurance.headunit.sync.WifiSecurity
import java.util.Locale

/**
 * The Wi-Fi screen, in Form's look, in place of Android's own Wi-Fi panel. Wi-Fi on this unit
 * is only for software updates and offline map downloads; it otherwise stays off.
 *
 * The host calls [onShown] when the screen opens and [onHidden] when it closes, and sends the
 * Back button to [back].
 */
class WifiPickerView(
    context: Context,
    private val onClose: () -> Unit,
    /** For a unit that is not a dedicated Form device, where Android will not let us manage networks. */
    private val onOpenStockSettings: () -> Unit
) : FrameLayout(context) {

    /** What this screen is showing. [open] is the only place it changes. */
    private sealed class State {
        object TurningOn : State()
        object Scanning : State()
        data class Networks(val list: List<WifiNetwork>, val fresh: Boolean) : State()
        data class EnterPassword(val network: WifiNetwork, val prefill: String) : State()
        data class Connecting(val network: WifiNetwork, val password: String?) : State()
        data class Connected(val ssid: String) : State()
        data class Failed(val network: WifiNetwork, val reason: ConnectFailure, val password: String?) : State()
        data class Unavailable(val message: String) : State()
        data class Unsupported(val ssid: String) : State()
    }

    private var state: State = State.TurningOn
    /** The last list of networks seen, so Back and Forget can return to it without a new scan. */
    private var lastList: List<WifiNetwork> = emptyList()
    private var lastFresh = true
    /** Stops whatever the current state has running (a wait, a scan, a connection attempt). */
    private var cancelWork: (() -> Unit)? = null
    private val handler = Handler(Looper.getMainLooper())

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    init {
        setBackgroundColor(FormTheme.GROUND)
        isClickable = true
    }

    /** The screen has opened: turn Wi-Fi on and look for networks. */
    fun onShown() {
        open(State.TurningOn)
    }

    /** The screen has closed: stop scanning and release the receivers. */
    fun onHidden() {
        stopWork()
    }

    /** Steps back from a network's page to the list. False on the list itself, so the host closes. */
    fun back(): Boolean = when (state) {
        is State.EnterPassword, is State.Connecting, is State.Connected,
        is State.Failed, is State.Unsupported -> {
            open(listState())
            true
        }
        else -> false
    }

    override fun onDetachedFromWindow() {
        stopWork()
        super.onDetachedFromWindow()
    }

    private fun stopWork() {
        cancelWork?.invoke()
        cancelWork = null
    }

    private fun later(delayMs: Long, block: () -> Unit) {
        val r = Runnable { block() }
        handler.postDelayed(r, delayMs)
        cancelWork = { handler.removeCallbacks(r) }
    }

    private fun listState(currentSsid: String? = WifiController.currentSsid(context)): State.Networks =
        State.Networks(WifiController.arrange(lastList, currentSsid), lastFresh)

    private fun open(next: State) {
        stopWork()
        state = next
        removeAllViews()
        addView(build(next))
        when (next) {
            is State.TurningOn -> {
                val on = WifiController.isWifiEnabled(context) || WifiController.setWifiEnabled(context, true)
                if (!on) open(State.Unavailable("Couldn't turn Wi-Fi on."))
                else waitForWifi(System.currentTimeMillis() + 6_000L)
            }
            is State.Scanning -> {
                val cancel = WifiController.scan(context) { outcome ->
                    when (outcome) {
                        is ScanOutcome.Networks -> {
                            lastList = outcome.list
                            lastFresh = outcome.fresh
                            open(State.Networks(outcome.list, outcome.fresh))
                        }
                        is ScanOutcome.WifiOff -> open(State.Unavailable("Wi-Fi is off."))
                        is ScanOutcome.Blocked ->
                            open(State.Unavailable("This unit won't let the app see nearby networks."))
                    }
                }
                cancelWork = cancel
            }
            is State.Connecting -> {
                val cancel = WifiController.connect(context, next.network.ssid, next.password) { outcome ->
                    // A late answer from an attempt the rider has already left must not move the screen.
                    if (state !== next) return@connect
                    when (outcome) {
                        is ConnectOutcome.Connected -> open(State.Connected(next.network.ssid))
                        is ConnectOutcome.Failed -> open(State.Failed(next.network, outcome.reason, next.password))
                        is ConnectOutcome.Unsupported -> open(State.Unsupported(next.network.ssid))
                    }
                }
                if (state === next) cancelWork = cancel
            }
            else -> Unit
        }
    }

    private fun waitForWifi(deadline: Long) {
        if (WifiController.isWifiEnabled(context)) {
            open(State.Scanning)
        } else if (System.currentTimeMillis() >= deadline) {
            open(State.Unavailable("Wi-Fi didn't turn on."))
        } else {
            later(300L) { waitForWifi(deadline) }
        }
    }

    // ── Pages ─────────────────────────────────────────────────────────────────

    private fun build(s: State): View = when (s) {
        is State.TurningOn -> statusPage("Turning Wi-Fi on", "This takes a few seconds.")
        is State.Scanning -> statusPage("Looking for networks", "This takes a few seconds.")
        is State.Networks -> networksPage(s)
        is State.EnterPassword -> passwordPage(s)
        is State.Connecting -> connectingPage(s)
        is State.Connected -> connectedPage(s)
        is State.Failed -> failedPage(s)
        is State.Unavailable -> unavailablePage(s)
        is State.Unsupported -> unsupportedPage(s)
    }

    private fun statusPage(title: String, detail: String): View {
        val col = column()
        col.addView(backRow("Back") { onClose() })
        col.addView(eyebrow(if (state is State.TurningOn) "WI-FI · STARTING" else "WI-FI · SCANNING"))
        col.addView(headline(FormTheme.editorialHeadline("Wi-Fi")))
        col.addView(messageCard(title, detail))
        return scroller(col)
    }

    private fun networksPage(s: State.Networks): View {
        val col = column()
        col.addView(backRow("Back") { onClose() })
        val joined = s.list.firstOrNull { it.connected }
        col.addView(
            eyebrow(
                if (joined != null) "CONNECTED · ${joined.ssid.uppercase(Locale.US)}" else "NOT CONNECTED"
            )
        )
        col.addView(headline(FormTheme.editorialHeadline("Wi-Fi")))

        if (s.list.isEmpty()) {
            col.addView(messageCard("No networks found", "Move closer to a router, then scan again."))
            col.addView(gap(10))
        } else {
            for (n in s.list) {
                col.addView(networkCard(n))
                col.addView(gap(10))
            }
            if (!s.fresh) {
                col.addView(note("Android limits how often it scans. This is the last list it gave."))
                col.addView(gap(6))
            }
        }
        col.addView(gap(4))
        col.addView(button("Scan again", primary = false) { open(State.Scanning) })
        col.addView(gap(14))
        col.addView(note("Wi-Fi is only used for software updates and offline map downloads."))
        col.addView(gap(24))
        return scroller(col)
    }

    private fun networkCard(n: WifiNetwork): View {
        val usable = n.security != WifiSecurity.UNSUPPORTED
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            background = FormTheme.pressableSurface(
                context,
                FormTheme.PANEL,
                if (n.connected) FormTheme.INK else FormTheme.LINE,
                20f,
                if (n.connected) 1.5f else 1f
            )
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        if (usable || n.connected) {
            card.setOnClickListener {
                when {
                    n.connected -> open(State.Connected(n.ssid))
                    n.security == WifiSecurity.OPEN -> open(State.Connecting(n, null))
                    else -> open(State.EnterPassword(n, ""))
                }
            }
        }
        card.addView(SignalBars(context, n.level, n.connected), LinearLayout.LayoutParams(dp(22), dp(18)))
        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(8), 0)
        }
        text.addView(
            TextView(context).apply {
                this.text = n.ssid
                setTextColor(if (usable) FormTheme.INK else FormTheme.MUTED)
                textSize = 16.5f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        text.addView(
            TextView(context).apply {
                this.text = when (n.security) {
                    WifiSecurity.OPEN -> "Open"
                    WifiSecurity.PSK -> "Secured"
                    WifiSecurity.UNSUPPORTED -> "Not supported"
                }
                setTextColor(FormTheme.MUTED)
                textSize = 12.5f
                typeface = FormTheme.fontRegular
                setPadding(0, dp(3), 0, 0)
            }
        )
        card.addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (n.connected) {
            card.addView(
                TextView(context).apply {
                    this.text = "CONNECTED"
                    setTextColor(FormTheme.ACCENT)
                    textSize = 9.5f
                    letterSpacing = 0.14f
                    typeface = FormTheme.fontBold
                }
            )
        }
        return card
    }

    private fun passwordPage(s: State.EnterPassword): View {
        val col = column()
        col.addView(backRow("Wi-Fi") { open(listState()) })
        col.addView(eyebrow("SECURED NETWORK"))
        col.addView(titleLine(s.network.ssid))

        val field = EditText(context).apply {
            // Typed with gloves, so the text stays readable. No suggestions: a Wi-Fi password is not a word.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = "Password"
            setHintTextColor(FormTheme.DIM)
            setTextColor(FormTheme.INK)
            textSize = 17f
            typeface = FormTheme.fontMedium
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 16f)
            setPadding(dp(16), 0, dp(16), 0)
            FormTheme.styleInput(this)
            setText(s.prefill)
            setSelection(text.length)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56))
        }
        col.addView(field)
        col.addView(gap(14))

        fun ready() = field.text.length >= MIN_PASSWORD
        val connect = button("Connect", primary = true) {
            if (ready()) open(State.Connecting(s.network, field.text.toString()))
        }
        fun restyle() = styleButton(connect, primary = true, enabled = ready())
        restyle()
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) = restyle()
        })
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE && ready()) {
                open(State.Connecting(s.network, field.text.toString()))
                true
            } else false
        }
        col.addView(connect)
        col.addView(gap(8))
        col.addView(note("At least 8 characters."))
        col.addView(gap(8))
        col.addView(button("Cancel", primary = false) { open(listState()) })
        col.addView(gap(24))
        // The global keyboard attaches to whichever field has focus.
        field.post { field.requestFocus() }
        return scroller(col)
    }

    private fun connectingPage(s: State.Connecting): View {
        val col = column()
        col.addView(backRow("Wi-Fi") { open(listState()) })
        col.addView(eyebrow("CONNECTING"))
        col.addView(titleLine(s.network.ssid))
        col.addView(messageCard("Connecting…", "This can take up to 20 seconds."))
        col.addView(gap(14))
        col.addView(button("Cancel", primary = false) { open(listState()) })
        return scroller(col)
    }

    private fun connectedPage(s: State.Connected): View {
        val col = column()
        col.addView(backRow("Wi-Fi") { open(listState()) })
        col.addView(eyebrow("CONNECTED"))
        col.addView(titleLine(s.ssid))
        col.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = FormTheme.surfaceDrawable(context, FormTheme.SUCCESS_BG, FormTheme.SUCCESS_BORDER, 20f)
                setPadding(dp(18), dp(16), dp(18), dp(18))
                addView(
                    TextView(context).apply {
                        text = "You're online"
                        setTextColor(FormTheme.SUCCESS_TEXT)
                        textSize = 17f
                        letterSpacing = -0.02f
                        typeface = FormTheme.fontSemiBold
                    }
                )
                addView(
                    TextView(context).apply {
                        text = "Updates and map downloads can use this network."
                        setTextColor(FormTheme.SUCCESS_TEXT)
                        textSize = 13.5f
                        typeface = FormTheme.fontRegular
                        setPadding(0, dp(6), 0, 0)
                    }
                )
            }
        )
        col.addView(gap(14))
        col.addView(button("Done", primary = true) { onClose() })
        col.addView(gap(8))
        col.addView(
            button("Forget this network", primary = false) {
                WifiController.forget(context, s.ssid)
                // The link drops a moment after the call, so do not ask Android who is joined.
                open(listState(currentSsid = null))
            }
        )
        return scroller(col)
    }

    private fun failedPage(s: State.Failed): View {
        val col = column()
        col.addView(backRow("Wi-Fi") { open(listState()) })
        col.addView(eyebrow("COULDN'T CONNECT"))
        col.addView(titleLine(s.network.ssid))
        val (title, detail) = when (s.reason) {
            ConnectFailure.WRONG_PASSWORD -> "Wrong password" to "Check it and try again."
            ConnectFailure.TIMED_OUT -> "No answer" to "The network didn't respond in time. Move closer and try again."
            ConnectFailure.WIFI_OFF -> "Wi-Fi turned off" to "Wi-Fi was switched off while connecting."
            ConnectFailure.REJECTED -> "Not accepted" to "This unit couldn't join that network."
        }
        col.addView(messageCard(title, detail))
        col.addView(gap(14))
        col.addView(
            button("Try again", primary = true) {
                if (s.network.security == WifiSecurity.OPEN) open(State.Connecting(s.network, null))
                else open(State.EnterPassword(s.network, s.password.orEmpty()))
            }
        )
        col.addView(gap(8))
        col.addView(button("Cancel", primary = false) { open(listState()) })
        return scroller(col)
    }

    private fun unavailablePage(s: State.Unavailable): View {
        val col = column()
        col.addView(backRow("Back") { onClose() })
        col.addView(eyebrow("WI-FI · UNAVAILABLE"))
        col.addView(headline(FormTheme.editorialHeadline("Wi-Fi")))
        col.addView(messageCard(s.message, "Wi-Fi is only used for software updates and offline map downloads."))
        col.addView(gap(14))
        col.addView(button("Try again", primary = true) { open(State.TurningOn) })
        return scroller(col)
    }

    private fun unsupportedPage(s: State.Unsupported): View {
        val col = column()
        col.addView(backRow("Wi-Fi") { open(listState()) })
        col.addView(eyebrow("NOT AVAILABLE ON THIS UNIT"))
        col.addView(titleLine(s.ssid))
        col.addView(
            messageCard(
                "Android has to do this one",
                "This install isn't set up as a dedicated Form unit, so Android won't let the app " +
                    "join networks. Use Android's own Wi-Fi settings instead."
            )
        )
        col.addView(gap(14))
        col.addView(button("Open Android Wi-Fi settings", primary = true) { onOpenStockSettings() })
        col.addView(gap(8))
        col.addView(button("Back", primary = false) { open(listState()) })
        return scroller(col)
    }

    // ── Pieces ────────────────────────────────────────────────────────────────

    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(4), 0, 0)
    }

    private fun scroller(content: View) = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        FormTheme.noOverscroll(this)
        addView(content)
    }

    private fun gap(heightDp: Int) = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun backRow(label: String, onClick: () -> Unit) = TextView(context).apply {
        text = "‹  $label"
        setTextColor(FormTheme.INK_SOFT)
        textSize = 17f
        typeface = FormTheme.fontMedium
        gravity = Gravity.CENTER_VERTICAL
        background = FormTheme.pressable(context, null, 12f)
        // Tall enough to hit with a glove.
        minHeight = dp(52)
        setPadding(dp(2), 0, dp(16), 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun eyebrow(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(FormTheme.MUTED)
        textSize = 11f
        letterSpacing = 0.14f
        typeface = FormTheme.fontBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun headline(title: CharSequence) = TextView(context).apply {
        text = title
        setTextColor(FormTheme.INK)
        textSize = 32f
        letterSpacing = -0.04f
        typeface = FormTheme.fontSemiBold
        includeFontPadding = false
        setPadding(0, dp(4), 0, dp(18))
    }

    /** A network's name as the page title. Long names wrap rather than push the page wide. */
    private fun titleLine(name: String) = TextView(context).apply {
        text = name
        setTextColor(FormTheme.INK)
        textSize = 28f
        letterSpacing = -0.035f
        typeface = FormTheme.fontSemiBold
        includeFontPadding = false
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(4), 0, dp(18))
    }

    private fun note(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(FormTheme.DIM)
        textSize = 12.5f
        typeface = FormTheme.fontRegular
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun messageCard(title: String, detail: String) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f)
        setPadding(dp(18), dp(16), dp(18), dp(18))
        addView(
            TextView(context).apply {
                text = title
                setTextColor(FormTheme.INK)
                textSize = 17f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
            }
        )
        addView(
            TextView(context).apply {
                text = detail
                setTextColor(FormTheme.MUTED)
                textSize = 13.5f
                typeface = FormTheme.fontRegular
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, dp(6), 0, 0)
            }
        )
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 15.5f
        letterSpacing = -0.01f
        typeface = FormTheme.fontSemiBold
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(54))
        setOnClickListener { onClick() }
        styleButton(this, primary, enabled = true)
    }

    /** Colours for a button. A disabled primary button looks like a secondary one, dimmed. */
    private fun styleButton(button: TextView, primary: Boolean, enabled: Boolean) {
        val bright = primary && enabled
        button.setTextColor(
            when {
                bright -> FormTheme.BLACK
                enabled -> FormTheme.INK
                else -> FormTheme.DIM
            }
        )
        button.background = if (bright) {
            FormTheme.pressableSurface(context, FormTheme.WHITE, FormTheme.WHITE, 16f)
        } else {
            FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 16f)
        }
    }

    /** Four rising bars; as many are lit as the signal is strong (at least one). */
    private class SignalBars(context: Context, level: Int, private val joined: Boolean) : View(context) {
        private val d = resources.displayMetrics.density
        private val lit = level.coerceIn(1, 4)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val barW = 4f * d
            val gapW = 2f * d
            val h = height.toFloat()
            for (i in 0 until 4) {
                val left = i * (barW + gapW)
                val top = h * (1f - (i + 1) / 4f)
                paint.color = when {
                    i >= lit -> FormTheme.DOT_OFF
                    joined -> FormTheme.ACCENT
                    else -> FormTheme.INK
                }
                canvas.drawRoundRect(left, top, left + barW, h, d, d, paint)
            }
        }
    }

    private companion object {
        /** The shortest WPA passphrase there is. */
        const val MIN_PASSWORD = 8
    }
}
