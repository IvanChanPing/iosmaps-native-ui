package com.iosmaps.rea

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.layoutcustomization.ActiveGuidanceUiState
import com.google.android.libraries.navigation.layoutcustomization.AutoHidingVerticalLayout
import com.google.android.libraries.navigation.layoutcustomization.NavigationLayoutDelegate
import com.google.android.libraries.navigation.layoutcustomization.NavigationReadyUiState
import com.google.android.libraries.navigation.layoutcustomization.NavigationUiButton
import com.google.android.libraries.navigation.layoutcustomization.NavigationUiParent
import com.google.android.libraries.navigation.layoutcustomization.StyleValues

/**
 * NavLayout — iOS-Maps nav layout built with Google's Navigation SDK layout API
 * (NavigationView.setLayoutDelegate / NavigationLayoutDelegate, the same mechanism as Google's
 * BottomSheetLayoutDelegateKt sample). Google hands us ITS views (turn card, ETA card, compass +
 * Report buttons, viewport, logo); we only arrange them and add a few controls around them.
 *
 * What the user sees during guidance (user request 2026-12-01):
 *  - top: Google's turn card (unchanged).
 *  - right column (bottom-right, above the sheet): Google's compass + Report buttons, then
 *    navVolumeButton — black 56dp circle with a white speaker icon; tap cycles
 *    sound on -> alerts only (dimmed icon) -> muted (crossed speaker).
 *  - bottom sheet "navEtaSheet": black, rounded top corners, grey drag handle on top.
 *      row = Google's own ETA card + navExitX on the RIGHT (outlined grey circle, white ✕, "End navigation").
 *      Drag the sheet up (or tap) -> "navSettingsList": Add a report (Google's report panel),
 *      Sound (same cycle), Show traffic on map (on/off). Drag down / tap -> collapses.
 * Status: compile-only; on-device look UNVERIFIED. Google marks this API experimental (pre-GA).
 */
// TODO(slice 5): retained SDK delegate; slice 1b never creates a NavigationView or installs this delegate.
class NavLayout(
    private val onExit: () -> Unit,
    private val onReport: () -> Unit,
    private val onAudio: (Int) -> Unit,
    private val trafficOn: () -> Boolean,
    private val onTraffic: (Boolean) -> Unit,
    // User 2026-12-01 "More settings" (Google nav sheet): Show satellite map + Show raised buildings switches.
    private val satelliteOn: () -> Boolean,
    private val onSatellite: (Boolean) -> Unit,
    private val buildingsOn: () -> Boolean,
    private val onBuildings: (Boolean) -> Unit,
    private val onRecenter: () -> Unit,
) : NavigationLayoutDelegate() {

    // navRecenterPill — fully rounded black pill, white location icon + "Re-center", bottom-left above the sheet.
    // Replaces Google's square re-center (setRecenterButtonEnabled(false)); shown only while the camera is NOT following.
    private var recenter: TextView? = null
    private var recenterVisible = false
    fun setRecenterVisible(v: Boolean) { recenterVisible = v; recenter?.visibility = if (v) View.VISIBLE else View.GONE }

    private var root: FrameLayout? = null
    private var guiding = false // SDK calls onLeaveActiveGuidance twice on End (stopGuidance + nav-UI disable); act once
    /** X tap: make the whole nav UI vanish in the tap frame; the SDK teardown runs a frame later (MainActivity.renderNav). */
    fun hideNow() { DiagLog.post("DBG/exit hideNow root=${root != null} attached=${root?.parent != null}"); root?.visibility = View.INVISIBLE }
    private var endControls: AutoHidingVerticalLayout? = null
    private var sheet: LinearLayout? = null
    private var settings: LinearLayout? = null
    private var volumeIcon: ImageView? = null
    private var soundRow: TextView? = null
    private var trafficRow: TextView? = null
    private var satelliteRow: TextView? = null
    private var buildingsRow: TextView? = null
    private var audio = Navigator.AudioGuidance.VOICE_ALERTS_AND_GUIDANCE
    private var expanded = false

    // navTheme (user 2026-12-01 "ETA box was black even in day"): sheet, X, rows, Re-center pill and volume circle follow
    // the SDK's day/night mode (NavigationView.OnNightModeChangedListener -> MainActivity -> setNight). Day = white/dark text.
    private var night = false
    private var sheetBg: GradientDrawable? = null
    private var exitX: TextView? = null
    private val rows = ArrayList<TextView>()
    private fun bg() = if (night) Color.BLACK else Color.WHITE
    private fun fg() = if (night) Color.WHITE else 0xFF202124.toInt()
    fun setNight(n: Boolean) { if (n != night) { night = n; applyTheme(); DiagLog.post("nav layout theme night=$n") } }
    private fun applyTheme() {
        sheetBg?.setColor(bg())
        exitX?.setTextColor(fg())
        rows.forEach { it.setTextColor(fg()) }
        recenter?.let { (it.background as? GradientDrawable)?.setColor(bg()); it.setTextColor(fg()); it.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(fg()) }
        volumeIcon?.let { (it.background as? GradientDrawable)?.setColor(bg()); it.setColorFilter(fg()) }
    }

    private fun px(c: Context, dp: Int) = (dp * c.resources.displayMetrics.density).toInt()
    private fun detach(v: View?) { (v?.parent as? ViewGroup)?.removeView(v) }

    /** SDK 8.1 (NavigationView decompile 2026-12-01): guidance start calls onEnterActiveGuidance while our root is STILL the
     * navigation layout (no onLeaveNavigationReady first). Re-setting it (remove+set) re-attached the whole tree in one frame
     * (trace: 74 ms frame at guidance start). So only set it when it is not attached; otherwise children change in place. */
    private fun attach(parent: NavigationUiParent, r: FrameLayout) { if (r.parent == null) parent.setNavigationLayout(r) }

    private fun rootFor(parent: NavigationUiParent): FrameLayout =
        root ?: FrameLayout(parent.viewContext).also { root = it }

    private fun endControlsFor(c: Context): AutoHidingVerticalLayout =
        endControls ?: AutoHidingVerticalLayout(c).apply {
            childSpacing = px(c, StyleValues.buttonVerticalPaddingDp())
        }.also { endControls = it }

    private fun addButtons(c: Context, buttons: List<NavigationUiButton>?) {
        val col = endControlsFor(c)
        buttons?.forEach { b ->
            detach(b.view)
            val lp = AutoHidingVerticalLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            if (b.type == NavigationUiButton.ButtonKnownType.COMPASS) lp.isHighPriority = true
            col.addView(b.view, lp)
        }
    }

    override fun onEnterNavigationReady(parent: NavigationUiParent, state: NavigationReadyUiState?) {
        // Purpose/Invocation: separate SDK ready-layout/prebuild cost from asynchronous engine acquisition.
        // Contract: unchanged main-thread hierarchy ownership. Verification: perf: CPU span, phone run pending.
        val readyStarted = System.nanoTime()
        val c = parent.viewContext
        val r = rootFor(parent); r.removeAllViews(); endControlsFor(c).removeAllViews()
        state?.viewport?.let { detach(it); r.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        state?.googleLogo?.let { detach(it); r.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)) }
        addButtons(c, state?.navigationReadyButtons)
        if (sheet == null) { buildSheet(c, null); volumeButton(c) } // prebuild off-screen (frame trace: first build cost 150+91 ms at guidance start)
        detach(endControls)
        r.addView(endControls, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        attach(parent, r)
        DiagLog.post("perf: NavLayout navigationReady=${(System.nanoTime() - readyStarted) / 1e6}ms")
    }

    override fun onLeaveNavigationReady(parent: NavigationUiParent, state: NavigationReadyUiState?) {
        val r = root ?: return
        endControls?.removeAllViews()
        state?.navigationReadyButtons?.forEach { detach(it.view) }
        r.removeAllViews(); parent.removeNavigationLayout(r); detach(r); r.visibility = View.VISIBLE
    }

    override fun onEnterActiveGuidance(parent: NavigationUiParent, old: NavigationReadyUiState?, state: ActiveGuidanceUiState?) {
        val dbgT = System.nanoTime() // DBG/frame
        val c = parent.viewContext
        val r = rootFor(parent); r.removeAllViews(); r.visibility = View.VISIBLE; guiding = true
        old?.navigationReadyButtons?.forEach { detach(it.view) }
        endControlsFor(c).removeAllViews()

        // Viewport = where the SDK frames the chevron/route: below the turn card, above the sheet.
        state?.viewport?.let { v ->
            detach(v)
            r.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { topMargin = px(c, 150); bottomMargin = px(c, 120) })
        }
        state?.turnCard?.let { detach(it); r.addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START)) }

        val bottom = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val aboveSheet = FrameLayout(c)
        state?.googleLogo?.let { detach(it); aboveSheet.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)) }
        val rc = recenter ?: TextView(c).also { recenter = it }
        detach(rc)
        rc.apply {
            text = "Re-center"; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER_VERTICAL
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_mylocation, 0, 0, 0)
            compoundDrawablePadding = px(c, 8); compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setPadding(px(c, 18), 0, px(c, 22), 0)
            background = GradientDrawable().apply { setColor(bg()); cornerRadius = px(c, 28).toFloat() }
            setTextColor(fg()); compoundDrawableTintList = android.content.res.ColorStateList.valueOf(fg())
            elevation = px(c, 4).toFloat()
            setOnClickListener { DiagLog.post("nav recenter tapped"); onRecenter() }
            visibility = if (recenterVisible) View.VISIBLE else View.GONE
        }
        aboveSheet.addView(rc, FrameLayout.LayoutParams(WRAP_CONTENT, px(c, 56), Gravity.BOTTOM or Gravity.START).apply { marginStart = px(c, 12); bottomMargin = px(c, 12) })
        addButtons(c, state?.activeGuidanceButtons)
        endControlsFor(c).addView(volumeButton(c), AutoHidingVerticalLayout.LayoutParams(px(c, 56), px(c, 56)).apply {
            val h = px(c, StyleValues.buttonHorizontalPaddingDp()); setMargins(h, 0, h, 0)
        })
        detach(endControls)
        aboveSheet.addView(endControls, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = px(c, 8) })
        bottom.addView(aboveSheet, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        bottom.addView(buildSheet(c, state?.etaCard), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        r.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        attach(parent, r)
        // navEnterSlide (user 2026-12-04 "slide, not fade"): turn card slides DOWN in from above the top edge, the bottom
        // ETA sheet + buttons slide UP in from below the bottom edge, over the iOS mode-transition time 0.45 s
        // (ModeTransitionController, REA). Offsets need the measured height, so they are set in the first pre-draw.
        val slideMs = LiveTune.navEnterFadeMs
        if (slideMs > 0) listOfNotNull(state?.turnCard?.let { it to -1f }, bottom to 1f).forEach { (v, dir) ->
            v.animate().cancel(); v.alpha = 1f; v.visibility = View.INVISIBLE
            v.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    v.viewTreeObserver.removeOnPreDrawListener(this)
                    v.translationY = dir * (v.height + (if (dir < 0) v.top else (v.parent as? View)?.height?.minus(v.bottom) ?: 0))
                    v.visibility = View.VISIBLE
                    v.animate().translationY(0f).setDuration(slideMs).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
                    return true
                }
            })
        }
        FrameTrace.mark("NavLayout enterGuidance ${(System.nanoTime() - dbgT) / 1_000_000}ms") // DBG/frame
        DiagLog.post("perf: NavLayout active guidance hierarchy=${(System.nanoTime() - dbgT) / 1e6}ms")
        DiagLog.post("nav layout enter guidance eta=${state?.etaCard != null} buttons=${state?.activeGuidanceButtons?.size}")
    }

    override fun onLeaveActiveGuidance(parent: NavigationUiParent, old: ActiveGuidanceUiState?, state: NavigationReadyUiState?) {
        if (!guiding) { DiagLog.post("nav layout leave guidance (duplicate, skipped)"); return } // trace: 2nd call rebuilt the layout = 76 ms frame
        guiding = false
        old?.turnCard?.let { detach(it) }
        old?.etaCard?.let { detach(it) }
        old?.activeGuidanceButtons?.forEach { detach(it.view) }
        expanded = false; setSettingsHeight(0)
        state?.let { onEnterNavigationReady(parent, it) }
        DiagLog.post("nav layout leave guidance")
    }

    private var etaSlot: FrameLayout? = null
    private var settingsFullH = 0

    private fun buildSheet(c: Context, eta: View?): View {
        val existing = sheet
        if (existing != null) {
            detach(existing)
            etaSlot?.removeAllViews()
            eta?.let { detach(it); etaSlot?.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
            setSettingsHeight(if (expanded) settingsFullH else 0)
            refreshLabels()
            return existing
        }
        val s = LinearLayout(c).also { sheet = it }
        s.orientation = LinearLayout.VERTICAL
        // navSheetBottomInset (user 2026-12-01 "fix bottom", screenshot: ETA card cut off by the gesture bar): the nav layout
        // is drawn edge-to-edge, so pad the sheet by the navigation-bar inset. Root insets are read on attach (a parent may
        // already have consumed the dispatched ones); the listener keeps it right after rotation / bar changes.
        fun applyNavBarInset(v: View, insets: androidx.core.view.WindowInsetsCompat?) {
            val b = insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom ?: return
            if (v.paddingBottom != b) { v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, b); DiagLog.post("nav sheet bottom inset=${b}px") }
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(s) { v, insets -> applyNavBarInset(v, insets); insets }
        s.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { applyNavBarInset(v, androidx.core.view.ViewCompat.getRootWindowInsets(v)) }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        s.background = GradientDrawable().also { sheetBg = it }.apply {
            setColor(bg()); val rr = px(c, StyleValues.defaultCornerRadiusDp()).toFloat()
            cornerRadii = floatArrayOf(rr, rr, rr, rr, 0f, 0f, 0f, 0f)
        }
        // navSheetHandle — small grey pill on top; the whole sheet is draggable (up = expand, down = collapse) and tappable.
        s.addView(View(c).apply {
            background = GradientDrawable().apply { setColor(0xFF5F6368.toInt()); cornerRadius = px(c, 2).toFloat() }
        }, LinearLayout.LayoutParams(px(c, 36), px(c, 4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = px(c, 8); bottomMargin = px(c, 4) })

        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, px(c, 12), 0) }
        val slot = FrameLayout(c).also { etaSlot = it }
        eta?.let { detach(it); slot.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        row.addView(slot, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        // navExitX — outlined grey circle with a white ✕, RIGHT side of Google's ETA card. Tap = End navigation.
        row.addView(TextView(c).also { exitX = it }.apply {
            text = "\u2715"; textSize = 24f; setTextColor(fg()); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT); setStroke(px(c, 2), 0xFF5F6368.toInt()) }
            contentDescription = "End navigation"
            setOnClickListener { DiagLog.post("nav exit X tapped"); onExit() }
        }, LinearLayout.LayoutParams(px(c, 56), px(c, 56)))
        s.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // navSettingsList — revealed by dragging the sheet up (or tapping it).
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = true }.also { settings = it }
        fun item(label: String, click: () -> Unit) = TextView(c).apply {
            text = label; textSize = 18f; setTextColor(fg()); setPadding(px(c, 24), px(c, 16), px(c, 24), px(c, 16))
            setOnClickListener { click() }
        }.also { rows += it }.also { list.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        item("Add a report") { DiagLog.post("nav settings report"); onReport() }
        soundRow = item("") { cycleAudio() }
        trafficRow = item("") { val on = !trafficOn(); onTraffic(on); refreshLabels() }
        satelliteRow = item("") { val on = !satelliteOn(); DiagLog.post("nav settings satellite=$on"); onSatellite(on); refreshLabels() }
        buildingsRow = item("") { val on = !buildingsOn(); DiagLog.post("nav settings buildings=$on"); onBuildings(on); refreshLabels() }
        list.measure(View.MeasureSpec.makeMeasureSpec(c.resources.displayMetrics.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        settingsFullH = list.measuredHeight
        s.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0))
        attachDrag(c, s)
        refreshLabels()
        return s
    }

    private var settleAnim: android.animation.ValueAnimator? = null
    private var dragTargetH = -1
    /** Codex list #4: drag MOVE events can arrive several times per frame; apply the newest height once per frame. */
    private fun setSettingsHeightNextFrame(h: Int) {
        val l = settings ?: return
        val first = dragTargetH < 0
        dragTargetH = h
        if (first) l.postOnAnimation { val t = dragTargetH; dragTargetH = -1; if (t >= 0) setSettingsHeight(t) }
    }
    private fun setSettingsHeight(h: Int) {
        val l = settings ?: return
        val lp = l.layoutParams ?: return
        if (lp.height != h) { lp.height = h; l.layoutParams = lp }
    }

    /** Drag up/down on the sheet = follow the finger, then settle open/closed with a decelerate tween (no physics). Tap = toggle. */
    private fun attachDrag(c: Context, s: View) {
        val slop = android.view.ViewConfiguration.get(c).scaledTouchSlop
        var downY = 0f; var startH = 0; var dragging = false
        s.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { settleAnim?.cancel(); settleAnim = null; downY = e.rawY; startH = settings?.layoutParams?.height ?: 0; dragging = false; true }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dy = downY - e.rawY
                    if (!dragging && kotlin.math.abs(dy) > slop) dragging = true
                    if (dragging) setSettingsHeightNextFrame((startH + dy).toInt().coerceIn(0, settingsFullH))
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) { v.performClick(); settle(!expanded) }
                    else settle((settings?.layoutParams?.height ?: 0) > settingsFullH / 3)
                    true
                }
                else -> false
            }
        }
    }

    private fun settle(open: Boolean) {
        expanded = open
        settleAnim?.cancel(); dragTargetH = -1 // one animator at a time; a pending drag frame is dropped
        val from = settings?.layoutParams?.height ?: 0
        val to = if (open) settingsFullH else 0
        settleAnim = android.animation.ValueAnimator.ofInt(from, to).apply {
            duration = 220; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setSettingsHeight(it.animatedValue as Int) }
            start()
        }
        DiagLog.post("nav sheet expanded=$open")
    }

    private fun volumeButton(c: Context): View {
        detach(volumeIcon)
        return (volumeIcon ?: ImageView(c).also { volumeIcon = it }).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg()) }
            setColorFilter(fg())
            val p = px(c, 14); setPadding(p, p, p, p)
            elevation = px(c, 4).toFloat()
            setOnClickListener { cycleAudio() }
            refreshLabels()
        }
    }

    private fun cycleAudio() {
        audio = when (audio) {
            Navigator.AudioGuidance.VOICE_ALERTS_AND_GUIDANCE -> Navigator.AudioGuidance.VOICE_ALERTS_ONLY
            Navigator.AudioGuidance.VOICE_ALERTS_ONLY -> Navigator.AudioGuidance.SILENT
            else -> Navigator.AudioGuidance.VOICE_ALERTS_AND_GUIDANCE
        }
        onAudio(audio); refreshLabels()
        DiagLog.post("nav audio=$audio")
    }

    private fun refreshLabels() {
        val muted = audio == Navigator.AudioGuidance.SILENT
        volumeIcon?.setImageResource(if (muted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off)
        volumeIcon?.alpha = if (audio == Navigator.AudioGuidance.VOICE_ALERTS_ONLY) 0.6f else 1f
        volumeIcon?.contentDescription = soundLabel()
        soundRow?.text = "Sound: ${soundLabel()}"
        trafficRow?.text = "Show traffic on map: ${if (trafficOn()) "On" else "Off"}"
        satelliteRow?.text = "Show satellite map: ${if (satelliteOn()) "On" else "Off"}"
        buildingsRow?.text = "Show raised buildings: ${if (buildingsOn()) "On" else "Off"}"
    }

    private fun soundLabel() = when (audio) {
        Navigator.AudioGuidance.VOICE_ALERTS_ONLY -> "Alerts only"
        Navigator.AudioGuidance.SILENT -> "Muted"
        else -> "On"
    }
}
