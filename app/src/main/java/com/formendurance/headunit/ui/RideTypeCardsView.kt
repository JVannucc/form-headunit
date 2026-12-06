package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.formendurance.headunit.model.RideSubtype

/**
 * 1:1 Form Steel Ride Type horizontal photo-card picker matching `form-mobile/src/ride/RideTypeCards.tsx`:
 *  - Cards: Road, Gravel, Mountain, Time trial, Indoor
 *  - Uses official Form sport artwork (`assets/art/cycling*.jpg`) with dark gradient scrim
 *  - Selected card has `#DBE6EE` 1.5dp border, full-brightness artwork, white check badge, white label
 *  - Unselected cards have `#29323A` 1dp border, dimmed artwork (50% alpha), hollow badge
 */
class RideTypeCardsView(context: Context) : LinearLayout(context) {

    var onSelect: ((RideSubtype) -> Unit)? = null

    private var selected: RideSubtype = RideSubtype.ROAD
    private val selectedValueText: TextView
    private val cardViews = linkedMapOf<RideSubtype, TypeCardView>()

    companion object {
        private val bitmapCache = HashMap<String, Bitmap?>()

        fun loadArtwork(context: Context, assetPath: String): Bitmap? {
            return synchronized(bitmapCache) {
                if (bitmapCache.containsKey(assetPath)) {
                    bitmapCache[assetPath]
                } else {
                    val bmp = runCatching {
                        context.assets.open(assetPath).use { BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                    bitmapCache[assetPath] = bmp
                    bmp
                }
            }
        }
    }

    init {
        orientation = VERTICAL

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        headerRow.addView(
            TextView(context).apply {
                text = "RIDE TYPE"
                setTextColor(FormTheme.DIM)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        selectedValueText = TextView(context).apply {
            text = selected.label
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontSemiBold
        }
        headerRow.addView(selectedValueText)
        addView(headerRow)

        val hScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val strip = LinearLayout(context).apply {
            orientation = HORIZONTAL
        }
        RideSubtype.values().forEachIndexed { idx, subtype ->
            if (idx > 0) {
                strip.addView(View(context).apply {
                    layoutParams = LayoutParams(dp(8), dp(1))
                })
            }
            val card = TypeCardView(context, subtype).apply {
                layoutParams = LayoutParams(dp(122), dp(84))
                setOnClickListener {
                    if (selected != subtype) {
                        selected = subtype
                        renderSelection()
                        onSelect?.invoke(subtype)
                    }
                }
            }
            cardViews[subtype] = card
            strip.addView(card)
        }
        hScroll.addView(strip)
        addView(hScroll)
        renderSelection()
    }

    fun setSelected(key: String) {
        val next = RideSubtype.fromKey(key)
        if (selected != next) {
            selected = next
            renderSelection()
        }
    }

    fun getSelected(): RideSubtype = selected

    private fun renderSelection() {
        selectedValueText.text = selected.label
        cardViews.forEach { (sub, card) -> card.setSelectedState(sub == selected) }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private class TypeCardView(
        context: Context,
        private val subtype: RideSubtype
    ) : View(context) {

        private var isCardSelected = false
        private val bmp: Bitmap? = loadArtwork(context, subtype.assetPath)
        private val clipPath = Path()
        private val checkPath = Path()
        private val rect = RectF()
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#101820")
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = FormTheme.fontSemiBold
            letterSpacing = -0.02f
        }

        init {
            isClickable = true
            isFocusable = true
        }

        fun setSelectedState(selected: Boolean) {
            if (isCardSelected != selected) {
                isCardSelected = selected
                invalidate()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            scrimPaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.parseColor("#0D050A0F"),
                    Color.parseColor("#33050A0F"),
                    Color.parseColor("#F0050A0F")
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dp = resources.displayMetrics.density
            val r = 16f * dp

            rect.set(0.75f * dp, 0.75f * dp, w - 0.75f * dp, h - 0.75f * dp)
            clipPath.reset()
            clipPath.addRoundRect(rect, r, r, Path.Direction.CW)

            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawColor(FormTheme.PANEL)

            bmp?.let { b ->
                val scale = maxOf(w / b.width.toFloat(), h / b.height.toFloat())
                val dw = b.width * scale
                val dh = b.height * scale
                val dx = (w - dw) * 0.5f
                val dy = (h - dh) * 0.35f
                bmpPaint.alpha = if (isCardSelected) 255 else 130
                canvas.drawBitmap(b, null, RectF(dx, dy, dx + dw, dy + dh), bmpPaint)
            }

            canvas.drawRect(rect, scrimPaint)

            // Top-right selection badge
            val badgeR = 9.5f * dp
            val cx = w - 11f * dp - badgeR
            val cy = 11f * dp + badgeR
            if (isCardSelected) {
                badgeFillPaint.color = FormTheme.WHITE
                canvas.drawCircle(cx, cy, badgeR, badgeFillPaint)
                checkPaint.strokeWidth = 2.0f * dp
                checkPath.reset()
                checkPath.moveTo(cx - 3.6f * dp, cy + 0.3f * dp)
                checkPath.lineTo(cx - 1.0f * dp, cy + 3.0f * dp)
                checkPath.lineTo(cx + 3.8f * dp, cy - 2.4f * dp)
                canvas.drawPath(checkPath, checkPaint)
            } else {
                badgeFillPaint.color = Color.parseColor("#5506090C")
                badgeStrokePaint.color = Color.parseColor("#66F2F4F6")
                badgeStrokePaint.strokeWidth = 1.2f * dp
                canvas.drawCircle(cx, cy, badgeR, badgeFillPaint)
                canvas.drawCircle(cx, cy, badgeR, badgeStrokePaint)
            }

            // Bottom label
            labelPaint.textSize = 13.5f * dp
            labelPaint.color = if (isCardSelected) Color.WHITE else Color.parseColor("#C8D0D8")
            canvas.drawText(subtype.label, 12f * dp, h - 11f * dp, labelPaint)

            canvas.restore()

            borderPaint.color = if (isCardSelected) Color.parseColor("#DBE6EE") else FormTheme.LINE
            borderPaint.strokeWidth = (if (isCardSelected) 1.5f else 1f) * dp
            canvas.drawRoundRect(rect, r, r, borderPaint)
        }
    }
}
