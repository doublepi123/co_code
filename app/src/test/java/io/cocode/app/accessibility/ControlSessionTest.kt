package io.cocode.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSessionTest {
    private val tap = OpLabel.Tap(long = false)

    private fun thread(state: CoxRunState, id: String = "t1", tool: String? = null) =
        CoxThread(id = id, title = "Send the invite", path = "/env/$id", state = state, tool = tool, message = null)

    @Test fun actionsAlternateBetweenOperatingAndThinking() {
        val tracker = ControlTracker()
        tracker.opStarted(OpLabel.Inspect, now = 1_000)
        assertEquals(Phase.Operating(OpLabel.Inspect, 1), tracker.session?.phase)
        tracker.refine(OpLabel.Node(NodeAction.Click, "Send"))
        assertEquals(Phase.Operating(OpLabel.Node(NodeAction.Click, "Send"), 1), tracker.session?.phase)
        tracker.opFinished(now = 1_400)
        assertEquals(Phase.Thinking(sinceMs = 1_400, tool = null), tracker.session?.phase)
        tracker.opStarted(tap, now = 3_000)
        assertEquals(Phase.Operating(tap, 2), tracker.session?.phase)
        assertEquals(listOf(1, 2), tracker.session?.recentSteps?.map { it.number })
    }

    @Test fun withoutCoxIdleEndsTheSessionAndALaterActionResumesIt() {
        val tracker = ControlTracker()
        tracker.opStarted(tap, now = 0)
        tracker.opFinished(now = 100)
        assertFalse(tracker.tick(now = 100 + IDLE_END_MS - 1))
        assertTrue(tracker.tick(now = 100 + IDLE_END_MS))
        assertEquals(Phase.Ended(Outcome.Idle), tracker.session?.phase)

        tracker.opStarted(tap, now = 100 + IDLE_END_MS + 1_000)
        assertEquals("an idle end was only a guess, so the session goes on", Phase.Operating(tap, 2), tracker.session?.phase)
        tracker.opFinished(now = 200_000)
        tracker.tick(now = 200_000 + IDLE_END_MS)
        assertTrue(tracker.tick(now = 200_000 + IDLE_END_MS + END_LINGER_MS))
        assertNull(tracker.session)
    }

    @Test fun coxStateIsAuthoritativeWhileLinked() {
        val tracker = ControlTracker()
        tracker.opStarted(tap, now = 0)
        tracker.coxThread(thread(CoxRunState.Running), now = 10)
        tracker.opFinished(now = 20)
        assertFalse("a linked run never ends by guessing", tracker.tick(now = 20 + IDLE_END_MS * 3))
        tracker.coxThread(thread(CoxRunState.Running, tool = "Bash"), now = 30)
        assertEquals(Phase.Thinking(sinceMs = 20, tool = "Bash"), tracker.session?.phase)
        tracker.coxThread(thread(CoxRunState.Waiting), now = 40)
        assertEquals(Phase.NeedsYou, tracker.session?.phase)
        tracker.coxThread(thread(CoxRunState.Completed, id = "other"), now = 50)
        assertEquals("another thread ending does not end this one", Phase.NeedsYou, tracker.session?.phase)
        tracker.coxThread(thread(CoxRunState.Completed), now = 60)
        assertEquals(Phase.Ended(Outcome.Completed), tracker.session?.phase)
        assertEquals(60L, tracker.session?.elapsedMs(now = 10_000))

        tracker.opStarted(tap, now = 70)
        assertEquals("a finished run's next action starts a new session", Phase.Operating(tap, 1), tracker.session?.phase)
    }

    @Test fun losingTheLinkFallsBackToInference() {
        val tracker = ControlTracker()
        tracker.coxThread(thread(CoxRunState.Running), now = 0)
        tracker.coxLinkLost(now = 5_000)
        assertNull(tracker.session?.thread)
        assertFalse(tracker.tick(now = 5_000 + IDLE_END_MS - 1))
        assertTrue(tracker.tick(now = 5_000 + IDLE_END_MS))
        assertEquals(Phase.Ended(Outcome.Idle), tracker.session?.phase)
    }

    @Test fun stopRefusesCallsUntilTheRunEnds() {
        val tracker = ControlTracker()
        tracker.opStarted(tap, now = 0)
        tracker.coxThread(thread(CoxRunState.Running), now = 0)
        tracker.opFinished(now = 10)
        assertEquals("t1", tracker.stop(now = 100))
        assertEquals(Phase.Ended(Outcome.Stopped), tracker.session?.phase)
        assertFalse(tracker.admit(now = 200))
        assertFalse(tracker.admit(now = 200 + STOP_QUIET_MS - 1))
        tracker.coxThread(thread(CoxRunState.Interrupted), now = 300)
        assertTrue(tracker.admit(now = 400))
    }

    @Test fun stopWithoutCoxHoldsUntilTheAgentGoesQuiet() {
        val tracker = ControlTracker()
        tracker.opStarted(tap, now = 0)
        assertNull(tracker.stop(now = 100))
        assertFalse(tracker.admit(now = 5_000))
        assertFalse("each refused attempt keeps the stop", tracker.admit(now = 5_000 + STOP_QUIET_MS - 1))
        assertTrue(tracker.admit(now = 5_000 + 2 * STOP_QUIET_MS))
        assertNull("nothing to stop without a session", ControlTracker().stop(now = 0))
    }

    @Test fun aHandoffShowsUntilTheUserContinuesAndNeverLooksIdle() {
        val tracker = ControlTracker()
        tracker.opStarted(tap, now = 0)
        tracker.opFinished(now = 100)
        tracker.handoffStarted("Enter the code", now = 200)
        assertEquals(Phase.YourTurn("Enter the code"), tracker.session?.phase)
        assertFalse("the user may take minutes", tracker.tick(now = 200 + IDLE_END_MS * 5))
        tracker.handoffEnded(now = 9_000)
        assertEquals(Phase.Thinking(sinceMs = 9_000, tool = null), tracker.session?.phase)

        tracker.handoffStarted("Pick a photo", now = 10_000)
        tracker.stop(now = 11_000)
        assertEquals("Stop wins over a handoff", Phase.Ended(Outcome.Stopped), tracker.session?.phase)
    }

    @Test fun parsesOnlyWellFormedThreadLines() {
        val line = """{"type":"thread","threadId":"t1","title":"Invite","path":"/env%201/t1","state":"waiting","tool":null,"message":"Asking"}"""
        assertEquals(
            CoxThread("t1", "Invite", "/env%201/t1", CoxRunState.Waiting, tool = null, message = "Asking"),
            parseCoxThreadLine(line),
        )
        assertNull(parseCoxThreadLine(line.replace("waiting", "sleeping")))
        assertNull(parseCoxThreadLine(line.replace("/env%201/t1", "https://example.com/x")))
        assertNull(parseCoxThreadLine(line.replace("\"thread\"", "\"other\"")))
        assertNull(parseCoxThreadLine("not json"))
        assertEquals("""{"type":"stop","threadId":"t1"}""", coxStopLine("t1"))
        // The exact shape Cox's relay sends: thread ids may carry a colon, encoded in the path.
        val fromCox = """{"type":"thread","threadId":"mcp:abc","title":"Inspect the phone","path":"/env-1/mcp%3Aabc","state":"running","tool":null,"message":null}"""
        assertEquals(CoxThread("mcp:abc", "Inspect the phone", "/env-1/mcp%3Aabc", CoxRunState.Running, tool = null, message = null), parseCoxThreadLine(fromCox))
    }
}
