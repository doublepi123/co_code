package io.cocode.app.accessibility

import android.content.Context
import android.net.LocalServerSocket
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import android.net.LocalSocket
import java.io.BufferedInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val BRIDGE_GUEST_DIR = "/opt/cocode/android-accessibility"
internal const val BRIDGE_ADDRESS_GUEST_FILE = "$BRIDGE_GUEST_DIR/address"
/** Above Android's longest gesture plus screenshot encoding; the adapter waits a little longer. */
private const val REPLY_TIMEOUT_MS = 65_000L
private const val PREFS = "android_bridge"
private const val KEY_ENABLED = "enabled"
private const val KEY_OVERLAY = "overlay"
private const val COX_LINK_VERSION = 1

internal data class BridgeState(
    val runtime: Boolean = false,
    val connected: Boolean = false,
    val enabled: Boolean = true,
    /** Show the on-screen phone-control overlay. */
    val overlay: Boolean = true,
)

/** Android UI operations run on the main thread. Each runtime gets a fresh socket address. */
internal object AndroidBridge {
    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(BridgeState())
    val state = mutableState.asStateFlow()
    private data class Endpoint(val socket: LocalServerSocket, val hostDir: File)
    @Volatile private var endpoint: Endpoint? = null
    private var service: CoCodeAccessibilityService? = null
    /** Cox's connection for thread run state; at most one, replaced by a newer one. */
    @Volatile private var coxLink: LocalSocket? = null
    private val linkWriter = Executors.newSingleThreadExecutor()
    private var appForeground = false
    @Volatile private var appContext: Context? = null

    internal val serviceForTest: CoCodeAccessibilityService? get() = service
    internal val coxLinked: Boolean get() = coxLink != null

    /**
     * The overlay shows only while it is wanted (or the user must answer a handoff), the bridge is on
     * and CoCode itself is not in front.
     */
    fun overlayVisible(forHandoff: Boolean): Boolean =
        state.value.let { (it.overlay || forHandoff) && it.enabled } && !appForeground

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mutableState.value = mutableState.value.copy(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            overlay = prefs.getBoolean(KEY_OVERLAY, true),
        )
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        mutableState.value = mutableState.value.copy(enabled = enabled)
        main.post { service?.refreshOverlay() }
    }

    fun setOverlayEnabled(context: Context, overlay: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_OVERLAY, overlay).apply()
        mutableState.value = mutableState.value.copy(overlay = overlay)
        main.post { service?.refreshOverlay() }
    }

    /** Main thread: CoCode's activity came to the front or left it. */
    fun setAppForeground(foreground: Boolean) {
        if (appForeground == foreground) return
        appForeground = foreground
        service?.refreshOverlay()
    }

    /** Asks Cox to interrupt the run of [threadId]; dropped when Cox is not linked. */
    fun sendCoxStop(threadId: String) {
        val link = coxLink ?: return
        linkWriter.execute {
            runCatching { link.outputStream.write((coxStopLine(threadId) + "\n").toByteArray(Charsets.UTF_8)) }
        }
    }

    @Synchronized
    fun start(context: Context, coxSettings: File): List<String> {
        stop()
        load(context)
        appContext = context.applicationContext
        val directory = File(context.filesDir, "android-accessibility-bridge")
        val address = "cocode-ui-" + UUID.randomUUID().toString()
        directory.mkdirs()
        for ((asset, name) in listOf("android-accessibility-mcp.cjs" to "mcp.cjs", "android-screen-text.cjs" to "android-screen-text.cjs")) {
            context.assets.open(asset).use { input -> File(directory, name).outputStream().use { input.copyTo(it) } }
        }
        File(directory, "address").writeText(address)
        runCatching { CoxMcpRegistration.registerIn(coxSettings) }
            .onFailure { Log.w("CoCodeBridge", "Could not register the Android MCP server in Cox settings", it) }
        val owned = Endpoint(LocalServerSocket(address), directory)
        endpoint = owned
        main.post {
            if (endpoint === owned) mutableState.value = mutableState.value.copy(runtime = true)
        }
        thread(name = "cocode-ui-bridge", isDaemon = true) {
            while (endpoint === owned) {
                val socket = runCatching { owned.socket.accept() }.getOrNull() ?: break
                var linked = false
                runCatching {
                    try {
                        // PRoot fakes root in the guest, but the kernel reports the app's real UID.
                        if (socket.peerCredentials.uid != Process.myUid()) return@runCatching
                        socket.soTimeout = 1200
                        val frame = readBridgeFrame(socket.inputStream) ?: return@runCatching
                        val request = runCatching { JSONObject(frame) }.getOrNull()
                        if (request?.optString("op") == "cox_link") {
                            linked = acceptCoxLink(owned, socket, request.optInt("version"))
                            return@runCatching
                        }
                        val reply = CompletableFuture<JSONObject>()
                        main.post {
                            if (endpoint === owned) dispatch(frame) { reply.complete(it) }
                            else reply.complete(bridgeError("runtime_stopped"))
                        }
                        val result = try {
                            reply.get(REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        } catch (_: Exception) {
                            bridgeError("result_unknown_inspect_again")
                        }
                        socket.outputStream.write((result.toString() + "\n").toByteArray(Charsets.UTF_8))
                    } finally {
                        if (!linked) runCatching { socket.close() }
                    }
                }
            }
        }
        return listOf("${owned.hostDir.absolutePath}:$BRIDGE_GUEST_DIR")
    }

    /**
     * Keeps Cox's connection open: Cox sends thread run-state lines, CoCode sends stop lines.
     * Returns false (and the caller closes the socket) for a version this app does not speak.
     */
    private fun acceptCoxLink(owned: Endpoint, socket: LocalSocket, version: Int): Boolean {
        if (version != COX_LINK_VERSION) {
            socket.outputStream.write((bridgeError("unsupported_version").toString() + "\n").toByteArray(Charsets.UTF_8))
            return false
        }
        socket.soTimeout = 0
        socket.outputStream.write("{\"ok\":true,\"version\":$COX_LINK_VERSION}\n".toByteArray(Charsets.UTF_8))
        val previous = coxLink
        coxLink = socket
        previous?.let { closeLink(it) }
        thread(name = "cocode-cox-link", isDaemon = true) {
            try {
                val input = BufferedInputStream(socket.inputStream)
                while (endpoint === owned && coxLink === socket) {
                    val line = readBridgeFrame(input) ?: break
                    val update = parseCoxThreadLine(line) ?: continue
                    main.post { if (coxLink === socket) service?.onCoxThread(update) }
                }
            } catch (_: Exception) {
                // A broken or closed link ends here; Cox reconnects on its own.
            } finally {
                closeLink(socket)
                main.post {
                    if (coxLink === socket) {
                        coxLink = null
                        service?.onCoxLinkLost()
                    }
                }
            }
        }
        return true
    }

    private fun closeLink(socket: LocalSocket) {
        runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { socket.close() }
    }

    @Synchronized
    fun stop() {
        coxLink?.let(::closeLink)
        val old = endpoint
        endpoint = null
        old?.let {
            runCatching { Os.shutdown(it.socket.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { it.socket.close() }
        }
        main.post { mutableState.value = mutableState.value.copy(runtime = endpoint != null) }
    }

    fun bind(instance: CoCodeAccessibilityService) {
        service = instance
        mutableState.value = mutableState.value.copy(connected = true)
    }

    fun unbind(instance: CoCodeAccessibilityService) {
        if (service !== instance) return
        service = null
        mutableState.value = mutableState.value.copy(connected = false)
    }

    private fun dispatch(frame: String, done: (JSONObject) -> Unit) {
        val request = runCatching { JSONObject(frame) }.getOrElse { return done(bridgeError("invalid_request")) }
        if (request.optString("op") == "status") {
            val context = appContext ?: return done(bridgeError("runtime_stopped"))
            return done(bridgeStatus(context, mutableState.value, service))
        }
        val current = service ?: return done(bridgeError("android_permission_required", PERMISSION_DETAIL))
        if (!mutableState.value.enabled) return done(bridgeError("bridge_disabled"))
        runCatching { current.handle(request, done) }
            .onFailure { done(bridgeError("operation_failed", it.message)) }
    }
}

private const val PERMISSION_DETAIL =
    "The CoCode accessibility service is off. Ask the user to turn on \"CoCode Android accessibility bridge\" in " +
        "Android Settings > Accessibility; android_status tells what else is missing."

internal fun bridgeError(code: String, detail: String? = null): JSONObject =
    JSONObject().put("ok", false).put("error", code).apply { if (detail != null) put("detail", detail) }
