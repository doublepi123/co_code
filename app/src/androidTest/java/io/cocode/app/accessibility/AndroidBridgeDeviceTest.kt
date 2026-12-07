package io.cocode.app.accessibility

import android.content.ComponentName
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        fun snapshot() = JSONObject().put("op", "inspect")
        val addressFile = File(context.filesDir, "android-accessibility-bridge/address")
        fun call(payload: JSONObject): JSONObject = LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(addressFile.readText(), LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 4000
            socket.outputStream.write((payload.toString() + "\n").toByteArray())
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }
        fun waitFor(detail: String, until: () -> Boolean) {
            repeat(60) {
                if (runCatching(until).getOrDefault(false)) return
                Thread.sleep(100)
            }
            throw AssertionError(detail)
        }
        val fixture = ComponentName(instrumentation.context.packageName, BridgeFixtureActivity::class.java.name)
        try {
            // This is a disposable emulator test, never a device setup or a production grant.
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            waitFor("accessibility should be disabled") { !AndroidBridge.state.value.connected }
            AndroidBridge.start(context)
            assertEquals("android_permission_required", call(snapshot()).getString("error"))

            shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            waitFor("accessibility service did not connect") { AndroidBridge.state.value.connected }
            assertEquals("native_grant_required", call(snapshot()).getString("error"))

            val target = AndroidBridge.candidates(context).single { it.packageName == fixture.packageName }
            instrumentation.runOnMainSync { AndroidBridge.grant(context, target) }
            shell("am start -W -n ${fixture.flattenToString()}")
            waitFor("granted fixture not visible") { call(snapshot()).optBoolean("ok") }
            Thread.sleep(300)
            val initial = call(snapshot())
            assertFalse(initial.toString().contains("DO_NOT_SERIALIZE_PASSWORD"))
            assertFalse(initial.toString().contains("DO_NOT_SERIALIZE_EDITABLE"))
            val nodes = initial.getJSONArray("nodes")
            val clickable = (0 until nodes.length()).map(nodes::getJSONObject)
                .first { it.optString("text") == "Bridge fixture button" && it.getJSONArray("actions").toString().contains("click") }
            val operation = JSONObject().put("op", "click").put("snapshot", initial.getString("snapshot"))
                .put("node", clickable.getInt("id"))
            val clicked = call(operation)
            assertTrue(clicked.toString(), clicked.optBoolean("ok"))
            waitFor("button was not clicked") { call(snapshot()).toString().contains("Bridge fixture clicked") }
            assertEquals("inspect_again", call(operation).getString("error"))

            shell("am start -W -a ${Intent.ACTION_MAIN} -c ${Intent.CATEGORY_HOME}")
            waitFor("home window should be rejected") {
                call(snapshot()).optString("error") == "open_the_granted_app"
            }
            assertEquals("inspect_again", call(operation).getString("error"))
            instrumentation.runOnMainSync { AndroidBridge.revoke() }
            assertEquals("native_grant_required", call(snapshot()).getString("error"))
            AndroidBridge.stop()
            AndroidBridge.start(context)
            assertEquals("native_grant_required", call(snapshot()).getString("error"))
        } finally {
            AndroidBridge.stop()
            shell(if (previous.isNullOrEmpty()) "settings delete secure enabled_accessibility_services"
                else "settings put secure enabled_accessibility_services $previous")
            shell("settings put secure accessibility_enabled $previousEnabled")
        }
    }
}
