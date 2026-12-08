package io.cocode.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CoCodeAccessibilityService : AccessibilityService() {
    private val nodes = BridgeNodes { allWindows -> roots(allWindows) }
    private lateinit var encoder: ExecutorService

    override fun onServiceConnected() {
        super.onServiceConnected()
        encoder = Executors.newSingleThreadExecutor()
        AndroidBridge.bind(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        AndroidBridge.unbind(this)
        nodes.clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AndroidBridge.unbind(this)
        if (::encoder.isInitialized) encoder.shutdownNow()
        super.onDestroy()
    }

    internal fun handle(request: JSONObject, done: (JSONObject) -> Unit) {
        when (request.optString("op")) {
            "inspect" -> done(nodes.inspect(request.optBoolean("all_windows")))
            "node" -> done(nodeAction(request))
            "tap" -> {
                val path = Path().apply { moveTo(coordinate(request, "x"), coordinate(request, "y")) }
                gesture(path, request.optLong("duration_ms", 50), done)
            }
            "swipe" -> {
                val path = Path().apply {
                    moveTo(coordinate(request, "x1"), coordinate(request, "y1"))
                    lineTo(coordinate(request, "x2"), coordinate(request, "y2"))
                }
                gesture(path, request.optLong("duration_ms", 300), done)
            }
            "global" -> done(global(request.optString("action")))
            "launch" -> done(launch(request.optString("package")))
            "apps" -> done(apps())
            "screenshot" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) screenshot(done)
                else done(bridgeError("screenshot_requires_android_11"))
            else -> done(bridgeError("unknown_operation"))
        }
    }

    private fun roots(allWindows: Boolean): List<AccessibilityNodeInfo> =
        if (allWindows) {
            windows.mapNotNull { window ->
                try { window.root } finally {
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
            return focused.useNode { perform(focused, action, text) }
        }
        val snapshot = if (request.has("snapshot")) request.getString("snapshot") else null
        return nodes.act(snapshot, request.getInt("node"), action, text)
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

    private fun launch(packageName: String): JSONObject {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return bridgeError("app_not_launchable")
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("ok", true)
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
