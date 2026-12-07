package io.cocode.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class CoCodeAccessibilityService : AccessibilityService() {
    private data class Snapshot(
        val token: String,
        val window: Int,
        val targets: MutableList<Target> = mutableListOf(),
    )
    private data class Target(val path: List<Int>, val identity: Identity, val actions: Set<String>)
    private data class Identity(
        val uniqueId: String?,
        val resourceId: String?,
        val className: String?,
        val text: String,
        val description: String,
    )

    private var snapshot: Snapshot? = null
    private var listeningForLock = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) AndroidBridge.revoke()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!listeningForLock) {
            ContextCompat.registerReceiver(
                this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            listeningForLock = true
        }
        AndroidBridge.bind(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Cached paths are not authority to act on a changed screen.
        invalidateSnapshot()
    }

    override fun onInterrupt() = AndroidBridge.revoke()

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        AndroidBridge.unbind(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (listeningForLock) unregisterReceiver(screenOff)
        listeningForLock = false
        AndroidBridge.unbind(this)
        super.onDestroy()
    }

    internal fun invalidateSnapshot() { snapshot = null }

    internal fun inspect(packageName: String): JSONObject {
        invalidateSnapshot()
        val root = permittedRoot(packageName) ?: return bridgeError("open_the_granted_app")
        val current = Snapshot(UUID.randomUUID().toString(), root.windowId)
        val nodes = JSONArray()
        var visited = 0
        var truncated = false

        fun visit(node: AccessibilityNodeInfo, path: List<Int>) {
            if (++visited > 480 || path.size > 25) {
                truncated = true
                return
            }
            if (!allowedNode(node, packageName, current.window)) return
            // Do not serialize editable contents, descriptions or descendants.
            if (node.isEditable) return
            val identity = identity(node)
            val actions = setOf("click", "scroll_forward", "scroll_backward").filterTo(mutableSetOf()) { op ->
                node.isEnabled && node.actionList.any { it.id == actionFor(op) }
            }
            if (identity.text.isNotEmpty() || identity.description.isNotEmpty() || actions.isNotEmpty()) {
                val id = current.targets.size
                current.targets.add(Target(path, identity, actions))
                nodes.put(
                    JSONObject().put("id", id).put("text", identity.text)
                        .put("description", identity.description).put("actions", JSONArray(actions)),
                )
            }
            for (i in 0 until node.childCount) {
                if (visited >= 480) {
                    truncated = true
                    break
                }
                node.getChild(i)?.let { child -> child.useNode { visit(child, path + i) } }
            }
        }
        root.useNode { visit(root, emptyList()) }
        snapshot = current
        return JSONObject().put("ok", true).put("snapshot", current.token)
            .put("package", packageName).put("nodes", nodes).put("truncated", truncated)
    }

    internal fun act(packageName: String, op: String, token: String, id: Int): JSONObject {
        val current = snapshot ?: return bridgeError("inspect_again")
        if (current.token != token) return bridgeError("inspect_again")
        invalidateSnapshot() // At most one mutation per inspection, including failed attempts.
        val target = current.targets.getOrNull(id) ?: return bridgeError("invalid_node")
        if (op !in target.actions) return bridgeError("unsupported_node_action")
        val path = target.path
        val root = permittedRoot(packageName) ?: return bridgeError("open_the_granted_app")
        val action = actionFor(op)
        fun apply(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (!allowedNode(node, packageName, current.window) || node.isEditable) return false
            if (depth == path.size) {
                return node.refresh() && allowedNode(node, packageName, current.window) &&
                    !node.isEditable && node.isEnabled && identity(node) == target.identity &&
                    node.actionList.any { it.id == action } &&
                    node.performAction(action)
            }
            val child = node.getChild(path[depth]) ?: return false
            return child.useNode { apply(child, depth + 1) }
        }
        return if (root.useNode { apply(root, 0) }) JSONObject().put("ok", true)
            else bridgeError("action_rejected_inspect_again")
    }

    private fun permittedRoot(packageName: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val window = root.window
        val permitted = try {
            window?.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive &&
                root.packageName?.toString() == packageName
        } finally {
            @Suppress("DEPRECATION")
            window?.recycle()
        }
        if (permitted) return root
        root.useNode {}
        return null
    }

    private fun allowedNode(node: AccessibilityNodeInfo, packageName: String, windowId: Int): Boolean =
        node.windowId == windowId && node.packageName?.toString() == packageName &&
            node.isVisibleToUser && !node.isPassword &&
            (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)

    private fun identity(node: AccessibilityNodeInfo) = Identity(
        uniqueId = if (Build.VERSION.SDK_INT >= 33) node.uniqueId else null,
        resourceId = node.viewIdResourceName,
        className = node.className?.toString(),
        text = node.text?.take(160)?.toString().orEmpty(),
        description = node.contentDescription?.take(160)?.toString().orEmpty(),
    )

    private fun actionFor(op: String): Int = when (op) {
        "click" -> AccessibilityNodeInfo.ACTION_CLICK
        "scroll_forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        "scroll_backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        else -> error("Unsupported operation")
    }

    @Suppress("DEPRECATION")
    private inline fun <T> AccessibilityNodeInfo.useNode(block: () -> T): T =
        try { block() } finally { recycle() }
}
