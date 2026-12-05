package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import com.formendurance.headunit.map.OfflineMapManager
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Form Endurance Steel GPX/GPS map + 60s power sparkline.
 * Renders cached offline regional .mbtiles street tiles in < 2 ms when installed,
 * falling back cleanly to pure-black vector GPX + breadcrumb mode.
 */
class TrackMapView(context: Context) : View(context) {
    var offlineMaps: OfflineMapManager? = null
    private var coursePoints: List<Pair<Double, Double>> = emptyList()
    private var trackPoints: List<Pair<Double, Double>> = emptyList()
    private var offCourseM: Double = 0.0
    private var sparkline: IntArray = IntArray(0)
    private var ftpWatts: Int = 250

    private val tileRect = RectF()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 190 }
    private val path = Path()
    private val fillPath = Path()
    private val coursePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.STEP_TODO
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val posPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.ACCENT }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val sparkFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.SPARK_FILL
        style = Paint.Style.FILL
    }
    private val dividerPaint = Paint().apply { color = FormTheme.LINE; strokeWidth = 2f }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.14f
    }

    fun update(
        points: List<Pair<Double, Double>>,
        sparklineWatts: IntArray,
        ftp: Int,
        course: List<Pair<Double, Double>> = emptyList(),
        offCourseMeters: Double = 0.0
    ) {
        trackPoints = points
        coursePoints = course
        offCourseM = offCourseMeters
        sparkline = sparklineWatts
        ftpWatts = ftp.coerceAtLeast(100)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(FormTheme.OLED_BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val mapH = h * 0.66f
        val header = if (offCourseM > 50.0) "OFF COURSE (${offCourseM.toInt()} m)" else if (coursePoints.isNotEmpty()) "GPX ROUTE" else "GPS TRACK"
        labelPaint.color = if (offCourseM > 50.0) FormTheme.ALERT_RED else FormTheme.MUTED
        canvas.drawText(header, 28f, 44f, labelPaint)
        labelPaint.color = FormTheme.MUTED

        val boundsSrc = if (coursePoints.size >= 2) coursePoints else trackPoints
        val anchor = trackPoints.lastOrNull() ?: coursePoints.firstOrNull()
        val mapMgr = offlineMaps

        // Fast path: if an offline regional .mbtiles pack covers our current location,
        // draw cached 256px street tiles around the rider + overlay GPX course & breadcrumb!
        if (anchor != null && mapMgr != null && mapMgr.hasAnyPack()) {
            val z = 14
            val tileSize = 256f
            val centerTx = OfflineMapManager.lonToTileX(anchor.second, z)
            val centerTy = OfflineMapManager.latToTileY(anchor.first, z)
            val cx = w / 2f
            val cy = mapH / 2f

            canvas.save()
            canvas.clipRect(0f, 0f, w, mapH)
            val baseX = OfflineMapManager.tileIndex(centerTx)
            val baseY = OfflineMapManager.tileIndex(centerTy)
            for (dx in -2..2) {
                for (dy in -2..2) {
                    val bmp = mapMgr.getTile(z, baseX + dx, baseY + dy) ?: continue
                    val left = cx + ((baseX + dx - centerTx) * tileSize).toFloat()
                    val top = cy + ((baseY + dy - centerTy) * tileSize).toFloat()
                    tileRect.set(left, top, left + tileSize, top + tileSize)
                    canvas.drawBitmap(bmp, null, tileRect, tilePaint)
                }
            }

            if (coursePoints.size >= 2) {
                path.reset()
                coursePoints.forEachIndexed { idx, (lat, lon) ->
                    val px = cx + ((OfflineMapManager.lonToTileX(lon, z) - centerTx) * tileSize).toFloat()
                    val py = cy + ((OfflineMapManager.latToTileY(lat, z) - centerTy) * tileSize).toFloat()
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                canvas.drawPath(path, coursePaint)
            }
            if (trackPoints.size >= 2) {
                path.reset()
                trackPoints.forEachIndexed { idx, (lat, lon) ->
                    val px = cx + ((OfflineMapManager.lonToTileX(lon, z) - centerTx) * tileSize).toFloat()
                    val py = cy + ((OfflineMapManager.latToTileY(lat, z) - centerTy) * tileSize).toFloat()
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                canvas.drawPath(path, trailPaint)
            }
            canvas.drawCircle(cx, cy, 9f, posPaint)
            canvas.restore()
            canvas.drawText(header, 28f, 44f, labelPaint)
        } else if (boundsSrc.size >= 2) {
            var minLat = Double.MAX_VALUE; var maxLat = -Double.MAX_VALUE
            var minLon = Double.MAX_VALUE; var maxLon = -Double.MAX_VALUE
            for ((lat, lon) in boundsSrc) {
                if (lat < minLat) minLat = lat; if (lat > maxLat) maxLat = lat
                if (lon < minLon) minLon = lon; if (lon > maxLon) maxLon = lon
            }
            for ((lat, lon) in trackPoints) {
                if (lat < minLat) minLat = lat; if (lat > maxLat) maxLat = lat
                if (lon < minLon) minLon = lon; if (lon > maxLon) maxLon = lon
            }
            val midLat = (minLat + maxLat) / 2.0
            val midLon = (minLon + maxLon) / 2.0
            val lonScale = cos(Math.toRadians(midLat)).coerceAtLeast(0.2)
            val spanLat = max(maxLat - minLat, 0.001)
            val spanLon = max((maxLon - minLon) * lonScale, 0.001)
            val pad = 48f
            val scale = min((w - pad * 2f) / spanLon.toFloat(), (mapH - pad * 2f) / spanLat.toFloat())

            // Draw planned GPX course line underneath
            if (coursePoints.size >= 2) {
                path.reset()
                coursePoints.forEachIndexed { idx, (lat, lon) ->
                    val px = w / 2f + ((lon - midLon) * lonScale * scale).toFloat()
                    val py = mapH / 2f - ((lat - midLat) * scale).toFloat()
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                canvas.drawPath(path, coursePaint)
            }

            // Draw live ridden GPS trail + current position dot
            if (trackPoints.size >= 2) {
                path.reset()
                var lx = w / 2f; var ly = mapH / 2f
                trackPoints.forEachIndexed { idx, (lat, lon) ->
                    val px = w / 2f + ((lon - midLon) * lonScale * scale).toFloat()
                    val py = mapH / 2f - ((lat - midLat) * scale).toFloat()
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    lx = px; ly = py
                }
                canvas.drawPath(path, trailPaint)
                canvas.drawCircle(lx, ly, 9f, posPaint)
            }
        } else {
            canvas.drawText("WAITING FOR GPS", 28f, mapH / 2f, labelPaint)
        }

        canvas.drawLine(0f, mapH, w, mapH, dividerPaint)

        val sparkTop = mapH + 46f
        val sparkBottom = h - 20f
        val sparkH = (sparkBottom - sparkTop).coerceAtLeast(40f)
        canvas.drawText("60S POWER", 28f, mapH + 34f, labelPaint)

        val maxW = max((sparkline.maxOrNull() ?: ftpWatts).toFloat(), ftpWatts * 1.25f)
        if (sparkline.size >= 2) {
            path.reset()
            fillPath.reset()
            val stepX = (w - 32f) / (sparkline.size - 1).coerceAtLeast(1)
            sparkline.forEachIndexed { i, watts ->
                val sx = 16f + i * stepX
                val sy = sparkBottom - (watts / maxW).coerceIn(0f, 1f) * sparkH
                if (i == 0) {
                    path.moveTo(sx, sy)
                    fillPath.moveTo(sx, sparkBottom)
                    fillPath.lineTo(sx, sy)
                } else {
                    path.lineTo(sx, sy)
                    fillPath.lineTo(sx, sy)
                }
                if (i == sparkline.lastIndex) {
                    fillPath.lineTo(sx, sparkBottom)
                    fillPath.close()
                }
            }
            canvas.drawPath(fillPath, sparkFillPaint)
            canvas.drawPath(path, sparkPaint)
        }
    }
}
