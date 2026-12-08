package io.cocode.app.accessibility

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The phone-control overlay against the real accessibility service, bridge socket and window
 * manager: what it shows for each phase, that the agent never sees or hits it, Stop, and the Cox link.
 * Screenshots of each state are kept in /data/local/tmp/overlay-qa/ on the emulator.
 */
@RunWith(AndroidJUnit4::class)
class BridgeOverlayDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation by lazy {
        instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    }
    private val addressFile get() = File(context.filesDir, "android-accessibility-bridge/address")

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun connect(): LocalSocket = LocalSocket().apply {
        connect(LocalSocketAddress(addressFile.readText(), LocalSocketAddress.Namespace.ABSTRACT))
        soTimeout = 70_000
    }

    private fun call(payload: JSONObject): JSONObject = connect().use { socket ->
        socket.outputStream.write((payload.toString() + "\n").toByteArray())
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }

    private fun op(name: String) = JSONObject().put("op", name)

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    /** Main thread only. */
    private fun service() = AndroidBridge.serviceForTest ?: throw AssertionError("service not bound")
    private fun phase() = onMain { service().sessionForTest?.phase }
    private fun chip(): Rect? = onMain { service().overlayForTest?.chipBounds }
    private fun expanded() = onMain { service().overlayForTest?.isExpanded == true }

    private fun waitFor(detail: String, until: () -> Boolean) {
        repeat(100) {
            if (runCatching(until).getOrDefault(false)) return
            Thread.sleep(100)
        }
        throw AssertionError("$detail; phase ${runCatching { phase() }}")
    }

    /** Evidence outlives the test APK, which the runner uninstalls: the shell writes it under /data/local/tmp. */
    private fun keep(name: String, write: (java.io.OutputStream) -> Unit) {
        val pipes = automation.executeShellCommandRw("tee /data/local/tmp/overlay-qa/$name")
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use(write)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use { it.readBytes() }
    }

    /** Lets the overlay's latest render reach the screen before a capture. */
    private fun awaitFrames() {
        instrumentation.waitForIdleSync()
        val drawn = java.util.concurrent.CountDownLatch(1)
        instrumentation.runOnMainSync {
            val frames = android.view.Choreographer.getInstance()
            frames.postFrameCallback { frames.postFrameCallback { frames.postFrameCallback { drawn.countDown() } } }
        }
        assertTrue("frames did not arrive", drawn.await(5, TimeUnit.SECONDS))
    }

    /** The emulator's compositor can trail the app by a few frames: keep the first of two identical captures. */
    private fun capture(name: String): Bitmap {
        awaitFrames()
        var shot = automation.takeScreenshot() ?: throw AssertionError("UiAutomation screenshot failed")
        for (attempt in 1..20) {
            awaitFrames()
            val next = automation.takeScreenshot() ?: throw AssertionError("UiAutomation screenshot failed")
            if (next.sameAs(shot)) break
            shot = next
        }
        keep("$name.png") { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return shot
    }

    /** Mean per-channel difference of two captures inside [area]; JPEG noise stays in single digits. */
    private fun difference(image: Bitmap, reference: Bitmap, area: Rect): Double {
        var total = 0.0
        var count = 0
        for (x in area.left until area.right step 2) for (y in area.top until area.bottom step 2) {
            val a = image.getPixel(x, y)
            val b = reference.getPixel(x, y)
            total += (abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))) / 3.0
            count += 1
        }
        return total / count
    }

    private fun thread(state: String, tool: String? = null) = JSONObject()
        .put("type", "thread").put("threadId", "thread-1").put("title", "Send the meeting invite")
        .put("path", "/env-1/thread-1").put("state", state).put("tool", tool ?: JSONObject.NULL)
        .put("message", "Found the chat, typing the meeting time now.")

    @Test fun overlayShowsProgressStaysOutOfTheAgentsWayAndStops() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("runAndroidBridge") == "true")
        assumeTrue(context.packageName.endsWith(".bridge.qa"))
        val service = ComponentName(context, CoCodeAccessibilityService::class.java)
        val previous = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val previousEnabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        val coxSettings = File(context.cacheDir, "overlay-qa/settings.json").apply { parentFile?.deleteRecursively() }
        val background = Executors.newSingleThreadExecutor()
        val fixturePackage = instrumentation.context.packageName
        try {
            shell("rm -rf /data/local/tmp/overlay-qa")
            shell("mkdir -p /data/local/tmp/overlay-qa")
            AndroidBridge.start(context, coxSettings)
            AndroidBridge.setEnabled(context, true)
            AndroidBridge.setOverlayEnabled(context, true)
            onMain { AndroidBridge.setAppForeground(false) }
            shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            waitFor("accessibility service did not connect") { AndroidBridge.state.value.connected }

            // Operating: a long press keeps one action running long enough to see it.
            assertTrue(call(op("launch").put("package", fixturePackage)).getBoolean("ok"))
            val pressing = background.submit<JSONObject> { call(op("tap").put("x", 40).put("y", 900).put("duration_ms", 2_500)) }
            waitFor("a running action should show as operating") { phase() is Phase.Operating }
            assertEquals(OpLabel.Tap(long = true), (phase() as Phase.Operating).label)
            val shown = chip()
            assertNotNull("the pill is on screen", shown)
            val screenCenter = context.resources.displayMetrics.widthPixels / 2
            assertTrue("the pill is centred: $shown", kotlin.math.abs(shown!!.centerX() - screenCenter) <= 2)
            capture("1-operating")
            assertTrue(pressing.get(30, TimeUnit.SECONDS).getBoolean("ok"))
            assertTrue("between actions the agent is thinking", phase() is Phase.Thinking)
            capture("2-thinking")
            val thinkingChip = chip()!!
            assertTrue("the thinking pill is centred: $thinkingChip", kotlin.math.abs(thinkingChip.centerX() - screenCenter) <= 2)

            // A slow drag spans several of the overlay's once-a-second refreshes; the pill must follow
            // the finger all the way, not stop when the pill is redrawn.
            fun drag(dy: Int) {
                val from = chip()!!
                shell("input swipe ${from.centerX()} ${from.centerY()} ${from.centerX()} ${from.centerY() + dy} 2600")
                instrumentation.waitForIdleSync()
                val to = chip()!!
                assertTrue("dragged ${dy}px from $from, ended at $to", abs(to.centerY() - (from.centerY() + dy)) <= 12)
                assertFalse("a drag is not a tap", expanded())
            }
            drag(700)
            drag(-700)

            // The agent never sees the overlay: not in the window list, not in screenshots.
            val all = call(op("inspect").put("all_windows", true))
            val windows = all.getJSONArray("windows").let { list -> (0 until list.length()).map(list::getJSONObject) }
            assertFalse(all.toString(), windows.any { it.optString("package") == context.packageName })
            assertFalse(all.toString(), all.toString().contains(context.getString(io.cocode.app.R.string.overlay_thinking)))
            val pill = chip()!!
            val withOverlay = capture("3-overlay-in-system-screenshot")
            val agentShot = call(op("screenshot"))
            assertTrue(agentShot.toString().take(200), agentShot.getBoolean("ok"))
            val shot = agentShot.getJSONObject("image")
            val jpeg = Base64.decode(shot.getString("data"), Base64.DEFAULT)
            val agentImage = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            val scale = shot.getDouble("scale")
            keep("4-agent-screenshot.jpg") { it.write(jpeg) }
            assertNotNull("the overlay comes back after the screenshot", chip())
            onMain { AndroidBridge.setOverlayEnabled(context, false) }
            waitFor("overlay off for the reference") { chip() == null }
            val reference = capture("3b-reference-without-overlay")
            onMain { AndroidBridge.setOverlayEnabled(context, true) }
            waitFor("overlay back") { chip() != null }
            assertTrue("the system screenshot shows the pill", difference(withOverlay, reference, pill) > 40)
            // The agent gets a scaled-down image: compare it with the reference scaled the same way.
            val scaledReference = Bitmap.createScaledBitmap(reference, agentImage.width, agentImage.height, true)
            val scaledPill = Rect((pill.left / scale).toInt(), (pill.top / scale).toInt(), (pill.right / scale).toInt(), (pill.bottom / scale).toInt())
            assertTrue("the agent's screenshot shows the app under the pill", difference(agentImage, scaledReference, scaledPill) < 12)

            // An injected tap on the pill reaches the app underneath instead of opening the panel.
            val tapped = call(op("tap").put("x", pill.centerX()).put("y", pill.centerY()))
            assertTrue(tapped.toString(), tapped.getBoolean("ok"))
            assertFalse("the agent's tap must pass through the pill", expanded())
            // The user's own tap still opens it.
            shell("input tap ${pill.centerX()} ${pill.centerY()}")
            waitFor("a user tap should expand the panel") { expanded() }
            capture("5-panel")

            // Settling is not lengthened by the overlay redrawing itself.
            fun clickDuration(): Long {
                val snapshot = call(op("inspect"))
                val button = snapshot.getJSONArray("nodes").let { list -> (0 until list.length()).map(list::getJSONObject) }
                    .first { it.optString("text") == "Bridge fixture button" }
                val started = System.nanoTime()
                val clicked = call(op("node").put("snapshot", snapshot.getString("snapshot")).put("node", button.getInt("id")).put("action", "click"))
                assertTrue(clicked.toString(), clicked.getBoolean("ok"))
                return (System.nanoTime() - started) / 1_000_000
            }
            val withPill = (1..3).minOf { clickDuration() }
            AndroidBridge.setOverlayEnabled(context, false)
            waitFor("the switch takes the overlay away") { chip() == null }
            val withoutPill = (1..3).minOf { clickDuration() }
            AndroidBridge.setOverlayEnabled(context, true)
            instrumentation.waitForIdleSync()
            assertTrue("settle with overlay ${withPill}ms vs without ${withoutPill}ms", withPill - withoutPill < 200)

            // Cox link: thread state drives the overlay; Stop reaches Cox and refuses further calls.
            connect().use { link ->
                link.soTimeout = 10_000
                val reader = link.inputStream.bufferedReader()
                fun send(line: JSONObject) = link.outputStream.write((line.toString() + "\n").toByteArray())
                send(JSONObject().put("op", "cox_link").put("version", 1))
                assertEquals(1, JSONObject(reader.readLine()).getInt("version"))
                waitFor("link registered") { AndroidBridge.coxLinked }
                send(thread("running", tool = "Bash"))
                waitFor("Cox tool shows while thinking") { (phase() as? Phase.Thinking)?.tool == "Bash" }
                capture("6-cox-running-tool")
                send(thread("waiting"))
                waitFor("waiting shows as needs you") { phase() == Phase.NeedsYou }
                capture("7-needs-you")
                send(thread("running"))
                waitFor("running again") { phase() is Phase.Thinking }
                onMain { service().stopControl() }
                assertEquals(Phase.Ended(Outcome.Stopped), phase())
                capture("8-stopped")
                assertEquals(JSONObject().put("type", "stop").put("threadId", "thread-1").toString(), reader.readLine())
                val refused = call(op("inspect"))
                assertEquals(refused.toString(), "stopped_by_user", refused.optString("error"))
                send(thread("interrupted"))
                waitFor("the stop is released when Cox ends the run") { call(op("inspect")).optBoolean("ok") }

                send(thread("running"))
                waitFor("a new run starts a session") { phase() is Phase.Thinking }
                send(thread("completed"))
                waitFor("completed") { phase() == Phase.Ended(Outcome.Completed) }
                capture("9-completed")
            }
            waitFor("the link closes with the socket") { !AndroidBridge.coxLinked }

            // An unknown link version is refused.
            connect().use { old ->
                old.outputStream.write("{\"op\":\"cox_link\",\"version\":2}\n".toByteArray())
                assertEquals("unsupported_version", JSONObject(old.inputStream.bufferedReader().readLine()).getString("error"))
            }

            // CoCode in front hides the overlay.
            assertTrue(call(op("inspect")).getBoolean("ok"))
            assertNotNull(chip())
            onMain { AndroidBridge.setAppForeground(true) }
            assertNull("hidden while CoCode is in front", chip())
            onMain { AndroidBridge.setAppForeground(false) }
            assertNotNull(chip())
        } finally {
            context.getSharedPreferences("android_bridge", android.content.Context.MODE_PRIVATE).edit()
                .remove("overlay_x").remove("overlay_y").apply()
            background.shutdownNow()
            onMain { AndroidBridge.setAppForeground(false) }
            AndroidBridge.stop()
            coxSettings.parentFile?.deleteRecursively()
            shell(if (previous.isNullOrEmpty()) "settings delete secure enabled_accessibility_services"
                else "settings put secure enabled_accessibility_services $previous")
            shell("settings put secure accessibility_enabled $previousEnabled")
        }
    }
}
