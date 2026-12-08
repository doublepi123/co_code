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
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val BRIDGE_GUEST_DIR = "/opt/cocode/android-accessibility"
/** Above Android's longest gesture plus screenshot encoding; the adapter waits a little longer. */
private const val REPLY_TIMEOUT_MS = 65_000L
private const val PREFS = "android_bridge"
private const val KEY_ENABLED = "enabled"

internal data class BridgeState(
    val runtime: Boolean = false,
    val connected: Boolean = false,
    val enabled: Boolean = true,
)

/** Android UI operations run on the main thread. Each runtime gets a fresh socket address. */
internal object AndroidBridge {
    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(BridgeState())
    val state = mutableState.asStateFlow()
    private data class Endpoint(val socket: LocalServerSocket, val hostDir: File)
    @Volatile private var endpoint: Endpoint? = null
    private var service: CoCodeAccessibilityService? = null

    fun load(context: Context) {
        val enabled = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
        mutableState.value = mutableState.value.copy(enabled = enabled)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        mutableState.value = mutableState.value.copy(enabled = enabled)
    }

    @Synchronized
    fun start(context: Context, coxSettings: File): List<String> {
        stop()
        load(context)
        val directory = File(context.filesDir, "android-accessibility-bridge")
        val address = "cocode-ui-" + UUID.randomUUID().toString()
        directory.mkdirs()
        context.assets.open("android-accessibility-mcp.cjs").use { input ->
            File(directory, "mcp.cjs").outputStream().use { input.copyTo(it) }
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
                runCatching {
                    socket.use {
                        // PRoot fakes root in the guest, but the kernel reports the app's real UID.
                        if (socket.peerCredentials.uid != Process.myUid()) return@use
                        socket.soTimeout = 1200
                        val frame = readBridgeFrame(socket.inputStream) ?: return@use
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
                    }
                }
            }
        }
        return listOf("${owned.hostDir.absolutePath}:$BRIDGE_GUEST_DIR")
    }

    @Synchronized
    fun stop() {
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
        val current = service ?: return done(bridgeError("android_permission_required"))
        if (!mutableState.value.enabled) return done(bridgeError("bridge_disabled"))
        val request = runCatching { JSONObject(frame) }.getOrElse { return done(bridgeError("invalid_request")) }
        runCatching { current.handle(request, done) }
            .onFailure { done(bridgeError("operation_failed", it.message)) }
    }
}

internal fun bridgeError(code: String, detail: String? = null): JSONObject =
    JSONObject().put("ok", false).put("error", code).apply { if (detail != null) put("detail", detail) }
