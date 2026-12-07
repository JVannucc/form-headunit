package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.*
import android.view.View

/**
 * Pixel-perfect native Android replica of Form Mobile's editorial "Your next session"
 * Overview hero card: full-bleed moody cycling photography on the right, multi-stop dark
 * Steel vignette scrim on the left/bottom, 24dp rounded frame with 1dp LINE hairline,
 * top-right ↗ arrow, and Inter SemiBold editorial typography.
 */
class EditorialHeroCardView(context: Context) : View(context) {
    private var eyebrowText = "Your next session · Today"
    private var sportText = "Ride"
    private var titleText = "Ready to ride"
    private var durationText = "Free ride"
    private var artAsset = "art/cycling.jpg"

    private var photoBitmap: Bitmap? = null
    private val photoRect = RectF()

    private val clipPath = Path()
    private val cardRect = RectF()
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrimBottomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = FormTheme.LINE
    }
    private val eyebrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK_SOFT
        typeface = FormTheme.fontMedium
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        typeface = FormTheme.fontMedium
        textAlign = Paint.Align.RIGHT
    }
    private val sportPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK_SOFT
        typeface = FormTheme.fontMedium
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        typeface = FormTheme.fontSemiBold
        letterSpacing = -0.03f
    }
    private val durationPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK_SOFT
        typeface = FormTheme.fontMedium
    }

    init {
        isClickable = true
        isFocusable = true
        foreground = FormTheme.pressable(context, null, 24f)
    }

    fun update(
        eyebrow: String,
        sport: String,
        title: String,
        duration: String,
        artAsset: String = "art/cycling.jpg"
    ) {
        eyebrowText = eyebrow
        sportText = sport
        titleText = title
        durationText = duration
        eyebrowPaint.typeface = FormTheme.fontMedium
        arrowPaint.typeface = FormTheme.fontMedium
        sportPaint.typeface = FormTheme.fontMedium
        titlePaint.typeface = FormTheme.fontSemiBold
        durationPaint.typeface = FormTheme.fontMedium
        if (this.artAsset != artAsset) {
            this.artAsset = artAsset
            if (width > 0 && height > 0) {
                val targetAsset = artAsset
                FormArtwork.request(context, targetAsset, width, height) { art ->
                    if (this.artAsset == targetAsset) {
                        photoBitmap = art
                        invalidate()
                    }
                }
            }
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val targetAsset = artAsset
        FormArtwork.request(context, targetAsset, w, h) { art ->
            if (this.artAsset == targetAsset) {
                photoBitmap = art
                invalidate()
            }
        }
        val wf = w.toFloat()
        val hf = h.toFloat()
        scrimLeftPaint.shader = LinearGradient(
            0f, 0f, wf, 0f,
            intArrayOf(
                FormTheme.photoScrim(0xFA),
                FormTheme.photoScrim(0xE6),
                FormTheme.photoScrim(0x8C),
                FormTheme.photoScrim(0x2E)
            ),
            floatArrayOf(0f, 0.38f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        scrimBottomPaint.shader = LinearGradient(
            0f, hf * 0.35f, 0f, hf,
            intArrayOf(
                FormTheme.photoScrim(0x00),
                FormTheme.photoScrim(0x99),
                FormTheme.photoScrim(0xEB)
            ),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val dp = resources.displayMetrics.density
        val radius = 24f * dp
        val pad = 20f * dp

        cardRect.set(0.5f * dp, 0.5f * dp, w - 0.5f * dp, h - 0.5f * dp)
        clipPath.reset()
        clipPath.addRoundRect(cardRect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(FormTheme.PANEL)

        // Full-bleed cycling photo anchored slightly right so the rider emerges cleanly
        photoBitmap?.let { bmp ->
            val scale = maxOf(w / bmp.width.toFloat(), h / bmp.height.toFloat())
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val dx = (w - dw) * 0.72f
            val dy = (h - dh) * 0.30f
            photoRect.set(dx, dy, dx + dw, dy + dh)
            canvas.drawBitmap(bmp, null, photoRect, bmpPaint)
        }

        // Moody Steel dark vignette scrims
        canvas.drawRect(cardRect, scrimLeftPaint)
        canvas.drawRect(cardRect, scrimBottomPaint)

        // Top row: "Your next session · Today" + "↗"
        eyebrowPaint.textSize = 13f * dp
        arrowPaint.textSize = 20f * dp
        // Leave room for the arrow so a long eyebrow stops before it instead of running under it.
        val eyebrowMaxW = w - pad * 2f - arrowPaint.measureText("↗") - 8f * dp
        canvas.drawText(clipText(eyebrowText, eyebrowPaint, eyebrowMaxW), pad, pad + 14f * dp, eyebrowPaint)
        canvas.drawText("↗", w - pad, pad + 17f * dp, arrowPaint)

        // Bottom-left editorial stack: Sport -> Title -> Duration ↗
        durationPaint.textSize = 14.5f * dp
        val durY = h - pad - 2f * dp
        canvas.drawText(clipText("$durationText   ↗", durationPaint, w - pad * 2f), pad, durY, durationPaint)

        titlePaint.textSize = 29f * dp
        val titleY = durY - 28f * dp
        val clippedTitle = clipText(titleText, titlePaint, w - pad * 2f)
        canvas.drawText(clippedTitle, pad, titleY, titlePaint)

        sportPaint.textSize = 13f * dp
        canvas.drawText(sportText, pad, titleY - 36f * dp, sportPaint)

        canvas.restore()

        // Crisp 1dp Steel hairline border
        borderPaint.strokeWidth = 1f * dp
        canvas.drawRoundRect(cardRect, radius, radius, borderPaint)
    }

    private fun clipText(text: String, paint: Paint, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        var end = text.length
        while (end > 3 && paint.measureText(text.substring(0, end) + "…") > maxW) end--
        return text.substring(0, end) + "…"
    }
}
