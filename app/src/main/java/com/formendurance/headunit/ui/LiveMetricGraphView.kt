package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import kotlin.math.max

/**
 * Silky real-time 60-second rolling area/line sparkline graph for Form Head Unit.
 * Renders cleanly inside BOTH a Hero slot and any 1x/2x custom data screen grid cell,
 * matching form-mobile's RideScreen.tsx Graph aesthetic in Form Steel.
 */
class LiveMetricGraphView(
    context: Context,
    initialKind: MetricKind = MetricKind.POWER
) : View(context) {

    enum class MetricKind(val defaultLabel: String, val unit: String) {
        POWER("POWER 60S", "W"),
        HR("HEART RATE 60S", "bpm"),
        ELEVATION("ELEVATION 60S", "m");

        companion object {
            fun fromFieldId(fieldId: String): MetricKind = when (fieldId) {
                "hrGraph" -> HR
                "elevationGraph" -> ELEVATION
                else -> POWER
            }
        }
    }

    /**
     * How big the graph draws its text and padding. AUTO keeps the old behaviour of guessing from
     * the laid-out height, for callers that do not say; a view whose size is not its role (the
     * short hero preview in the Screens editor) sets HERO or COMPACT explicitly.
     */
    enum class DrawMode { AUTO, HERO, COMPACT }

    private var kind: MetricKind = initialKind
    private var drawMode: DrawMode = DrawMode.AUTO
    private var samples: FloatArray = FloatArray(0)
    private var labelOverride: String? = null
    private var currentValueText: String = "—"

    /**
     * True while the sensor behind this graph is delivering a reading. A live sensor that reads
     * zero (coasting) is still live, so "waiting" is never guessed from the samples being zero.
     */
    private var sensorLive: Boolean = false
    private var fillBackground: Boolean = false
    private var compactHeader: Boolean = false

    private val linePath = Path()
    private val fillPath = Path()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.CHART_GRID
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.ACCENT
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.withAlpha(FormTheme.ACCENT, FormTheme.CHART_HALO_ALPHA)
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        letterSpacing = 0.11f
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        textAlign = Paint.Align.RIGHT
        fontFeatureSettings = "tnum"
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        textAlign = Paint.Align.RIGHT
    }
    private val waitingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.DIM
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.14f
    }
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.DIM
        textAlign = Paint.Align.LEFT
        fontFeatureSettings = "tnum"
    }

    private var lastShaderHeight = -1f
    private var lastShaderTop = -1f
    private var lastShaderKind: MetricKind? = null

    fun setKind(metricKind: MetricKind) {
        if (kind == metricKind) return
        kind = metricKind
        lastShaderKind = null
        invalidate()
    }

    fun setDrawMode(mode: DrawMode) {
        if (drawMode == mode) return
        drawMode = mode
        invalidate()
    }

    /** Optional: paint `#06090C` ground behind the graph (default false = transparent). */
    fun setFillBackground(fill: Boolean) {
        if (fillBackground == fill) return
        fillBackground = fill
        invalidate()
    }

    /** Hides top header row when the parent cell already draws its own label header. */
    fun setCompactHeader(compact: Boolean) {
        if (compactHeader == compact) return
        compactHeader = compact
        invalidate()
    }

    /**
     * Updates the rolling series from IntArray (e.g. powerSparkline, hrSparkline).
     * [sensorConnected] says whether the sensor is live; when omitted, a non-null
     * [currentValue] is taken to mean it is.
     */
    fun update(
        values: IntArray,
        currentValue: Int? = values.lastOrNull(),
        metricKind: MetricKind = kind,
        customLabel: String? = null,
        sensorConnected: Boolean? = null
    ) {
        val valueText = currentValue?.toString() ?: "—"
        val live = sensorConnected ?: (currentValue != null)
        var same = kind == metricKind && labelOverride == customLabel && currentValueText == valueText &&
            sensorLive == live && samples.size == values.size
        if (same) {
            for (i in values.indices) {
                if (samples[i] != values[i].toFloat()) { same = false; break }
            }
        }
        // The series scrolls by a sample a second, but a flat stretch (coasting, a held
        // target) repeats exactly: then there is nothing new to draw.
        if (same) return
        kind = metricKind
        labelOverride = customLabel
        // The same array is refilled, so a steady stream of updates allocates nothing.
        if (samples.size != values.size) samples = FloatArray(values.size)
        for (i in values.indices) samples[i] = values[i].toFloat()
        currentValueText = valueText
        sensorLive = live
        invalidate()
    }

    /** Updates the rolling series from FloatArray (e.g. elevationSparkline). */
    fun update(
        values: FloatArray,
        currentValue: Float? = values.lastOrNull(),
        metricKind: MetricKind = kind,
        customLabel: String? = null,
        sensorConnected: Boolean? = null
    ) {
        val valueText = currentValue?.toInt()?.toString() ?: "—"
        val live = sensorConnected ?: (currentValue != null)
        if (kind == metricKind && labelOverride == customLabel && currentValueText == valueText &&
            sensorLive == live && samples.contentEquals(values)
        ) return
        kind = metricKind
        labelOverride = customLabel
        if (samples.size != values.size) samples = FloatArray(values.size)
        values.copyInto(samples)
        currentValueText = valueText
        sensorLive = live
        invalidate()
    }

    /** Populates a restrained realistic curve for WYSIWYG editor previews. */
    fun showSamplePreview(metricKind: MetricKind) {
        kind = metricKind
        val demo = when (metricKind) {
            MetricKind.POWER -> intArrayOf(
                215, 224, 232, 240, 268, 285, 294, 288, 272, 260,
                254, 262, 279, 296, 305, 292, 284, 276, 281, 288
            )
            MetricKind.HR -> intArrayOf(
                142, 143, 145, 146, 148, 150, 152, 153, 152, 151,
                152, 153, 155, 156, 157, 156, 155, 154, 155, 156
            )
            MetricKind.ELEVATION -> intArrayOf(
                365, 368, 372, 376, 381, 386, 392, 397, 402, 405,
                408, 411, 415, 418, 421, 420, 418, 416, 414, 412
            )
        }
        update(demo, demo.last(), metricKind)
    }

    private fun refreshShaders(topY: Float, bottomY: Float) {
        if (lastShaderTop == topY && lastShaderHeight == bottomY && lastShaderKind == kind) return
        lastShaderTop = topY
        lastShaderHeight = bottomY
        lastShaderKind = kind

        val strokeCol = when (kind) {
            MetricKind.POWER -> FormTheme.ACCENT
            MetricKind.HR -> FormTheme.INK
            MetricKind.ELEVATION -> FormTheme.DOT_ACCENT
        }
        val fillTop = FormTheme.withAlpha(strokeCol, FormTheme.CHART_FILL_TOP_ALPHA)
        val fillBot = FormTheme.withAlpha(strokeCol, FormTheme.CHART_FILL_BOTTOM_ALPHA)
        val haloCol = FormTheme.withAlpha(strokeCol, FormTheme.CHART_HALO_ALPHA)
        linePaint.color = strokeCol
        dotHaloPaint.color = haloCol
        fillPaint.shader = LinearGradient(
            0f, topY, 0f, bottomY,
            intArrayOf(fillTop, fillBot),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (fillBackground) {
            canvas.drawColor(FormTheme.GROUND)
        }

        val dp = resources.displayMetrics.density
        val isHero = when (drawMode) {
            DrawMode.HERO -> true
            DrawMode.COMPACT -> false
            DrawMode.AUTO -> h >= 120f * dp
        }
        val padH = (if (isHero) 12f else 6f) * dp
        val padTop = (if (isHero) 8f else 4f) * dp
        val padBot = (if (isHero) 8f else 4f) * dp

        labelPaint.typeface = FormTheme.fontBold
        valuePaint.typeface = FormTheme.fontSemiBold
        unitPaint.typeface = FormTheme.fontMedium
        waitingPaint.typeface = FormTheme.fontBold
        scalePaint.typeface = FormTheme.fontMedium

        // Waiting = nothing to plot yet, or (power / HR) the sensor is silent and never produced
        // a reading in this window. A connected sensor reading 0 draws a flat line and shows "0".
        val needsSensor = kind == MetricKind.POWER || kind == MetricKind.HR
        val waiting = samples.size < 2 || (needsSensor && !sensorLive && samples.none { it > 0f })
        val effectiveValueText = currentValueText

        var chartTop = padTop
        if (!compactHeader) {
            val labelSz = (if (isHero) 10.5f else 9f) * dp
            val valSz = (if (isHero) 22f else 15.5f) * dp
            val unitSz = (if (isHero) 11f else 9.5f) * dp

            labelPaint.textSize = labelSz
            valuePaint.textSize = valSz
            unitPaint.textSize = unitSz

            val headerBaseline = padTop + max(labelSz, valSz * 0.85f)
            canvas.drawText(labelOverride ?: kind.defaultLabel, padH, headerBaseline - (if (isHero) 4f else 2f) * dp, labelPaint)

            val unitStr = if (effectiveValueText != "—" && kind.unit.isNotEmpty()) " ${kind.unit}" else ""
            val unitW = if (unitStr.isNotEmpty()) unitPaint.measureText(unitStr) else 0f
            if (unitStr.isNotEmpty()) {
                canvas.drawText(unitStr, w - padH, headerBaseline, unitPaint)
            }
            canvas.drawText(effectiveValueText, w - padH - unitW, headerBaseline, valuePaint)

            chartTop = headerBaseline + (if (isHero) 10f else 6f) * dp
        }

        val chartLeft = padH
        val chartRight = w - padH
        val chartBottom = h - padBot
        val chartW = (chartRight - chartLeft).coerceAtLeast(1f)
        val chartH = (chartBottom - chartTop).coerceAtLeast(1f)

        // Subtle mid & bottom reference hairlines
        gridPaint.strokeWidth = 1f * dp
        val midY = chartTop + chartH * 0.5f
        canvas.drawLine(chartLeft, midY, chartRight, midY, gridPaint)
        canvas.drawLine(chartLeft, chartBottom, chartRight, chartBottom, gridPaint)

        if (waiting) {
            waitingPaint.letterSpacing = 0.12f
            waitingPaint.textSize = (if (isHero) 10.5f else 9f) * dp
            val waitText = when (kind) {
                MetricKind.POWER -> "WAITING FOR POWER"
                MetricKind.HR -> "WAITING FOR HR"
                MetricKind.ELEVATION -> "WAITING FOR GPS"
            }
            canvas.drawText(waitText, w * 0.5f, chartTop + chartH * 0.56f, waitingPaint)
            return
        }

        var minVal = Float.MAX_VALUE
        var maxVal = -Float.MAX_VALUE
        for (v in samples) {
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        val rawSpan = maxVal - minVal
        val minSpan = when (kind) {
            MetricKind.POWER -> 40f
            MetricKind.HR -> 12f
            MetricKind.ELEVATION -> 10f
        }
        val padRange = max(1f, max(rawSpan, minSpan) * 0.14f)
        val lo = minVal - padRange
        val hi = maxVal + padRange
        val span = max(1f, hi - lo)

        refreshShaders(chartTop, chartBottom)

        val n = samples.size
        val stepX = chartW / (n - 1).toFloat()

        linePath.reset()
        fillPath.reset()

        var prevX = chartLeft
        var prevY = chartBottom - ((samples[0] - lo) / span).coerceIn(0f, 1f) * chartH
        linePath.moveTo(prevX, prevY)
        fillPath.moveTo(chartLeft, chartBottom)
        fillPath.lineTo(prevX, prevY)

        var lastX = prevX
        var lastY = prevY
        for (i in 1 until n) {
            val x = chartLeft + i * stepX
            val y = chartBottom - ((samples[i] - lo) / span).coerceIn(0f, 1f) * chartH
            val midX = (prevX + x) * 0.5f
            linePath.cubicTo(midX, prevY, midX, y, x, y)
            fillPath.cubicTo(midX, prevY, midX, y, x, y)
            prevX = x
            prevY = y
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, chartBottom)
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        linePaint.strokeWidth = (if (isHero) 2.2f else 1.8f) * dp
        canvas.drawPath(linePath, linePaint)

        // Subtle live indicator dot on the latest telemetry sample
        val dotR = (if (isHero) 3.0f else 2.2f) * dp
        canvas.drawCircle(lastX, lastY, dotR * 2.1f, dotHaloPaint)
        canvas.drawCircle(lastX, lastY, dotR, dotPaint)

        // Subtle peak annotation in Hero mode
        if (isHero) {
            scalePaint.textSize = 9.5f * dp
            canvas.drawText("${maxVal.toInt()}", chartLeft, chartTop + 9.5f * dp, scalePaint)
            canvas.drawText("${minVal.toInt()}", chartLeft, chartBottom - 3f * dp, scalePaint)
        }
    }
}
