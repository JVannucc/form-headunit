package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View
import com.formendurance.headunit.model.ClimbProState
import java.util.Locale
import kotlin.math.max

/**
 * Garmin ClimbPro-style elevation profile graph in Form Endurance's Steel aesthetic:
 *  - Draws the full hill profile ahead with subtle gradient-severity shading
 *  - Sweeps a crisp white live progress cursor across the climb
 *  - Shows Climb #/N, CAT badge, Distance Remaining, Ascent Remaining, and Avg Grade Remaining
 */
class ClimbProView(context: Context) : View(context) {
    private var state: ClimbProState? = null

    private val fillPath = Path()
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.WHITE
        strokeWidth = 4f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        textSize = 28f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.ACCENT
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
    }

    fun update(next: ClimbProState?) {
        state = next
        visibility = if (next != null) VISIBLE else GONE
        if (next != null) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawColor(FormTheme.PAD_BG)

        val head = if (s.active) {
            "CLIMB ${s.climbNumber}/${s.totalClimbs} · CAT ${s.category}"
        } else {
            "CLIMB ${s.climbNumber}/${s.totalClimbs} IN ${s.distanceToStartM.toInt()} m"
        }
        canvas.drawText(head, 16f, 34f, titlePaint)

        val remKm = s.distanceRemainingM / 1000.0
        val stats = String.format(
            Locale.US,
            "%.2f km left · +%d m · %.1f%% avg",
            remKm,
            s.ascentRemainingM.toInt(),
            s.avgGradeRemainingPct
        )
        canvas.drawText(stats, 16f, 64f, metaPaint)

        val pts = s.profileSlice
        if (pts.size < 2) return

        val topY = 76f
        val botY = h - 10f
        val chartH = max(24f, botY - topY)
        val minEle = pts.minOf { it.elevationM }
        val spanEle = max(10.0, pts.maxOf { it.elevationM } - minEle)
        val startD = pts.first().distanceM
        val spanD = max(10.0, pts.last().distanceM - startD)

        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            val x1 = ((a.distanceM - startD) / spanD).toFloat() * w
            val x2 = ((b.distanceM - startD) / spanD).toFloat() * w
            val y1 = botY - ((a.elevationM - minEle) / spanEle).toFloat() * chartH
            val y2 = botY - ((b.elevationM - minEle) / spanEle).toFloat() * chartH

            val segD = max(1.0, b.distanceM - a.distanceM)
            val grade = ((b.elevationM - a.elevationM) / segD) * 100.0
            segPaint.color = gradeColor(grade)

            fillPath.reset()
            fillPath.moveTo(x1, botY)
            fillPath.lineTo(x1, y1)
            fillPath.lineTo(x2, y2)
            fillPath.lineTo(x2, botY)
            fillPath.close()
            canvas.drawPath(fillPath, segPaint)
            canvas.drawLine(x1, y1, x2, y2, linePaint)
        }

        // Live progress cursor
        val cx = s.progressFrac * w
        canvas.drawLine(cx, topY, cx, botY, cursorPaint)
    }

    private fun gradeColor(grade: Double): Int = when {
        grade < 3.0 -> Color.parseColor("#33315342")
        grade < 6.0 -> Color.parseColor("#8875C69B")
        grade < 9.0 -> Color.parseColor("#AA D9A441".replace(" ", ""))
        grade < 12.0 -> Color.parseColor("#BBC2643C")
        else -> Color.parseColor("#CCC94A4A")
    }
}
