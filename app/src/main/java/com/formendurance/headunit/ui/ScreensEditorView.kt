package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.formendurance.headunit.model.ComputerPageSpec
import com.formendurance.headunit.model.FieldCatalog
import com.formendurance.headunit.model.FieldSpec
import com.formendurance.headunit.model.FlatInterval
import com.formendurance.headunit.model.SyncedComputerProfile
import java.util.Locale

/**
 * World-class WYSIWYG Data Screens Editor for Form Head Unit.
 * Features editorial Steel header, profile switcher + creator, page tabs (1–4),
 * interactive wireframe preview with live graph previews, layout toggles, and
 * a sleek grouped Field Picker bottom sheet (POWER / HEART / RIDE / GRAPHS).
 */
class ScreensEditorView(
    context: Context,
    private val onProfilesChanged: (profiles: List<SyncedComputerProfile>, activeProfileIndex: Int) -> Unit,
    private val onDoneMidRide: () -> Unit = {}
) : FrameLayout(context) {

    private var profiles: MutableList<SyncedComputerProfile> = FieldCatalog.defaultProfiles().toMutableList()
    private var activeProfileIdx: Int = 0
    private var activePageIdx: Int = 0
    private var midRideMode: Boolean = false
    private var confirmRemovePageIdx: Int = -1

    // Picking target: -1 = hero, >= 0 = grid slot index, null = closed
    private var pickingSlot: Int? = null
    private var pickerCategory: String = FieldCatalog.groups.first()

    // Core containers
    private val donePill: Button
    private val profileStrip: LinearLayout
    private val pageTabsRow: LinearLayout
    private val removePageBtn: TextView
    private val wireframeCard: LinearLayout
    private val heroToggleRow: LinearLayout
    private val colsToggleRow: LinearLayout
    private val rowsToggleRow: LinearLayout

    // Overlay sheets (Field Picker + Profile Sheet)
    private val fieldPickerOverlay: FrameLayout
    private val pickerCategoryRow: LinearLayout
    private val pickerListContainer: LinearLayout
    private val pickerTitleText: TextView

    private val profileSheetOverlay: FrameLayout
    private val profileSheetTitle: TextView
    private val profileNameInput: EditText
    private val profileSheetPrimaryBtn: Button
    private var profileSheetIsRename: Boolean = false

    private val sampleWorkoutIntervals = listOf(
        FlatInterval("Warmup", "warmup", 300, 150, 175, "150–175 W"),
        FlatInterval("Tempo", "work", 480, 225, 240, "225–240 W"),
        FlatInterval("Threshold", "work", 360, 275, 290, "275–290 W"),
        FlatInterval("Recovery", "recovery", 180, 145, 165, "145–165 W"),
        FlatInterval("VO2", "work", 240, 315, 335, "315–335 W"),
        FlatInterval("Cooldown", "cooldown", 240, 140, 160, "140–160 W")
    )

    init {
        setBackgroundColor(FormTheme.GROUND)

        val rootScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(24))
        }

        // ── Editorial Header Row (DATA SCREENS / Screens. + optional mid-ride Done pill) ──
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(4), 0, dp(14))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            TextView(context).apply {
                text = "DATA SCREENS"
                setTextColor(FormTheme.MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = FormTheme.fontBold
            }
        )
        titleCol.addView(
            TextView(context).apply {
                text = FormTheme.editorialHeadline("Screens")
                setTextColor(FormTheme.INK)
                textSize = 32f
                letterSpacing = -0.04f
                typeface = FormTheme.fontSemiBold
                includeFontPadding = false
                setPadding(0, dp(2), 0, 0)
            }
        )
        donePill = makePillButton(
            label = "Done",
            bg = FormTheme.CTA_BG,
            fg = FormTheme.BLACK,
            border = null,
            heightDp = 36
        ) {
            onDoneMidRide()
        }.apply {
            visibility = View.GONE
            setPadding(dp(18), 0, dp(18), 0)
        }
        headerRow.addView(titleCol)
        headerRow.addView(donePill)
        body.addView(headerRow)

        // ── Profile Selector Strip ──
        val profileScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        profileStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        profileScroll.addView(profileStrip)
        body.addView(profileScroll)

        // ── Page Tabs Row (Page 1..4 + Add + subtle Remove) ──
        val pageBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val pageTabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        pageTabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pageTabsScroll.addView(pageTabsRow)
        removePageBtn = TextView(context).apply {
            text = "Remove"
            setTextColor(FormTheme.MUTED)
            textSize = 12f
            typeface = FormTheme.fontMedium
            gravity = Gravity.CENTER
            minHeight = dp(36)
            setPadding(dp(10), 0, dp(4), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { handleRemovePageClick() }
        }
        pageBar.addView(pageTabsScroll)
        pageBar.addView(removePageBtn)
        body.addView(pageBar)

        // Subtle interactive hint
        body.addView(
            TextView(context).apply {
                text = "TAP ANY SLOT TO ASSIGN A FIELD OR LIVE GRAPH"
                setTextColor(FormTheme.DIM)
                textSize = 9.5f
                letterSpacing = 0.11f
                typeface = FormTheme.fontBold
                setPadding(dp(2), 0, 0, dp(8))
            }
        )

        // ── Interactive WYSIWYG Wireframe Preview Card ──
        wireframeCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            clipToOutline = true
        }
        body.addView(
            wireframeCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        body.addView(spacer(dp(14)))

        // ── Compact Steel Layout Controls Card ──
        val controlsCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FormTheme.surfaceDrawable(context, FormTheme.PANEL, FormTheme.LINE, 20f, 1f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        heroToggleRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        colsToggleRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        rowsToggleRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        controlsCard.addView(buildControlRow("Big field on top", heroToggleRow))
        controlsCard.addView(hairline())
        controlsCard.addView(buildControlRow("Columns", colsToggleRow))
        controlsCard.addView(hairline())
        controlsCard.addView(buildControlRow("Rows", rowsToggleRow))

        body.addView(controlsCard)
        rootScroll.addView(body)
        addView(rootScroll)

        // ── Field Picker Bottom Sheet Overlay ──
        fieldPickerOverlay = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#B3000000"))
            isClickable = true
            isFocusable = true
            setOnClickListener { closeFieldPicker() }
        }
        val pickerSheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = topSheetDrawable()
            setPadding(dp(16), dp(10), dp(16), dp(18))
            isClickable = true // prevent scrim dismiss when tapping sheet body
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        // Drag handle pill
        pickerSheet.addView(
            View(context).apply {
                background = FormTheme.surfaceDrawable(context, FormTheme.LINE, null, 999f, 0f)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(12)
                }
            }
        )
        val pickerHead = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        pickerTitleText = TextView(context).apply {
            text = "Choose a field"
            setTextColor(FormTheme.INK)
            textSize = 20f
            letterSpacing = -0.03f
            typeface = FormTheme.fontSemiBold
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closePickerBtn = makePillButton("Close", FormTheme.BTN_BG, FormTheme.INK, FormTheme.LINE, heightDp = 34) {
            closeFieldPicker()
        }
        pickerHead.addView(pickerTitleText)
        pickerHead.addView(closePickerBtn)
        pickerSheet.addView(pickerHead)

        pickerCategoryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(12))
        }
        pickerSheet.addView(pickerCategoryRow)

        val pickerScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(340))
        }
        pickerListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        pickerScroll.addView(pickerListContainer)
        pickerSheet.addView(pickerScroll)
        fieldPickerOverlay.addView(pickerSheet)
        addView(fieldPickerOverlay)

        // ── New / Rename Profile Bottom Sheet Overlay ──
        profileSheetOverlay = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#B3000000"))
            isClickable = true
            isFocusable = true
            setOnClickListener { closeProfileSheet() }
        }
        val profileSheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = topSheetDrawable()
            setPadding(dp(18), dp(12), dp(18), dp(20))
            isClickable = true
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        profileSheet.addView(
            View(context).apply {
                background = FormTheme.surfaceDrawable(context, FormTheme.LINE, null, 999f, 0f)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(12)
                }
            }
        )
        val pHead = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        profileSheetTitle = TextView(context).apply {
            text = "New profile"
            setTextColor(FormTheme.INK)
            textSize = 20f
            letterSpacing = -0.03f
            typeface = FormTheme.fontSemiBold
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val pCloseBtn = makePillButton("Close", FormTheme.BTN_BG, FormTheme.INK, FormTheme.LINE, heightDp = 34) {
            closeProfileSheet()
        }
        pHead.addView(profileSheetTitle)
        pHead.addView(pCloseBtn)
        profileSheet.addView(pHead)

        profileNameInput = EditText(context).apply {
            hint = "Profile name (e.g. Gravel, Race)"
            setHintTextColor(FormTheme.DIM)
            setTextColor(FormTheme.INK)
            textSize = 15.5f
            typeface = FormTheme.fontMedium
            isSingleLine = true
            background = FormTheme.surfaceDrawable(context, FormTheme.GROUND, FormTheme.LINE, 14f, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        profileSheet.addView(
            profileNameInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        )
        profileSheet.addView(spacer(dp(10)))

        // Quick preset chips for one-tap handlebar creation
        val presetsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        listOf("Road", "Gravel", "Race", "Climb", "Trainer").forEachIndexed { idx, preset ->
            val chip = makePillButton(preset, FormTheme.BTN_BG, FormTheme.MUTED, FormTheme.LINE, heightDp = 32) {
                profileNameInput.setText(preset)
                profileNameInput.setSelection(preset.length)
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                if (idx > 0) marginStart = dp(6)
            }
            presetsRow.addView(chip, lp)
        }
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetsRow)
        }
        profileSheet.addView(presetScroll)
        profileSheet.addView(spacer(dp(14)))

        profileSheetPrimaryBtn = makePillButton("Create profile", FormTheme.CTA_BG, FormTheme.BLACK, null, heightDp = 48) {
            submitProfileSheet()
        }
        profileSheet.addView(
            profileSheetPrimaryBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        )
        profileSheetOverlay.addView(profileSheet)
        addView(profileSheetOverlay)

        renderAll()
    }

    /** Binds the editor to the current synced computer profiles and optional mid-ride state. */
    fun bind(
        profiles: List<SyncedComputerProfile>,
        activeProfileIndex: Int,
        initialPageIndex: Int = 0,
        midRide: Boolean = false
    ) {
        this.profiles = if (profiles.isNotEmpty()) profiles.toMutableList() else FieldCatalog.defaultProfiles().toMutableList()
        this.activeProfileIdx = activeProfileIndex.coerceIn(0, this.profiles.lastIndex)
        val pages = currentProfile().pages
        this.activePageIdx = initialPageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        this.midRideMode = midRide
        this.confirmRemovePageIdx = -1
        donePill.visibility = if (midRide) View.VISIBLE else View.GONE
        closeFieldPicker()
        closeProfileSheet()
        renderAll()
    }

    fun isSheetOpen(): Boolean =
        fieldPickerOverlay.visibility == View.VISIBLE || profileSheetOverlay.visibility == View.VISIBLE

    /** Closes any open bottom sheet; returns true if one was dismissed. */
    fun dismissSheets(): Boolean {
        if (fieldPickerOverlay.visibility == View.VISIBLE) {
            closeFieldPicker()
            return true
        }
        if (profileSheetOverlay.visibility == View.VISIBLE) {
            closeProfileSheet()
            return true
        }
        return false
    }

    private fun currentProfile(): SyncedComputerProfile {
        if (profiles.isEmpty()) profiles.addAll(FieldCatalog.defaultProfiles())
        activeProfileIdx = activeProfileIdx.coerceIn(0, profiles.lastIndex)
        return profiles[activeProfileIdx]
    }

    private fun currentPage(): ComputerPageSpec {
        val pages = currentProfile().pages
        activePageIdx = activePageIdx.coerceIn(0, pages.lastIndex)
        return pages[activePageIdx].normalized()
    }

    private fun updateCurrentProfile(transform: (SyncedComputerProfile) -> SyncedComputerProfile) {
        val updated = transform(currentProfile())
        profiles[activeProfileIdx] = updated
        confirmRemovePageIdx = -1
        onProfilesChanged(profiles.toList(), activeProfileIdx)
        renderAll()
    }

    private fun updateCurrentPage(transform: (ComputerPageSpec) -> ComputerPageSpec) {
        updateCurrentProfile { prof ->
            val newPages = prof.pages.mapIndexed { idx, p ->
                if (idx == activePageIdx) transform(p).normalized() else p
            }
            prof.copy(pages = newPages)
        }
    }

    private fun renderAll() {
        renderProfileStrip()
        renderPageTabs()
        renderWireframe()
        renderLayoutControls()
    }

    private fun renderProfileStrip() {
        profileStrip.removeAllViews()
        profiles.forEachIndexed { idx, prof ->
            val selected = idx == activeProfileIdx
            val pill = makePillButton(
                label = prof.name,
                bg = if (selected) FormTheme.CTA_BG else FormTheme.PANEL,
                fg = if (selected) FormTheme.BLACK else FormTheme.INK,
                border = if (selected) null else FormTheme.LINE,
                heightDp = 36
            ) {
                if (activeProfileIdx == idx) {
                    openProfileSheet(rename = true)
                } else {
                    activeProfileIdx = idx
                    activePageIdx = 0
                    confirmRemovePageIdx = -1
                    onProfilesChanged(profiles.toList(), activeProfileIdx)
                    renderAll()
                }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                marginEnd = dp(8)
            }
            profileStrip.addView(pill, lp)
        }
        val addBtn = makePillButton(
            label = "+ Profile",
            bg = FormTheme.BTN_BG,
            fg = FormTheme.MUTED,
            border = FormTheme.LINE,
            heightDp = 36
        ) {
            openProfileSheet(rename = false)
        }
        profileStrip.addView(addBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)))
    }

    private fun renderPageTabs() {
        pageTabsRow.removeAllViews()
        val pages = currentProfile().pages
        pages.forEachIndexed { idx, _ ->
            val active = idx == activePageIdx
            val pill = makePillButton(
                label = "Page ${idx + 1}",
                bg = if (active) FormTheme.ELEVATED else FormTheme.PANEL,
                fg = if (active) FormTheme.INK else FormTheme.MUTED,
                border = if (active) FormTheme.SLATE_LINE else FormTheme.LINE,
                heightDp = 34
            ) {
                activePageIdx = idx
                confirmRemovePageIdx = -1
                renderAll()
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginEnd = dp(6)
            }
            pageTabsRow.addView(pill, lp)
        }
        if (pages.size < FieldCatalog.MAX_PAGES) {
            val addPageBtn = makePillButton(
                label = "+ Add",
                bg = FormTheme.BTN_BG,
                fg = FormTheme.MUTED,
                border = FormTheme.LINE,
                heightDp = 34
            ) {
                updateCurrentProfile { prof ->
                    val nextPage = ComputerPageSpec().normalized()
                    activePageIdx = prof.pages.size
                    prof.copy(pages = prof.pages + nextPage)
                }
            }
            pageTabsRow.addView(addPageBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        }

        if (pages.size > 1) {
            removePageBtn.visibility = View.VISIBLE
            val armed = confirmRemovePageIdx == activePageIdx
            removePageBtn.text = if (armed) "Tap again" else "Remove"
            removePageBtn.setTextColor(if (armed) FormTheme.DANGER_TEXT else FormTheme.MUTED)
        } else {
            removePageBtn.visibility = View.GONE
        }
    }

    private fun handleRemovePageClick() {
        val pages = currentProfile().pages
        if (pages.size <= 1) return
        if (confirmRemovePageIdx != activePageIdx) {
            confirmRemovePageIdx = activePageIdx
            renderPageTabs()
            return
        }
        val dropIdx = activePageIdx
        activePageIdx = (dropIdx - 1).coerceAtLeast(0)
        updateCurrentProfile { prof ->
            prof.copy(pages = prof.pages.filterIndexed { i, _ -> i != dropIdx })
        }
    }

    private fun renderWireframe() {
        wireframeCard.removeAllViews()
        val page = currentPage()

        if (page.showHero) {
            val heroSpec = FieldCatalog.byId(page.hero)
            val heroSlot = buildWireframeSlot(heroSpec, isHero = true) {
                openFieldPicker(slot = -1, currentFieldId = page.hero)
            }
            wireframeCard.addView(
                heroSlot,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            wireframeCard.addView(hairline())
        }

        for (r in 0 until page.rows) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (c in 0 until page.columns) {
                val slot = r * page.columns + c
                val fieldId = page.grid.getOrElse(slot) { "speed" }
                val spec = FieldCatalog.byId(fieldId)
                val cell = buildWireframeSlot(spec, isHero = false) {
                    openFieldPicker(slot = slot, currentFieldId = fieldId)
                }
                rowLayout.addView(
                    cell,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                )
                if (c < page.columns - 1) {
                    rowLayout.addView(
                        View(context).apply {
                            setBackgroundColor(FormTheme.LINE)
                            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT)
                        }
                    )
                }
            }
            wireframeCard.addView(
                rowLayout,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            if (r < page.rows - 1) {
                wireframeCard.addView(hairline())
            }
        }
    }

    private fun buildWireframeSlot(spec: FieldSpec, isHero: Boolean, onTap: () -> Unit): LinearLayout {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isHero) Gravity.CENTER else Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (isHero) 84 else 60)
            setPadding(dp(14), dp(if (isHero) 12 else 9), dp(14), dp(if (isHero) 12 else 9))
            isClickable = true
            isFocusable = true
            setOnClickListener { onTap() }
        }

        if (spec.isGraph) {
            if (spec.id == "workoutGraph") {
                container.addView(
                    TextView(context).apply {
                        text = spec.label.uppercase(Locale.US)
                        setTextColor(FormTheme.MUTED)
                        textSize = 9.5f
                        letterSpacing = 0.11f
                        typeface = FormTheme.fontBold
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        gravity = if (isHero) Gravity.CENTER_HORIZONTAL else Gravity.START
                    }
                )
                val wg = WorkoutGraphView(context).apply {
                    update(sampleWorkoutIntervals, 640, 280, emptyList())
                }
                container.addView(
                    wg,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(if (isHero) 48 else 32)).apply {
                        topMargin = dp(6)
                    }
                )
            } else {
                val graph = LiveMetricGraphView(context, LiveMetricGraphView.MetricKind.fromFieldId(spec.id)).apply {
                    showSamplePreview(LiveMetricGraphView.MetricKind.fromFieldId(spec.id))
                }
                container.setPadding(dp(6), dp(6), dp(6), dp(6))
                container.addView(
                    graph,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(if (isHero) 76 else 52))
                )
            }
            return container
        }

        val labelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isHero) Gravity.CENTER_HORIZONTAL else Gravity.START
        }
        labelRow.addView(
            TextView(context).apply {
                text = if (spec.unit.isNotEmpty() && isHero) {
                    "${spec.label.uppercase(Locale.US)} · ${spec.unit}"
                } else {
                    spec.label.uppercase(Locale.US)
                }
                setTextColor(FormTheme.MUTED)
                textSize = 9.5f
                letterSpacing = 0.11f
                typeface = FormTheme.fontBold
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        container.addView(labelRow)

        val valueRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isHero) Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM else Gravity.START or Gravity.BOTTOM
            setPadding(0, dp(2), 0, 0)
        }
        valueRow.addView(
            TextView(context).apply {
                text = spec.sample
                setTextColor(FormTheme.INK)
                textSize = if (isHero) 34f else 20f
                letterSpacing = if (isHero) -0.04f else -0.02f
                typeface = FormTheme.fontSemiBold
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        if (!isHero && spec.unit.isNotEmpty() && !spec.sample.endsWith(spec.unit)) {
            valueRow.addView(
                TextView(context).apply {
                    text = " ${spec.unit}"
                    setTextColor(FormTheme.MUTED)
                    textSize = 10.5f
                    typeface = FormTheme.fontMedium
                    maxLines = 1
                    setPadding(dp(2), 0, 0, dp(2))
                }
            )
        }
        container.addView(valueRow)
        return container
    }

    private fun buildControlRow(title: String, rightContainer: LinearLayout): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(0, dp(6), 0, dp(6))
            addView(
                TextView(context).apply {
                    text = title
                    setTextColor(FormTheme.INK)
                    textSize = 14.5f
                    typeface = FormTheme.fontSemiBold
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            addView(rightContainer)
        }
    }

    private fun renderLayoutControls() {
        val page = currentPage()

        heroToggleRow.removeAllViews()
        heroToggleRow.addView(buildSegmentedOption("On", page.showHero, 48) {
            if (!page.showHero) updateCurrentPage { it.copy(showHero = true) }
        })
        heroToggleRow.addView(spacer(dp(6)))
        heroToggleRow.addView(buildSegmentedOption("Off", !page.showHero, 48) {
            if (page.showHero) updateCurrentPage { it.copy(showHero = false) }
        })

        colsToggleRow.removeAllViews()
        listOf(1 to "1 Col", 2 to "2 Cols").forEachIndexed { idx, (c, label) ->
            if (idx > 0) colsToggleRow.addView(spacer(dp(6)))
            colsToggleRow.addView(buildSegmentedOption(label, page.columns == c, 58) {
                if (page.columns != c) updateCurrentPage { it.copy(columns = c) }
            })
        }

        rowsToggleRow.removeAllViews()
        listOf(2, 3, 4).forEachIndexed { idx, r ->
            if (idx > 0) rowsToggleRow.addView(spacer(dp(6)))
            rowsToggleRow.addView(buildSegmentedOption(r.toString(), page.rows == r, 40) {
                if (page.rows != r) updateCurrentPage { it.copy(rows = r) }
            })
        }
    }

    private fun buildSegmentedOption(label: String, active: Boolean, minWdp: Int, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            stateListAnimator = null
            textSize = 12.5f
            typeface = if (active) FormTheme.fontSemiBold else FormTheme.fontMedium
            fontFeatureSettings = "tnum"
            setTextColor(if (active) FormTheme.BLACK else FormTheme.MUTED)
            background = FormTheme.surfaceDrawable(
                context,
                fillColor = if (active) FormTheme.CTA_BG else FormTheme.BTN_BG,
                strokeColor = if (active) null else FormTheme.LINE,
                radiusDp = 999f,
                strokeWidthDp = 1f
            )
            minHeight = dp(34)
            minimumHeight = dp(34)
            minWidth = dp(minWdp)
            minimumWidth = dp(minWdp)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onClick() }
        }
    }

    // ── Field Picker Sheet ──

    private fun openFieldPicker(slot: Int, currentFieldId: String) {
        pickingSlot = slot
        pickerTitleText.text = if (slot == -1) "Big field on top" else "Choose a field"
        val currentSpec = FieldCatalog.byId(currentFieldId)
        pickerCategory = if (currentSpec.group in FieldCatalog.groups) currentSpec.group else FieldCatalog.groups.first()
        renderFieldPicker(currentFieldId)
        fieldPickerOverlay.visibility = View.VISIBLE
    }

    private fun closeFieldPicker() {
        pickingSlot = null
        fieldPickerOverlay.visibility = View.GONE
    }

    private fun renderFieldPicker(currentFieldId: String) {
        pickerCategoryRow.removeAllViews()
        FieldCatalog.groups.forEachIndexed { idx, grp ->
            val selected = grp == pickerCategory
            val chip = Button(context).apply {
                text = grp.uppercase(Locale.US)
                isAllCaps = false
                stateListAnimator = null
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = FormTheme.fontBold
                setTextColor(if (selected) FormTheme.BLACK else FormTheme.MUTED)
                background = FormTheme.surfaceDrawable(
                    context,
                    fillColor = if (selected) FormTheme.CTA_BG else FormTheme.BTN_BG,
                    strokeColor = if (selected) null else FormTheme.LINE,
                    radiusDp = 999f,
                    strokeWidthDp = 1f
                )
                minHeight = dp(34)
                minimumHeight = dp(34)
                setPadding(dp(4), 0, dp(4), 0)
                setOnClickListener {
                    pickerCategory = grp
                    renderFieldPicker(currentFieldId)
                }
            }
            val lp = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (idx > 0) marginStart = dp(6)
            }
            pickerCategoryRow.addView(chip, lp)
        }

        pickerListContainer.removeAllViews()
        val fields = FieldCatalog.all.filter { it.group == pickerCategory }
        for (field in fields) {
            val isCurrent = field.id == currentFieldId
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = FormTheme.surfaceDrawable(
                    context,
                    fillColor = if (isCurrent) FormTheme.SUCCESS_BG else FormTheme.BTN_BG,
                    strokeColor = if (isCurrent) FormTheme.SUCCESS_BORDER else FormTheme.LINE,
                    radiusDp = 12f,
                    strokeWidthDp = 1f
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { assignPickedField(field.id) }
            }

            if (isCurrent) {
                row.addView(
                    View(context).apply {
                        background = FormTheme.surfaceDrawable(context, FormTheme.ACCENT, null, 999f, 0f)
                        layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                            marginEnd = dp(10)
                        }
                    }
                )
            }

            val leftCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(
                TextView(context).apply {
                    text = field.label
                    setTextColor(FormTheme.INK)
                    textSize = 15f
                    typeface = FormTheme.fontSemiBold
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            val metaParts = buildList {
                when {
                    field.id == "workoutGraph" -> add("Interval profile")
                    field.isGraph -> add("Live 60s graph")
                    field.unit.isNotEmpty() -> add(field.unit)
                    else -> add(field.group)
                }
                if (field.trainerOnly) add("trainer")
            }
            leftCol.addView(
                TextView(context).apply {
                    text = metaParts.joinToString(" · ")
                    setTextColor(if (isCurrent) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                    textSize = 11.5f
                    typeface = FormTheme.fontRegular
                    maxLines = 1
                }
            )
            row.addView(leftCol)

            row.addView(
                TextView(context).apply {
                    text = if (field.unit.isNotEmpty() && !field.isGraph && !field.sample.endsWith(field.unit)) {
                        "${field.sample} ${field.unit}"
                    } else {
                        field.sample
                    }
                    setTextColor(if (isCurrent) FormTheme.SUCCESS_TEXT else FormTheme.MUTED)
                    textSize = 13.5f
                    typeface = FormTheme.fontSemiBold
                    fontFeatureSettings = "tnum"
                    setPadding(dp(8), 0, 0, 0)
                }
            )

            pickerListContainer.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            )
        }
    }

    private fun assignPickedField(fieldId: String) {
        val slot = pickingSlot ?: return
        closeFieldPicker()
        if (slot == -1) {
            updateCurrentPage { it.copy(hero = fieldId) }
        } else {
            updateCurrentPage { page ->
                val newGrid = page.grid.toMutableList()
                while (newGrid.size <= slot) newGrid.add("speed")
                newGrid[slot] = fieldId
                page.copy(grid = newGrid)
            }
        }
    }

    // ── Profile Create / Rename Sheet ──

    private fun openProfileSheet(rename: Boolean) {
        profileSheetIsRename = rename
        profileSheetTitle.text = if (rename) "Rename profile" else "New profile"
        profileSheetPrimaryBtn.text = if (rename) "Save name" else "Create profile"
        profileNameInput.setText(if (rename) currentProfile().name else "")
        profileNameInput.setSelection(profileNameInput.text.length)
        profileSheetOverlay.visibility = View.VISIBLE
    }

    private fun closeProfileSheet() {
        hideKeyboard()
        profileSheetOverlay.visibility = View.GONE
    }

    private fun submitProfileSheet() {
        val name = profileNameInput.text.toString().trim().take(24)
        if (name.isEmpty()) return
        closeProfileSheet()
        if (profileSheetIsRename) {
            updateCurrentProfile { it.copy(name = name) }
        } else {
            val basePages = currentProfile().pages.map { it.copy(grid = it.grid.toList()) }
            val newId = "p_${System.currentTimeMillis()}"
            profiles.add(SyncedComputerProfile(id = newId, name = name, pages = basePages))
            activeProfileIdx = profiles.lastIndex
            activePageIdx = 0
            onProfilesChanged(profiles.toList(), activeProfileIdx)
            renderAll()
        }
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(profileNameInput.windowToken, 0)
    }

    // ── Styling Helpers ──

    private fun topSheetDrawable(): GradientDrawable {
        val r = dp(24).toFloat()
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(FormTheme.PANEL)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(dp(1), FormTheme.LINE)
        }
    }

    private fun makePillButton(
        label: String,
        bg: Int,
        fg: Int,
        border: Int?,
        heightDp: Int,
        onClick: () -> Unit
    ): Button = Button(context).apply {
        text = label
        isAllCaps = false
        stateListAnimator = null
        textSize = 13f
        typeface = FormTheme.fontSemiBold
        setTextColor(fg)
        background = FormTheme.surfaceDrawable(context, bg, border, 999f, 1f)
        minHeight = dp(heightDp)
        minimumHeight = dp(heightDp)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(14), 0, dp(14), 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { onClick() }
    }

    private fun hairline(): View = View(context).apply {
        setBackgroundColor(FormTheme.LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun spacer(heightPx: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(heightPx, heightPx)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
