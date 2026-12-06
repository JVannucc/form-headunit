package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.formendurance.headunit.map.OfflineMapManager
import kotlin.math.abs
import kotlin.math.ceil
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
    private var route: com.formendurance.headunit.model.RouteProgress? = null
    private var sparkline: IntArray = IntArray(0)
    private var ftpWatts: Int = 250
    private var powerSensorLive: Boolean? = null

    private val density = context.resources.displayMetrics.density
    private val riderDotRadius = 3.5f * density

    private val tileRect = RectF()
    /** Called on the main thread when a requested tile lands; the draw then picks it up. */
    private val onTileLoaded: () -> Unit = { invalidate() }
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 190 }
    private val path = Path()
    private val fillPath = Path()

    /**
     * A route or trail projected once into plain numbers around its own first point. Moving the
     * rider or changing the zoom only changes the matrix it is drawn through, so the whole
     * course is not run through log/tan and rebuilt into a Path on every frame.
     */
    private class ProjectedPath {
        val path = Path()
        var valid = false
        /** The first point, in the same units the source projection uses (degrees or tile index). */
        var originX = 0.0
        var originY = 0.0
    }
    private class LatLonBounds {
        var minLat = Double.MAX_VALUE
        var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE
        var maxLon = -Double.MAX_VALUE
        fun reset() {
            minLat = Double.MAX_VALUE; maxLat = -Double.MAX_VALUE
            minLon = Double.MAX_VALUE; maxLon = -Double.MAX_VALUE
        }
        fun add(lat: Double, lon: Double) {
            if (lat < minLat) minLat = lat; if (lat > maxLat) maxLat = lat
            if (lon < minLon) minLon = lon; if (lon > maxLon) maxLon = lon
        }
    }
    // Vector map: x = longitude offset, y = minus latitude offset, in degrees from the first point.
    private val courseVec = ProjectedPath()
    private val trackVec = ProjectedPath()
    // Street-tile map: offsets in pixels at the fixed tile zoom.
    private val courseTile = ProjectedPath()
    private val trackTile = ProjectedPath()
    private val courseBounds = LatLonBounds()
    private val trackBounds = LatLonBounds()
    private val projection = Matrix()
    private val drawPath = Path()
    private val coursePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // The road ahead has to read at a glance in daylight; the old dark slate did not.
        color = FormTheme.DOT_ACCENT
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.INK
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val posPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.ACCENT }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.ACCENT
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2f * density
    }
    private val sparkFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.SPARK_FILL
        style = Paint.Style.FILL
    }
    private val dividerPaint = Paint().apply {
        color = FormTheme.LINE
        strokeWidth = 1f * density
    }
    private val refLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.CHART_GRID
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val labelPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.MUTED
        textSize = 10f * context.resources.displayMetrics.scaledDensity
        typeface = FormTheme.fontBold
        letterSpacing = 0.12f
    }
    private val waitingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FormTheme.DIM
        textSize = 10.5f * context.resources.displayMetrics.scaledDensity
        typeface = FormTheme.fontBold
        letterSpacing = 0.14f
        textAlign = Paint.Align.CENTER
    }

    /**
     * [powerLive] says whether a power meter is connected right now. When it is, a minute of
     * coasting draws as a flat line instead of "WAITING FOR POWER". Null keeps the old inference
     * (any sample above zero) for callers that do not know.
     */
    fun update(
        points: List<Pair<Double, Double>>,
        sparklineWatts: IntArray,
        ftp: Int,
        course: List<Pair<Double, Double>> = emptyList(),
        offCourseMeters: Double = 0.0,
        powerLive: Boolean? = null,
        route: com.formendurance.headunit.model.RouteProgress? = null
    ) {
        val ftpNow = ftp.coerceAtLeast(100)
        val courseChanged = !(course === coursePoints || course == coursePoints)
        val trackChanged = !(points === trackPoints || points == trackPoints)
        // The same picture arrives while the rider is stopped or coasting: only draw on a change.
        if (!courseChanged && !trackChanged && this.route == route && offCourseM == offCourseMeters &&
            sparkline.contentEquals(sparklineWatts) && ftpWatts == ftpNow && powerSensorLive == powerLive
        ) return
        this.route = route
        if (trackChanged) {
            trackPoints = points
            trackVec.valid = false
            trackTile.valid = false
            trackBounds.reset()
            for ((lat, lon) in points) trackBounds.add(lat, lon)
        }
        if (courseChanged) {
            coursePoints = course
            courseVec.valid = false
            courseTile.valid = false
            courseBounds.reset()
            for ((lat, lon) in course) courseBounds.add(lat, lon)
        }
        offCourseM = offCourseMeters
        sparkline = sparklineWatts
        ftpWatts = ftpNow
        powerSensorLive = powerLive
        invalidate()
    }

    /** Fills [out] with [points] projected around their first point, thinned to at most [maxPoints]. */
    private fun buildProjected(points: List<Pair<Double, Double>>, tile: Boolean, maxPoints: Int, out: ProjectedPath) {
        out.path.reset()
        out.valid = true
        val n = points.size
        if (n < 2) return
        val o = points[0]
        val oTx = if (tile) OfflineMapManager.lonToTileX(o.second, TILE_ZOOM) else o.second
        val oTy = if (tile) OfflineMapManager.latToTileY(o.first, TILE_ZOOM) else o.first
        out.originX = oTx
        out.originY = oTy
        val stride = if (n > maxPoints) ceil(n / maxPoints.toDouble()).toInt() else 1
        var i = 0
        while (i < n) {
            val (lat, lon) = points[i]
            val x: Double
            val y: Double
            if (tile) {
                x = (OfflineMapManager.lonToTileX(lon, TILE_ZOOM) - oTx) * TILE_SIZE
                y = (OfflineMapManager.latToTileY(lat, TILE_ZOOM) - oTy) * TILE_SIZE
            } else {
                x = lon - oTx
                y = -(lat - oTy)
            }
            if (i == 0) out.path.moveTo(x.toFloat(), y.toFloat()) else out.path.lineTo(x.toFloat(), y.toFloat())
            // Thinning must still end exactly on the last point, where the rider is.
            i = if (i < n - 1 && i + stride > n - 1) n - 1 else i + stride
        }
    }

    /** Draws a cached projection through [projection] with [paint]. */
    private fun drawProjected(canvas: Canvas, src: ProjectedPath, paint: Paint) {
        src.path.transform(projection, drawPath)
        canvas.drawPath(drawPath, paint)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(FormTheme.OLED_BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val mapH = h * 0.66f
        val boundsSrc = if (coursePoints.size >= 2) coursePoints else trackPoints
        val rider = trackPoints.lastOrNull()
        val anchor = rider ?: coursePoints.firstOrNull()
        val mapMgr = offlineMaps

        // Street tiles are only used when a pack actually has tiles for what is on screen.
        // An installed pack for somewhere else falls through to the vector map below.
        // Reading a tile from the pack takes a database query and a decode, far too slow for
        // onDraw, so only tiles already in memory are used here and the rest are requested
        // from the background; each arrival redraws. Until the first tile of the window is in
        // memory the vector map shows, so a map with no coverage settles on it (a tile no
        // pack has never redraws anything) and a covered one switches to street tiles as they land.
        val z = 14
        val tileSize = 256f
        val cx = w / 2f
        val cy = mapH / 2f
        val rangeX = ceil(cx / tileSize).toInt()
        val rangeY = ceil(cy / tileSize).toInt()
        var centerTx = 0.0
        var centerTy = 0.0
        var baseX = 0
        var baseY = 0
        var tilesCoverView = false
        if (anchor != null && mapMgr != null && mapMgr.hasAnyPack()) {
            centerTx = OfflineMapManager.lonToTileX(anchor.second, z)
            centerTy = OfflineMapManager.latToTileY(anchor.first, z)
            baseX = OfflineMapManager.tileIndex(centerTx)
            baseY = OfflineMapManager.tileIndex(centerTy)
            // Nearest tiles first, so the middle of the screen fills in before the edges.
            for (ring in 0..max(rangeX, rangeY)) {
                for (dx in -rangeX..rangeX) {
                    for (dy in -rangeY..rangeY) {
                        if (max(abs(dx), abs(dy)) != ring) continue
                        if (mapMgr.peekTile(z, baseX + dx, baseY + dy) != null) {
                            tilesCoverView = true
                        } else if (!mapMgr.isTileKnownMissing(z, baseX + dx, baseY + dy)) {
                            mapMgr.requestTile(z, baseX + dx, baseY + dy, onTileLoaded)
                        }
                    }
                }
            }
        }

        if (tilesCoverView && mapMgr != null) {
            canvas.save()
            canvas.clipRect(0f, 0f, w, mapH)
            for (dx in -rangeX..rangeX) {
                for (dy in -rangeY..rangeY) {
                    val bmp = mapMgr.peekTile(z, baseX + dx, baseY + dy) ?: continue
                    val left = cx + ((baseX + dx - centerTx) * tileSize).toFloat()
                    val top = cy + ((baseY + dy - centerTy) * tileSize).toFloat()
                    tileRect.set(left, top, left + tileSize, top + tileSize)
                    canvas.drawBitmap(bmp, null, tileRect, tilePaint)
                }
            }

            if (coursePoints.size >= 2) {
                if (!courseTile.valid) buildProjected(coursePoints, true, MAX_COURSE_DRAW_POINTS, courseTile)
                projection.setTranslate(
                    cx + ((courseTile.originX - centerTx) * tileSize).toFloat(),
                    cy + ((courseTile.originY - centerTy) * tileSize).toFloat()
                )
                drawProjected(canvas, courseTile, coursePaint)
            }
            if (trackPoints.size >= 2) {
                if (!trackTile.valid) buildProjected(trackPoints, true, Int.MAX_VALUE, trackTile)
                projection.setTranslate(
                    cx + ((trackTile.originX - centerTx) * tileSize).toFloat(),
                    cy + ((trackTile.originY - centerTy) * tileSize).toFloat()
                )
                drawProjected(canvas, trackTile, trailPaint)
            }
            // The map is centred on the rider only when there is a fix. Before the first fix
            // it is centred on the start of the course, and no rider dot is drawn.
            if (rider != null) canvas.drawCircle(cx, cy, riderDotRadius, posPaint)
            canvas.restore()
        } else if (boundsSrc.size >= 2 || rider != null) {
            // Bounds are kept up to date by [update]; the course ones are only used when a
            // course is what the map is fitted to.
            var minLat = trackBounds.minLat; var maxLat = trackBounds.maxLat
            var minLon = trackBounds.minLon; var maxLon = trackBounds.maxLon
            if (coursePoints.size >= 2) {
                minLat = min(minLat, courseBounds.minLat); maxLat = max(maxLat, courseBounds.maxLat)
                minLon = min(minLon, courseBounds.minLon); maxLon = max(maxLon, courseBounds.maxLon)
            }
            // Following a route: keep the rider in the middle with the next couple of
            // kilometres of road around them. Fitting the whole route in the frame, as before,
            // turned a 100 km loop into a thumbnail with the rider as a dot on it, which says
            // nothing about the next turn. Before the first fix there is no rider to centre on,
            // so the whole route is shown.
            // Once the route is further away than the frame would show, zoom out instead so
            // the rider can see which way it lies.
            val following = rider != null && coursePoints.size >= 2 && offCourseM < FOLLOW_SPAN_M / 2.0
            val pad = 18f * density
            val midLat: Double
            val midLon: Double
            val lonScale: Double
            val scale: Float
            if (following && rider != null) {
                midLat = rider.first
                midLon = rider.second
                lonScale = cos(Math.toRadians(midLat)).coerceAtLeast(0.2)
                scale = (min(w, mapH) - pad * 2f) / (FOLLOW_SPAN_M / 111_320.0).toFloat()
            } else {
                midLat = (minLat + maxLat) / 2.0
                midLon = (minLon + maxLon) / 2.0
                lonScale = cos(Math.toRadians(midLat)).coerceAtLeast(0.2)
                val spanLat = max(maxLat - minLat, 0.001)
                val spanLon = max((maxLon - minLon) * lonScale, 0.001)
                scale = min((w - pad * 2f) / spanLon.toFloat(), (mapH - pad * 2f) / spanLat.toFloat())
            }
            canvas.save()
            canvas.clipRect(0f, 0f, w, mapH)

            // Draw planned GPX course line underneath
            if (coursePoints.size >= 2) {
                if (!courseVec.valid) buildProjected(coursePoints, false, MAX_COURSE_DRAW_POINTS, courseVec)
                setVectorProjection(courseVec, midLat, midLon, lonScale, scale, w, mapH)
                drawProjected(canvas, courseVec, coursePaint)
            }

            // Draw live ridden GPS trail
            if (trackPoints.size >= 2) {
                if (!trackVec.valid) buildProjected(trackPoints, false, Int.MAX_VALUE, trackVec)
                setVectorProjection(trackVec, midLat, midLon, lonScale, scale, w, mapH)
                drawProjected(canvas, trackVec, trailPaint)
            }
            // Current position: drawn from the first fix, not only once there is a trail.
            if (rider != null) {
                val px = w / 2f + ((rider.second - midLon) * lonScale * scale).toFloat()
                val py = mapH / 2f - ((rider.first - midLat) * scale).toFloat()
                canvas.drawCircle(px, py, riderDotRadius, posPaint)
            }
            canvas.restore()
        } else {
            waitingPaint.typeface = FormTheme.fontBold
            canvas.drawText("WAITING FOR GPS", w * 0.5f, mapH * 0.52f, waitingPaint)
        }

        // Header: drawn once, on top of the map, red while off course.
        val offCourse = offCourseM > 50.0
        val r = route
        // Riding to a route is not the same as having left it: only the second is an alarm.
        val approaching = offCourse && r != null && !r.joined
        val header = when {
            approaching && r != null -> "${formatAway(offCourseM)} TO ROUTE · ${r.name.uppercase()}"
            offCourse && r != null -> "OFF ROUTE · ${formatAway(offCourseM)} · ${r.name.uppercase()}"
            offCourse -> "OFF ROUTE · ${formatAway(offCourseM)}"
            r != null && r.finished -> "${r.name.uppercase()} · ROUTE COMPLETE"
            r != null -> "${r.name.uppercase()} · ${formatKm(r.remainingM)} KM TO GO"
            coursePoints.isNotEmpty() -> "ROUTE"
            else -> "GPS TRACK"
        }
        labelPaint.typeface = FormTheme.fontBold
        labelPaint.color = if (offCourse && !approaching) FormTheme.ALERT_RED else FormTheme.MUTED
        val headerMaxW = w - 28f * density
        val shown = android.text.TextUtils.ellipsize(
            header, labelPaint, headerMaxW, android.text.TextUtils.TruncateAt.MIDDLE
        ).toString()
        canvas.drawText(shown, 14f * density, 18f * density, labelPaint)
        labelPaint.color = FormTheme.MUTED

        canvas.drawLine(0f, mapH, w, mapH, dividerPaint)

        val padH = 14f * density
        val sparkTop = mapH + 28f * density
        val sparkBottom = h - 14f * density
        val sparkH = (sparkBottom - sparkTop).coerceAtLeast(36f * density)
        labelPaint.typeface = FormTheme.fontBold
        canvas.drawText("60S POWER", padH, mapH + 18f * density, labelPaint)

        // Subtle horizontal midpoint reference line
        val midY = sparkTop + sparkH * 0.5f
        canvas.drawLine(padH, midY, w - padH, midY, refLinePaint)

        val powerKnown = powerSensorLive ?: false
        val hasPowerTrace = sparkline.size >= 2 && (powerKnown || sparkline.any { it > 0 })
        if (hasPowerTrace) {
            val maxW = max((sparkline.maxOrNull() ?: ftpWatts).toFloat(), ftpWatts * 1.25f)
            path.reset()
            fillPath.reset()
            val stepX = (w - padH * 2f) / (sparkline.size - 1).coerceAtLeast(1)
            sparkline.forEachIndexed { i, watts ->
                val sx = padH + i * stepX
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
        } else {
            waitingPaint.typeface = FormTheme.fontBold
            canvas.drawText("WAITING FOR POWER", w * 0.5f, midY + 4f * density, waitingPaint)
        }
    }

    /** Same mapping as drawing each point by hand: centred on (midLat, midLon), longitude squeezed by [lonScale]. */
    private fun setVectorProjection(
        src: ProjectedPath, midLat: Double, midLon: Double, lonScale: Double, scale: Float, w: Float, mapH: Float
    ) {
        projection.setScale((scale * lonScale).toFloat(), scale)
        projection.postTranslate(
            w / 2f + ((src.originX - midLon) * lonScale * scale).toFloat(),
            mapH / 2f - ((src.originY - midLat) * scale).toFloat()
        )
    }

    private fun formatKm(m: Double): String =
        if (m >= 10_000.0) String.format(java.util.Locale.US, "%.0f", m / 1000.0)
        else String.format(java.util.Locale.US, "%.1f", m / 1000.0)

    private fun formatAway(m: Double): String =
        if (m >= 1_000.0) String.format(java.util.Locale.US, "%.1f KM", m / 1000.0) else "${m.toInt()} M"

    private companion object {
        /** Ground shown across the shorter side of the map while following a route. */
        const val FOLLOW_SPAN_M = 1_200.0
        /** A longer course is thinned to this many points for drawing; a phone screen cannot show more. */
        const val MAX_COURSE_DRAW_POINTS = 600
        const val TILE_ZOOM = 14
        const val TILE_SIZE = 256.0
    }
}
