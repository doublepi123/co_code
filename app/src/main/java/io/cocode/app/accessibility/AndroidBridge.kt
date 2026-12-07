package io.cocode.app.accessibility

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.LocalServerSocket
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val BRIDGE_GUEST_DIR = "/opt/cocode/android-accessibility"
private const val LEASE_MS = 10 * 60 * 1000L
internal data class BridgeTarget(val packageName: String, val label: String)
internal data class BridgeState(
    val runtime: Boolean = false,
    val connected: Boolean = false,
    val target: BridgeTarget? = null,
)

/** All grants and Android UI operations run on the main thread. Each runtime gets a fresh address. */
internal object AndroidBridge {
    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(BridgeState())
    val state = mutableState.asStateFlow()
    private data class Endpoint(val socket: LocalServerSocket, val hostDir: File)
    @Volatile private var endpoint: Endpoint? = null
    private var service: CoCodeAccessibilityService? = null
    private var deadline = 0L
    private val expire = Runnable { revoke() }

    @Synchronized
    fun start(context: Context): List<String> {
        stop()
        val directory = File(context.filesDir, "android-accessibility-bridge")
        val address = "cocode-ui-" + UUID.randomUUID().toString()
        directory.mkdirs()
        context.assets.open("android-accessibility-mcp.cjs").use { input ->
            File(directory, "mcp.cjs").outputStream().use { input.copyTo(it) }
        }
        File(directory, "address").writeText(address)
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
                        val reply = FutureTask {
                            if (endpoint === owned) dispatch(frame)
                            else bridgeError("runtime_stopped")
                        }
                        main.post(reply)
                        val result = try {
                            reply.get(1500, TimeUnit.MILLISECONDS)
                        } catch (_: Exception) {
                            reply.cancel(false)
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
        main.post {
            revoke()
            mutableState.value = mutableState.value.copy(runtime = endpoint != null)
        }
    }

    fun bind(instance: CoCodeAccessibilityService) {
        service = instance
        mutableState.value = mutableState.value.copy(connected = true)
    }

    fun unbind(instance: CoCodeAccessibilityService) {
        if (service !== instance) return
        revoke()
        service = null
        mutableState.value = mutableState.value.copy(connected = false)
    }

    fun candidates(context: Context): List<BridgeTarget> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        val homePackages = pm.queryIntentActivities(home, 0).map { it.activityInfo.packageName }.toSet()
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter {
                it.packageName != context.packageName && it.packageName !in homePackages &&
                    it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            }
            .map { BridgeTarget(it.packageName, pm.getApplicationLabel(it).toString()) }
            .sortedBy { it.label.lowercase() }
    }

    fun grant(context: Context, target: BridgeTarget) {
        if (endpoint == null || service == null || target !in candidates(context)) return
        revoke()
        deadline = SystemClock.elapsedRealtime() + LEASE_MS
        mutableState.value = mutableState.value.copy(target = target)
        main.postDelayed(expire, LEASE_MS)
    }

    fun revoke() {
        main.removeCallbacks(expire)
        deadline = 0L
        service?.invalidateSnapshot()
        mutableState.value = mutableState.value.copy(target = null)
    }

    private fun dispatch(frame: String): JSONObject {
        val current = service ?: return bridgeError("android_permission_required")
        val target = mutableState.value.target ?: return bridgeError("native_grant_required")
        if (SystemClock.elapsedRealtime() >= deadline) {
            revoke()
            return bridgeError("native_grant_expired")
        }
        val keyguard = current.getSystemService(KeyguardManager::class.java)
        val power = current.getSystemService(PowerManager::class.java)
        if (keyguard?.isKeyguardLocked != false || power?.isInteractive != true) {
            revoke()
            return bridgeError("screen_locked")
        }
        return runCatching {
            val request = JSONObject(frame)
            when (request.opt("op")) {
                "inspect" -> current.inspect(target.packageName)
                "click", "scroll_forward", "scroll_backward" -> {
                    val node = request.opt("node") as? Int ?: return bridgeError("invalid_node")
                    val snapshot = request.opt("snapshot") as? String ?: return bridgeError("invalid_snapshot")
                    current.act(target.packageName, request.getString("op"), snapshot, node)
                }
                else -> bridgeError("unknown_operation")
            }
        }.getOrElse { bridgeError("operation_failed") }
    }
}

internal fun bridgeError(code: String) = JSONObject().put("ok", false).put("error", code)
