package io.cocode.app.accessibility

import android.os.Handler
import android.os.SystemClock
import org.json.JSONObject

/** How long the user may keep the phone before the handoff lapses. */
internal const val HANDOFF_MAX_MS = 10 * 60_000L
/** One call waits at most this long, below the tool-call timeouts of MCP clients. */
internal const val HANDOFF_WAIT_MAX_MS = 45_000L
private const val REASON_CHARS = 200
private const val STILL_WAITING =
    "The user still has the phone. Call android_handoff again (the reason may be omitted) to keep waiting; do not act on the phone meanwhile."

/**
 * The agent gives the phone to the user (for a login, a code, a payment or a choice only they can make)
 * and waits in bounded calls until they press Continue or Stop in the overlay. Main thread only.
 */
internal class Handoff(
    private val main: Handler,
    private val tracker: ControlTracker,
    private val changed: () -> Unit,
) {
    private class Pending(var reason: String, val expiresAt: Long) {
        var waiter: ((JSONObject) -> Unit)? = null
        var wait: Runnable? = null
        /** Continue arrived while no call was waiting; the next call gets it at once. */
        var result: JSONObject? = null
    }

    private var pending: Pending? = null
    private val expiry = Runnable { finish(bridgeError("handoff_expired", "The user did not continue within 10 minutes.")) }

    val waiting: Boolean get() = pending.let { it != null && it.result == null }
    val callWaiting: Boolean get() = pending?.waiter != null

    fun request(reason: String?, waitMs: Long, done: (JSONObject) -> Unit) {
        val now = SystemClock.uptimeMillis()
        val text = reason?.trim()?.replace(Regex("\\s+"), " ")?.take(REASON_CHARS)?.takeIf { it.isNotEmpty() }
        val current = pending ?: run {
            text ?: return done(bridgeError("invalid_request", "Give the reason the user should take over."))
            Pending(text, now + HANDOFF_MAX_MS).also {
                pending = it
                main.postAtTime(expiry, it.expiresAt)
                tracker.handoffStarted(text, now)
                changed()
            }
        }
        current.result?.let { result ->
            pending = null
            return done(result)
        }
        if (text != null && text != current.reason) {
            current.reason = text
            tracker.handoffStarted(text, now)
            changed()
        }
        // Only one call waits; an older one is told to call again.
        release(current)?.invoke(JSONObject().put("ok", true).put("status", "waiting").put("detail", STILL_WAITING))
        val wait = Runnable {
            if (pending === current) release(current)?.invoke(JSONObject().put("ok", true).put("status", "waiting").put("detail", STILL_WAITING))
        }
        current.waiter = done
        current.wait = wait
        main.postAtTime(wait, minOf(now + waitMs.coerceIn(0, HANDOFF_WAIT_MAX_MS), current.expiresAt))
    }

    fun resume() {
        val current = pending ?: return
        main.removeCallbacks(expiry)
        tracker.handoffEnded(SystemClock.uptimeMillis())
        changed()
        val result = JSONObject().put("ok", true).put("status", "continued")
        val waiter = release(current)
        if (waiter != null) {
            pending = null
            waiter(result)
        } else {
            current.result = result
        }
    }

    /** Ends a handoff that is still open, answering a waiting call with [error]. */
    fun finish(error: JSONObject) {
        val current = pending ?: return
        pending = null
        main.removeCallbacks(expiry)
        tracker.handoffEnded(SystemClock.uptimeMillis())
        changed()
        release(current)?.invoke(error)
    }

    private fun release(current: Pending): ((JSONObject) -> Unit)? {
        current.wait?.let(main::removeCallbacks)
        current.wait = null
        return current.waiter.also { current.waiter = null }
    }
}
