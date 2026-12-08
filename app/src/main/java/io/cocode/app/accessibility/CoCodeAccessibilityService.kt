package io.cocode.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import io.cocode.app.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** An action has settled once no accessibility event arrived for this long. */
private const val QUIET_MS = 200L
private const val SETTLE_MAX_MS = 1_000L
private const val LAUNCH_MAX_MS = 4_000L
private const val LAUNCH_BLOCKED_DETAIL =
    "Android did not bring the app to the front. Some systems block apps from opening other apps while in the " +
        "background (for example MIUI/HyperOS \"Display pop-up windows while running in the background\"): allow it " +
        "for CoCode in App info, or go home and tap the app icon."
private const val STOPPED_DETAIL =
    "The user stopped phone control from the CoCode overlay. End your turn now and do not call Android tools again."
/** A tap held at least this long is shown as a long press. */
private const val LONG_PRESS_MS = 400L
private const val OVERLAY_TICK_MS = 1_000L
private const val OVERLAY_WINDOW_WAIT_MS = 1_000L
/** Screenshots for the model are scaled down to this longest edge unless full resolution is asked for. */
private const val SCREENSHOT_LONG_EDGE = 1280
private const val SCREENSHOT_INTERVAL_MS = 350L
private const val SCREENSHOT_RETRIES = 3
private const val MAX_BATCH_STEPS = 20
private const val MAX_WAIT_MS = 5_000L
/** Operations that change the screen; they can return what the screen shows afterwards. */
private val SCREEN_CHANGING = setOf("node", "tap", "swipe", "global", "launch", "open_url", "share", "intent", "collect", "batch")
/** Operations a batch may run as steps. */
private val BATCH_STEPS = setOf("node", "tap", "swipe", "global", "launch", "open_url", "share", "intent")
private const val DEFAULT_COLLECT_PAGES = 10
private const val HANDOFF_PENDING_DETAIL =
    "The user has the phone after android_handoff. Call android_handoff again to wait for them instead of acting."
private const val NOTHING_OPENED_DETAIL =
    "Nothing new came to the front. Some systems block apps from opening others while in the background (for example " +
        "MIUI/HyperOS \"Display pop-up windows while running in the background\"): allow it for CoCode in App info."
internal const val ACTION_OPEN_CONVERSATION = "io.cocode.app.action.OPEN_CONVERSATION"
internal const val EXTRA_CONVERSATION_PATH = "io.cocode.app.extra.CONVERSATION_PATH"

class CoCodeAccessibilityService : AccessibilityService() {
    private val nodes = BridgeNodes { allWindows -> roots(allWindows) }
    private lateinit var encoder: ExecutorService
    private val main = Handler(Looper.getMainLooper())
    private var lastEventAt = 0L
    /** The window the user works in; only its content changes count while an action settles. */
    private var activeWindowId = -1
    /** Launches waiting for their app to become the active window; each returns true once finished. */
    private val launchWatchers = mutableListOf<() -> Boolean>()
    private val tracker = ControlTracker()
    private val handoff = Handoff(main, tracker, ::showControl)
    /** The service's own keyboard, created by Android 13+ for this service. */
    private var keyboard: ServiceKeyboard? = null
    private val textInput = TextInput(main) { keyboard }
    /** Counts activity/window changes in front, so an opened intent can be told apart from nothing happening. */
    private var windowStateChanges = 0L
    private var overlay: BridgeOverlay? = null
    /** Windows of our own overlay; their events are not the screen reacting to an action. */
    private val overlayWindows = LinkedHashSet<Int>()
    private val ticker = Runnable { showControl() }

    internal val overlayForTest: BridgeOverlay? get() = overlay
    internal val sessionForTest: ControlSession? get() = tracker.session

    override fun onServiceConnected() {
        super.onServiceConnected()
        encoder = Executors.newSingleThreadExecutor()
        overlay = BridgeOverlay(this, onStop = ::stopControl, onOpen = ::openConversation, onContinue = handoff::resume)
        activeWindowId = currentActiveWindowId()
        AndroidBridge.bind(this)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod = ServiceKeyboard(this).also { keyboard = it }

    internal val keyboardAvailable: Boolean get() = keyboard != null
    internal val handoffWaiting: Boolean get() = handoff.waiting
    internal val handoffCallWaitingForTest: Boolean get() = handoff.callWaiting
    internal fun foregroundPackage(): String? = activePackage()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && isOwnOverlay(event.windowId)) return
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                activeWindowId = currentActiveWindowId()
                windowStateChanges += 1
                lastEventAt = SystemClock.uptimeMillis()
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                activeWindowId = currentActiveWindowId()
                // A window coming, going or taking over counts; another window only moving or relayering does not.
                val structural = Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
                    event.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_ADDED or AccessibilityEvent.WINDOWS_CHANGE_REMOVED or
                        AccessibilityEvent.WINDOWS_CHANGE_ACTIVE) != 0
                if (structural || event.windowId == activeWindowId) lastEventAt = SystemClock.uptimeMillis()
            }
            // A clock or a notification icon redrawing elsewhere is not the screen reacting to an action.
            else -> if (event == null || activeWindowId < 0 || event.windowId == activeWindowId) {
                lastEventAt = SystemClock.uptimeMillis()
            }
        }
        launchWatchers.removeAll { it() }
    }

    private fun currentActiveWindowId(): Int = rootInActiveWindow?.let { root -> root.useNode { root.windowId } } ?: -1

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        handoff.finish(bridgeError("android_permission_required"))
        AndroidBridge.unbind(this)
        nodes.clear()
        closeOverlay()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handoff.finish(bridgeError("android_permission_required"))
        AndroidBridge.unbind(this)
        closeOverlay()
        if (::encoder.isInitialized) encoder.shutdownNow()
        super.onDestroy()
    }

    private fun closeOverlay() {
        main.removeCallbacks(ticker)
        overlay?.destroy()
        overlay = null
    }

    internal fun handle(request: JSONObject, done: (JSONObject) -> Unit) {
        val op = request.optString("op")
        val observe: (JSONObject) -> Unit = { result ->
            if (op in SCREEN_CHANGING) observe(result, request.optString("observe"), done) else done(result)
        }
        when {
            op == "handoff" -> handOver(request, done)
            handoff.waiting && op in SCREEN_CHANGING -> done(bridgeError("handoff_pending", HANDOFF_PENDING_DETAIL))
            op == "batch" -> batch(request, observe)
            else -> perform(request, observe)
        }
    }

    /** Gives the phone to the user and waits, in one bounded call, for Continue; the screen comes back with it. */
    private fun handOver(request: JSONObject, done: (JSONObject) -> Unit) {
        if (!tracker.admit(SystemClock.uptimeMillis())) return done(bridgeError("stopped_by_user", STOPPED_DETAIL))
        val reason = if (request.has("reason")) request.getString("reason") else null
        handoff.request(reason, request.optLong("wait_ms", HANDOFF_WAIT_MAX_MS)) { result ->
            if (result.optString("status") == "continued") observe(result, request.optString("observe"), done) else done(result)
        }
    }

    /**
     * Adds what the screen shows now: the visible nodes of the active window with a snapshot to act
     * on, or a scaled-down screenshot. Also after a failed action, so the agent can carry on without
     * inspecting again; never after a stop, which ends phone control.
     */
    private fun observe(result: JSONObject, mode: String, done: (JSONObject) -> Unit) {
        if (result.optString("error") == "stopped_by_user") return done(result)
        when (mode) {
            "nodes" -> done(result.put("screen", nodes.inspect(allWindows = false, visibleOnly = true)))
            "screenshot" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    screenshot(full = false) { shot -> done(result.put("image", shot.optJSONObject("image") ?: shot)) }
                } else {
                    done(result)
                }
            else -> done(result)
        }
    }

    /** Runs steps in order, each settled before the next; the first failure ends the batch. */
    private fun batch(request: JSONObject, done: (JSONObject) -> Unit) {
        val steps = request.optJSONArray("steps")
        if (steps == null || steps.length() == 0 || steps.length() > MAX_BATCH_STEPS) return done(bridgeError("invalid_request"))
        val results = JSONArray()
        fun next(index: Int) {
            if (index == steps.length()) return done(JSONObject().put("ok", true).put("steps", results))
            val step = steps.optJSONObject(index) ?: return done(bridgeError("invalid_request"))
            if (step.optString("op") == "wait") {
                results.put(JSONObject().put("ok", true))
                main.postDelayed({ next(index + 1) }, step.optLong("ms").coerceIn(0, MAX_WAIT_MS))
                return
            }
            if (step.optString("op") !in BATCH_STEPS) return done(bridgeError("invalid_request"))
            perform(step) { result ->
                results.put(result)
                if (result.optBoolean("ok")) {
                    next(index + 1)
                } else {
                    done(bridgeError(result.optString("error"), result.optString("detail").takeIf { it.isNotEmpty() })
                        .put("failed_step", index).put("steps", results))
                }
            }
        }
        next(0)
    }

    private fun perform(request: JSONObject, done: (JSONObject) -> Unit) {
        val label = initialLabel(request) ?: return done(bridgeError("unknown_operation"))
        if (!tracker.admit(SystemClock.uptimeMillis())) return done(bridgeError("stopped_by_user", STOPPED_DETAIL))
        tracker.opStarted(label, SystemClock.uptimeMillis())
        showControl()
        var finished = false
        val finish: (JSONObject) -> Unit = { result ->
            if (!finished) {
                finished = true
                tracker.opFinished(SystemClock.uptimeMillis())
                showControl()
                done(result)
            }
        }
        runCatching { run(request, finish) }.onFailure { finish(bridgeError("operation_failed", it.message)) }
    }

    private fun run(request: JSONObject, done: (JSONObject) -> Unit) {
        when (request.optString("op")) {
            "inspect" -> done(nodes.inspect(request.optBoolean("all_windows")))
            "node" -> if (request.optString("action") == "set_text") type(request, done) else settle(nodeAction(request), done)
            "tap" -> {
                val x = coordinate(request, "x")
                val y = coordinate(request, "y")
                overlay?.ripple(x, y)
                val path = Path().apply { moveTo(x, y) }
                passingTouches(RectF(x, y, x, y)) { restore -> gesture(path, request.optLong("duration_ms", 50)) { restore(); settle(it, done) } }
            }
            "swipe" -> {
                val x1 = coordinate(request, "x1")
                val y1 = coordinate(request, "y1")
                val x2 = coordinate(request, "x2")
                val y2 = coordinate(request, "y2")
                overlay?.swipe(x1, y1, x2, y2)
                val path = Path().apply {
                    moveTo(x1, y1)
                    lineTo(x2, y2)
                }
                val area = RectF(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
                passingTouches(area) { restore -> gesture(path, request.optLong("duration_ms", 300)) { restore(); settle(it, done) } }
            }
            "global" -> settle(global(request.optString("action")), done)
            "launch" -> launch(request.optString("package"), done)
            "open_url", "share", "intent" -> startIntent(request, done)
            "clipboard" -> done(if (request.has("text")) writeClipboard(this, request.getString("text")) else readClipboard(this))
            "collect" -> collect(request, done)
            "apps" -> done(apps())
            "screenshot" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) screenshot(request.optBoolean("full_resolution"), done)
                else done(bridgeError("screenshot_requires_android_11"))
        }
    }

    private fun initialLabel(request: JSONObject): OpLabel? = when (request.optString("op")) {
        "inspect" -> OpLabel.Inspect
        "screenshot" -> OpLabel.Screenshot
        "apps" -> OpLabel.ListApps
        "swipe" -> OpLabel.Swipe
        "tap" -> OpLabel.Tap(long = request.optLong("duration_ms", 50) >= LONG_PRESS_MS)
        "global" -> OpLabel.Global(request.optString("action"))
        "launch" -> request.optString("package").let { OpLabel.Launch(appLabel(it) ?: it) }
        "open_url" -> OpLabel.OpenUrl
        "share" -> OpLabel.Share
        "intent" -> OpLabel.StartActivity
        "clipboard" -> OpLabel.Clipboard(write = request.has("text"))
        "collect" -> OpLabel.Collect
        "node" -> when (val action = request.optString("action")) {
            "set_text" -> OpLabel.Type(target = null, length = request.optString("text").length)
            else -> OpLabel.Node(nodeAction(action), target = null)
        }
        else -> null
    }

    private fun nodeAction(action: String) = when (action) {
        "long_click" -> NodeAction.LongClick
        "scroll_forward" -> NodeAction.ScrollForward
        "scroll_backward" -> NodeAction.ScrollBackward
        else -> NodeAction.Click
    }

    private fun appLabel(packageName: String): String? = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()

    private fun targetFound(node: AccessibilityNodeInfo, action: String) {
        overlay?.highlight(android.graphics.Rect().also(node::getBoundsInScreen))
        when (action) {
            "click", "long_click" -> tracker.refine(OpLabel.Node(nodeAction(action), node.overlayName()))
            else -> return
        }
        showControl()
    }

    /**
     * Runs an injected gesture with the overlay letting touches through to the app underneath. A
     * gesture that stays away from the pill or panel runs at once.
     */
    private fun passingTouches(area: RectF, gesture: (restore: () -> Unit) -> Unit) {
        val current = overlay?.takeIf { it.covers(area) } ?: return gesture {}
        current.passTouches()
        whenOverlayWindows({ !overlayListed(touchable = true) }) { gesture { current.restoreTouch() } }
    }

    /**
     * Input, the screen and accessibility read the same window list, so once our overlay changed
     * there, an injected gesture or a screenshot no longer meets it. Bounded, so nothing is held up.
     */
    private fun whenOverlayWindows(
        settled: () -> Boolean,
        deadline: Long = SystemClock.uptimeMillis() + OVERLAY_WINDOW_WAIT_MS,
        then: () -> Unit,
    ) {
        if (settled() || SystemClock.uptimeMillis() >= deadline) return then()
        Choreographer.getInstance().postFrameCallback { whenOverlayWindows(settled, deadline, then) }
    }

    /** Whether a window of our overlay is listed; with [touchable], only one that takes touches. */
    private fun overlayListed(touchable: Boolean): Boolean {
        if (touchable && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val region = Region()
        return windows.any { window ->
            try {
                if (touchable) window.getRegionInScreen(region)
                (!touchable || !region.isEmpty) && isOwnOverlayWindow(window)
            } finally {
                @Suppress("DEPRECATION")
                window.recycle()
            }
        }
    }

    private fun showControl() {
        val now = SystemClock.uptimeMillis()
        tracker.tick(now)
        overlay?.render(tracker.session, now, AndroidBridge.overlayVisible(forHandoff = handoff.waiting))
        main.removeCallbacks(ticker)
        if (tracker.session != null) main.postDelayed(ticker, OVERLAY_TICK_MS)
    }

    internal fun onCoxThread(thread: CoxThread) {
        tracker.coxThread(thread, SystemClock.uptimeMillis())
        showControl()
    }

    internal fun onCoxLinkLost() {
        tracker.coxLinkLost(SystemClock.uptimeMillis())
        showControl()
    }

    internal fun refreshOverlay() = showControl()

    internal fun stopControl() {
        val thread = tracker.stop(SystemClock.uptimeMillis())
        handoff.finish(bridgeError("stopped_by_user", STOPPED_DETAIL))
        showControl()
        if (thread != null) AndroidBridge.sendCoxStop(thread)
    }

    private fun openConversation(path: String?) {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_CONVERSATION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (path != null) intent.putExtra(EXTRA_CONVERSATION_PATH, path)
        runCatching { startActivity(intent) }.onFailure { Log.w("CoCodeOverlay", "Could not open CoCode from the overlay", it) }
        showControl()
    }

    private fun isOwnOverlay(windowId: Int): Boolean {
        if (windowId < 0) return false
        if (windowId in overlayWindows) return true
        if (tracker.session == null) return false
        val own = windows.any { window ->
            try {
                window.id == windowId && isOwnOverlayWindow(window)
            } finally {
                @Suppress("DEPRECATION")
                window.recycle()
            }
        }
        if (own) rememberOverlayWindow(windowId)
        return own
    }

    /** Matched by title: the root of an overlay window is not always available, its title is. */
    private fun isOwnOverlayWindow(window: AccessibilityWindowInfo): Boolean =
        window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && window.title?.toString() == BridgeOverlay.OVERLAY_TITLE

    private fun rememberOverlayWindow(id: Int) {
        overlayWindows.add(id)
        if (overlayWindows.size > 16) overlayWindows.remove(overlayWindows.first())
    }

    /**
     * Answers once the UI has stopped changing, so the next inspection sees the result of the action:
     * at least [QUIET_MS] after the action and after the last accessibility event, at most [SETTLE_MAX_MS].
     */

    private fun settle(result: JSONObject, done: (JSONObject) -> Unit) {
        if (!result.optBoolean("ok")) return done(result)
        val start = SystemClock.uptimeMillis()
        val check = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                val quietSince = maxOf(start, lastEventAt)
                if (now - quietSince >= QUIET_MS || now - start >= SETTLE_MAX_MS) {
                    done(result)
                } else {
                    main.postAtTime(this, minOf(quietSince + QUIET_MS, start + SETTLE_MAX_MS))
                }
            }
        }
        main.postAtTime(check, start + QUIET_MS)
    }

    private fun activePackage(): String? {
        val root = rootInActiveWindow ?: return null
        return root.useNode { root.packageName?.toString() }
    }

    /**
     * Our own overlay is never part of what the agent sees or acts on. While an app comes to the
     * front, Android can report its active root before listing its window; it is added then.
     */
    private fun roots(allWindows: Boolean): List<AccessibilityNodeInfo> =
        if (allWindows) {
            val listed = windows.mapNotNull { window ->
                try {
                    if (isOwnOverlayWindow(window)) {
                        rememberOverlayWindow(window.id)
                        null
                    } else {
                        window.root
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    window.recycle()
                }
            }
            val active = rootInActiveWindow?.takeIf { root ->
                listed.none { it.windowId == root.windowId } || run {
                    root.useNode {}
                    false
                }
            }
            listed + listOfNotNull(active)
        } else {
            listOfNotNull(rootInActiveWindow)
        }

    private fun nodeAction(request: JSONObject): JSONObject {
        val action = request.optString("action")
        if (!request.has("node")) return bridgeError("invalid_node")
        return nodes.act(snapshotOf(request), request.getInt("node"), action, null) { targetFound(it, action) }
    }

    private fun snapshotOf(request: JSONObject): String? = if (request.has("snapshot")) request.getString("snapshot") else null

    /** Typing goes to the given node, or to the input that has focus when no node is given. */
    private fun type(request: JSONObject, done: (JSONObject) -> Unit) {
        val node = if (request.has("node")) {
            when (val found = nodes.find(snapshotOf(request), request.getInt("node"))) {
                is Lookup.Missing -> return done(found.error)
                is Lookup.Found -> found.node
            }
        } else {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        node?.let { targetFound(it, "set_text") }
        textInput.type(node, request.optString("text"), request.optBoolean("submit")) { settle(it, done) }
    }

    /** Reads the given scrollable node, or the biggest list on screen, to its end. */
    private fun collect(request: JSONObject, done: (JSONObject) -> Unit) {
        val list = if (request.has("node")) {
            when (val found = nodes.find(snapshotOf(request), request.getInt("node"))) {
                is Lookup.Missing -> return done(found.error)
                is Lookup.Found -> found.node.takeIf { it.isScrollable } ?: run {
                    found.node.useNode {}
                    return done(bridgeError("not_scrollable"))
                }
            }
        } else {
            rootInActiveWindow?.let { root -> root.useNode { largestScrollable(root) } }
                ?: return done(bridgeError("no_list", "Nothing on screen scrolls."))
        }
        overlay?.highlight(android.graphics.Rect().also(list::getBoundsInScreen))
        val pages = request.optInt("max_pages", DEFAULT_COLLECT_PAGES).coerceIn(1, COLLECT_MAX_PAGES)
        collectList(list, pages, ::settle, done)
    }

    private fun coordinate(request: JSONObject, key: String): Float {
        val value = request.getDouble(key)
        require(value >= 0) { "$key must not be negative" }
        return value.toFloat()
    }

    private fun gesture(path: Path, durationMs: Long, done: (JSONObject) -> Unit) {
        val duration = durationMs.coerceIn(1, GestureDescription.getMaxGestureDuration())
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done(JSONObject().put("ok", true))
            override fun onCancelled(gestureDescription: GestureDescription?) = done(bridgeError("gesture_cancelled"))
        }
        if (!dispatchGesture(description, callback, null)) done(bridgeError("gesture_rejected"))
    }

    private fun global(action: String): JSONObject {
        val id = when (action) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN
                else return bridgeError("lock_screen_requires_android_9")
            else -> return bridgeError("unknown_global_action")
        }
        return if (performGlobalAction(id)) JSONObject().put("ok", true) else bridgeError("action_rejected")
    }

    /** Succeeds only when the app is still the active window after the UI settles. */
    private fun launch(packageName: String, done: (JSONObject) -> Unit) {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return done(bridgeError("app_not_launchable"))
        open(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), arrived = { activePackage() == packageName }, failure = { bridgeError("launch_not_foreground", LAUNCH_BLOCKED_DETAIL) }, done)
    }

    /** Opens a link, share sheet or activity; succeeds once something new came to the front. */
    private fun startIntent(request: JSONObject, done: (JSONObject) -> Unit) {
        val intent = try {
            requestedIntent(request)
        } catch (error: InvalidIntent) {
            return done(bridgeError("invalid_intent", error.message))
        }
        val before = windowStateChanges
        open(intent, arrived = { windowStateChanges != before }, failure = { bridgeError("nothing_opened", NOTHING_OPENED_DETAIL) }, done)
    }

    /**
     * Starts [intent] and waits up to [LAUNCH_MAX_MS] for [arrived], then for the UI to settle, then
     * checks [arrived] again. The result names the app in front.
     */
    private fun open(intent: Intent, arrived: () -> Boolean, failure: () -> JSONObject, done: (JSONObject) -> Unit) {
        val verify: (JSONObject) -> Unit = {
            done(if (arrived()) it.put("foreground", activePackage()) else failure())
        }
        val ok = JSONObject().put("ok", true)
        var finished = false
        lateinit var timeout: Runnable
        val watcher = {
            if (!finished && arrived()) {
                finished = true
                main.removeCallbacks(timeout)
                settle(ok) { verify(it) }
            }
            finished
        }
        timeout = Runnable {
            if (!finished) {
                finished = true
                launchWatchers.remove(watcher)
                verify(ok)
            }
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            return done(bridgeError("no_app_for_intent", "No installed app handles this."))
        } catch (error: SecurityException) {
            return done(bridgeError("intent_not_allowed", error.message))
        }
        if (!watcher()) {
            launchWatchers.add(watcher)
            main.postDelayed(timeout, LAUNCH_MAX_MS)
        }
    }

    private fun apps(): JSONObject {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val found = packageManager.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .map { info ->
                JSONObject().put("package", info.packageName)
                    .put("label", packageManager.getApplicationLabel(info).toString())
                    .put("system", info.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            }
            .sortedBy { it.getString("label").lowercase() }
        return JSONObject().put("ok", true).put("apps", JSONArray(found))
    }

    /** Answers `{ok, image}` on the main thread; the overlay is hidden while the screen is captured. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun screenshot(full: Boolean, done: (JSONObject) -> Unit) {
        val current = overlay ?: return capture(full, done)
        current.hideForCapture()
        whenOverlayWindows({ !overlayListed(touchable = false) }) {
            // One more frame, so the composition without the overlay is the one captured.
            Choreographer.getInstance().postFrameCallback {
                capture(full, { result ->
                    current.showAfterCapture()
                    done(result)
                })
            }
        }
    }

    /**
     * Encodes on the encoder thread and answers on the main thread. Unless [full], the image is
     * scaled so its longest edge is [SCREENSHOT_LONG_EDGE]; `scale` turns image pixels into screen pixels.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun capture(full: Boolean, done: (JSONObject) -> Unit, retries: Int = SCREENSHOT_RETRIES) {
        val answer: (JSONObject) -> Unit = { result -> main.post { done(result) } }
        takeScreenshot(Display.DEFAULT_DISPLAY, encoder, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val screen = try {
                    Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    buffer.close()
                } ?: return answer(bridgeError("screenshot_failed"))
                val longEdge = maxOf(screen.width, screen.height)
                val image = if (full || longEdge <= SCREENSHOT_LONG_EDGE) {
                    screen
                } else {
                    val factor = SCREENSHOT_LONG_EDGE.toFloat() / longEdge
                    Bitmap.createScaledBitmap(screen, Math.round(screen.width * factor), Math.round(screen.height * factor), true)
                }
                val jpeg = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                val scale = Math.round(screen.width * 10_000.0 / image.width) / 10_000.0
                answer(
                    JSONObject().put("ok", true).put(
                        "image",
                        JSONObject().put("mime", "image/jpeg")
                            .put("width", image.width).put("height", image.height)
                            .put("screen_width", screen.width).put("screen_height", screen.height)
                            .put("scale", scale)
                            .put("data", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)),
                    ),
                )
                if (image !== screen) image.recycle()
                screen.recycle()
            }

            override fun onFailure(errorCode: Int) {
                // Android allows one screenshot about every 333 ms; a second one right away waits its turn.
                if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && retries > 0) {
                    main.postDelayed({ capture(full, done, retries - 1) }, SCREENSHOT_INTERVAL_MS)
                } else {
                    answer(bridgeError("screenshot_failed", "code $errorCode"))
                }
            }
        })
    }
}
