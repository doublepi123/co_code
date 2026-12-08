package io.cocode.app.accessibility

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Bounds a pathological tree; real screens stay far below these. */
private const val MAX_NODES = 5000
private const val MAX_DEPTH = 200
private const val KEPT_SNAPSHOTS = 8

internal val NODE_ACTIONS = linkedMapOf(
    "click" to AccessibilityNodeInfo.ACTION_CLICK,
    "long_click" to AccessibilityNodeInfo.ACTION_LONG_CLICK,
    "scroll_forward" to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
    "scroll_backward" to AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
    "set_text" to AccessibilityNodeInfo.ACTION_SET_TEXT,
)

/** What must still match before acting on a node found again by its path. */
private data class Identity(val uniqueId: String?, val resourceId: String?, val className: String?, val text: String?)
private data class Target(val window: Int, val path: List<Int>, val identity: Identity)
private class Snapshot(val token: String, val targets: List<Target>)

internal sealed interface Lookup {
    data class Found(val node: AccessibilityNodeInfo) : Lookup
    data class Missing(val error: JSONObject) : Lookup
}

/** Serializes the nodes of the active or all windows and acts on them again later; a snapshot stays usable until its node changes. */
internal class BridgeNodes(private val roots: (allWindows: Boolean) -> List<AccessibilityNodeInfo>) {
    private val snapshots = object : LinkedHashMap<String, Snapshot>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>) = size > KEPT_SNAPSHOTS
    }
    private var latest: Snapshot? = null

    fun clear() {
        snapshots.clear()
        latest = null
    }

    fun inspect(allWindows: Boolean, visibleOnly: Boolean = false): JSONObject {
        val found = roots(allWindows)
        if (found.isEmpty()) return bridgeError("no_window")
        val targets = mutableListOf<Target>()
        val windows = JSONArray()
        val nodes = JSONArray()
        var truncated = false

        /** [parent] is the id of the nearest listed ancestor, so readers can tell which text sits inside which row. */
        fun visit(node: AccessibilityNodeInfo, window: Int, path: List<Int>, parent: Int?) {
            if (targets.size >= MAX_NODES || path.size > MAX_DEPTH) {
                truncated = true
                return
            }
            val entry = describe(node)?.takeUnless { visibleOnly && it.optBoolean("offscreen") }
            var listed = parent
            if (entry != null) {
                listed = targets.size
                nodes.put(entry.put("id", listed).put("window", window).apply { if (parent != null) put("parent", parent) })
                targets.add(Target(window, path, identity(node)))
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { child -> child.useNode { visit(child, window, path + i, listed) } }
        }
        for (root in found) root.useNode {
            windows.put(describeWindow(root))
            visit(root, root.windowId, emptyList(), null)
        }
        val snapshot = Snapshot(UUID.randomUUID().toString(), targets)
        snapshots[snapshot.token] = snapshot
        latest = snapshot
        return JSONObject().put("ok", true).put("snapshot", snapshot.token).put("windows", windows)
            .put("nodes", nodes).put("truncated", truncated)
    }

    fun act(
        token: String?,
        id: Int,
        action: String,
        text: String?,
        onTarget: (AccessibilityNodeInfo) -> Unit = {},
    ): JSONObject = when (val found = find(token, id)) {
        is Lookup.Missing -> found.error
        is Lookup.Found -> found.node.useNode {
            onTarget(found.node)
            perform(found.node, action, text)
        }
    }

    /** Finds node [id] of a snapshot again and checks it is still the same element; the caller recycles it. */
    fun find(token: String?, id: Int): Lookup {
        val snapshot = (if (token == null) latest else snapshots[token]) ?: return Lookup.Missing(bridgeError("inspect_first"))
        val target = snapshot.targets.getOrNull(id) ?: return Lookup.Missing(bridgeError("invalid_node"))
        var node = roots(true).let { all ->
            val match = all.firstOrNull { it.windowId == target.window }
            all.forEach { if (it !== match) it.useNode {} }
            match
        } ?: return Lookup.Missing(bridgeError("window_gone_inspect_again"))
        for (index in target.path) {
            val child = node.getChild(index)
            node.useNode {}
            node = child ?: return Lookup.Missing(bridgeError("node_changed_inspect_again"))
        }
        if (!node.refresh() || identity(node) != target.identity) {
            node.useNode {}
            return Lookup.Missing(bridgeError("node_changed_inspect_again"))
        }
        return Lookup.Found(node)
    }

    private fun describe(node: AccessibilityNodeInfo): JSONObject? {
        val hidden = node.isRedacted()
        val text = if (hidden) "" else node.text?.toString().orEmpty()
        val description = if (hidden) "" else node.contentDescription?.toString().orEmpty()
        val hint = node.hintText?.toString().orEmpty()
        val actions = NODE_ACTIONS.filterValues { id -> node.actionList.any { it.id == id } }.keys
        if (text.isEmpty() && description.isEmpty() && hint.isEmpty() && actions.isEmpty() && !node.isEditable) return null
        val bounds = Rect().also(node::getBoundsInScreen)
        return JSONObject().apply {
            if (text.isNotEmpty()) put("text", text)
            if (description.isNotEmpty()) put("description", description)
            if (hint.isNotEmpty()) put("hint", hint)
            node.className?.let { put("class", it.toString().substringAfterLast('.')) }
            node.viewIdResourceName?.let { put("resource", it) }
            put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            put("actions", JSONArray(actions))
            if (node.isEditable) put("editable", true)
            if (hidden) put("redacted", true)
            if (node.isCheckable) put("checked", node.isChecked)
            if (node.isSelected) put("selected", true)
            if (node.isFocused) put("focused", true)
            if (!node.isEnabled) put("disabled", true)
            if (!node.isVisibleToUser) put("offscreen", true)
        }
    }

    private fun describeWindow(root: AccessibilityNodeInfo): JSONObject {
        val result = JSONObject().put("id", root.windowId).put("package", root.packageName?.toString().orEmpty())
        val window = root.window ?: return result
        try {
            val bounds = Rect().also(window::getBoundsInScreen)
            result.put("type", windowType(window.type)).put("active", window.isActive).put("focused", window.isFocused)
                .put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            window.title?.let { result.put("title", it.toString()) }
        } finally {
            @Suppress("DEPRECATION")
            window.recycle()
        }
        return result
    }

    private fun windowType(type: Int) = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "split_screen_divider"
        else -> "other"
    }

    private fun identity(node: AccessibilityNodeInfo) = Identity(
        uniqueId = if (Build.VERSION.SDK_INT >= 33) node.uniqueId else null,
        resourceId = node.viewIdResourceName,
        className = node.className?.toString(),
        // Typing changes an input's text, so inputs are matched without it.
        text = if (node.isEditable) null else "${node.text}\u0000${node.contentDescription}",
    )
}

internal fun perform(node: AccessibilityNodeInfo, action: String, text: String?): JSONObject {
    val id = NODE_ACTIONS[action] ?: return bridgeError("unknown_action")
    val arguments = if (action == "set_text") {
        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text.orEmpty()) }
    } else {
        null
    }
    return if (node.performAction(id, arguments)) JSONObject().put("ok", true) else bridgeError("action_rejected")
}

internal fun AccessibilityNodeInfo.isRedacted(): Boolean =
    isPassword || (Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive)

/** What the overlay may call a node: its visible words, never those of a password or sensitive field. */
internal fun AccessibilityNodeInfo.overlayName(): String? {
    if (isRedacted()) return null
    val words = listOf(text, contentDescription, hintText).firstNotNullOfOrNull { value ->
        value?.toString()?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
    } ?: return null
    return if (words.length > 24) words.take(23) + "…" else words
}

@Suppress("DEPRECATION")
internal inline fun <T> AccessibilityNodeInfo.useNode(block: () -> T): T =
    try { block() } finally { recycle() }
