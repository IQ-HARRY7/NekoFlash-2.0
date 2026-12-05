package ru.forum.adbfastboottool

import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior

/**
 * Owns the persistent Console Bottom Sheet state.
 *
 * The Material behavior performs all vertical dragging. This controller only
 * coordinates stable states and compact-header presentation, keeping manual
 * height mutation and gesture handling out of [MainActivity].
 */
internal class ConsoleDockController(
    private val activity: AppCompatActivity,
    private val onExpanded: () -> Unit = {},
) {
    private val root: View by lazy { activity.findViewById(R.id.rootCoordinator) }
    private val panel: View by lazy { activity.findViewById(R.id.consolePanel) }
    private val handle: View by lazy { activity.findViewById(R.id.consoleResizeHandle) }
    private val header: View by lazy { activity.findViewById(R.id.consoleHeader) }
    private val body: View by lazy { activity.findViewById(R.id.consoleBody) }
    private val toggle: TextView by lazy { activity.findViewById(R.id.tvConsoleToggle) }
    private val peek: TextView by lazy { activity.findViewById(R.id.tvConsolePeek) }
    private val logsButton: View by lazy { activity.findViewById(R.id.btnConsoleLogs) }
    private val historyUp: View by lazy { activity.findViewById(R.id.btnHistoryUp) }
    private val historyDown: View by lazy { activity.findViewById(R.id.btnHistoryDown) }
    private val commandInput: EditText by lazy { activity.findViewById(R.id.etCommand) }

    private lateinit var behavior: BottomSheetBehavior<View>
    private var focusCommandWhenExpanded: Boolean = false
    private var imeVisible: Boolean = false
    private var lastPeekLine: String = ""
    private var bodyHeightUpdateQueued: Boolean = false
    private var bodyHeightUpdatePending: Boolean = false
    private var imeRequestGeneration: Long = 0

    /** True while the Console body is visible above its collapsed peek height. */
    var isExpanded: Boolean = false
        private set

    /** Binds the Material Bottom Sheet and compact-header interactions. */
    fun initialize() {
        behavior = BottomSheetBehavior.from(panel).apply {
            isFitToContents = false
            isHideable = false
            skipCollapsed = false
            isDraggable = false
            halfExpandedRatio = HALF_EXPANDED_RATIO
            // Leave the fixed USB panel accessible while the terminal owns the
            // entire remaining working area.
            expandedOffset = activity.resources.getDimensionPixelSize(
                R.dimen.usb_panel_height,
            )
            peekHeight = 0 // REV6: terminal is visible only after explicit open().
            saveFlags = BottomSheetBehavior.SAVE_ALL
            state = BottomSheetBehavior.STATE_COLLAPSED
            addBottomSheetCallback(
                object : BottomSheetBehavior.BottomSheetCallback() {
                    override fun onStateChanged(bottomSheet: View, newState: Int) {
                        renderState(newState)
                        scheduleVisibleBodyHeightUpdate()
                    }

                    override fun onSlide(bottomSheet: View, slideOffset: Float) {
                        applySheetMotion(slideOffset)
                        scheduleVisibleBodyHeightUpdate()
                    }
                },
            )
        }

        val toggleSheet = View.OnClickListener { toggleExpandedState() }
        header.setOnClickListener(toggleSheet)
        handle.setOnClickListener(toggleSheet)

        // Only explicit UI actions open the sheet. IME focus callbacks can
        // arrive after collapse or during Activity recreation; responding by
        // expanding again makes the Close button feel stuck.

        bindWindowInsets()
        val usbHeader = activity.findViewById<View>(R.id.usbHeader)
        usbHeader.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncExpandedOffset()
        }
        panel.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) {
                scheduleVisibleBodyHeightUpdate()
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncExpandedOffset()
        }

        renderState(behavior.state)
        scheduleVisibleBodyHeightUpdate()
    }

    /** Updates the single-line preview shown while the Console is collapsed. */
    fun updatePeek(lastLine: String) {
        lastPeekLine = lastLine.trim()
        if (!isExpanded) peek.text = compactPeekText()
    }

    /** Opens the unified Console and optionally focuses its embedded command input. */
    fun open(requestCommandFocus: Boolean = false) {
        focusCommandWhenExpanded = requestCommandFocus
        if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
            // Material can restore EXPANDED without dispatching a state-change
            // callback. Reconcile the header and renderer even on a no-op open.
            renderState(BottomSheetBehavior.STATE_EXPANDED)
            scheduleVisibleBodyHeightUpdate()
        } else {
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    /** Called after Android restores CoordinatorLayout/BottomSheet view state. */
    fun restoreState(expanded: Boolean) {
        val target = if (expanded) BottomSheetBehavior.STATE_EXPANDED else BottomSheetBehavior.STATE_COLLAPSED
        if (behavior.state == target) {
            renderState(target)
            scheduleVisibleBodyHeightUpdate()
        } else {
            behavior.state = target
        }
    }

    /** Expands the Console to its full-height state without opening the keyboard. */
    fun expand() {
        open(requestCommandFocus = false)
    }

    /** Returns the Console to its compact persistent header. */
    fun collapse() {
        // Drop focus even when insets report IME already hidden. This also
        // prevents a delayed IME visibility callback from re-opening the sheet.
        hideCommandIme()
        if (behavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
            behavior.state = BottomSheetBehavior.STATE_COLLAPSED
        }
    }

    /**
     * Handles the Console-specific part of Back navigation.
     *
     * Priority is deliberately local and predictable: hide the IME first,
     * then close the terminal.
     * Returning false delegates the remaining Back action to [MainActivity].
     */
    fun handleBack(): Boolean {
        val rootInsets = ViewCompat.getRootWindowInsets(root)
        val imeOrCommandActive = imeVisible ||
            rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true ||
            commandInput.hasFocus()
        val stableState = when (behavior.state) {
            BottomSheetBehavior.STATE_EXPANDED -> ConsoleSheetPolicy.StableState.EXPANDED
            BottomSheetBehavior.STATE_HALF_EXPANDED -> ConsoleSheetPolicy.StableState.HALF_EXPANDED
            BottomSheetBehavior.STATE_COLLAPSED -> ConsoleSheetPolicy.StableState.COLLAPSED
            else -> ConsoleSheetPolicy.StableState.TRANSIENT
        }

        return when {
            imeOrCommandActive -> {
                hideCommandIme()
                true
            }
            stableState != ConsoleSheetPolicy.StableState.COLLAPSED -> {
                collapse()
                true
            }
            else -> false
        }
    }

    private fun applySheetMotion(slideOffset: Float) {
        val progress = slideOffset.coerceIn(0f, 1f)
        val easedProgress = progress * progress * (3f - 2f * progress)
        body.alpha = 0.92f + easedProgress * 0.08f
        body.translationY = (1f - easedProgress) * 8f * activity.resources.displayMetrics.density
    }

    private fun compactPeekText(): String = lastPeekLine.ifBlank {
        activity.getString(R.string.console_peek_hint)
    }

    private fun toggleExpandedState() {
        when (behavior.state) {
            BottomSheetBehavior.STATE_EXPANDED,
            BottomSheetBehavior.STATE_HALF_EXPANDED -> collapse()

            else -> expand()
        }
    }

    private fun renderState(state: Int) {
        isExpanded = state != BottomSheetBehavior.STATE_COLLAPSED
        when (state) {
            BottomSheetBehavior.STATE_EXPANDED -> applySheetMotion(1f)
            BottomSheetBehavior.STATE_HALF_EXPANDED -> applySheetMotion(HALF_EXPANDED_RATIO)
            BottomSheetBehavior.STATE_COLLAPSED -> applySheetMotion(0f)
        }
        toggle.text = activity.getString(
            if (isExpanded) R.string.layout_icon_down else R.string.layout_icon_up,
        )
        logsButton.visibility = if (isExpanded) View.VISIBLE else View.GONE
        historyUp.visibility = if (isExpanded) View.VISIBLE else View.GONE
        historyDown.visibility = if (isExpanded) View.VISIBLE else View.GONE
        peek.visibility = if (isExpanded) View.GONE else View.VISIBLE
        header.contentDescription = activity.getString(
            if (isExpanded) R.string.console_collapse_action_desc else R.string.console_expand_action_desc,
        )
        if (!isExpanded) peek.text = compactPeekText()

        if (state == BottomSheetBehavior.STATE_EXPANDED) {
            // Catch the RecyclerView up only when the user opens the terminal.
            // Offscreen bursts must not keep reformatting and notifying rows.
            onExpanded()
            focusPendingCommandInput()
        }
    }


    /**
     * Material keeps this sheet measured at full screen height and changes only
     * its top position. Without constraining the body to the currently visible
     * slice, the RecyclerView bottom and command bar stay below the window in
     * half-expanded state.
     *
     * One body remeasure per display frame even when BottomSheet callbacks,
     * root layout and IME insets arrive together. Height and bottom bar still
     * follow the actual current sheet top; no intermediate resize is discarded
     * from the next frame's observable state.
     */
    private fun syncExpandedOffset() {
        val headerHeight = activity.findViewById<View>(R.id.usbHeader).height
        if (headerHeight > 0 && behavior.expandedOffset != headerHeight) {
            behavior.expandedOffset = headerHeight
            panel.requestLayout()
        }
        scheduleVisibleBodyHeightUpdate()
    }

    private fun scheduleVisibleBodyHeightUpdate() {
        if (bodyHeightUpdateQueued) {
            bodyHeightUpdatePending = true
            return
        }
        bodyHeightUpdateQueued = true
        panel.postOnAnimation {
            bodyHeightUpdateQueued = false
            if (activity.isDestroyed || activity.isFinishing) {
                bodyHeightUpdatePending = false
                return@postOnAnimation
            }
            val repeatAfterLayout = bodyHeightUpdatePending
            bodyHeightUpdatePending = false
            updateVisibleBodyHeight()
            if (repeatAfterLayout) scheduleVisibleBodyHeightUpdate()
        }
    }

    private fun updateVisibleBodyHeight(bottomSheet: View = panel) {
        if (root.height <= 0 || handle.height <= 0 || header.height <= 0) return

        val targetHeight = ConsoleSheetPolicy.visibleBodyHeight(
            rootHeightPx = root.height,
            sheetTopPx = bottomSheet.top,
            chromeHeightPx = handle.height + header.height,
        )
        val params = body.layoutParams as? LinearLayout.LayoutParams ?: return
        if (params.height == targetHeight && params.weight == 0f) return

        params.height = targetHeight
        params.weight = 0f
        body.layoutParams = params
    }

    private fun focusPendingCommandInput() {
        if (!focusCommandWhenExpanded) return
        panel.post {
            if (!focusCommandWhenExpanded || behavior.state != BottomSheetBehavior.STATE_EXPANDED || !commandInput.isShown || !commandInput.isEnabled) {
                focusCommandWhenExpanded = false
                return@post
            }
            // Request IME against the actual editable view rather than the
            // CoordinatorLayout. Some Android 14 emulator keyboards ignore the
            // first request during the sheet's expansion animation.
            commandInput.requestFocus()
            val requestGeneration = ++imeRequestGeneration
            WindowInsetsControllerCompat(activity.window, commandInput).show(
                WindowInsetsCompat.Type.ime(),
            )
            focusCommandWhenExpanded = false
            // One bounded retry, only while the user still has the terminal
            // open and the command editor focused. Never reopen after Close.
            commandInput.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed &&
                    requestGeneration == imeRequestGeneration &&
                    behavior.state == BottomSheetBehavior.STATE_EXPANDED &&
                    commandInput.isShown && commandInput.hasFocus() &&
                    ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) != true
                ) {
                    WindowInsetsControllerCompat(activity.window, commandInput).show(
                        WindowInsetsCompat.Type.ime(),
                    )
                }
            }, 180L)
        }
    }

    /**
     * Observes IME state without consuming insets or applying a second keyboard
     * padding. MainActivity keeps `adjustResize`, so the system already resizes
     * the CoordinatorLayout and the bottom-pinned command bar stays above IME.
     */
    private fun bindWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val nextImeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (nextImeVisible != imeVisible) {
                imeVisible = nextImeVisible
                // Once a show request has produced visible IME, its retry is
                // obsolete. Otherwise a quick hide (Send/rotation/Back) can be
                // undone by the delayed callback while the editor keeps focus.
                if (nextImeVisible) imeRequestGeneration++
                behavior.isDraggable = false
                panel.requestLayout()
                scheduleVisibleBodyHeightUpdate()
            }

            // Window insets report keyboard visibility; they do not get to
            // override the user's explicit Collapse action.

            // Do not consume or duplicate IME/system-bar insets. `adjustResize`
            // remains the single owner of the available window height.
            insets
        }

        ViewCompat.requestApplyInsets(root)
    }

    private fun hideCommandIme() {
        imeRequestGeneration++
        focusCommandWhenExpanded = false
        WindowInsetsControllerCompat(activity.window, root).hide(
            WindowInsetsCompat.Type.ime(),
        )
        imeVisible = false
        behavior.isDraggable = false
        // clearFocus() alone may immediately hand focus back to the only
        // focusable EditText on Android 8 (observed in instrumented REV31 CI).
        // Give it an explicit, non-editable destination before collapsing.
        root.isFocusableInTouchMode = true
        root.requestFocus()
        commandInput.clearFocus()
    }

    private companion object {
        const val HALF_EXPANDED_RATIO = 0.55f
    }
}
