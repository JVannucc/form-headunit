package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * Pure monochrome Form Steel vector icons for the bottom navigation bar —
 * matching form-mobile's exact TabIcon glyphs with zero system emoji.
 */
class NavIconView(
    context: Context,
    private val kind: Kind,
    color: Int
) : View(context) {

    enum class Kind { OVERVIEW, ACTIVITIES, ROUTES, TRAINER, SENSORS }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val arcRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        val ox = (width - s) * 0.5f
        val oy = (height - s) * 0.5f
        val u = s / 24f
        strokePaint.strokeWidth = 1.9f * u

        canvas.save()
        canvas.translate(ox, oy)
        when (kind) {
            Kind.OVERVIEW -> {
                // Speedometer / gauge arc + needle (matches form-mobile Overview icon)
                arcRect.set(3.5f * u, 5f * u, 20.5f * u, 22f * u)
                canvas.drawArc(arcRect, 180f, 180f, false, strokePaint)
                canvas.drawLine(3.5f * u, 16.5f * u, 20.5f * u, 16.5f * u, strokePaint)
                canvas.drawLine(12f * u, 16.5f * u, 15.8f * u, 10.2f * u, strokePaint)
                canvas.drawCircle(12f * u, 16.5f * u, 1.6f * u, fillPaint)
            }
            Kind.ACTIVITIES -> {
                // 3-column bar chart (matches form-mobile Activities icon)
                canvas.drawRoundRect(RectF(4f * u, 13f * u, 8f * u, 19.5f * u), 1f * u, 1f * u, strokePaint)
                canvas.drawRoundRect(RectF(10f * u, 9f * u, 14f * u, 19.5f * u), 1f * u, 1f * u, strokePaint)
                canvas.drawRoundRect(RectF(16f * u, 5f * u, 20f * u, 19.5f * u), 1f * u, 1f * u, strokePaint)
            }
            Kind.ROUTES -> {
                // S-curve route with start & end nodes (matches form-mobile Courses icon)
                canvas.drawCircle(6.5f * u, 6.5f * u, 2.2f * u, strokePaint)
                canvas.drawCircle(17.5f * u, 17.5f * u, 2.2f * u, strokePaint)
                path.reset()
                path.moveTo(8.7f * u, 6.5f * u)
                path.lineTo(15f * u, 6.5f * u)
                path.cubicTo(19f * u, 6.5f * u, 19f * u, 12f * u, 15f * u, 12f * u)
                path.lineTo(9f * u, 12f * u)
                path.cubicTo(5f * u, 12f * u, 5f * u, 17.5f * u, 9f * u, 17.5f * u)
                path.lineTo(15.3f * u, 17.5f * u)
                canvas.drawPath(path, strokePaint)
            }
            Kind.TRAINER -> {
                // Clean monochrome lightning bolt (matches form-mobile Workout icon)
                path.reset()
                path.moveTo(13.2f * u, 3.2f * u)
                path.lineTo(6.2f * u, 13.2f * u)
                path.lineTo(11.6f * u, 13.2f * u)
                path.lineTo(10.8f * u, 20.8f * u)
                path.lineTo(17.8f * u, 10.8f * u)
                path.lineTo(12.4f * u, 10.8f * u)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            Kind.SENSORS -> {
                // 3 crisp horizontal dots (matches form-mobile More icon)
                canvas.drawCircle(6f * u, 12f * u, 1.5f * u, fillPaint)
                canvas.drawCircle(12f * u, 12f * u, 1.5f * u, fillPaint)
                canvas.drawCircle(18f * u, 12f * u, 1.5f * u, fillPaint)
            }
        }
        canvas.restore()
    }
}
