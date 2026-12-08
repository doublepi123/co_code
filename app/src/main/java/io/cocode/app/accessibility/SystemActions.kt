package io.cocode.app.accessibility

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

internal class InvalidIntent(message: String) : IllegalArgumentException(message)

/**
 * The intent of an `open_url`, `share` or `intent` request. Apps are reached through what they
 * declare (links, shares, actions, settings pages) instead of through their UI.
 */
internal fun requestedIntent(request: JSONObject): Intent {
    fun text(key: String): String? = request.optString(key).takeIf { request.has(key) && it.isNotEmpty() }
    val intent = when (request.optString("op")) {
        "open_url" -> Intent(Intent.ACTION_VIEW, Uri.parse(text("url") ?: throw InvalidIntent("url is required")))
        "share" -> {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text("text") ?: throw InvalidIntent("text is required"))
            text("subject")?.let { send.putExtra(Intent.EXTRA_SUBJECT, it) }
            if (text("package") == null) Intent.createChooser(send, null) else send
        }
        "intent" -> Intent().apply {
            text("action")?.let(::setAction)
            val data = text("data")?.let(Uri::parse)
            val type = text("type")
            when {
                data != null && type != null -> setDataAndType(data, type)
                data != null -> setData(data)
                type != null -> setType(type)
            }
            text("component")?.let { name ->
                component = ComponentName.unflattenFromString(name) ?: throw InvalidIntent("component must be package/class")
            }
            request.optJSONArray("categories")?.let { list -> for (i in 0 until list.length()) addCategory(list.getString(i)) }
            request.optJSONArray("extras")?.let { putExtras(this, it) }
            if (action == null && component == null) throw InvalidIntent("give an action or a component")
        }
        else -> throw InvalidIntent("unknown intent operation")
    }
    text("package")?.let { if (intent.component == null && intent.action != Intent.ACTION_CHOOSER) intent.setPackage(it) }
    return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

private fun putExtras(intent: Intent, extras: JSONArray) {
    for (i in 0 until extras.length()) {
        val extra = extras.getJSONObject(i)
        val key = extra.getString("key")
        when (val type = extra.getString("type")) {
            "string" -> intent.putExtra(key, extra.getString("value"))
            "int" -> intent.putExtra(key, extra.getInt("value"))
            "long" -> intent.putExtra(key, extra.getLong("value"))
            "double" -> intent.putExtra(key, extra.getDouble("value"))
            "bool" -> intent.putExtra(key, extra.getBoolean("value"))
            "string_array" -> extra.getJSONArray("value").let { list ->
                intent.putExtra(key, Array(list.length()) { list.getString(it) })
            }
            else -> throw InvalidIntent("unknown extra type $type")
        }
    }
}

internal fun readClipboard(context: Context): JSONObject {
    // Since Android 10 only the app in front and the keyboard may read the clipboard; others get nothing.
    val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        ?: return bridgeError("clipboard_unreadable", CLIPBOARD_HIDDEN)
    val text = (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).coerceToText(context) }
    return JSONObject().put("ok", true).put("text", text)
}

internal fun writeClipboard(context: Context, text: String): JSONObject {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CoCode", text))
    return JSONObject().put("ok", true)
}

private const val CLIPBOARD_HIDDEN =
    "Android lets only the app in front and the keyboard read the clipboard, or it is empty. To see it, long-press " +
        "an input, choose Paste, and read the input."
