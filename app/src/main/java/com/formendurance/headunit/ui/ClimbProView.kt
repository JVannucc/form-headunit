package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.formendurance.headunit.model.ClimbProState
import java.util.Locale
import kotlin.math.max

/**
 * Garmin ClimbPro-style elevation profile graph in Form Endurance's Steel aesthetic:
 *  - Draws the full hill profile ahead with subtle gradient-severity shading
 *  - Sweeps a crisp white live progress cursor across the climb
 *  - Shows Climb #/N, CAT badge, Distance Remaining, Ascent Remaining, and Avg Grade Remaining
 *
 * [update] is the only thing that changes this view's visibility: a climb shows it, null hides it.
 */
class ClimbProView(context: Context) : View(context) {
    private var state: ClimbProState? = null

    private val density = context.resources.displayMetrics.density

    private val fillPath = Path()
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.WHITE
        strokeWidth = 1.5f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        textSize = 14f * density
        typeface = FormTheme.fontBold
        letterSpacing = 0.04f
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.ACCENT
        textSize = 13f * density
        typeface = FormTheme.fontSemiBold
        fontFeatureSettings = "tnum"
    }

    fun update(next: ClimbProState?) {
        visibility = if (next != null) VISIBLE else GONE
        // The service sends a fresh state every second; most of them repeat the last one.
        if (next == state) return
        state = next
        if (next != null) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawColor(FormTheme.PAD_BG)
        titlePaint.typeface = FormTheme.fontBold
        metaPaint.typeface = FormTheme.fontSemiBold

        val padX = 12f * density
        val head = if (s.active) {
            "CLIMB ${s.climbNumber}/${s.totalClimbs} · CAT ${s.category}"
        } else {
            "CLIMB ${s.climbNumber}/${s.totalClimbs} IN ${s.distanceToStartM.toInt()} m"
        }
        canvas.drawText(head, padX, 20f * density, titlePaint)

        val remKm = s.distanceRemainingM / 1000.0
        val stats = String.format(
            Locale.US,
            "%.2f km left · +%d m · %.1f%% avg",
            remKm,
            s.ascentRemainingM.toInt(),
            s.avgGradeRemainingPct
        )
        canvas.drawText(stats, padX, 39f * density, metaPaint)

        val pts = s.profileSlice
        if (pts.size < 2) return

        val topY = 48f * density
        val botY = h - 4f * density
        val chartH = max(12f * density, botY - topY)
        val minEle = pts.minOf { it.elevationM }
        val spanEle = max(10.0, pts.maxOf { it.elevationM } - minEle)
        val startD = pts.first().distanceM
        val spanD = max(10.0, pts.last().distanceM - startD)
        // One distance-to-x mapping for the profile and the cursor, so they cannot disagree.
        fun xAt(distanceM: Double): Float = ((distanceM - startD) / spanD).toFloat() * w

        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            val x1 = xAt(a.distanceM)
            val x2 = xAt(b.distanceM)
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

        // Live progress cursor, at the rider's real distance along the route. On the climb it is
        // kept inside the drawn slice (a thinned route may start the slice a little after the
        // foot); while approaching it is hidden until the rider is within the slice.
        val endD = pts.last().distanceM
        val riderD = s.courseDistanceM
        val cursorD = when {
            s.active -> riderD.coerceIn(startD, endD)
            riderD in startD..endD -> riderD
            else -> null
        }
        if (cursorD != null) {
            val cx = xAt(cursorD)
            canvas.drawLine(cx, topY, cx, botY, cursorPaint)
        }
    }

    private fun gradeColor(grade: Double): Int {
        val ramp = FormTheme.CLIMB_GRADE_RAMP
        return when {
            grade < 3.0 -> ramp[0]
            grade < 6.0 -> ramp[1]
            grade < 9.0 -> ramp[2]
            grade < 12.0 -> ramp[3]
            else -> ramp[4]
        }
    }
}
