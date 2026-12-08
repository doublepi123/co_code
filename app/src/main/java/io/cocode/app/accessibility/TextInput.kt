package io.cocode.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import org.json.JSONObject

private const val KEYBOARD_START_MS = 1_000L

/**
 * The accessibility service's own keyboard (Android 13+): it types into the focused editor like an
 * input method, for apps whose fields ignore ACTION_SET_TEXT (custom editors, some web and game views).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class ServiceKeyboard(service: AccessibilityService) : InputMethod(service) {
    var onStart: (() -> Unit)? = null

    val ready: Boolean get() = currentInputStarted && currentInputConnection != null

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        onStart?.invoke()
    }

    /** Replaces the editor's text where it supports selecting all, otherwise inserts at the cursor. */
    fun type(text: String): Boolean {
        val connection = currentInputConnection ?: return false
        connection.performContextMenuAction(android.R.id.selectAll)
        connection.commitText(text, 1, null)
        return true
    }

    fun submit(): Boolean {
        val connection = currentInputConnection ?: return false
        val action = (currentInputEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        if (action == EditorInfo.IME_ACTION_UNSPECIFIED || action == EditorInfo.IME_ACTION_NONE) {
            val now = SystemClock.uptimeMillis()
            connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
            connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
        } else {
            connection.performEditorAction(action)
        }
        return true
    }
}

/**
 * Typing for `set_text`: ACTION_SET_TEXT where the field takes it, the service keyboard where it
 * does not, then the optional submit (the keyboard's enter or the field's IME action). The result
 * carries the field's text afterwards as `value`, never for password or sensitive fields.
 */
internal class TextInput(private val main: Handler, private val keyboard: () -> ServiceKeyboard?) {
    /** [node] is owned by this call and recycled when it finishes; null types into the editor with focus. */
    fun type(node: AccessibilityNodeInfo?, text: String, submit: Boolean, done: (JSONObject) -> Unit) {
        val finish: (JSONObject) -> Unit = { result ->
            if (result.optBoolean("ok") && node != null && node.refresh() && !node.isRedacted()) {
                result.put("value", node.text?.toString().orEmpty())
            }
            node?.useNode {}
            done(result)
        }
        val accepted = node != null && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } && perform(node, "set_text", text).optBoolean("ok")
        if (accepted) return finish(if (submit) submit(node!!) else ok())
        val board = keyboard() ?: return finish(
            bridgeError(if (node == null) "no_focused_input" else "action_rejected", "This field does not take text from accessibility; Android 13+ can type into it with the service keyboard."),
        )
        withEditor(board, node) { started ->
            when {
                !started -> finish(bridgeError("keyboard_unavailable", "The field did not start text input; tap it first."))
                !board.type(text) -> finish(bridgeError("keyboard_unavailable"))
                else -> finish(ok().put("via", "keyboard").also { if (submit && !board.submit()) it.put("ok", false).put("error", "submit_unsupported") })
            }
        }
    }

    /** Runs [then] once the service keyboard is connected to [node]'s editor (focusing it first). */
    private fun withEditor(board: ServiceKeyboard, node: AccessibilityNodeInfo?, then: (Boolean) -> Unit) {
        if (board.ready && (node == null || node.isFocused)) return then(true)
        if (node == null) return then(false)
        var answered = false
        val timeout = Runnable {
            if (!answered) {
                answered = true
                board.onStart = null
                then(board.ready)
            }
        }
        board.onStart = {
            if (!answered) {
                answered = true
                board.onStart = null
                main.removeCallbacks(timeout)
                // onStartInput runs before the connection is handed over; act on the next turn of the loop.
                main.post { then(board.ready) }
            }
        }
        main.postDelayed(timeout, KEYBOARD_START_MS)
        if (!node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun submit(node: AccessibilityNodeInfo): JSONObject {
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.refresh()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val enter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            if (node.actionList.any { it.id == enter }) {
                return if (node.performAction(enter)) ok() else bridgeError("submit_rejected")
            }
        }
        val board = keyboard()
        return if (board != null && board.ready && board.submit()) ok() else bridgeError("submit_unsupported")
    }

    private fun ok() = JSONObject().put("ok", true)
}
