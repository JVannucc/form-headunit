package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Form Endurance Steel pure-black AMOLED semi-circular Power Target Gauge.
 * Shows:
 *  - Background arc (0 -> 155% FTP)
 *  - Highlighted target interval zone band (#315342)
 *  - Live 3s power arc (#75c69b in-zone, #f2f4f6 otherwise) + crisp needle
 *  - Giant center wattage + Coggan zone + W/kg
 */
class PowerArcGaugeView(context: Context) : View(context) {

    private var livePower: Int? = null
    private var ftpWatts: Int = 250
    private var targetMin: Int? = null
    private var targetMax: Int? = null
    private var wPerKg: Double? = null

    private val arcRect = RectF()
    private val density = context.resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.BAR_TRACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val targetBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.STEP_DONE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val valueArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.ACCENT
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.BUTT
    }
    private val powerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        textAlign = Paint.Align.CENTER
        typeface = FormTheme.fontSemiBold
        fontFeatureSettings = "tnum"
        letterSpacing = -0.04f
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        textAlign = Paint.Align.CENTER
        typeface = FormTheme.fontBold
        fontFeatureSettings = "tnum"
        letterSpacing = 0.08f
    }

    fun update(livePower: Int?, ftpWatts: Int, targetMin: Int?, targetMax: Int?, wPerKg: Double?) {
        val ftp = ftpWatts.coerceAtLeast(100)
        // The same reading arrives every second while the rider coasts or holds a target:
        // nothing to redraw then.
        if (this.livePower == livePower && this.ftpWatts == ftp && this.targetMin == targetMin &&
            this.targetMax == targetMax && this.wPerKg == wPerKg
        ) return
        this.livePower = livePower
        this.ftpWatts = ftp
        this.targetMin = targetMin
        this.targetMax = targetMax
        this.wPerKg = wPerKg
        powerTextPaint.typeface = FormTheme.fontSemiBold
        subTextPaint.typeface = FormTheme.fontBold
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(FormTheme.OLED_BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Every clamp below is in dp, so the gauge keeps its proportions on any screen density.
        val strokeW = (min(w, h) * 0.085f).coerceIn(6f * density, 14f * density)
        trackPaint.strokeWidth = strokeW
        targetBandPaint.strokeWidth = strokeW + 2f * density
        valueArcPaint.strokeWidth = strokeW

        val radius = min(w * 0.44f, h * 0.80f) - strokeW
        val cx = w / 2f
        val cy = h * 0.84f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        // 200-degree sweep from 170° to 370°
        val startAngle = 170f
        val sweepTotal = 200f
        val maxScale = (ftpWatts * 1.55f).coerceAtLeast((targetMax ?: 0) * 1.25f)

        canvas.drawArc(arcRect, startAngle, sweepTotal, false, trackPaint)

        // Draw target interval zone band
        // A reversed min/max has no band. The 6-degree minimum is kept inside the track, so a
        // target at the top of the scale is pulled back instead of drawn past the end.
        val bandMin = targetMin
        val bandMax = targetMax
        if (bandMin != null && bandMax != null && bandMin <= bandMax) {
            val trackEnd = startAngle + sweepTotal
            val minBand = 6f
            val a1 = (startAngle + (bandMin / maxScale).coerceIn(0f, 1f) * sweepTotal)
                .coerceAtMost(trackEnd - minBand)
            val a2 = startAngle + (bandMax / maxScale).coerceIn(0f, 1f) * sweepTotal
            canvas.drawArc(arcRect, a1, (a2 - a1).coerceIn(minBand, trackEnd - a1), false, targetBandPaint)
        }

        // Draw live power sweep & needle only when positive power is active
        val p = livePower ?: 0
        val frac = (p / maxScale).coerceIn(0f, 1f)
        val zoneColor = resolveColor(livePower)
        valueArcPaint.color = zoneColor
        if (livePower != null && p > 0) {
            canvas.drawArc(arcRect, startAngle, frac * sweepTotal, false, valueArcPaint)
            val angleRad = Math.toRadians((startAngle + frac * sweepTotal).toDouble())
            val innerR = radius - strokeW * 0.9f
            val outerR = radius + strokeW * 0.65f
            canvas.drawLine(
                cx + (innerR * cos(angleRad)).toFloat(),
                cy + (innerR * sin(angleRad)).toFloat(),
                cx + (outerR * cos(angleRad)).toFloat(),
                cy + (outerR * sin(angleRad)).toFloat(),
                needlePaint
            )
        }

        // Giant center power readout
        powerTextPaint.typeface = FormTheme.fontSemiBold
        subTextPaint.typeface = FormTheme.fontBold
        // Both lines must sit inside the arc, so each is shrunk to the inner chord if it is too wide.
        val innerWidth = ((radius - strokeW) * 1.7f).coerceAtLeast(1f)
        val powerStr = livePower?.toString() ?: "—"
        powerTextPaint.textSize = (radius * 0.56f).coerceIn(34f * density, 110f * density)
        fitTextWidth(powerTextPaint, powerStr, innerWidth)
        canvas.drawText(powerStr, cx, cy - radius * 0.14f, powerTextPaint)

        // Zone + W/kg subtitle
        subTextPaint.textSize = (radius * 0.15f).coerceIn(11f * density, 20f * density)
        subTextPaint.color = zoneColor
        val wkgStr = wPerKg?.let { String.format(Locale.US, " · %.2f W/kg", it) } ?: ""
        val subStr = "${zoneLabel(livePower)}$wkgStr"
        fitTextWidth(subTextPaint, subStr, innerWidth)
        canvas.drawText(subStr, cx, cy + radius * 0.08f, subTextPaint)
    }

    private fun fitTextWidth(paint: Paint, text: String, maxWidth: Float) {
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) paint.textSize = paint.textSize * (maxWidth / measured)
    }

    private fun resolveColor(power: Int?): Int {
        if (power == null) return FormTheme.MUTED
        if (targetMin != null && targetMax != null) {
            return when {
                power in (targetMin!! - 5)..(targetMax!! + 5) -> FormTheme.ACCENT
                else -> FormTheme.INK
            }
        }
        val pct = power.toFloat() / ftpWatts
        return when {
            pct < 0.56f -> FormTheme.BAND_LOW
            pct < 0.76f -> FormTheme.ACCENT
            pct < 1.06f -> FormTheme.BAND_HIGH
            else -> FormTheme.BAND_STRAIN
        }
    }

    private fun zoneLabel(power: Int?): String {
        if (power == null) return "NO POWER"
        val pct = power.toFloat() / ftpWatts
        return when {
            pct < 0.56f -> "Z1 RECOVERY"
            pct < 0.76f -> "Z2 ENDURANCE"
            pct < 0.91f -> "Z3 TEMPO"
            pct < 1.06f -> "Z4 THRESHOLD"
            pct < 1.21f -> "Z5 VO2 MAX"
            else -> "Z6 ANAEROBIC"
        }
    }
}
