package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Color
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.widget.EditText
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.core.content.res.ResourcesCompat
import com.formendurance.headunit.R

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

    // ── Derived tokens: every one is an existing Steel colour, optionally at a fixed opacity ──

    /** [color] at [alpha] (0..255). The only way a view should build a translucent colour. */
    fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    /** Secondary text and glyph tint where MUTED is too dim: over photography, on icon tiles. */
    val INK_SOFT = Color.parseColor("#D2DCE2")

    /** Fill of an outline-only control (an unselected filter chip): nothing, just its border. */
    val NO_FILL = withAlpha(GROUND, 0x00)

    /** Dim layer behind a bottom sheet. */
    val SHEET_SCRIM = withAlpha(OLED_BLACK, 0xB3)

    /** GROUND-toned gradient stop laid over photography so text stays readable. */
    fun photoScrim(alpha: Int): Int = withAlpha(GROUND, alpha)

    /** Hollow "not selected" badge on a photo card: fill and ring. */
    val BADGE_OFF_FILL = withAlpha(GROUND, 0x55)
    val BADGE_OFF_RING = withAlpha(INK, 0x66)

    /** Touch feedback laid over dark surfaces, and over white CTA surfaces. */
    val PRESS_ON_DARK = withAlpha(INK, 0x2E)
    val PRESS_ON_LIGHT = withAlpha(OLED_BLACK, 0x33)

    /** Text-selection highlight inside inputs. */
    val INPUT_SELECTION = withAlpha(ACCENT, 0x55)

    /** Faint reference lines inside charts (mid-line, baseline, map grid). */
    val CHART_GRID = BAR_TRACK
    /** Recessed chart / map well inside a PANEL card. */
    val CHART_WELL = GROUND
    /** Area-fill under a chart line: opacity at the line, at the baseline, and of the live-dot halo. */
    const val CHART_FILL_TOP_ALPHA = 0x3B
    const val CHART_FILL_BOTTOM_ALPHA = 0x04
    const val CHART_HALO_ALPHA = 0x44
    /** Soft glow drawn under a route line. */
    val ROUTE_GLOW = withAlpha(ACCENT, 0x33)

    /** Time-in-zone ramp, easiest zone first. Zone charts interpolate across these five. */
    val ZONE_RAMP: IntArray = intArrayOf(BAND_LOW, BAND_OPTIMAL, BAND_HIGH, BAND_STRAIN, ALERT_RED)

    /** Activity trace colours. One series per chart, so they only need to read as Form, not differ. */
    val TRACE_HEART_RATE = BAND_STRAIN
    val TRACE_POWER = ACCENT
    val TRACE_PACE = BAND_LOW
    val TRACE_ELEVATION = DOT_ACCENT
    val TRACE_CADENCE = BAND_HIGH
    val TRACE_GRADE = BAND_OPTIMAL

    /** Climb profile shading by gradient: under 3 %, 3-6 %, 6-9 %, 9-12 %, 12 % and over. */
    val CLIMB_GRADE_RAMP: IntArray = intArrayOf(
        withAlpha(STEP_DONE, 0x33),
        withAlpha(ACCENT, 0x88),
        withAlpha(BAND_HIGH, 0xAA),
        withAlpha(BAND_STRAIN, 0xBB),
        withAlpha(ALERT_RED, 0xCC)
    )

    /** 100 % FTP reference line across the workout bars. */
    val WORKOUT_FTP_LINE = withAlpha(MUTED, 0x33)
    /** Workout step that has not started yet; drawn at 130..255 opacity by intensity. */
    val WORKOUT_STEP_UPCOMING = SLATE_LINE

    // Real Inter font family, loaded from res/font (the app theme uses the same files)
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
        loadFont(context, R.font.inter_regular)?.let { fontRegular = it }
        loadFont(context, R.font.inter_medium)?.let { fontMedium = it }
        loadFont(context, R.font.inter_semibold)?.let { fontSemiBold = it }
        loadFont(context, R.font.inter_bold)?.let { fontBold = it }
    }

    private fun loadFont(context: Context, resId: Int): Typeface? =
        runCatching { ResourcesCompat.getFont(context, resId) }.getOrNull()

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

    /**
     * Wraps [content] so the control shows a Form-toned highlight while pressed.
     * Pass `content = null` for a control with no surface of its own (a list row, a custom-drawn
     * card used as `foreground`); the highlight is then clipped to a [radiusDp] rounded rect.
     */
    fun pressable(
        context: Context,
        content: Drawable?,
        radiusDp: Float = 0f,
        onLight: Boolean = false
    ): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(WHITE)
            cornerRadius = radiusDp * context.resources.displayMetrics.density
        }
        return RippleDrawable(
            ColorStateList.valueOf(if (onLight) PRESS_ON_LIGHT else PRESS_ON_DARK),
            content,
            mask
        )
    }

    /** [surfaceDrawable] with pressed feedback; picks the dark or light highlight from the fill. */
    fun pressableSurface(
        context: Context,
        fillColor: Int,
        strokeColor: Int? = null,
        radiusDp: Float = 20f,
        strokeWidthDp: Float = 1f
    ): Drawable = pressable(
        context,
        surfaceDrawable(context, fillColor, strokeColor, radiusDp, strokeWidthDp),
        radiusDp,
        onLight = Color.alpha(fillColor) > 0x80 && Color.luminance(fillColor) > 0.5f
    )

    /** Removes the stock overscroll glow / stretch from a ScrollView or HorizontalScrollView. */
    fun noOverscroll(scroller: View) {
        scroller.overScrollMode = View.OVER_SCROLL_NEVER
    }

    /** Form cursor, selection handles and selection highlight instead of the theme's stock teal. */
    fun styleInput(input: EditText) {
        input.highlightColor = INPUT_SELECTION
        if (Build.VERSION.SDK_INT >= 29) {
            val density = input.resources.displayMetrics.density
            input.textCursorDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(ACCENT)
                setSize((2f * density).toInt().coerceAtLeast(2), 0)
            }
            input.textSelectHandle?.mutate()?.let { it.setTint(ACCENT); input.setTextSelectHandle(it) }
            input.textSelectHandleLeft?.mutate()?.let { it.setTint(ACCENT); input.setTextSelectHandleLeft(it) }
            input.textSelectHandleRight?.mutate()?.let { it.setTint(ACCENT); input.setTextSelectHandleRight(it) }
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
