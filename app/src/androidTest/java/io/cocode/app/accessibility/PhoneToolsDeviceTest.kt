package io.cocode.app.accessibility

import android.content.ComponentName
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The tools beyond touching the screen, against the real service: status, intents, clipboard,
 * typing with submit and through the service keyboard, reading a whole list, and handing the
 * phone to the user. Evidence lands in /data/local/tmp/bridge-qa/ on the emulator.
 */
@RunWith(AndroidJUnit4::class)
class PhoneToolsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation by lazy {
        instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    }
    private val addressFile get() = File(context.filesDir, "android-accessibility-bridge/address")
    private val fixturePackage get() = instrumentation.context.packageName

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun keep(name: String, text: String) {
        val pipes = automation.executeShellCommandRw("tee /data/local/tmp/bridge-qa/$name")
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { it.write(text.toByteArray()) }
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use { it.readBytes() }
    }

    private fun call(payload: JSONObject): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(addressFile.readText(), LocalSocketAddress.Namespace.ABSTRACT))
        socket.soTimeout = 70_000
        socket.outputStream.write((payload.toString() + "\n").toByteArray())
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }

    private fun op(name: String) = JSONObject().put("op", name)
    private fun nodes(result: JSONObject) = result.getJSONArray("nodes").let { array -> (0 until array.length()).map(array::getJSONObject) }
    private fun inspect() = call(op("inspect"))
    private fun activePackage() = inspect().getJSONArray("windows").getJSONObject(0).getString("package")

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun waitFor(detail: String, until: () -> Boolean) {
        repeat(100) {
            if (runCatching(until).getOrDefault(false)) return
            Thread.sleep(100)
        }
        throw AssertionError(detail)
    }

    private fun launchFixture() {
        val launched = call(op("launch").put("package", fixturePackage))
        assertTrue(launched.toString(), launched.getBoolean("ok"))
    }

    @Test fun phoneToolsBeyondTouch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("runAndroidBridge") == "true")
        assumeTrue(context.packageName.endsWith(".bridge.qa"))
        val service = ComponentName(context, CoCodeAccessibilityService::class.java)
        val previous = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val previousEnabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        val coxSettings = File(context.cacheDir, "tools-qa/settings.json").apply { parentFile?.deleteRecursively() }
        val background = Executors.newSingleThreadExecutor()
        try {
            shell("rm -rf /data/local/tmp/bridge-qa")
            shell("mkdir -p /data/local/tmp/bridge-qa")
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            waitFor("accessibility should be disabled") { !AndroidBridge.state.value.connected }
            AndroidBridge.start(context, coxSettings)
            AndroidBridge.setEnabled(context, true)
            AndroidBridge.setOverlayEnabled(context, true)
            onMain { AndroidBridge.setAppForeground(false) }

            // Status answers while the service is off and says what the user must do.
            val off = call(op("status"))
            keep("status-off.json", off.toString(2))
            assertTrue(off.toString(), off.getBoolean("ok"))
            assertFalse(off.getBoolean("accessibility_service"))
            assertFalse(off.getJSONObject("can").getBoolean("read_screen"))
            assertTrue(off.getJSONArray("hints").toString().contains("Accessibility"))
            assertTrue(inspect().optString("detail").contains("android_status"))

            shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            waitFor("accessibility service did not connect") { AndroidBridge.state.value.connected }
            val on = call(op("status"))
            keep("status-on.json", on.toString(2))
            assertTrue(on.getBoolean("accessibility_service"))
            assertTrue(on.getJSONObject("can").getBoolean("screenshot"))
            assertTrue("Android 13+ types through the service keyboard", on.getJSONObject("can").getBoolean("keyboard_input"))
            assertTrue(on.getJSONObject("screen").getBoolean("on"))

            // Intents reach apps without navigating their UI.
            val settings = call(op("intent").put("action", "android.settings.SETTINGS").put("observe", "nodes"))
            assertTrue(settings.toString().take(300), settings.getBoolean("ok"))
            assertEquals("com.android.settings", settings.getString("foreground"))
            keep("settings-inspect.json", inspect().toString())
            val opened = call(op("open_url").put("url", "cocode-qa://opened/42").put("observe", "nodes"))
            keep("open-url.json", opened.toString(2))
            assertTrue(opened.toString().take(300), opened.getBoolean("ok"))
            assertEquals(fixturePackage, opened.getString("foreground"))
            assertTrue(nodes(opened.getJSONObject("screen")).any { it.optString("text") == "Bridge fixture opened cocode-qa://opened/42" })
            assertEquals("invalid_intent", call(op("intent").put("data", "content://x")).getString("error"))
            assertEquals("no_app_for_intent", call(op("open_url").put("url", "cocode-qa-nobody://x")).getString("error"))
            val shared = call(op("share").put("text", "Shared from the bridge"))
            assertTrue(shared.toString(), shared.getBoolean("ok"))
            // While the share sheet animates in, Android may not report the active window's app yet.
            assertTrue("the share sheet is in front: $shared", shared.optString("foreground") != fixturePackage)
            assertTrue(call(op("global").put("action", "back")).getBoolean("ok"))

            // The clipboard can always be written; Android decides whether a background app may read it.
            assertTrue(call(op("clipboard").put("text", "剪贴板 QA")).getBoolean("ok"))
            val clip = call(op("clipboard"))
            keep("clipboard-read.json", clip.toString(2))
            if (clip.getBoolean("ok")) assertEquals("剪贴板 QA", clip.getString("text"))
            else assertEquals("clipboard_unreadable", clip.getString("error"))

            // Typing: submit presses the field's IME action; a field without ACTION_SET_TEXT gets the service keyboard.
            launchFixture()
            val screen = inspect()
            val send = nodes(screen).first { it.optString("hint") == "Bridge fixture send field" }.getInt("id")
            val submitted = call(op("node").put("action", "set_text").put("snapshot", screen.getString("snapshot")).put("node", send)
                .put("text", "提交 QA").put("submit", true).put("observe", "nodes"))
            assertTrue(submitted.toString(), submitted.getBoolean("ok"))
            assertEquals("提交 QA", submitted.getString("value"))
            assertTrue(submitted.getJSONObject("screen").toString().contains("Bridge fixture submitted 提交 QA"))
            val field = nodes(screen).first { it.optString("description") == "Bridge fixture keyboard field" }.getInt("id")
            val keyed = call(op("node").put("action", "set_text").put("snapshot", screen.getString("snapshot")).put("node", field)
                .put("text", "键盘 QA").put("observe", "nodes"))
            assertTrue(keyed.toString(), keyed.getBoolean("ok"))
            assertEquals("keyboard", keyed.getString("via"))
            assertTrue(keyed.getJSONObject("screen").toString().contains("Bridge fixture keyboard: 键盘 QA"))

            // A whole list in one call.
            val list = call(op("intent").put("component", "$fixturePackage/io.cocode.app.accessibility.BridgeListFixtureActivity"))
            assertTrue(list.toString(), list.getBoolean("ok"))
            val collected = call(op("collect").put("max_pages", 15))
            keep("collect.json", collected.toString(2))
            assertTrue(collected.toString(), collected.getBoolean("ok"))
            val items = collected.getJSONArray("items").let { array -> (0 until array.length()).map(array::getString) }
            assertEquals((1..60).map { "Bridge row $it" }, items)
            assertEquals("end_of_list", collected.getString("end"))
            assertTrue(call(op("global").put("action", "back")).getBoolean("ok"))

            // Handoff: the user gets the phone, the agent waits in bounded calls and is kept off the screen.
            launchFixture()
            assertEquals("invalid_request", call(op("handoff").put("wait_ms", 100)).getString("error"))
            val waiting = call(op("handoff").put("reason", "Sign in with your password").put("wait_ms", 300))
            assertEquals(waiting.toString(), "waiting", waiting.getString("status"))
            assertEquals(Phase.YourTurn("Sign in with your password"), onMain { AndroidBridge.serviceForTest?.sessionForTest?.phase })
            assertEquals("handoff_pending", call(op("tap").put("x", 10).put("y", 900)).getString("error"))
            assertTrue("reading stays allowed", inspect().getBoolean("ok"))
            val continueAt = onMain { AndroidBridge.serviceForTest?.overlayForTest?.continueBounds }
            assertNotNull("the panel opens with Continue", continueAt)
            val shot = automation.takeScreenshot()
            val pipes = automation.executeShellCommandRw("tee /data/local/tmp/bridge-qa/handoff-panel.png")
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use { it.readBytes() }
            val resumed = background.submit<JSONObject> { call(op("handoff").put("wait_ms", 20_000).put("observe", "nodes")) }
            // The waiting call must be registered before the user's tap, or Continue is kept for the next call.
            waitFor("the second call waits") { onMain { AndroidBridge.serviceForTest?.handoffCallWaitingForTest } == true }
            shell("input tap ${continueAt!!.centerX()} ${continueAt.centerY()}")
            val continued = resumed.get(30, TimeUnit.SECONDS)
            assertEquals(continued.toString().take(300), "continued", continued.getString("status"))
            assertTrue("the screen the user left comes back", continued.has("screen"))
            assertTrue(call(op("tap").put("x", 10).put("y", 900)).getBoolean("ok"))

            assertEquals("waiting", call(op("handoff").put("reason", "Pick the photo").put("wait_ms", 100)).getString("status"))
            val stopping = background.submit<JSONObject> { call(op("handoff").put("wait_ms", 20_000)) }
            waitFor("waiting before stop") { onMain { AndroidBridge.serviceForTest?.handoffCallWaitingForTest } == true }
            onMain { AndroidBridge.serviceForTest!!.stopControl() }
            assertEquals("stopped_by_user", stopping.get(30, TimeUnit.SECONDS).getString("error"))
        } finally {
            background.shutdownNow()
            AndroidBridge.stop()
            coxSettings.parentFile?.deleteRecursively()
            shell(if (previous.isNullOrEmpty()) "settings delete secure enabled_accessibility_services"
                else "settings put secure enabled_accessibility_services $previous")
            shell("settings put secure accessibility_enabled $previousEnabled")
        }
    }
}
