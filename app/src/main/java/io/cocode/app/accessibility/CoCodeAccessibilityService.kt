package io.cocode.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Path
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
private const val QUIET_MS = 300L
private const val SETTLE_MAX_MS = 2_000L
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
internal const val ACTION_OPEN_CONVERSATION = "io.cocode.app.action.OPEN_CONVERSATION"
internal const val EXTRA_CONVERSATION_PATH = "io.cocode.app.extra.CONVERSATION_PATH"

class CoCodeAccessibilityService : AccessibilityService() {
    private val nodes = BridgeNodes { allWindows -> roots(allWindows) }
    private lateinit var encoder: ExecutorService
    private val main = Handler(Looper.getMainLooper())
    private var lastEventAt = 0L
    /** Launches waiting for their app to become the active window; each returns true once finished. */
    private val launchWatchers = mutableListOf<() -> Boolean>()
    private val tracker = ControlTracker()
    private var overlay: BridgeOverlay? = null
    /** Windows of our own overlay; their events are not the screen reacting to an action. */
    private val overlayWindows = LinkedHashSet<Int>()
    private val ticker = Runnable { showControl() }

    internal val overlayForTest: BridgeOverlay? get() = overlay
    internal val sessionForTest: ControlSession? get() = tracker.session

    override fun onServiceConnected() {
        super.onServiceConnected()
        encoder = Executors.newSingleThreadExecutor()
        overlay = BridgeOverlay(this, onStop = ::stopControl, onOpen = ::openConversation)
        AndroidBridge.bind(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && isOwnOverlay(event.windowId)) return
        lastEventAt = SystemClock.uptimeMillis()
        launchWatchers.removeAll { it() }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        AndroidBridge.unbind(this)
        nodes.clear()
        closeOverlay()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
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
            "node" -> settle(nodeAction(request), done)
            "tap" -> {
                val x = coordinate(request, "x")
                val y = coordinate(request, "y")
                overlay?.ripple(x, y)
                val path = Path().apply { moveTo(x, y) }
                passingTouches { restore -> gesture(path, request.optLong("duration_ms", 50)) { restore(); settle(it, done) } }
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
                passingTouches { restore -> gesture(path, request.optLong("duration_ms", 300)) { restore(); settle(it, done) } }
            }
            "global" -> settle(global(request.optString("action")), done)
            "launch" -> launch(request.optString("package"), done)
            "apps" -> done(apps())
            "screenshot" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) screenshot(done)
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

    /** Runs an injected gesture with the overlay letting touches through to the app underneath. */
    private fun passingTouches(gesture: (restore: () -> Unit) -> Unit) {
        val current = overlay ?: return gesture {}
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
        overlay?.render(tracker.session, now, AndroidBridge.overlayVisible)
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

    /** Our own overlay is never part of what the agent sees or acts on. */
    private fun roots(allWindows: Boolean): List<AccessibilityNodeInfo> =
        if (allWindows) {
            windows.mapNotNull { window ->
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
        } else {
            listOfNotNull(rootInActiveWindow)
        }

    private fun nodeAction(request: JSONObject): JSONObject {
        val action = request.optString("action")
        val text = if (request.has("text")) request.getString("text") else null
        if (!request.has("node")) {
            // Typing without a node goes to the input that currently has focus.
            if (action != "set_text") return bridgeError("invalid_node")
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return bridgeError("no_focused_input")
            return focused.useNode {
                targetFound(focused, action)
                perform(focused, action, text)
            }
        }
        val snapshot = if (request.has("snapshot")) request.getString("snapshot") else null
        return nodes.act(snapshot, request.getInt("node"), action, text) { targetFound(it, action) }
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
        val verify: (JSONObject) -> Unit = {
            done(if (activePackage() == packageName) it else bridgeError("launch_not_foreground", LAUNCH_BLOCKED_DETAIL))
        }
        val ok = JSONObject().put("ok", true)
        var finished = false
        lateinit var timeout: Runnable
        val watcher = {
            if (!finished && activePackage() == packageName) {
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
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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

    @RequiresApi(Build.VERSION_CODES.R)
    private fun screenshot(done: (JSONObject) -> Unit) {
        val current = overlay ?: return capture(done)
        current.hideForCapture()
        whenOverlayWindows({ !overlayListed(touchable = false) }) {
            // One more frame, so the composition without the overlay is the one captured.
            Choreographer.getInstance().postFrameCallback {
                capture { result ->
                    main.post {
                        current.showAfterCapture()
                        done(result)
                    }
                }
            }
        }
    }

    /** Answers on the encoder thread. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun capture(done: (JSONObject) -> Unit) {
        takeScreenshot(Display.DEFAULT_DISPLAY, encoder, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val bitmap = try {
                    Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    buffer.close()
                } ?: return done(bridgeError("screenshot_failed"))
                val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                done(
                    JSONObject().put("ok", true).put("mime", "image/jpeg")
                        .put("width", bitmap.width).put("height", bitmap.height)
                        .put("data", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)),
                )
                bitmap.recycle()
            }

            override fun onFailure(errorCode: Int) = done(bridgeError("screenshot_failed", "code $errorCode"))
        })
    }
}
