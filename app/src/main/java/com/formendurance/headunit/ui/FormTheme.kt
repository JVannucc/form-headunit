package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan

/**
 * Exact Form Endurance Steel design tokens + Inter font family,
 * matching form-mobile/src/theme.ts and form-mobile/src/screens/RideScreen.tsx 1:1.
 */
object FormTheme {
    val OLED_BLACK = Color.parseColor("#000000")
    val GROUND = Color.parseColor("#06090C")
    val HOME_GROUND = GROUND
    val PANEL = Color.parseColor("#0E141A")
    val PAD_BG = Color.parseColor("#0E141A")
    val ELEVATED = Color.parseColor("#202A33")
    val BTN_BG = Color.parseColor("#161C22")
    val BAR_TRACK = Color.parseColor("#1C2229")
    val LINE = Color.parseColor("#29323A")
    val BTN_BORDER = Color.parseColor("#29323A")
    val DOT_OFF = Color.parseColor("#263039")

    val INK = Color.parseColor("#F2F4F6")
    val CTA_BG = Color.parseColor("#FFFFFF")
    val WHITE = CTA_BG
    val BLACK = Color.parseColor("#111111")
    val MUTED = Color.parseColor("#9CA6B0")
    val DIM = Color.parseColor("#86939F")

    // Editorial steel-blue accent dot (Overview. / Activities. / Screens. / Sensors.) & slate surfaces
    val DOT_ACCENT = Color.parseColor("#8FA8BE")
    val SLATE = Color.parseColor("#26343F")
    val SLATE_LINE = Color.parseColor("#43515E")
    val NAV_ACTIVE_PILL = Color.parseColor("#1B232C")

    // Semantic load / intensity bands (matching form-mobile theme.ts `band`)
    val BAND_LOW = Color.parseColor("#7FA8C9")
    val BAND_OPTIMAL = Color.parseColor("#4F9D6C")
    val BAND_HIGH = Color.parseColor("#D9A441")
    val BAND_STRAIN = Color.parseColor("#C2643C")

    // Single restrained live/target accent — zero rainbow clutter
    val ACCENT = Color.parseColor("#75C69B")
    val SUCCESS_BG = Color.parseColor("#12271F")
    val SUCCESS_BORDER = Color.parseColor("#315342")
    val SUCCESS_TEXT = Color.parseColor("#A5DFBC")
    val STEP_DONE = Color.parseColor("#315342")
    val STEP_TODO = Color.parseColor("#263039")
    val SPARK_FILL = Color.parseColor("#2975C69B")

    // Safety-critical alerts only (radar approaching / DJI active REC / danger delete)
    val WARN_AMBER = Color.parseColor("#D2BF58")
    val ALERT_RED = Color.parseColor("#C94A4A")
    val DANGER_TEXT = Color.parseColor("#F3A69B")
    val DANGER_BG = Color.parseColor("#2B191B")
    val DANGER_BORDER = Color.parseColor("#674047")

    // Real Inter font family loaded from assets/fonts/
    var fontRegular: Typeface = Typeface.SANS_SERIF
        private set
    var fontMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private set
    var fontSemiBold: Typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        private set
    var fontBold: Typeface = Typeface.DEFAULT_BOLD
        private set

    private var fontsLoaded = false

    fun initFonts(context: Context) {
        if (fontsLoaded) return
        fontsLoaded = true
        runCatching { fontRegular = Typeface.createFromAsset(context.assets, "fonts/Inter_400Regular.ttf") }
        runCatching { fontMedium = Typeface.createFromAsset(context.assets, "fonts/Inter_500Medium.ttf") }
        runCatching { fontSemiBold = Typeface.createFromAsset(context.assets, "fonts/Inter_600SemiBold.ttf") }
        runCatching { fontBold = Typeface.createFromAsset(context.assets, "fonts/Inter_700Bold.ttf") }
    }

    /** Crisp rounded Steel card/pill drawable with optional 1dp hairline border. */
    fun surfaceDrawable(
        context: Context,
        fillColor: Int,
        strokeColor: Int? = null,
        radiusDp: Float = 20f,
        strokeWidthDp: Float = 1f
    ): GradientDrawable = GradientDrawable().apply {
        val density = context.resources.displayMetrics.density
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = radiusDp * density
        if (strokeColor != null && strokeWidthDp > 0f) {
            setStroke((strokeWidthDp * density).toInt().coerceAtLeast(1), strokeColor)
        }
    }

    /** Editorial Form headline with the signature `#8FA8BE` steel-blue trailing period (e.g., `Screens.`). */
    fun editorialHeadline(title: String): CharSequence {
        val clean = title.trimEnd('.')
        return SpannableStringBuilder(clean).apply {
            val dotStart = length
            append(".")
            setSpan(
                ForegroundColorSpan(DOT_ACCENT),
                dotStart,
                length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }
}
