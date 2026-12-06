package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import com.formendurance.headunit.model.RadarTarget

/**
 * Full-height right-edge Rear Radar threat overlay (Garmin Varia / Coospo TR70).
 * Sits transparently over every screen. It lights nothing when the road is clear, an
 * amber/red strip with vehicle dots when cars approach, and a dashed grey strip when the
 * radar drops out mid-ride, so that "no cars" and "no radar" never look the same.
 */
class RadarOverlayView(context: Context) : View(context) {

    private sealed class State {
        /** No radar linked. Nothing drawn. */
        object NoRadar : State()
        /** Radar linked, road clear. Nothing drawn. */
        object Clear : State()
        data class Vehicles(val targets: List<RadarTarget>) : State()
        /** Short all-clear flash after the last vehicle has gone. */
        data class JustCleared(val untilMs: Long) : State()
        /** The radar was linked on this ride and has stopped reporting. */
        object SignalLost : State()
    }

    private var state: State = State.NoRadar

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(6f)), 0f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.WHITE }
    private val dotOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.OLED_BLACK
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val rect = RectF()

    /**
     * @param linked whether a radar is connected right now
     * @param riding whether a ride is being recorded; a lost radar is only flagged during one
     */
    fun update(targets: List<RadarTarget>, linked: Boolean, riding: Boolean) {
        val now = SystemClock.uptimeMillis()
        val prev = state
        val next: State = when {
            targets.isNotEmpty() -> State.Vehicles(targets)
            !linked -> if (riding && prev !is State.NoRadar) State.SignalLost else State.NoRadar
            prev is State.Vehicles -> State.JustCleared(now + CLEAR_FLASH_MS)
            prev is State.JustCleared && now < prev.untilMs -> prev
            else -> State.Clear
        }
        if (next == prev) return
        state = next
        if (next is State.JustCleared && prev !is State.JustCleared) {
            // Redraw once the flash is due to end, even if no further snapshot arrives.
            postDelayed({ update(emptyList(), linked = true, riding = riding) }, CLEAR_FLASH_MS + 50L)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val stripW = dp(9f)
        val left = w - stripW
        val inset = dp(6f)
        val radius = dp(4f)
        rect.set(left, inset, w - dp(1f), h - inset)

        when (val s = state) {
            is State.NoRadar, is State.Clear -> return
            is State.SignalLost -> {
                canvas.drawRoundRect(rect, radius, radius, lostPaint)
            }
            is State.JustCleared -> {
                barPaint.color = FormTheme.ACCENT
                canvas.drawRoundRect(rect, radius, radius, barPaint)
            }
            is State.Vehicles -> {
                val maxThreat = s.targets.maxOf { it.threatLevel }
                barPaint.color = if (maxThreat >= 2) FormTheme.ALERT_RED else FormTheme.WARN_AMBER
                canvas.drawRoundRect(rect, radius, radius, barPaint)
                val dotR = dp(3.3f)
                val travelInset = dp(13f)
                val cx = left + (stripW - dp(1f)) / 2f
                for (t in s.targets) {
                    val norm = (t.distanceMeters / 140f).coerceIn(0f, 1f)
                    val cy = travelInset + norm * (h - 2 * travelInset) // top = closest, bottom = 140 m
                    canvas.drawCircle(cx, cy, dotR, dotPaint)
                    canvas.drawCircle(cx, cy, dotR, dotOutline)
                }
            }
        }
    }

    private companion object {
        const val CLEAR_FLASH_MS = 1_800L
    }
}
