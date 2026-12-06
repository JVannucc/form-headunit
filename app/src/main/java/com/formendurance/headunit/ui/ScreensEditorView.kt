package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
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

    /** Which slot the field picker is choosing for. */
    private sealed class PickTarget {
        object Hero : PickTarget()
        data class Grid(val slot: Int) : PickTarget()
    }

    private enum class NameMode { CREATE, RENAME }

    /**
     * The one transient thing the editor can be in the middle of. Exactly one at a time, so a
     * sheet cannot be open while "Remove" is armed, and two sheets cannot be open together.
     * [setInteraction] is the only place this changes; the sheets and the Remove label are
     * drawn from it.
     */
    private sealed class Interaction {
        object Idle : Interaction()
        /** "Remove" was tapped once on the current page and waits for the confirming tap. */
        object RemovePageArmed : Interaction()
        data class PickingField(
            val target: PickTarget,
            val category: String,
            val currentFieldId: String
        ) : Interaction()
        data class NamingProfile(val mode: NameMode) : Interaction()
    }
    private var interaction: Interaction = Interaction.Idle
    private val disarmRemovePage = Runnable {
        if (interaction is Interaction.RemovePageArmed) setInteraction(Interaction.Idle)
    }

    /**
     * True from the moment the editor leaves the screen until the next [bind]. Only a bind that
     * opens the editor may move it to another page; a bind while it is already open (a sync
     * arriving) must leave the rider where they are.
     */
    private var freshOpenPending = true
    private var lastBoundPageIndex = 0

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
    private val pickerScroll: ScrollView
    private val pickerTitleText: TextView

    private val profileSheetOverlay: FrameLayout
    private val profileSheetTitle: TextView
    private val profileNameInput: EditText
    private val profileSheetPrimaryBtn: Button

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
            FormTheme.noOverscroll(this)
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
            FormTheme.noOverscroll(this)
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
            FormTheme.noOverscroll(this)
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
            setPadding(dp(10), 0, dp(10), 0)
            isClickable = true
            isFocusable = true
            background = FormTheme.pressable(context, null, 10f)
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
            setBackgroundColor(FormTheme.SHEET_SCRIM)
            isClickable = true
            isFocusable = true
            setOnClickListener { setInteraction(Interaction.Idle) }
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
            setInteraction(Interaction.Idle)
        }
        pickerHead.addView(pickerTitleText)
        pickerHead.addView(closePickerBtn)
        pickerSheet.addView(pickerHead)

        pickerCategoryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(12))
        }
        pickerSheet.addView(pickerCategoryRow)

        pickerScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            FormTheme.noOverscroll(this)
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
            setBackgroundColor(FormTheme.SHEET_SCRIM)
            isClickable = true
            isFocusable = true
            setOnClickListener { setInteraction(Interaction.Idle) }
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
            setInteraction(Interaction.Idle)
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
            FormTheme.styleInput(this)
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
            FormTheme.noOverscroll(this)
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

    /**
     * Binds the editor to the current synced computer profiles and optional mid-ride state.
     *
     * [initialPageIndex] is applied when the editor is being opened (it was off screen), or when
     * the caller asks for a different page than last time. A bind while the editor is already on
     * screen keeps the page the rider is on, and does nothing at all if nothing changed, so an
     * open sheet or a half-typed profile name is not thrown away by a background sync.
     */
    fun bind(
        profiles: List<SyncedComputerProfile>,
        activeProfileIndex: Int,
        initialPageIndex: Int = 0,
        midRide: Boolean = false
    ) {
        val incoming = withUsablePages(if (profiles.isNotEmpty()) profiles else FieldCatalog.defaultProfiles())
        val incomingActive = activeProfileIndex.coerceIn(0, incoming.lastIndex)

        val opening = freshOpenPending || midRide != midRideMode
        val pageRequested = initialPageIndex != lastBoundPageIndex
        val profilesChanged = incoming != this.profiles
        val activeChanged = incomingActive != activeProfileIdx
        freshOpenPending = false
        lastBoundPageIndex = initialPageIndex
        if (!opening && !pageRequested && !profilesChanged && !activeChanged) return

        this.profiles = incoming.toMutableList()
        this.activeProfileIdx = incomingActive
        this.midRideMode = midRide
        donePill.visibility = if (midRide) View.VISIBLE else View.GONE

        val lastPage = (currentProfile().pages.size - 1).coerceAtLeast(0)
        activePageIdx = if (opening || pageRequested || activeChanged) {
            initialPageIndex.coerceIn(0, lastPage)
        } else {
            activePageIdx.coerceIn(0, lastPage)
        }
        // Whatever was half done referred to the old profiles or the old page.
        setInteraction(Interaction.Idle)
        renderAll()
    }

    fun isSheetOpen(): Boolean =
        interaction is Interaction.PickingField || interaction is Interaction.NamingProfile

    /** Closes any open bottom sheet; returns true if one was dismissed. */
    fun dismissSheets(): Boolean {
        if (!isSheetOpen()) return false
        setInteraction(Interaction.Idle)
        return true
    }

    /** A profile with no pages cannot be shown or edited; give it one default page. */
    private fun withUsablePages(list: List<SyncedComputerProfile>): List<SyncedComputerProfile> =
        list.map { if (it.pages.isEmpty()) it.copy(pages = listOf(ComputerPageSpec().normalized())) else it }

    // ── Interaction state ──

    private fun setInteraction(next: Interaction) {
        val previous = interaction
        interaction = next

        removeCallbacks(disarmRemovePage)
        if (next is Interaction.RemovePageArmed) postDelayed(disarmRemovePage, REMOVE_ARM_TIMEOUT_MS)
        if (previous is Interaction.NamingProfile && next !is Interaction.NamingProfile) hideKeyboard()

        renderRemoveButton()

        if (next is Interaction.PickingField) {
            pickerTitleText.text = if (next.target is PickTarget.Hero) "Big field on top" else "Choose a field"
            renderFieldPicker(next)
            // A newly opened sheet, or another category, starts at the top of its list.
            if ((previous as? Interaction.PickingField)?.category != next.category) pickerScroll.scrollTo(0, 0)
            fieldPickerOverlay.visibility = View.VISIBLE
        } else {
            fieldPickerOverlay.visibility = View.GONE
        }

        if (next is Interaction.NamingProfile) {
            if (previous != next) {
                val rename = next.mode == NameMode.RENAME
                profileSheetTitle.text = if (rename) "Rename profile" else "New profile"
                profileSheetPrimaryBtn.text = if (rename) "Save name" else "Create profile"
                profileNameInput.setText(if (rename) currentProfile().name else "")
                profileNameInput.setSelection(profileNameInput.text.length)
            }
            profileSheetOverlay.visibility = View.VISIBLE
        } else {
            profileSheetOverlay.visibility = View.GONE
        }
    }

    /** A touch anywhere but the armed "Tap again" cancels it; the touch itself still goes through. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            interaction is Interaction.RemovePageArmed &&
            !isTouchInside(removePageBtn, ev)
        ) {
            setInteraction(Interaction.Idle)
        }
        return super.dispatchTouchEvent(ev)
    }

    private val touchProbe = IntArray(2)

    private fun isTouchInside(target: View, ev: MotionEvent): Boolean {
        if (!target.isShown) return false
        target.getLocationOnScreen(touchProbe)
        val x = ev.rawX
        val y = ev.rawY
        return x >= touchProbe[0] && x < touchProbe[0] + target.width &&
            y >= touchProbe[1] && y < touchProbe[1] + target.height
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!isShown) {
            // Leaving the editor: nothing half done survives, and the next bind is an opening.
            freshOpenPending = true
            if (interaction != Interaction.Idle) setInteraction(Interaction.Idle)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(disarmRemovePage)
        super.onDetachedFromWindow()
    }

    private fun currentProfile(): SyncedComputerProfile {
        if (profiles.isEmpty()) profiles.addAll(FieldCatalog.defaultProfiles())
        activeProfileIdx = activeProfileIdx.coerceIn(0, profiles.lastIndex)
        val profile = profiles[activeProfileIdx]
        if (profile.pages.isNotEmpty()) return profile
        return profile.copy(pages = listOf(ComputerPageSpec().normalized())).also { profiles[activeProfileIdx] = it }
    }

    private fun currentPage(): ComputerPageSpec {
        val pages = currentProfile().pages
        activePageIdx = activePageIdx.coerceIn(0, pages.lastIndex)
        return pages[activePageIdx].normalized()
    }

    /** Every edit goes through here: it ends whatever was half done, saves, and redraws. */
    private fun updateCurrentProfile(transform: (SyncedComputerProfile) -> SyncedComputerProfile) {
        val updated = transform(currentProfile())
        profiles[activeProfileIdx] = updated
        setInteraction(Interaction.Idle)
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

    /**
     * Changes the grid's shape. Fields that no longer fit move into the page's stored overflow
     * (see ComputerPageSpec.normalized) and come back in their old slots when the grid grows again.
     */
    private fun resizeGrid(columns: Int, rows: Int) {
        updateCurrentPage { page -> page.copy(columns = columns, rows = rows) }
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
                    setInteraction(Interaction.NamingProfile(NameMode.RENAME))
                } else {
                    activeProfileIdx = idx
                    activePageIdx = 0
                    setInteraction(Interaction.Idle)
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
            setInteraction(Interaction.NamingProfile(NameMode.CREATE))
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
                setInteraction(Interaction.Idle)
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

        renderRemoveButton()
    }

    /** Updates "Remove" in place (never rebuilt, so it can be re-labelled while a touch is down). */
    private fun renderRemoveButton() {
        if (currentProfile().pages.size > 1) {
            removePageBtn.visibility = View.VISIBLE
            val armed = interaction is Interaction.RemovePageArmed
            removePageBtn.text = if (armed) "Tap again" else "Remove"
            removePageBtn.setTextColor(if (armed) FormTheme.DANGER_TEXT else FormTheme.MUTED)
        } else {
            removePageBtn.visibility = View.GONE
        }
    }

    private fun handleRemovePageClick() {
        val pages = currentProfile().pages
        if (pages.size <= 1) return
        if (interaction !is Interaction.RemovePageArmed) {
            setInteraction(Interaction.RemovePageArmed)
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
                openFieldPicker(PickTarget.Hero, currentFieldId = page.hero)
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
                    openFieldPicker(PickTarget.Grid(slot), currentFieldId = fieldId)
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
            background = FormTheme.pressable(context, null)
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
                    setDrawMode(
                        if (isHero) LiveMetricGraphView.DrawMode.HERO else LiveMetricGraphView.DrawMode.COMPACT
                    )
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
                if (page.columns != c) resizeGrid(columns = c, rows = page.rows)
            })
        }

        rowsToggleRow.removeAllViews()
        listOf(2, 3, 4).forEachIndexed { idx, r ->
            if (idx > 0) rowsToggleRow.addView(spacer(dp(6)))
            rowsToggleRow.addView(buildSegmentedOption(r.toString(), page.rows == r, 40) {
                if (page.rows != r) resizeGrid(columns = page.columns, rows = r)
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
            background = FormTheme.pressableSurface(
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

    private fun openFieldPicker(target: PickTarget, currentFieldId: String) {
        val currentSpec = FieldCatalog.byId(currentFieldId)
        val category = if (currentSpec.group in FieldCatalog.groups) currentSpec.group else FieldCatalog.groups.first()
        setInteraction(Interaction.PickingField(target, category, currentFieldId))
    }

    private fun renderFieldPicker(picking: Interaction.PickingField) {
        val currentFieldId = picking.currentFieldId
        val pickerCategory = picking.category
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
                background = FormTheme.pressableSurface(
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
                    val now = interaction as? Interaction.PickingField ?: return@setOnClickListener
                    if (now.category != grp) setInteraction(now.copy(category = grp))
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
                background = FormTheme.pressableSurface(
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
        val picking = interaction as? Interaction.PickingField ?: return
        // updateCurrentPage closes the sheet (every edit returns the editor to Idle).
        when (val target = picking.target) {
            is PickTarget.Hero -> updateCurrentPage { it.copy(hero = fieldId) }
            is PickTarget.Grid -> updateCurrentPage { page ->
                val newGrid = page.grid.toMutableList()
                while (newGrid.size <= target.slot) newGrid.add("speed")
                newGrid[target.slot] = fieldId
                page.copy(grid = newGrid)
            }
        }
    }

    // ── Profile Create / Rename Sheet ──

    private fun submitProfileSheet() {
        val naming = interaction as? Interaction.NamingProfile ?: return
        val name = profileNameInput.text.toString().trim().take(24)
        if (name.isEmpty()) return
        when (naming.mode) {
            NameMode.RENAME -> updateCurrentProfile { it.copy(name = name) }
            NameMode.CREATE -> {
                val basePages = currentProfile().pages.map { it.copy(grid = it.grid.toList()) }
                val newId = "p_${System.currentTimeMillis()}"
                profiles.add(SyncedComputerProfile(id = newId, name = name, pages = basePages))
                activeProfileIdx = profiles.lastIndex
                activePageIdx = 0
                setInteraction(Interaction.Idle)
                onProfilesChanged(profiles.toList(), activeProfileIdx)
                renderAll()
            }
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
        background = FormTheme.pressableSurface(context, bg, border, 999f, 1f)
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

    private companion object {
        /** How long "Tap again" stays armed before it goes back to "Remove". */
        const val REMOVE_ARM_TIMEOUT_MS = 4000L
    }
}
