package io.cocode.app.accessibility

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** Without bridge calls or a word from Cox for this long, phone control has probably ended. */
internal const val IDLE_END_MS = 30_000L
/** An ended session stays on screen this long before the overlay goes away. */
internal const val END_LINGER_MS = 5_000L
/** After the user stops phone control, calls are refused until the agent has been quiet this long. */
internal const val STOP_QUIET_MS = 10_000L
private const val KEPT_STEPS = 4

/** Run state of a Cox thread that controls the phone, as reported over the Cox link. */
internal enum class CoxRunState { Running, Waiting, Completed, Failed, Interrupted }

internal data class CoxThread(
    val id: String,
    val title: String,
    /** Cox web route of the conversation, `/<environment>/<thread>`. */
    val path: String,
    val state: CoxRunState,
    /** Another tool the run is busy with (not a phone action), if any. */
    val tool: String?,
    /** The agent's latest message, already shortened by Cox. */
    val message: String?,
)

internal enum class NodeAction { Click, LongClick, ScrollForward, ScrollBackward }

/** One bridge operation as the user sees it; Android resources turn it into text. */
internal sealed interface OpLabel {
    data object Inspect : OpLabel
    data object Screenshot : OpLabel
    data class Node(val action: NodeAction, val target: String?) : OpLabel
    data class Type(val target: String?, val length: Int) : OpLabel
    data class Tap(val long: Boolean) : OpLabel
    data object Swipe : OpLabel
    data class Global(val action: String) : OpLabel
    data class Launch(val app: String) : OpLabel
    data object ListApps : OpLabel
    data object OpenUrl : OpLabel
    data object StartActivity : OpLabel
    data object Share : OpLabel
    data class Clipboard(val write: Boolean) : OpLabel
    data object Collect : OpLabel
}

internal enum class Outcome { Completed, Failed, Stopped, Idle }

internal sealed interface Phase {
    data class Operating(val label: OpLabel, val step: Int) : Phase
    /** Between phone actions; [tool] is another tool Cox reports the run is using. */
    data class Thinking(val sinceMs: Long, val tool: String?) : Phase
    data object NeedsYou : Phase
    /** The agent handed the phone to the user, who continues with the overlay's Continue button. */
    data class YourTurn(val reason: String) : Phase
    data class Ended(val outcome: Outcome) : Phase
}

internal data class Step(val number: Int, val label: OpLabel)

/** One stretch of phone control, from the first action until it ends and leaves the screen. */
internal data class ControlSession(
    val startedAt: Long,
    val steps: List<Step> = emptyList(),
    val stepCount: Int = 0,
    val running: Step? = null,
    val idleSince: Long = startedAt,
    val thread: CoxThread? = null,
    val outcome: Outcome? = null,
    val endedAt: Long? = null,
    /** Why the agent handed the phone to the user, while it waits for Continue. */
    val handoff: String? = null,
) {
    val phase: Phase
        get() = when {
            outcome != null -> Phase.Ended(outcome)
            handoff != null -> Phase.YourTurn(handoff)
            running != null -> Phase.Operating(running.label, running.number)
            thread?.state == CoxRunState.Waiting -> Phase.NeedsYou
            else -> Phase.Thinking(idleSince, thread?.tool)
        }

    fun elapsedMs(now: Long): Long = (endedAt ?: now) - startedAt

    val recentSteps: List<Step> get() = (steps + listOfNotNull(running)).takeLast(KEPT_STEPS)
}

/**
 * Decides what the overlay shows from bridge calls (exact while an action runs, inferred between
 * them) and, when Cox is linked, from the run state of the thread that controls the phone.
 * Also holds the stop the user gave: calls are refused until the run ends or the agent goes quiet.
 */
internal class ControlTracker {
    var session: ControlSession? = null
        private set
    private var stoppedThread: String? = null
    private var stopAttemptAt: Long? = null

    /** False while a stop holds; every refused attempt keeps it holding. */
    fun admit(now: Long): Boolean {
        val last = stopAttemptAt ?: return true
        if (now - last >= STOP_QUIET_MS) {
            releaseStop()
            return true
        }
        stopAttemptAt = now
        return false
    }

    fun opStarted(label: OpLabel, now: Long) {
        val current = session?.takeIf { it.outcome == null || it.outcome == Outcome.Idle }
            ?: ControlSession(startedAt = now)
        val number = current.stepCount + 1
        session = current.copy(stepCount = number, running = Step(number, label), outcome = null, endedAt = null)
    }

    fun refine(label: OpLabel) {
        val current = session ?: return
        val running = current.running ?: return
        session = current.copy(running = running.copy(label = label))
    }

    fun opFinished(now: Long) {
        val current = session ?: return
        val running = current.running ?: return
        session = current.copy(steps = (current.steps + running).takeLast(KEPT_STEPS), running = null, idleSince = now)
    }

    /** The agent hands the phone to the user; the session stays open while they work. */
    fun handoffStarted(reason: String, now: Long) {
        val current = session?.takeIf { it.outcome == null || it.outcome == Outcome.Idle }
            ?: ControlSession(startedAt = now)
        session = current.copy(handoff = reason, outcome = null, endedAt = null)
    }

    fun handoffEnded(now: Long) {
        val current = session ?: return
        if (current.handoff != null) session = current.copy(handoff = null, idleSince = now)
    }

    fun coxThread(thread: CoxThread, now: Long) {
        val outcome = when (thread.state) {
            CoxRunState.Completed -> Outcome.Completed
            CoxRunState.Failed -> Outcome.Failed
            CoxRunState.Interrupted -> Outcome.Stopped
            CoxRunState.Running, CoxRunState.Waiting -> null
        }
        if (outcome == null) {
            val current = session?.takeIf { it.outcome == null || it.outcome == Outcome.Idle }
            session = current?.copy(thread = thread, outcome = null, endedAt = null)
                ?: ControlSession(startedAt = now, thread = thread)
            return
        }
        if (thread.id == stoppedThread) releaseStop()
        val current = session ?: return
        if (current.thread?.id != thread.id || current.outcome != null) return
        session = current.copy(thread = thread, running = null, handoff = null, outcome = outcome, endedAt = now)
    }

    /** Without Cox, the remaining state is inferred from bridge calls again. */
    fun coxLinkLost(now: Long) {
        val current = session ?: return
        if (current.outcome == null && current.thread != null) session = current.copy(thread = null, idleSince = now)
    }

    /** Ends the session as stopped; returns the Cox thread to interrupt, if known. */
    fun stop(now: Long): String? {
        val current = session?.takeIf { it.outcome == null } ?: return null
        session = current.copy(running = null, handoff = null, outcome = Outcome.Stopped, endedAt = now)
        stoppedThread = current.thread?.id
        stopAttemptAt = now
        return current.thread?.id
    }

    /** Applies the time-based rules; returns true when something visible changed. */
    fun tick(now: Long): Boolean {
        stopAttemptAt?.let { if (now - it >= STOP_QUIET_MS) releaseStop() }
        val current = session ?: return false
        val ended = current.endedAt
        if (ended != null) {
            if (now - ended < END_LINGER_MS) return false
            session = null
            return true
        }
        if (current.running == null && current.thread == null && current.handoff == null && now - current.idleSince >= IDLE_END_MS) {
            session = current.copy(outcome = Outcome.Idle, endedAt = now)
            return true
        }
        return false
    }

    private fun releaseStop() {
        stoppedThread = null
        stopAttemptAt = null
    }
}

private val linkJson = Json { ignoreUnknownKeys = true }

internal fun parseCoxThreadLine(line: String): CoxThread? {
    val value = runCatching { linkJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
    fun text(key: String): String? = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    if (text("type") != "thread") return null
    val state = when (text("state")) {
        "running" -> CoxRunState.Running
        "waiting" -> CoxRunState.Waiting
        "completed" -> CoxRunState.Completed
        "failed" -> CoxRunState.Failed
        "interrupted" -> CoxRunState.Interrupted
        else -> return null
    }
    val id = text("threadId")?.takeIf { it.isNotBlank() } ?: return null
    val path = text("path")?.takeIf(::isConversationPath) ?: return null
    return CoxThread(
        id = id,
        title = text("title").orEmpty(),
        path = path,
        state = state,
        tool = text("tool")?.takeIf { it.isNotBlank() },
        message = text("message")?.takeIf { it.isNotBlank() },
    )
}

internal fun coxStopLine(threadId: String): String =
    JsonObject(mapOf("type" to JsonPrimitive("stop"), "threadId" to JsonPrimitive(threadId))).toString()

private val conversationPath = Regex("^/[A-Za-z0-9%._~-]{1,200}/[A-Za-z0-9%._~-]{1,200}$")

/** A Cox conversation route: two percent-encoded segments, nothing else. */
internal fun isConversationPath(path: String): Boolean = conversationPath.matches(path)
