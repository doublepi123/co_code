package io.cocode.app.accessibility

import android.content.ComponentName
import android.graphics.BitmapFactory
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.Settings
import android.util.Base64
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

@RunWith(AndroidJUnit4::class)
class AndroidBridgeDeviceTest {
    @Test fun realAccessibilityServiceAndPrivateTransport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("runAndroidBridge") == "true")
        assumeTrue(context.packageName.endsWith(".bridge.qa"))
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val service = ComponentName(context, CoCodeAccessibilityService::class.java)
        val previous = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val previousEnabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        fun shell(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        val addressFile = File(context.filesDir, "android-accessibility-bridge/address")
        fun call(payload: JSONObject): JSONObject = LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(addressFile.readText(), LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 70_000
            socket.outputStream.write((payload.toString() + "\n").toByteArray())
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }
        fun op(name: String) = JSONObject().put("op", name)
        fun inspect() = call(op("inspect"))
        fun waitFor(detail: String, until: () -> Boolean) {
            repeat(100) {
                if (runCatching(until).getOrDefault(false)) return
                Thread.sleep(100)
            }
            throw AssertionError("$detail; last inspection: ${runCatching { inspect() }.getOrNull()}")
        }
        fun activePackage() = inspect().getJSONArray("windows").getJSONObject(0).getString("package")
        fun nodes(result: JSONObject) = result.getJSONArray("nodes").let { array -> (0 until array.length()).map(array::getJSONObject) }
        fun node(result: JSONObject, text: String) = nodes(result).first { it.optString("text") == text }
        fun nodeAction(snapshot: String, id: Int, action: String) =
            call(op("node").put("snapshot", snapshot).put("node", id).put("action", action))
        val fixturePackage = instrumentation.context.packageName
        val fixture = ComponentName(fixturePackage, BridgeFixtureActivity::class.java.name)
        val coxSettings = File(context.cacheDir, "bridge-qa/settings.json").apply { parentFile?.deleteRecursively() }
        try {
            // This is a disposable emulator test, never a device setup.
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            waitFor("accessibility should be disabled") { !AndroidBridge.state.value.connected }
            AndroidBridge.start(context, coxSettings)
            assertTrue(coxSettings.readText().contains("\"$BRIDGE_MCP_SERVER_NAME\""))
            assertEquals("android_permission_required", inspect().getString("error"))

            AndroidBridge.setEnabled(context, true)
            shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            waitFor("accessibility service did not connect") { AndroidBridge.state.value.connected }

            // No per-app grant: launching and inspecting any app works as soon as the service is on.
            // Every action answers after the screen settles, so each check below reads once, without retrying.
            val launched = call(op("launch").put("package", fixturePackage))
            assertTrue(launched.toString(), launched.getBoolean("ok"))
            assertEquals(fixturePackage, activePackage())
            val initial = inspect()
            assertFalse(initial.toString().contains("BRIDGE_PASSWORD_SECRET"))
            assertTrue(nodes(initial).any { it.optBoolean("redacted") && it.optBoolean("editable") })
            val snapshot = initial.getString("snapshot")
            val button = node(initial, "Bridge fixture button")
            val first = nodeAction(snapshot, button.getInt("id"), "click")
            assertTrue(first.toString(), first.getBoolean("ok"))
            // The settled screen comes back with the action, including the app's late update.
            val second = call(op("node").put("snapshot", snapshot).put("node", button.getInt("id")).put("action", "click").put("observe", "nodes"))
            assertTrue(second.toString(), second.getBoolean("ok"))
            assertTrue("both clicks from one snapshot should land", second.getJSONObject("screen").toString().contains("Bridge fixture clicks 2"))
            assertFalse("without observe nothing extra is sent", first.has("screen"))

            val relabel = node(initial, "Bridge fixture relabel").getInt("id")
            assertTrue(nodeAction(snapshot, relabel, "click").getBoolean("ok"))
            assertTrue("relabel click did not land", inspect().toString().contains("Bridge fixture relabeled"))
            assertEquals("node_changed_inspect_again", nodeAction(snapshot, relabel, "click").getString("error"))

            val editable = node(initial, "Bridge fixture editable").getInt("id")
            val typed = call(op("node").put("snapshot", snapshot).put("node", editable).put("action", "set_text").put("text", "输入 via bridge"))
            assertTrue(typed.toString(), typed.getBoolean("ok"))
            assertTrue("typed text not visible", inspect().toString().contains("输入 via bridge"))

            val bounds = node(inspect(), "Bridge fixture button").getJSONArray("bounds")
            val tap = op("tap").put("x", (bounds.getInt(0) + bounds.getInt(2)) / 2).put("y", (bounds.getInt(1) + bounds.getInt(3)) / 2)
            assertTrue(call(tap).getBoolean("ok"))
            inspect().toString().let { screen -> assertTrue("coordinate tap $tap did not land: $screen", screen.contains("Bridge fixture clicks 3")) }

            // Several steps in one call, from the screen the last action returned.
            val screen = call(op("node").put("snapshot", snapshot).put("node", button.getInt("id")).put("action", "click").put("observe", "nodes"))
                .getJSONObject("screen")
            assertTrue(screen.toString().contains("Bridge fixture clicks 4"))
            val fresh = screen.getString("snapshot")
            val freshButton = node(screen, "Bridge fixture button").getInt("id")
            val freshInput = nodes(screen).first { it.optBoolean("editable") && !it.optBoolean("redacted") }.getInt("id")
            fun step(action: String, id: Int) = JSONObject().put("op", "node").put("action", action).put("node", id).put("snapshot", fresh)
            val batch = call(op("batch").put("observe", "nodes").put("steps", org.json.JSONArray()
                .put(step("click", freshButton))
                .put(step("set_text", freshInput).put("text", "批量输入"))
                .put(JSONObject().put("op", "wait").put("ms", 100))
                .put(step("click", freshButton))))
            assertTrue(batch.toString(), batch.getBoolean("ok"))
            assertEquals(4, batch.getJSONArray("steps").length())
            val after = batch.getJSONObject("screen").toString()
            assertTrue("the batch's last click and typing are on the returned screen: $after",
                after.contains("Bridge fixture clicks 6") && after.contains("批量输入"))
            // A step whose node changed stops the batch; later steps do not run.
            val stopped = call(op("batch").put("observe", "nodes").put("steps", org.json.JSONArray()
                .put(step("click", freshButton))
                .put(JSONObject().put("op", "node").put("action", "click").put("node", relabel).put("snapshot", snapshot))
                .put(step("click", freshButton))))
            assertEquals(stopped.toString(), "node_changed_inspect_again", stopped.optString("error"))
            assertEquals(1, stopped.getInt("failed_step"))
            assertEquals(2, stopped.getJSONArray("steps").length())
            assertTrue("only the step before the failure ran", stopped.getJSONObject("screen").toString().contains("Bridge fixture clicks 7"))

            val screenshot = call(op("screenshot"))
            assertTrue(screenshot.toString().take(200), screenshot.getBoolean("ok"))
            val shot = screenshot.getJSONObject("image")
            val jpeg = Base64.decode(shot.getString("data"), Base64.DEFAULT)
            val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertNotNull(image)
            assertEquals(shot.getInt("width"), image!!.width)
            val display = context.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            assertEquals(display.width(), shot.getInt("screen_width"))
            assertTrue("scaled to 1280 on the long edge: $shot", maxOf(image.width, image.height) == 1280)
            assertEquals(shot.getInt("screen_width").toDouble(), shot.getDouble("scale") * image.width, 1.0)
            val full = call(op("screenshot").put("full_resolution", true)).getJSONObject("image")
            assertEquals(display.width(), full.getInt("width"))
            assertEquals(1.0, full.getDouble("scale"), 0.0)
            val observed = call(op("global").put("action", "back").put("observe", "screenshot"))
            assertEquals(1280, maxOf(observed.getJSONObject("image").getInt("width"), observed.getJSONObject("image").getInt("height")))

            val apps = call(op("apps")).getJSONArray("apps").let { array -> (0 until array.length()).map(array::getJSONObject) }
            assertTrue(apps.any { it.getString("package") == "com.android.settings" && it.getBoolean("system") })
            val settings = call(op("launch").put("package", "com.android.settings"))
            assertTrue(settings.toString(), settings.getBoolean("ok"))
            assertEquals("com.android.settings", activePackage())

            // A launch the system does not keep in front is reported, not claimed as done.
            shell("settings put global ${BridgeFixtureActivity.FINISH_ON_RESUME} 1")
            val blocked = call(op("launch").put("package", fixturePackage))
            assertEquals(blocked.toString(), "launch_not_foreground", blocked.optString("error"))
            shell("settings delete global ${BridgeFixtureActivity.FINISH_ON_RESUME}")
            assertEquals("com.android.settings", activePackage())

            assertTrue(call(op("global").put("action", "home")).getBoolean("ok"))
            val launcher = activePackage()
            assertTrue("launcher should be in front, not $launcher", launcher != "com.android.settings" && launcher != fixturePackage)
            assertTrue(inspect().getBoolean("ok"))
            val all = call(op("inspect").put("all_windows", true))
            assertTrue(all.getJSONArray("windows").length() > 1)

            AndroidBridge.setEnabled(context, false)
            assertEquals("bridge_disabled", inspect().getString("error"))
            AndroidBridge.setEnabled(context, true)
            assertTrue(inspect().getBoolean("ok"))
            AndroidBridge.stop()
            AndroidBridge.start(context, coxSettings)
            assertTrue("enabled bridge survives a runtime restart", inspect().getBoolean("ok"))
        } finally {
            shell("settings delete global ${BridgeFixtureActivity.FINISH_ON_RESUME}")
            AndroidBridge.stop()
            coxSettings.parentFile?.deleteRecursively()
            shell(if (previous.isNullOrEmpty()) "settings delete secure enabled_accessibility_services"
                else "settings put secure enabled_accessibility_services $previous")
            shell("settings put secure accessibility_enabled $previousEnabled")
        }
    }
}
