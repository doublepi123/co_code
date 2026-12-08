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
            repeat(2) {
                val clicked = nodeAction(snapshot, button.getInt("id"), "click")
                assertTrue(clicked.toString(), clicked.getBoolean("ok"))
            }
            assertTrue("both clicks from one snapshot should land", inspect().toString().contains("Bridge fixture clicks 2"))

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
            assertTrue("coordinate tap did not land", inspect().toString().contains("Bridge fixture clicks 3"))

            val screenshot = call(op("screenshot"))
            assertTrue(screenshot.toString().take(200), screenshot.getBoolean("ok"))
            val jpeg = Base64.decode(screenshot.getString("data"), Base64.DEFAULT)
            val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertNotNull(image)
            assertEquals(screenshot.getInt("width"), image!!.width)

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
