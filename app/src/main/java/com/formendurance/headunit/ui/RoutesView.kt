package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.location.Location
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.analytics.ClimbProEngine
import com.formendurance.headunit.model.CourseClimb
import com.formendurance.headunit.model.CoursePoint
import com.formendurance.headunit.model.SyncedCourse
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The routes on this unit: a list to choose from and a page per route with its map, elevation
 * profile and climbs. The same screen serves before a ride (start on a route, or keep one for
 * the next ride) and during one (follow a route from here, switch, or stop following).
 *
 * It replaces a pill on Overview that stepped to the next route on each tap, with nothing to
 * say what a route was beyond its name.
 */
class RoutesView(
    context: Context,
    private val onClose: () -> Unit,
    /** Before a ride: start one on this route now. During a ride: follow it from here. */
    private val onRideRoute: (SyncedCourse) -> Unit,
    /** Before a ride only: keep this route for the next ride and go back. */
    private val onChooseForLater: (SyncedCourse) -> Unit,
    /** Before a ride: ride without a route. During a ride: stop following the route. */
    private val onClearRoute: () -> Unit
) : FrameLayout(context) {

    /** Whether a ride is in progress. It decides what the buttons do and say. */
    enum class Mode { BEFORE_RIDE, RIDING }

    /** What this screen is showing. [open] is the only place it changes. */
    private sealed class Page {
        object RouteList : Page()
        data class Detail(val courseId: String) : Page()
    }

    private var page: Page = Page.RouteList
    private var courses: List<SyncedCourse> = emptyList()
    /** The route chosen for the next ride, or being followed on this one. */
    private var chosenId: String? = null
    private var mode = Mode.BEFORE_RIDE
    private var here: Pair<Double, Double>? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    init {
        setBackgroundColor(FormTheme.GROUND)
        isClickable = true
    }

    /**
     * @param chosenId the route chosen for the next ride, or followed on this one
     * @param here the rider's position if there is a current GPS fix
     * @param fromTop true when the screen is being opened, false when its data changed under it
     */
    fun bind(
        courses: List<SyncedCourse>,
        chosenId: String?,
        mode: Mode,
        here: Pair<Double, Double>?,
        fromTop: Boolean
    ) {
        this.courses = courses
        this.chosenId = chosenId?.takeIf { id -> courses.any { it.id == id } }
        this.mode = mode
        this.here = here
        val current = page
        open(
            when {
                fromTop -> Page.RouteList
                // A phone sync can remove the route whose page is open.
                current is Page.Detail && courses.none { it.id == current.courseId } -> Page.RouteList
                else -> current
            }
        )
    }

    /** Steps back from a route's page to the list. False when already on the list. */
    fun back(): Boolean {
        if (page is Page.Detail) {
            open(Page.RouteList)
            return true
        }
        return false
    }

    private fun open(next: Page) {
        page = next
        removeAllViews()
        when (next) {
            is Page.RouteList -> addView(buildList())
            is Page.Detail -> {
                val course = courses.firstOrNull { it.id == next.courseId }
                if (course == null) {
                    page = Page.RouteList
                    addView(buildList())
                } else {
                    addView(buildDetail(course))
                }
            }
        }
    }

    // ── List ──────────────────────────────────────────────────────────────────

    private fun buildList(): View {
        val col = column()
        col.addView(backRow(if (mode == Mode.RIDING) "Back to ride" else "Overview") { onClose() })

        val chosen = courses.firstOrNull { it.id == chosenId }
        col.addView(
            eyebrow(
                when {
                    courses.isEmpty() -> "NO ROUTES ON THIS UNIT"
                    mode == Mode.RIDING && chosen != null -> "FOLLOWING · ${chosen.name.uppercase(Locale.US)}"
                    mode == Mode.RIDING -> "CHOOSE A ROUTE TO FOLLOW"
                    chosen != null -> "NEXT RIDE · ${chosen.name.uppercase(Locale.US)}"
                    else -> "${courses.size} ON THIS UNIT"
                }
            )
        )
        col.addView(
            TextView(context).apply {
                text = FormTheme.editorialHeadline("Routes")
                setTextColor(FormTheme.INK)
                textSize = 32f
                letterSpacing = -0.04f
                typeface = FormTheme.fontSemiBold
                includeFontPadding = false
                setPadding(0, dp(4), 0, dp(18))
            }
        )

        if (courses.isEmpty()) {
            col.addView(emptyCard())
        } else {
            // Nearest start first when we know where the rider is; otherwise as synced.
            val ordered = courses
                .map { it to distanceToStartM(it) }
                .let { list -> if (list.all { it.second != null }) list.sortedBy { it.second } else list }
            for ((course, awayM) in ordered) {
                col.addView(routeCard(course, awayM))
                col.addView(gap(10))
            }
            if (chosen != null) {
                col.addView(gap(6))
                col.addView(
                    button(
                        if (mode == Mode.RIDING) "Stop following route" else "Ride without a route",
                        primary = false
                    ) { onClearRoute() }
                )
            }
        }
        col.addView(gap(24))
        return scroller(col)
    }

    private fun emptyCard(): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f)
        setPadding(dp(18), dp(18), dp(18), dp(20))
        addView(
            TextView(context).apply {
                text = "Send a route from your phone"
                setTextColor(FormTheme.INK)
                textSize = 17f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
            }
        )
        addView(
            TextView(context).apply {
                text = "Add a course in the Form app under Courses, then sync with this unit. " +
                    "Up to twelve come across at a time, each with its map, climbs and turn cues."
                setTextColor(FormTheme.MUTED)
                textSize = 13.5f
                typeface = FormTheme.fontRegular
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, dp(8), 0, 0)
            }
        )
    }

    private fun routeCard(course: SyncedCourse, awayM: Double?): View {
        val isChosen = course.id == chosenId
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = FormTheme.pressableSurface(
                context,
                FormTheme.PANEL,
                if (isChosen) FormTheme.INK else FormTheme.LINE,
                20f,
                if (isChosen) 1.5f else 1f
            )
            setPadding(dp(12), dp(12), dp(14), dp(12))
            setOnClickListener { open(Page.Detail(course.id)) }
        }
        card.addView(
            RouteShapeView(context, latLon(course), null, large = false),
            LinearLayout.LayoutParams(dp(72), dp(72))
        )
        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(8), 0)
        }
        if (isChosen) {
            text.addView(
                TextView(context).apply {
                    this.text = if (mode == Mode.RIDING) "FOLLOWING" else "NEXT RIDE"
                    setTextColor(FormTheme.ACCENT)
                    textSize = 9.5f
                    letterSpacing = 0.14f
                    typeface = FormTheme.fontBold
                    setPadding(0, 0, 0, dp(3))
                }
            )
        }
        text.addView(
            TextView(context).apply {
                this.text = course.name
                setTextColor(FormTheme.INK)
                textSize = 16.5f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        text.addView(
            TextView(context).apply {
                this.text = statsLine(course)
                setTextColor(FormTheme.MUTED)
                textSize = 12.5f
                typeface = FormTheme.fontRegular
                fontFeatureSettings = "tnum"
                setPadding(0, dp(3), 0, 0)
            }
        )
        if (awayM != null) {
            text.addView(
                TextView(context).apply {
                    this.text = awayLine(awayM)
                    setTextColor(FormTheme.DIM)
                    textSize = 12f
                    typeface = FormTheme.fontRegular
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(2), 0, 0)
                }
            )
        }
        card.addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(
            TextView(context).apply {
                this.text = "›"
                setTextColor(FormTheme.MUTED)
                textSize = 22f
                typeface = FormTheme.fontRegular
            }
        )
        return card
    }

    // ── Detail ────────────────────────────────────────────────────────────────

    private fun buildDetail(course: SyncedCourse): View {
        val isChosen = course.id == chosenId
        val climbs = ClimbProEngine.climbsFor(course)
        val points = latLon(course)

        val col = column()
        col.addView(backRow("Routes") { open(Page.RouteList) })
        col.addView(
            eyebrow(
                when {
                    isChosen && mode == Mode.RIDING -> "ROUTE · FOLLOWING NOW"
                    isChosen -> "ROUTE · SET FOR YOUR NEXT RIDE"
                    else -> "ROUTE"
                }
            )
        )
        col.addView(
            TextView(context).apply {
                text = course.name
                setTextColor(FormTheme.INK)
                textSize = 28f
                letterSpacing = -0.035f
                typeface = FormTheme.fontSemiBold
                includeFontPadding = false
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(16))
            }
        )

        // Distance · climbing · climbs
        val stats = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        stats.addView(stat("DISTANCE", "${km(totalM(course))} km"), weight())
        stats.addView(stat("CLIMBING", "${gainM(course).roundToInt()} m"), weight())
        stats.addView(stat("CLIMBS", climbs.size.toString()), weight())
        col.addView(stats)
        col.addView(gap(10))

        // Map
        val mapCard = FrameLayout(context).apply {
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f)
            setPadding(dp(1), dp(1), dp(1), dp(1))
        }
        if (points.size >= 2) {
            mapCard.addView(
                RouteShapeView(context, points, here, large = true),
                LayoutParams(LayoutParams.MATCH_PARENT, dp(230))
            )
        } else {
            mapCard.addView(
                TextView(context).apply {
                    text = "This route came without map points. Distance and climbs still work."
                    setTextColor(FormTheme.MUTED)
                    textSize = 13f
                    typeface = FormTheme.fontRegular
                    setPadding(dp(17), dp(16), dp(17), dp(16))
                }
            )
        }
        col.addView(mapCard)
        distanceToStartM(course)?.let { awayM ->
            col.addView(
                TextView(context).apply {
                    text = awayLine(awayM) + " · green ring is the start"
                    setTextColor(FormTheme.DIM)
                    textSize = 12f
                    typeface = FormTheme.fontRegular
                    fontFeatureSettings = "tnum"
                    setPadding(dp(4), dp(8), 0, 0)
                }
            )
        }
        col.addView(gap(10))

        // Elevation profile
        if (course.profile.size >= 2) {
            val eleCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f)
                setPadding(dp(16), dp(14), dp(16), dp(12))
            }
            val lo = course.profile.minOf { it.elevationM }
            val hi = course.profile.maxOf { it.elevationM }
            eleCard.addView(sectionLabel("ELEVATION · ${lo.roundToInt()} TO ${hi.roundToInt()} M"))
            eleCard.addView(
                RouteElevationView(context, course.profile, climbs),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)).apply {
                    topMargin = dp(10)
                }
            )
            col.addView(eleCard)
            col.addView(gap(10))
        }

        // Climbs
        if (climbs.isNotEmpty()) {
            val climbCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f)
                setPadding(dp(16), dp(14), dp(16), dp(6))
            }
            climbCard.addView(sectionLabel("CLIMBS"))
            climbs.forEachIndexed { i, cl -> climbCard.addView(climbRow(i + 1, cl, last = i == climbs.lastIndex)) }
            col.addView(climbCard)
        }
        col.addView(gap(20))

        // Actions stay pinned under the scrolling content, always within reach of a thumb.
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FormTheme.GROUND)
            setPadding(0, dp(10), 0, dp(14))
        }
        when {
            mode == Mode.RIDING && isChosen ->
                actions.addView(button("Stop following this route", primary = false) { onClearRoute() })
            mode == Mode.RIDING ->
                actions.addView(button("Follow this route", primary = true) { onRideRoute(course) })
            else -> {
                actions.addView(button("Start ride on this route", primary = true) { onRideRoute(course) })
                actions.addView(gap(8))
                actions.addView(
                    if (isChosen) button("Remove from next ride", primary = false) { onClearRoute() }
                    else button("Use for next ride", primary = false) { onChooseForLater(course) }
                )
            }
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroller(col), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(actions)
        }
    }

    private fun climbRow(n: Int, cl: CourseClimb, last: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(11), 0, dp(11))
        }
        row.addView(
            TextView(context).apply {
                text = if (cl.category.equals("HC", ignoreCase = true)) "HC" else "Cat ${cl.category}"
                setTextColor(FormTheme.INK)
                textSize = 11f
                typeface = FormTheme.fontSemiBold
                gravity = Gravity.CENTER
                background = FormTheme.surfaceDrawable(context, gradeColor(cl.avgGradientPct), null, 999f, 0f)
                setPadding(dp(9), dp(4), dp(9), dp(4))
            },
            LinearLayout.LayoutParams(dp(58), LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        text.addView(
            TextView(context).apply {
                // Synced climbs carry a name; detected ones are only numbered.
                this.text = cl.label.takeIf { it.isNotBlank() && !it.startsWith("Climb ") } ?: "Climb $n"
                setTextColor(FormTheme.INK)
                textSize = 14.5f
                typeface = FormTheme.fontMedium
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        text.addView(
            TextView(context).apply {
                this.text = String.format(
                    Locale.US,
                    "%s km at %.1f%% · %d m up · starts at km %s",
                    km(cl.lengthM), cl.avgGradientPct, cl.gainM.roundToInt(), km(cl.startM)
                )
                setTextColor(FormTheme.MUTED)
                textSize = 12f
                typeface = FormTheme.fontRegular
                fontFeatureSettings = "tnum"
                setPadding(0, dp(2), 0, 0)
            }
        )
        row.addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(row)
            if (!last) {
                addView(
                    View(context).apply { setBackgroundColor(FormTheme.LINE) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                )
            }
        }
    }

    // ── Pieces ────────────────────────────────────────────────────────────────

    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(4), 0, 0)
    }

    private fun scroller(content: View) = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        FormTheme.noOverscroll(this)
        addView(content)
    }

    private fun gap(heightDp: Int) = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun weight() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun backRow(label: String, onClick: () -> Unit) = TextView(context).apply {
        text = "‹  $label"
        setTextColor(FormTheme.INK_SOFT)
        textSize = 17f
        typeface = FormTheme.fontMedium
        gravity = Gravity.CENTER_VERTICAL
        background = FormTheme.pressable(context, null, 12f)
        // Tall enough to hit with a glove.
        minHeight = dp(52)
        setPadding(dp(2), 0, dp(16), 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun eyebrow(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(FormTheme.MUTED)
        textSize = 11f
        letterSpacing = 0.14f
        typeface = FormTheme.fontBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun sectionLabel(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(FormTheme.MUTED)
        textSize = 10.5f
        letterSpacing = 0.12f
        typeface = FormTheme.fontBold
    }

    private fun stat(label: String, value: String) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(sectionLabel(label))
        addView(
            TextView(context).apply {
                text = value
                setTextColor(FormTheme.INK)
                textSize = 20f
                letterSpacing = -0.02f
                typeface = FormTheme.fontSemiBold
                fontFeatureSettings = "tnum"
                setPadding(0, dp(4), 0, 0)
            }
        )
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(context).apply {
        text = label
        setTextColor(if (primary) FormTheme.BLACK else FormTheme.INK)
        textSize = 15.5f
        letterSpacing = -0.01f
        typeface = FormTheme.fontSemiBold
        gravity = Gravity.CENTER
        background = if (primary) {
            FormTheme.pressableSurface(context, FormTheme.WHITE, FormTheme.WHITE, 16f)
        } else {
            FormTheme.pressableSurface(context, FormTheme.BTN_BG, FormTheme.BTN_BORDER, 16f)
        }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(54))
        setOnClickListener { onClick() }
    }

    // ── Numbers ───────────────────────────────────────────────────────────────

    private fun latLon(course: SyncedCourse): List<Pair<Double, Double>> =
        course.profile.mapNotNull { p -> if (p.lat != null && p.lon != null) Pair(p.lat, p.lon) else null }

    private fun totalM(course: SyncedCourse): Double =
        course.profile.lastOrNull()?.distanceM?.takeIf { it > 0.0 } ?: (course.distanceKm * 1000.0)

    /** The synced figure when there is one, else the sum of the rises in the profile. */
    private fun gainM(course: SyncedCourse): Double {
        if (course.elevationGainM > 0.0) return course.elevationGainM
        var gain = 0.0
        for (i in 1 until course.profile.size) {
            val rise = course.profile[i].elevationM - course.profile[i - 1].elevationM
            if (rise > 0.0) gain += rise
        }
        return gain
    }

    private fun distanceToStartM(course: SyncedCourse): Double? {
        val (lat, lon) = here ?: return null
        val start = course.profile.firstOrNull { it.lat != null && it.lon != null } ?: return null
        val out = FloatArray(1)
        Location.distanceBetween(lat, lon, start.lat!!, start.lon!!, out)
        return out[0].toDouble()
    }

    private fun statsLine(course: SyncedCourse): String {
        val climbs = ClimbProEngine.climbsFor(course).size
        val climbText = when (climbs) {
            0 -> "no climbs"
            1 -> "1 climb"
            else -> "$climbs climbs"
        }
        return "${km(totalM(course))} km · ${gainM(course).roundToInt()} m up · $climbText"
    }

    private fun awayLine(awayM: Double): String =
        if (awayM < 150.0) "Starts here" else "Starts ${km(awayM)} km from here"

    private fun km(m: Double): String =
        if (m >= 100_000.0) String.format(Locale.US, "%.0f", m / 1000.0)
        else String.format(Locale.US, "%.1f", m / 1000.0)

    private companion object {
        fun gradeColor(grade: Double): Int {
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

    /**
     * The route's shape, north up. Small in a list card; large on the route's page, where the
     * start (ring), the finish (solid dot) and the rider's own position are marked.
     */
    private class RouteShapeView(
        context: Context,
        private val points: List<Pair<Double, Double>>,
        private val here: Pair<Double, Double>?,
        private val large: Boolean
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private val wellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FormTheme.CHART_WELL }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.ROUTE_GLOW
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = (if (large) 9f else 6f) * d
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.INK
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = (if (large) 2.6f else 2f) * d
        }
        private val startRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.ACCENT
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * d
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = (if (large) 19f else 14f) * d
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, wellPaint)
            if (points.size < 2) return

            // The rider is part of the picture only when close enough not to shrink the route
            // to a speck: within one route-width of it.
            var minLat = points.minOf { it.first }
            var maxLat = points.maxOf { it.first }
            var minLon = points.minOf { it.second }
            var maxLon = points.maxOf { it.second }
            val rider = here?.takeIf { (lat, lon) ->
                val padLat = max(maxLat - minLat, 0.002)
                val padLon = max(maxLon - minLon, 0.002)
                lat in (minLat - padLat)..(maxLat + padLat) && lon in (minLon - padLon)..(maxLon + padLon)
            }
            if (rider != null) {
                minLat = minOf(minLat, rider.first); maxLat = maxOf(maxLat, rider.first)
                minLon = minOf(minLon, rider.second); maxLon = maxOf(maxLon, rider.second)
            }

            val cosLat = cos(Math.toRadians((minLat + maxLat) * 0.5)).coerceAtLeast(0.2)
            val spanX = ((maxLon - minLon) * cosLat).coerceAtLeast(1e-5)
            val spanY = (maxLat - minLat).coerceAtLeast(1e-5)
            val pad = (if (large) 22f else 11f) * d
            val scale = minOf((w - pad * 2f) / spanX.toFloat(), (h - pad * 2f) / spanY.toFloat())
            val offX = (w - spanX.toFloat() * scale) * 0.5f
            val offY = (h - spanY.toFloat() * scale) * 0.5f
            fun x(lon: Double): Float = offX + ((lon - minLon) * cosLat).toFloat() * scale
            fun y(lat: Double): Float = h - (offY + (lat - minLat).toFloat() * scale)

            path.reset()
            points.forEachIndexed { i, (lat, lon) ->
                if (i == 0) path.moveTo(x(lon), y(lat)) else path.lineTo(x(lon), y(lat))
            }
            canvas.drawPath(path, glowPaint)
            canvas.drawPath(path, linePaint)

            if (!large) return
            val start = points.first()
            val end = points.last()
            // Finish first, so on a loop the start ring sits on top of it.
            fill.color = FormTheme.INK
            canvas.drawCircle(x(end.second), y(end.first), 4.5f * d, fill)
            fill.color = FormTheme.CHART_WELL
            canvas.drawCircle(x(start.second), y(start.first), 6f * d, fill)
            canvas.drawCircle(x(start.second), y(start.first), 6f * d, startRing)
            if (rider != null) {
                fill.color = FormTheme.DOT_ACCENT
                canvas.drawCircle(x(rider.second), y(rider.first), 5f * d, fill)
            }
        }
    }

    /** Elevation against distance, with each climb shaded by how steep it is. */
    private class RouteElevationView(
        context: Context,
        private val profile: List<CoursePoint>,
        private val climbs: List<CourseClimb>
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.TRACE_ELEVATION
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2f * d
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val climbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val gridPaint = Paint().apply {
            color = FormTheme.CHART_GRID
            strokeWidth = 1f * d
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FormTheme.DIM
            textSize = 10f * resources.displayMetrics.scaledDensity
            typeface = FormTheme.fontMedium
            fontFeatureSettings = "tnum"
        }
        private val line = Path()
        private val area = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || profile.size < 2) return
            val total = profile.last().distanceM
            if (total <= 0.0) return
            val lo = profile.minOf { it.elevationM }
            val hi = profile.maxOf { it.elevationM }
            // A flat route should look flat, not fill the chart with a few metres of noise.
            val span = max(hi - lo, 60.0)
            val axisH = 16f * d
            val top = 4f * d
            val bottom = h - axisH
            fun x(m: Double): Float = (m / total).toFloat() * w
            fun y(ele: Double): Float = bottom - ((ele - lo) / span).toFloat() * (bottom - top)

            canvas.drawLine(0f, bottom, w, bottom, gridPaint)

            // Climb spans, behind the profile.
            for (cl in climbs) {
                val pts = profile.filter { it.distanceM in cl.startM..cl.endM }
                if (pts.size < 2) continue
                area.reset()
                area.moveTo(x(pts.first().distanceM), bottom)
                for (p in pts) area.lineTo(x(p.distanceM), y(p.elevationM))
                area.lineTo(x(pts.last().distanceM), bottom)
                area.close()
                climbPaint.color = gradeColor(cl.avgGradientPct)
                canvas.drawPath(area, climbPaint)
            }

            line.reset()
            area.reset()
            area.moveTo(0f, bottom)
            profile.forEachIndexed { i, p ->
                val px = x(p.distanceM)
                val py = y(p.elevationM)
                if (i == 0) line.moveTo(px, py) else line.lineTo(px, py)
                area.lineTo(px, py)
            }
            area.lineTo(w, bottom)
            area.close()
            fillPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                FormTheme.withAlpha(FormTheme.TRACE_ELEVATION, FormTheme.CHART_FILL_TOP_ALPHA),
                FormTheme.withAlpha(FormTheme.TRACE_ELEVATION, FormTheme.CHART_FILL_BOTTOM_ALPHA),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(area, fillPaint)
            canvas.drawPath(line, linePaint)

            // Distance axis: start, middle, end.
            val baseline = h - 3f * d
            labelPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("0", 0f, baseline, labelPaint)
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(String.format(Locale.US, "%.0f km", total / 2000.0), w / 2f, baseline, labelPaint)
            labelPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(String.format(Locale.US, "%.0f km", total / 1000.0), w, baseline, labelPaint)
        }
    }
}
