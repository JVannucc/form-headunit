package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.formendurance.headunit.model.RadarTarget

/**
 * Full-height right-edge Rear Radar threat overlay (Garmin Varia / Coospo TR70).
 * Sits transparently over EVERY ride page — draws nothing (0 pixels lit) when the road is clear,
 * and lights up a vivid amber/red threat bar + animated vehicle dots when cars approach.
 */
class RadarOverlayView(context: Context) : View(context) {
    private var targets: List<RadarTarget> = emptyList()
    private var clearFlashUntilMs: Long = 0L

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val dotOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val rect = RectF()

    fun update(nextTargets: List<RadarTarget>) {
        val hadTargets = targets.isNotEmpty()
        targets = nextTargets
        if (hadTargets && nextTargets.isEmpty()) {
            clearFlashUntilMs = System.currentTimeMillis() + 1_800L
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.currentTimeMillis()
        val showClear = targets.isEmpty() && now < clearFlashUntilMs
        if (targets.isEmpty() && !showClear) return

        val w = width.toFloat()
        val h = height.toFloat()
        val stripW = 24f
        val left = w - stripW

        val maxThreat = targets.maxOfOrNull { it.threatLevel } ?: 0
        barPaint.color = when {
            showClear -> FormTheme.ACCENT
            maxThreat >= 2 -> FormTheme.ALERT_RED
            else -> FormTheme.WARN_AMBER
        }

        rect.set(left, 16f, w - 2f, h - 16f)
        canvas.drawRoundRect(rect, 10f, 10f, barPaint)

        for (t in targets) {
            val norm = (t.distanceMeters / 140f).coerceIn(0f, 1f)
            val cy = 36f + norm * (h - 72f) // top = closest (0m), bottom = 140m
            val cx = left + (stripW - 2f) / 2f
            canvas.drawCircle(cx, cy, 9f, dotPaint)
            canvas.drawCircle(cx, cy, 9f, dotOutline)
        }
    }
}
