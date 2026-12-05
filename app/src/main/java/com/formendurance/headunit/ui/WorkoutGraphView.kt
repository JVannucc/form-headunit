package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.formendurance.headunit.model.FlatInterval
import com.formendurance.headunit.model.RadarTarget

/**
 * Height-scaled Form Endurance workout interval bars (matching the Form Trainer & ProfileChart):
 *  - Width proportional to step duration
 *  - Height proportional to %FTP target intensity (bottom-aligned)
 *  - Restrained Steel palette: #315342 done, #75C69B active, #263039–#3A4856 upcoming
 *  - Crisp white playhead cursor sweeping across the active interval in real time
 */
class WorkoutGraphView(context: Context) : View(context) {

    private var intervals: List<FlatInterval> = emptyList()
    private var elapsedSec: Int = 0
    private var ftpWatts: Int = 250

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.WHITE
        strokeWidth = 3f
    }
    private val ftpLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#339CA6B0")
        strokeWidth = 1.5f
    }
    private val rect = RectF()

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

        val density = resources.displayMetrics.density
        val totalSec = intervals.sumOf { it.durationSec }.coerceAtLeast(1).toFloat()
        val maxWatts = (intervals.maxOfOrNull { it.targetMaxWatts ?: ftpWatts } ?: ftpWatts)
            .coerceAtLeast((ftpWatts * 1.15).toInt()).toFloat()

        // Subtle 100% FTP reference hairline
        val ftpY = h - ((ftpWatts / maxWatts).coerceIn(0.1f, 0.95f) * (h - 4f))
        canvas.drawLine(0f, ftpY, w, ftpY, ftpLinePaint)

        val gap = 2.5f * density
        val radius = 3f * density
        val usableW = (w - gap * (intervals.size - 1)).coerceAtLeast(1f)

        var x = 0f
        var accSec = 0
        for (step in intervals) {
            val stepW = ((step.durationSec / totalSec) * usableW).coerceAtLeast(4f)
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
                    Color.argb(alpha, 0x3A, 0x48, 0x56)
                }
            }

            rect.set(x, h - barH, x + stepW, h)
            canvas.drawRoundRect(rect, radius, radius, barPaint)
            x += stepW + gap
            accSec += step.durationSec
        }

        // Live progress playhead during active ride
        if (elapsedSec > 0) {
            val cx = (elapsedSec.coerceAtMost(totalSec.toInt()) / totalSec) * w
            canvas.drawLine(cx, 0f, cx, h, cursorPaint)
        }
    }
}
