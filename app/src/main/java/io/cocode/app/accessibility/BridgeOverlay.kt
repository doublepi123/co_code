package io.cocode.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.cocode.app.R
import kotlin.math.abs

private const val PILL_BACKGROUND = 0xEB18181B.toInt()
private const val PANEL_BACKGROUND = 0xF218181B.toInt()
private const val MUTED_TEXT = 0xFFA1A1AA.toInt()
private const val CURRENT_STEP_TEXT = 0xFF93C5FD.toInt()
private const val EDGE = 0x40FFFFFF
private const val EFFECT_MS = 900L

internal fun phaseColor(phase: Phase): Int = when (phase) {
    is Phase.Operating -> 0xFF2563EB.toInt()
    is Phase.Thinking -> 0xFF7C3AED.toInt()
    Phase.NeedsYou, is Phase.YourTurn -> 0xFFD97706.toInt()
    is Phase.Ended -> when (phase.outcome) {
        Outcome.Completed -> 0xFF16A34A.toInt()
        Outcome.Failed -> 0xFFDC2626.toInt()
        Outcome.Stopped, Outcome.Idle -> 0xFF71717A.toInt()
    }
}

/**
 * The on-screen status of phone control: a draggable pill that expands into a panel with the
 * recent steps, Stop and Open conversation, plus a non-touchable stage that tints the screen edges
 * and marks each action's target. Both are accessibility overlay windows of the service, so no
 * extra permission is needed. They hide for screenshots and let injected gestures through.
 */
internal class BridgeOverlay(
    private val service: AccessibilityService,
    private val onStop: () -> Unit,
    private val onOpen: (path: String?) -> Unit,
    private val onContinue: () -> Unit,
) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val prefs = service.getSharedPreferences("android_bridge", Context.MODE_PRIVATE)
    private val density = service.resources.displayMetrics.density
    private fun dp(value: Float) = (value * density).toInt()

    private val stage = StageView(service)
    private val stageRoot = FrameLayout(service).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(stage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
    private val chipRoot = FrameLayout(service)
    private val stageParams = overlayParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
        flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    private val chipParams = overlayParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        gravity = Gravity.TOP or Gravity.START
        y = prefs.getInt(KEY_Y, -1).takeIf { it >= 0 } ?: (statusBarHeight() + dp(6f))
    }
    /** Where the user dragged the chip, as an offset of its centre from the screen centre. */
    private var centerOffset = prefs.getInt(KEY_X, 0)
    private var attached = false
    private var expanded = false
    private var untouchable = 0
    private var shown: ControlSession? = null
    /**
     * A finger is on the pill or panel. Rebuilding the content then would remove the view that
     * owns the gesture and end the drag, so content changes wait until the finger lifts.
     */
    private var touching = false
    private var stale = false
    private var now = 0L

    /** For the device test: where the pill or panel is on screen, and whether it is expanded. */
    internal val chipBounds: Rect?
        get() = if (!attached) null else IntArray(2).let { at ->
            chipRoot.getLocationOnScreen(at)
            Rect(at[0], at[1], at[0] + chipRoot.width, at[1] + chipRoot.height)
        }
    internal val isExpanded get() = expanded
    private var continueButton: View? = null
    /** For the device test: where the handoff's Continue button is on screen. */
    internal val continueBounds: Rect?
        get() = continueButton?.takeIf { it.isAttachedToWindow }?.let { view ->
            IntArray(2).let { at ->
                view.getLocationOnScreen(at)
                Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
            }
        }

    private fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width,
        height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { title = OVERLAY_TITLE }

    fun render(session: ControlSession?, nowMs: Long, visible: Boolean) {
        now = nowMs
        val wanted = session.takeIf { visible }
        if (wanted == null) {
            detach()
            shown = null
            return
        }
        if (shown?.startedAt != wanted.startedAt && !touching) expanded = false
        // A handoff opens the panel, so Continue is one tap away.
        if (wanted.phase is Phase.YourTurn && shown?.phase !is Phase.YourTurn && !touching) expanded = true
        shown = wanted
        if (touching) stale = true else rebuildChip(wanted)
        attach()
        stage.phase = wanted.phase
    }

    fun highlight(bounds: Rect) {
        if (attached) stage.show(StageEffect.Target(RectF(bounds)))
    }

    fun ripple(x: Float, y: Float) {
        if (attached) stage.show(StageEffect.Ripple(x, y))
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (attached) stage.show(StageEffect.Swipe(x1, y1, x2, y2))
    }

    /**
     * Makes the overlay ignore touches while an injected gesture runs, so the gesture reaches the
     * app underneath. The window manager applies this asynchronously; the caller waits for it.
     * Pair with [restoreTouch].
     */
    fun passTouches() {
        untouchable += 1
        if (attached && untouchable == 1) applyChipFlags()
    }

    /** Whether a gesture over [area] (screen pixels) could land on the pill or panel. */
    fun covers(area: RectF): Boolean {
        val chip = chipBounds ?: return false
        val margin = dp(16f)
        return RectF(chip).apply { inset(-margin.toFloat(), -margin.toFloat()) }.intersects(area.left, area.top, area.right, area.bottom)
    }

    fun restoreTouch() {
        untouchable = (untouchable - 1).coerceAtLeast(0)
        if (untouchable == 0 && attached) applyChipFlags()
    }

    /**
     * Hides both windows until [showAfterCapture]. An invisible root takes the window off screen and
     * out of the window list, which is what the caller waits for before capturing.
     */
    fun hideForCapture() {
        chipRoot.visibility = View.INVISIBLE
        stageRoot.visibility = View.INVISIBLE
    }

    fun showAfterCapture() {
        chipRoot.visibility = View.VISIBLE
        stageRoot.visibility = View.VISIBLE
    }

    fun destroy() {
        detach()
        stage.release()
    }

    private fun applyChipFlags() {
        chipParams.flags = if (untouchable > 0) {
            chipParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            chipParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        relayoutChip()
    }

    /** Centred on the screen, moved by the user's drag, never off screen. */
    private fun placeChip() {
        val screenWidth = service.resources.displayMetrics.widthPixels
        val room = (screenWidth - chipParams.width).coerceAtLeast(0)
        chipParams.x = (room / 2 + centerOffset).coerceIn(0, room)
    }

    private fun relayoutChip() {
        runCatching { windows.updateViewLayout(chipRoot, chipParams) }
            .onFailure { Log.w("CoCodeOverlay", "Could not lay out the phone-control overlay", it) }
    }

    private fun attach() {
        if (attached) return
        runCatching {
            windows.addView(stageRoot, stageParams)
            windows.addView(chipRoot, chipParams)
            attached = true
            if (untouchable > 0) applyChipFlags()
        }.onFailure { detach() }
    }

    private fun detach() {
        touching = false
        stale = false
        if (stageRoot.isAttachedToWindow) runCatching { windows.removeViewImmediate(stageRoot) }
        if (chipRoot.isAttachedToWindow) runCatching { windows.removeViewImmediate(chipRoot) }
        attached = false
        stage.phase = null
    }

    private fun statusBarHeight(): Int {
        val id = service.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) service.resources.getDimensionPixelSize(id) else dp(24f)
    }

    private fun rebuildChip(session: ControlSession) {
        stale = false
        val content = if (expanded) panel(session) else pill(session)
        chipRoot.removeAllViews()
        chipRoot.addView(content)
        // A wrap-content overlay window never shrinks to new content, and its transparent rest would
        // still take touches: size the window to the content and lay it out again.
        content.measure(
            View.MeasureSpec.makeMeasureSpec(service.resources.displayMetrics.widthPixels, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        chipParams.width = content.measuredWidth
        chipParams.height = content.measuredHeight
        placeChip()
        if (attached) relayoutChip()
    }

    private fun text(size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(service).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius * density
    }

    /** The pill and panel are dark everywhere; a faint edge keeps them apart from dark app bars. */
    private fun surface(color: Int, radius: Float) = rounded(color, radius).apply { setStroke(dp(1f), EDGE) }

    private fun dot(phase: Phase) = View(service).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(phaseColor(phase))
        }
        layoutParams = LinearLayout.LayoutParams(dp(10f), dp(10f)).apply { marginEnd = dp(8f) }
    }

    private fun pill(session: ControlSession): View {
        val phase = session.phase
        return LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = surface(PILL_BACKGROUND, 18f)
            setPadding(dp(10f), dp(7f), dp(14f), dp(7f))
            addView(dot(phase))
            addView(text(13f, bold = true).apply {
                text = headline(phase)
                maxWidth = (service.resources.displayMetrics.widthPixels * 0.55f).toInt()
            })
            val detail = pillDetail(session)
            if (detail.isNotEmpty()) addView(text(12f, MUTED_TEXT).apply {
                text = detail
                setPadding(dp(8f), 0, 0, 0)
            })
            contentDescription = listOf(headline(phase), detail).filter { it.isNotEmpty() }.joinToString(", ")
            draggable(this) { tapPill(session) }
        }
    }

    private fun panel(session: ControlSession): View {
        val phase = session.phase
        val width = minOf(service.resources.displayMetrics.widthPixels - dp(24f), dp(360f))
        return LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(PANEL_BACKGROUND, 16f)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            minimumWidth = width
            layoutParams = FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            val header = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(dot(phase))
                addView(text(14f, bold = true).apply { text = headline(phase) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(text(12f, MUTED_TEXT).apply { text = elapsed(session.elapsedMs(now)) })
                contentDescription = service.getString(R.string.overlay_collapse)
            }
            draggable(header) {
                expanded = false
                shown?.let(::rebuildChip)
            }
            addView(header)
            addView(text(12f, MUTED_TEXT).apply {
                text = session.thread?.title?.takeIf { it.isNotBlank() } ?: service.getString(R.string.overlay_panel_title)
                setPadding(0, dp(4f), 0, dp(6f))
            })
            val note = (phase as? Phase.YourTurn)?.reason ?: session.thread?.message
            note?.let { message ->
                addView(text(12.5f, 0xFFE4E4E7.toInt()).apply {
                    text = message
                    maxLines = 4
                    background = rounded(0x14FFFFFF, 8f)
                    setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                })
            }
            val running = session.running?.number
            for (step in session.recentSteps) {
                addView(text(12.5f, if (step.number == running) CURRENT_STEP_TEXT else 0xFFD4D4D8.toInt()).apply {
                    text = service.getString(R.string.overlay_step_line, step.number, label(step.label))
                    setPadding(0, dp(3f), 0, 0)
                })
            }
            addView(LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10f), 0, 0)
                continueButton = null
                if (phase is Phase.YourTurn) addView(button(R.string.overlay_continue, 0xFF16A34A.toInt()) { onContinue() }.also { continueButton = it })
                if (phase !is Phase.Ended) addView(button(R.string.overlay_stop, 0xFFDC2626.toInt()) { onStop() })
                val path = session.thread?.path
                if (phase !is Phase.YourTurn) addView(button(if (path != null) R.string.overlay_open_conversation else R.string.overlay_open_app, 0x29FFFFFF) {
                    expanded = false
                    onOpen(path)
                })
            })
        }
    }

    private fun button(label: Int, color: Int, onClick: () -> Unit) = text(13f, bold = true).apply {
        text = service.getString(label)
        gravity = Gravity.CENTER
        background = rounded(color, 8f)
        setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f) }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun tapPill(session: ControlSession) {
        val path = session.thread?.path
        val opens = when (session.phase) {
            Phase.NeedsYou, is Phase.Ended -> path != null
            is Phase.Operating, is Phase.Thinking, is Phase.YourTurn -> false
        }
        if (opens) {
            onOpen(path)
        } else {
            expanded = true
            rebuildChip(session)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun draggable(view: View, onTap: () -> Unit) {
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        view.isClickable = true
        view.setOnClickListener { onTap() }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = centerOffset
                    startY = chipParams.y
                    dragging = false
                    touching = true
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val half = service.resources.displayMetrics.widthPixels / 2
                        centerOffset = (startX + dx.toInt()).coerceIn(-half, half)
                        chipParams.y = (startY + dy.toInt()).coerceIn(0, service.resources.displayMetrics.heightPixels - chipRoot.height)
                        placeChip()
                        relayoutChip()
                    }
                    dragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        prefs.edit().putInt(KEY_X, centerOffset).putInt(KEY_Y, chipParams.y).apply()
                        view.isPressed = false
                    }
                    touching = false
                    // After the click this event may trigger has run, show what changed meanwhile.
                    view.post { if (!touching && stale) shown?.let(::rebuildChip) }
                    dragging
                }
                else -> false
            }
        }
    }

    private fun headline(phase: Phase): String = when (phase) {
        is Phase.Operating -> label(phase.label)
        is Phase.Thinking -> when {
            phase.tool != null -> service.getString(R.string.overlay_running_tool, phase.tool)
            now - phase.sinceMs >= 60_000 -> service.getString(R.string.overlay_thinking_long)
            else -> service.getString(R.string.overlay_thinking)
        }
        Phase.NeedsYou -> service.getString(R.string.overlay_needs_you)
        is Phase.YourTurn -> service.getString(R.string.overlay_your_turn)
        is Phase.Ended -> service.getString(
            when (phase.outcome) {
                Outcome.Completed -> R.string.overlay_completed
                Outcome.Failed -> R.string.overlay_failed
                Outcome.Stopped -> R.string.overlay_stopped
                Outcome.Idle -> R.string.overlay_idle
            },
        )
    }

    private fun pillDetail(session: ControlSession): String = when (val phase = session.phase) {
        is Phase.Operating -> service.getString(R.string.overlay_step, phase.step)
        is Phase.Thinking -> elapsed(now - phase.sinceMs)
        Phase.NeedsYou -> service.getString(if (session.thread?.path != null) R.string.overlay_tap_to_open else R.string.overlay_tap_for_details)
        is Phase.YourTurn -> phase.reason
        is Phase.Ended -> service.resources.getQuantityString(R.plurals.overlay_steps, session.stepCount, session.stepCount) +
            " · " + elapsed(session.elapsedMs(now))
    }

    private fun elapsed(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        return if (seconds < 60) service.getString(R.string.overlay_seconds, seconds)
        else "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun label(label: OpLabel): String = when (label) {
        OpLabel.Inspect -> service.getString(R.string.overlay_op_inspect)
        OpLabel.Screenshot -> service.getString(R.string.overlay_op_screenshot)
        OpLabel.ListApps -> service.getString(R.string.overlay_op_list_apps)
        OpLabel.OpenUrl -> service.getString(R.string.overlay_op_open_url)
        OpLabel.StartActivity -> service.getString(R.string.overlay_op_start_activity)
        OpLabel.Share -> service.getString(R.string.overlay_op_share)
        OpLabel.Collect -> service.getString(R.string.overlay_op_collect)
        is OpLabel.Clipboard -> service.getString(if (label.write) R.string.overlay_op_clipboard_write else R.string.overlay_op_clipboard_read)
        OpLabel.Swipe -> service.getString(R.string.overlay_op_swipe)
        is OpLabel.Tap -> service.getString(if (label.long) R.string.overlay_op_long_press else R.string.overlay_op_tap)
        is OpLabel.Launch -> service.getString(R.string.overlay_op_launch, label.app)
        is OpLabel.Type -> service.resources.getQuantityString(R.plurals.overlay_op_type, label.length, label.length)
        is OpLabel.Global -> service.getString(
            when (label.action) {
                "back" -> R.string.overlay_op_back
                "home" -> R.string.overlay_op_home
                "recents" -> R.string.overlay_op_recents
                "notifications" -> R.string.overlay_op_notifications
                "quick_settings" -> R.string.overlay_op_quick_settings
                "power_dialog" -> R.string.overlay_op_power_dialog
                "lock_screen" -> R.string.overlay_op_lock_screen
                else -> R.string.overlay_op_system
            },
        )
        is OpLabel.Node -> {
            val target = label.target
            when (label.action) {
                NodeAction.Click -> if (target != null) service.getString(R.string.overlay_op_click_target, target) else service.getString(R.string.overlay_op_click)
                NodeAction.LongClick -> if (target != null) service.getString(R.string.overlay_op_long_click_target, target) else service.getString(R.string.overlay_op_long_click)
                NodeAction.ScrollForward -> service.getString(R.string.overlay_op_scroll_forward)
                NodeAction.ScrollBackward -> service.getString(R.string.overlay_op_scroll_backward)
            }
        }
    }

    internal companion object {
        const val OVERLAY_TITLE = "io.cocode.app.phone-control-overlay"
        private const val KEY_X = "overlay_x"
        private const val KEY_Y = "overlay_y"
    }
}

private sealed interface StageEffect {
    data class Target(val bounds: RectF) : StageEffect
    data class Ripple(val x: Float, val y: Float) : StageEffect
    data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : StageEffect
}

/** Tints the screen edges with the phase colour and briefly marks where the last action landed. */
private class StageView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
    }
    private val origin = IntArray(2)
    private var effect: StageEffect? = null
    private var progress = 1f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = EFFECT_MS
        addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
    }

    var phase: Phase? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    fun show(next: StageEffect) {
        effect = next
        animator.cancel()
        animator.start()
    }

    fun release() = animator.cancel()

    override fun onDraw(canvas: Canvas) {
        val phase = phase ?: return
        val color = phaseColor(phase)
        if (phase !is Phase.Ended) drawEdges(canvas, color)
        val current = effect ?: return
        if (progress >= 1f) return
        getLocationOnScreen(origin)
        canvas.save()
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        val alpha = ((1f - progress) * 255).toInt()
        fill.color = color
        stroke.color = color
        when (current) {
            is StageEffect.Target -> {
                fill.alpha = alpha / 4
                stroke.alpha = alpha
                canvas.drawRoundRect(current.bounds, 8 * density, 8 * density, fill)
                canvas.drawRoundRect(current.bounds, 8 * density, 8 * density, stroke)
            }
            is StageEffect.Ripple -> {
                val radius = (12 + 28 * progress) * density
                fill.alpha = alpha / 3
                stroke.alpha = alpha
                canvas.drawCircle(current.x, current.y, radius, fill)
                canvas.drawCircle(current.x, current.y, radius, stroke)
            }
            is StageEffect.Swipe -> {
                stroke.alpha = alpha
                canvas.drawLine(current.x1, current.y1, current.x2, current.y2, stroke)
                fill.alpha = alpha
                canvas.drawCircle(current.x2, current.y2, 6 * density, fill)
            }
        }
        canvas.restore()
    }

    private fun drawEdges(canvas: Canvas, color: Int) {
        val depth = 10 * density
        val strong = (color and 0x00FFFFFF) or 0x66000000
        val clear = color and 0x00FFFFFF
        val w = width.toFloat()
        val h = height.toFloat()
        edge.shader = LinearGradient(0f, 0f, 0f, depth, strong, clear, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, depth, edge)
        edge.shader = LinearGradient(0f, h, 0f, h - depth, strong, clear, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, h - depth, w, h, edge)
        edge.shader = LinearGradient(0f, 0f, depth, 0f, strong, clear, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, depth, h, edge)
        edge.shader = LinearGradient(w, 0f, w - depth, 0f, strong, clear, Shader.TileMode.CLAMP)
        canvas.drawRect(w - depth, 0f, w, h, edge)
    }
}
