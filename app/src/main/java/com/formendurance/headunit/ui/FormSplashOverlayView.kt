package com.formendurance.headunit.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Ultra-crisp 420ms Form Endurance wake animation using the official 3-bar FormMark
 * and Inter SemiBold wordmark on #06090c Steel ground.
 */
class FormSplashOverlayView(context: Context) : View(context) {
    private var progress = 0f
    private var activeAnim: ValueAnimator? = null
    private var subtitle = "BIKE COMPUTER"

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.FILL
    }
    private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        textAlign = Paint.Align.CENTER
        typeface = FormTheme.fontSemiBold
        letterSpacing = -0.02f
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        textAlign = Paint.Align.CENTER
        typeface = FormTheme.fontBold
        letterSpacing = 0.18f
    }
    private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.ACCENT
        style = Paint.Style.FILL
    }

    fun playWake(batteryPct: Int) {
        activeAnim?.cancel()
        subtitle = if (batteryPct > 0) "BIKE COMPUTER  ·  $batteryPct%" else "BIKE COMPUTER"
        wordPaint.typeface = FormTheme.fontSemiBold
        subPaint.typeface = FormTheme.fontBold
        visibility = VISIBLE
        alpha = 1f
        progress = 0f
        activeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                progress = it.animatedValue as Float
                alpha = if (progress > 0.72f) ((1f - progress) / 0.28f).coerceIn(0f, 1f) else 1f
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    visibility = GONE
                    alpha = 1f
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        // Ends the wake animation (and hides the overlay) if the activity goes away mid-play.
        activeAnim?.cancel()
        activeAnim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val dp = resources.displayMetrics.density
        canvas.drawColor(FormTheme.GROUND)

        val cx = w * 0.5f
        val cy = h * 0.44f
        val scale = 0.94f + 0.06f * (progress / 0.6f).coerceIn(0f, 1f)
        val markSize = 48f * dp * scale
        val s = markSize / 100f
        val mx = cx - markSize * 0.5f
        val my = cy - markSize * 0.5f

        val barAlpha = (255f * (progress / 0.35f).coerceIn(0f, 1f)).toInt()
        barPaint.alpha = barAlpha
        // Staggered horizontal wipe of the 3 official FormMark bars
        val p1 = (progress / 0.32f).coerceIn(0f, 1f)
        val p2 = ((progress - 0.06f) / 0.32f).coerceIn(0f, 1f)
        val p3 = ((progress - 0.12f) / 0.32f).coerceIn(0f, 1f)
        canvas.drawRect(mx + 15f * s, my + 14f * s, mx + (15f + 70f * p1) * s, my + 30f * s, barPaint)
        canvas.drawRect(mx + 15f * s, my + 42f * s, mx + (15f + 52f * p2) * s, my + 58f * s, barPaint)
        canvas.drawRect(mx + 15f * s, my + 70f * s, mx + (15f + 30f * p3) * s, my + 86f * s, barPaint)

        wordPaint.textSize = 24f * dp
        wordPaint.alpha = barAlpha
        canvas.drawText("Form", cx, my + markSize + 30f * dp, wordPaint)

        // Subtle #75c69b accent line
        val ruleHalf = 22f * dp * (progress / 0.45f).coerceIn(0f, 1f)
        rulePaint.alpha = barAlpha
        canvas.drawRoundRect(
            RectF(cx - ruleHalf, my + markSize + 40f * dp, cx + ruleHalf, my + markSize + 42f * dp),
            dp, dp, rulePaint
        )

        subPaint.textSize = 9.5f * dp
        subPaint.alpha = (210f * ((progress - 0.15f) / 0.35f).coerceIn(0f, 1f)).toInt()
        canvas.drawText(subtitle, cx, my + markSize + 60f * dp, subPaint)
    }
}
