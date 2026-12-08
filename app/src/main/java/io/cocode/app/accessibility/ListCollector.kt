package io.cocode.app.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

internal const val COLLECT_MAX_PAGES = 15
private const val MAX_ITEMS = 500
private const val ITEM_CHARS = 200

/**
 * Reads a whole list: takes the rows of [list], scrolls it forward, and repeats until it stops
 * moving, shows nothing new or [maxPages] were read. Rows are the text of each child (below single
 * wrappers), deduplicated in order. [list] is owned by this call; [settle] waits for the scroll.
 */
internal fun collectList(
    list: AccessibilityNodeInfo,
    maxPages: Int,
    settle: (JSONObject, (JSONObject) -> Unit) -> Unit,
    done: (JSONObject) -> Unit,
) {
    val seen = LinkedHashSet<String>()
    fun finish(end: String, pages: Int) {
        list.useNode {}
        done(JSONObject().put("ok", true).put("items", JSONArray(seen.toList())).put("pages", pages).put("end", end))
    }
    fun page(number: Int) {
        if (!list.refresh()) return finish("list_gone", number - 1)
        val before = seen.size
        rows(list).forEach { if (seen.size < MAX_ITEMS) seen.add(it) }
        when {
            number > 1 && seen.size == before -> finish("end_of_list", number)
            seen.size >= MAX_ITEMS -> finish("max_items", number)
            number >= maxPages -> finish("max_pages", number)
            !list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) -> finish("end_of_list", number)
            else -> settle(JSONObject().put("ok", true)) { page(number + 1) }
        }
    }
    page(1)
}

/** The biggest scrollable node under [root], which is what "the list" means on most screens; caller recycles. */
internal fun largestScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var best: AccessibilityNodeInfo? = null
    var bestArea = 0L
    val bounds = android.graphics.Rect()
    fun visit(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > 60) return
        if (node.isScrollable) {
            node.getBoundsInScreen(bounds)
            val area = bounds.width().toLong() * bounds.height()
            if (area > bestArea) {
                best?.useNode {}
                @Suppress("DEPRECATION")
                best = AccessibilityNodeInfo.obtain(node)
                bestArea = area
            }
        }
        for (i in 0 until node.childCount) node.getChild(i)?.let { child -> child.useNode { visit(child, depth + 1) } }
    }
    visit(root, 0)
    return best
}

private fun rows(list: AccessibilityNodeInfo): List<String> {
    @Suppress("DEPRECATION")
    var container = AccessibilityNodeInfo.obtain(list)
    while (container.childCount == 1) {
        val only = container.getChild(0) ?: break
        container.useNode {}
        container = only
    }
    return container.useNode {
        (0 until container.childCount).mapNotNull { i ->
            container.getChild(i)?.let { row -> row.useNode { texts(row).joinToString(" · ").take(ITEM_CHARS).ifEmpty { null } } }
        }
    }
}

private fun texts(node: AccessibilityNodeInfo, into: LinkedHashSet<String> = LinkedHashSet(), depth: Int = 0): LinkedHashSet<String> {
    if (depth > 30 || node.isRedacted()) return into
    listOf(node.text, node.contentDescription).forEach { value ->
        value?.toString()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let(into::add)
    }
    for (i in 0 until node.childCount) node.getChild(i)?.let { child -> child.useNode { texts(child, into, depth + 1) } }
    return into
}
