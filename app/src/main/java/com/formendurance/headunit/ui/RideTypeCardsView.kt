package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.formendurance.headunit.model.RideSubtype
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Form sport artwork (`assets/art/`), decoded off the main thread and downsampled to the size of
 * the view that asked for it. The source photos are far larger than any card on the head unit.
 */
internal object FormArtwork {
    private const val CACHE_BYTES = 24 * 1024 * 1024

    private val decoder = Executors.newSingleThreadExecutor { work ->
        Thread(work, "form-artwork").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val sourceSizes = ConcurrentHashMap<String, IntArray>()
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * Hands [onReady] the artwork at [assetPath], decoded just large enough to cover
     * [widthPx] x [heightPx]. [onReady] always runs on the main thread: at once when the bitmap
     * is already cached, otherwise after a background decode. It gets null if the asset is missing.
     */
    fun request(context: Context, assetPath: String, widthPx: Int, heightPx: Int, onReady: (Bitmap?) -> Unit) {
        if (widthPx <= 0 || heightPx <= 0) return
        val known = sourceSizes[assetPath]
        if (known != null) {
            val hit = cache.get(cacheKey(assetPath, sampleFor(known, widthPx, heightPx)))
            if (hit != null) {
                onReady(hit)
                return
            }
        }
        val assets = context.applicationContext.assets
        decoder.execute {
            val bmp = runCatching {
                val size = sourceSizes[assetPath] ?: run {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, bounds) }
                    intArrayOf(bounds.outWidth, bounds.outHeight).also { sourceSizes[assetPath] = it }
                }
                val sample = sampleFor(size, widthPx, heightPx)
                val key = cacheKey(assetPath, sample)
                cache.get(key) ?: assets.open(assetPath).use { stream ->
                    BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }?.also { cache.put(key, it) }
            }.getOrNull()
            main.post { onReady(bmp) }
        }
    }

    private fun cacheKey(assetPath: String, sample: Int) = "$assetPath@$sample"

    /** Largest power-of-two reduction that still covers the requested size (centre-crop fit). */
    private fun sampleFor(source: IntArray, widthPx: Int, heightPx: Int): Int {
        if (source[0] <= 0 || source[1] <= 0) return 1
        var sample = 1
        while (source[0] / (sample * 2) >= widthPx && source[1] / (sample * 2) >= heightPx) sample *= 2
        return sample
    }
}

/**
 * 1:1 Form Steel Ride Type horizontal photo-card picker matching `form-mobile/src/ride/RideTypeCards.tsx`:
 *  - Cards: Road, Gravel, Mountain, Time trial, Indoor
 *  - Uses official Form sport artwork (`assets/art/cycling*.jpg`) with dark gradient scrim
 *  - Selected card has an INK 1.5dp border, full-brightness artwork, white check badge, white label
 *  - Unselected cards have a LINE 1dp border, dimmed artwork (50% alpha), hollow badge
 */
class RideTypeCardsView(context: Context) : LinearLayout(context) {

    var onSelect: ((RideSubtype) -> Unit)? = null

    private var selected: RideSubtype = RideSubtype.ROAD
    private val selectedValueText: TextView
    private val cardViews = linkedMapOf<RideSubtype, TypeCardView>()
    private val cardScroll: HorizontalScrollView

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
            FormTheme.noOverscroll(this)
        }
        cardScroll = hScroll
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
        revealSelected()
    }

    fun getSelected(): RideSubtype = selected

    private fun renderSelection() {
        selectedValueText.text = selected.label
        cardViews.forEach { (sub, card) -> card.setSelectedState(sub == selected) }
    }

    /** Scrolls the strip so a card selected from outside (a saved ride type) is on screen. */
    private fun revealSelected() {
        val card = cardViews[selected] ?: return
        cardScroll.post {
            val viewport = cardScroll.width
            if (viewport <= 0) return@post
            val left = card.left
            val right = card.right
            val x = cardScroll.scrollX
            when {
                left < x -> cardScroll.scrollTo(left, 0)
                right > x + viewport -> cardScroll.scrollTo(right - viewport, 0)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private class TypeCardView(
        context: Context,
        private val subtype: RideSubtype
    ) : View(context) {

        private var isCardSelected = false
        private var bmp: Bitmap? = null
        private val bmpRect = RectF()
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
            color = FormTheme.BLACK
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
            foreground = FormTheme.pressable(context, null, 16f)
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
                    FormTheme.photoScrim(0x0D),
                    FormTheme.photoScrim(0x33),
                    FormTheme.photoScrim(0xF0)
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            FormArtwork.request(context, subtype.assetPath, w, h) { art ->
                // A late answer for an older size is still the right picture; just draw it.
                bmp = art
                invalidate()
            }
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
                bmpRect.set(dx, dy, dx + dw, dy + dh)
                canvas.drawBitmap(b, null, bmpRect, bmpPaint)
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
                badgeFillPaint.color = FormTheme.BADGE_OFF_FILL
                badgeStrokePaint.color = FormTheme.BADGE_OFF_RING
                badgeStrokePaint.strokeWidth = 1.2f * dp
                canvas.drawCircle(cx, cy, badgeR, badgeFillPaint)
                canvas.drawCircle(cx, cy, badgeR, badgeStrokePaint)
            }

            // Bottom label
            labelPaint.textSize = 13.5f * dp
            labelPaint.color = if (isCardSelected) FormTheme.WHITE else FormTheme.INK_SOFT
            canvas.drawText(subtype.label, 12f * dp, h - 11f * dp, labelPaint)

            canvas.restore()

            borderPaint.color = if (isCardSelected) FormTheme.INK else FormTheme.LINE
            borderPaint.strokeWidth = (if (isCardSelected) 1.5f else 1f) * dp
            canvas.drawRoundRect(rect, r, r, borderPaint)
        }
    }
}
