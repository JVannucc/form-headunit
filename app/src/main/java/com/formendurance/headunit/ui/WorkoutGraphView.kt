package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.formendurance.headunit.model.FlatInterval
import com.formendurance.headunit.model.RadarTarget
import kotlin.math.max
import kotlin.math.min

/**
 * Height-scaled Form Endurance workout interval bars (matching the Form Trainer & ProfileChart):
 *  - Width proportional to step duration
 *  - Height proportional to %FTP target intensity (bottom-aligned)
 *  - Restrained Steel palette: STEP_DONE done, ACCENT active, WORKOUT_STEP_UPCOMING upcoming
 *  - Crisp white playhead cursor sweeping across the active interval in real time
 */
class WorkoutGraphView(context: Context) : View(context) {

    private var intervals: List<FlatInterval> = emptyList()
    private var elapsedSec: Int = 0
    private var ftpWatts: Int = 250

    private val density = context.resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.WHITE
        strokeWidth = 1.1f * density
    }
    private val ftpLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.WORKOUT_FTP_LINE
        strokeWidth = 0.55f * density
    }
    private val rect = RectF()
    private var barWidths = FloatArray(0)

    fun update(intervals: List<FlatInterval>, elapsedSec: Int, ftpWatts: Int, radarTargets: List<RadarTarget>) {
        this.intervals = intervals
        this.elapsedSec = elapsedSec
        this.ftpWatts = ftpWatts.coerceAtLeast(100)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || intervals.isEmpty()) return

        val n = intervals.size
        val totalSec = intervals.sumOf { it.durationSec }.coerceAtLeast(1).toFloat()
        val maxWatts = (intervals.maxOfOrNull { it.targetMaxWatts ?: ftpWatts } ?: ftpWatts)
            .coerceAtLeast((ftpWatts * 1.15).toInt()).toFloat()

        // Subtle 100% FTP reference hairline
        val ftpY = h - ((ftpWatts / maxWatts).coerceIn(0.1f, 0.95f) * (h - 4f))
        canvas.drawLine(0f, ftpY, w, ftpY, ftpLinePaint)

        // Lay the bars out first, so the bars and the playhead share one x mapping and the
        // row always ends exactly at the right edge, however many short steps there are.
        val gap = if (n > 1) min(2.5f * density, (w * 0.3f) / (n - 1)) else 0f
        val radius = 3f * density
        val usableW = (w - gap * (n - 1)).coerceAtLeast(1f)
        val minBarW = min(4f, usableW / n)
        if (barWidths.size != n) barWidths = FloatArray(n)
        var widthSum = 0f
        for (i in 0 until n) {
            barWidths[i] = max((intervals[i].durationSec / totalSec) * usableW, minBarW)
            widthSum += barWidths[i]
        }
        val fit = if (widthSum > usableW) usableW / widthSum else 1f

        var x = 0f
        var accSec = 0
        var playheadX = -1f
        for (i in 0 until n) {
            val step = intervals[i]
            val stepW = barWidths[i] * fit
            val midW = ((step.targetMinWatts ?: (ftpWatts * 0.60).toInt()) +
                (step.targetMaxWatts ?: (ftpWatts * 0.70).toInt())) / 2f
            val intensity = (midW / maxWatts).coerceIn(0.22f, 1.0f)
            val barH = intensity * (h - 4f)

            val isDone = elapsedSec >= accSec + step.durationSec
            val isActive = elapsedSec in accSec until (accSec + step.durationSec)

            barPaint.color = when {
                isActive -> FormTheme.ACCENT
                isDone -> FormTheme.STEP_DONE
                else -> {
                    // Subtle intensity shading on upcoming Steel bars (no rainbow clutter)
                    val alpha = (130 + (intensity * 125).toInt()).coerceIn(130, 255)
                    FormTheme.withAlpha(FormTheme.WORKOUT_STEP_UPCOMING, alpha)
                }
            }

            rect.set(x, h - barH, x + stepW, h)
            canvas.drawRoundRect(rect, radius, radius, barPaint)

            if (isActive) {
                // Inside the active bar, at the fraction of that step already ridden.
                playheadX = x + ((elapsedSec - accSec).toFloat() / step.durationSec) * stepW
            }
            x += stepW + gap
            accSec += step.durationSec
        }

        // Live progress playhead during active ride
        if (elapsedSec > 0) {
            // No active step means the workout is finished: park the playhead at the end.
            val cx = (if (playheadX >= 0f) playheadX else x - gap).coerceIn(0f, w)
            canvas.drawLine(cx, 0f, cx, h, cursorPaint)
        }
    }
}
