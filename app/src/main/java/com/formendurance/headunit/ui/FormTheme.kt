package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface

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

    // Single restrained live/target accent — zero rainbow clutter
    val ACCENT = Color.parseColor("#75C69B")
    val SUCCESS_BG = Color.parseColor("#12271F")
    val SUCCESS_BORDER = Color.parseColor("#315342")
    val SUCCESS_TEXT = Color.parseColor("#A5DFBC")
    val STEP_DONE = Color.parseColor("#315342")
    val STEP_TODO = Color.parseColor("#263039")
    val SPARK_FILL = Color.parseColor("#2475C69B")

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
}
