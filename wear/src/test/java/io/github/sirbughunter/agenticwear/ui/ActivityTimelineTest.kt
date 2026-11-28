package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.*
import org.junit.Test

class ActivityTimelineTest {
    private fun message(id: String, turn: String = "turn", phase: ChatPhase = ChatPhase.COMMENTARY) =
        ChatMessage(id, turn, ChatRole.ASSISTANT, "Update $id", phase)
    private fun step(id: String, anchor: String?, turn: String = "turn", state: ActivityState = ActivityState.COMPLETED) =
        ActivityStep(id, turn, ActivityIcon.TERMINAL, "Ran Python", state, anchor)

    @Test fun `while the turn runs a chip shows only during a running step, and finished work stays one summary`() {
        val steps = (0 until 48).map { step("$it", "update") }
        // Between steps (nothing running): no chip at all; Thinking alone is shown.
        assertTrue(activityDisplayBlocks(steps, working = true, current = true).isEmpty())
        assertTrue(activityDisplayBlocks(listOf(steps[0]), working = true, current = true).isEmpty())
        // A running step: one live chip naming it.
        val running = steps + step("live", "update", state = ActivityState.RUNNING).copy(title = "Running Gradle")
        val live = activityDisplayBlocks(running, working = true, current = true).single()
        assertTrue(live.live); assertEquals("Running Gradle", liveActivityStep(live.steps, working = true)!!.title)
        // A turn that ended (without a final reply to fold under): one summary.
        val finished = activityDisplayBlocks(steps, working = false, current = false)
        assertEquals(1, finished.size); assertFalse(finished.single().live)
        assertEquals("Ran 48 commands", activityGroupSummary(finished.single().steps))
        assertTrue(activityDisplayBlocks(emptyList(), working = true, current = true).isEmpty())
        // Once the turn stopped, a step left "running" is not presented as live.
        val stale = listOf(step("a", "update"), step("b", "update", state = ActivityState.RUNNING))
        assertFalse(activityDisplayBlocks(stale, working = false, current = false).single().live)
    }

    @Test fun `consecutive identical activity steps share a row without merging distinct outcomes or turns`() {
        val first = step("a", "u").copy(icon = ActivityIcon.FILE, title = "Read a file")
        val repeated = listOf(first, first.copy(id = "b"), first.copy(id = "c", afterMessageId = "update"))
        val search = step("d", "u").copy(icon = ActivityIcon.SEARCH, title = "Searched files")
        val later = first.copy(id = "e")
        val running = first.copy(id = "f", state = ActivityState.RUNNING)
        val failed = first.copy(id = "g", state = ActivityState.FAILED)
        val differentTurn = failed.copy(id = "h", turnId = "next")
        val runs = consecutiveActivityRuns(repeated + listOf(search, later, running, failed, differentTurn))
        assertEquals(listOf("a", "d", "e", "f", "g", "h"), runs.map { it.first.id })
        assertEquals(listOf(3, 1, 1, 1, 1, 1), runs.map { it.count })
        assertEquals(8, runs.sumOf { it.count })
        assertTrue(consecutiveActivityRuns(emptyList()).isEmpty())
    }

    @Test fun `an opened chip shows the most recent steps in order`() {
        val steps = (0 until 20).map { step("$it", "update", state = if (it == 2) ActivityState.FAILED else ActivityState.COMPLETED) }
        val (shown, hidden) = boundedActivitySteps(steps)
        assertEquals((12 until 20).map { "$it" }, shown.map { it.id })
        assertEquals(12, hidden)
        assertEquals(steps.take(5) to 0, boundedActivitySteps(steps.take(5)))
    }

    @Test fun `a finished turn folds its commentary and steps but keeps the reply, questions, approvals and pictures`() {
        fun msg(id: String, turn: String, role: ChatRole = ChatRole.ASSISTANT, phase: ChatPhase = ChatPhase.COMMENTARY) = ChatMessage(id, turn, role, "Text $id", phase)
        val messages = listOf(
            msg("u1", "t1", ChatRole.USER, ChatPhase.UNKNOWN), msg("c1", "t1"), msg("c2", "t1"),
            msg("q1", "t1").copy(questions = listOf(ChatQuestion("Which build?")), questionItemId = "qi1"),
            ChatMessage("p1", "t1", ChatRole.ASSISTANT, "Run tests?", ChatPhase.COMMENTARY, kind = ChatMessageKind.PERMISSION),
            msg("f1", "t1", phase = ChatPhase.FINAL_ANSWER),
            msg("u2", "t2", ChatRole.USER, ChatPhase.UNKNOWN), msg("c3", "t2"),
        )
        val steps = listOf(step("s1", "u1", "t1"), step("s2", "c1", "t1"), step("s3", "u2", "t2", ActivityState.RUNNING))
        val timeline = activityTimeline(messages, steps, working = true)
        val folds = finishedTurnFolds(messages, timeline, liveTurns = setOf("t2"))
        val fold = folds.getValue("t1")
        assertEquals(setOf("c1", "c2"), fold.hiddenIds)
        assertEquals(listOf("s1", "s2"), fold.steps.map { it.id })
        assertEquals("u1", fold.afterId)
        assertEquals("Ran 2 commands · 2 updates", fold.summary)
        // The live turn is never folded; a turn without a final reply is not finished.
        assertFalse("t2" in folds)
        assertTrue(finishedTurnFolds(messages.filter { it.id != "f1" }, timeline, emptySet()).isEmpty())
    }

    @Test fun `a new turn without steps keeps the previous turn folded and shows no borrowed action`() {
        fun msg(id: String, turn: String, role: ChatRole = ChatRole.ASSISTANT, phase: ChatPhase = ChatPhase.COMMENTARY) = ChatMessage(id, turn, role, "Text $id", phase)
        // Turn A finished (commentary, steps, final); turn B has just started with only the user's message.
        val messages = listOf(msg("uA", "A", ChatRole.USER, ChatPhase.UNKNOWN), msg("cA", "A"), msg("fA", "A", phase = ChatPhase.FINAL_ANSWER),
            msg("uB", "B", ChatRole.USER, ChatPhase.UNKNOWN))
        val steps = listOf(step("s1", "uA", "A"), step("s2", "cA", "A"))
        val timeline = activityTimeline(messages, steps, working = true)
        val folds = finishedTurnFolds(messages, timeline)
        assertEquals(setOf("cA"), folds.getValue("A").hiddenIds)
        assertEquals(listOf("s1", "s2"), folds.getValue("A").steps.map { it.id })
        // B owns no step: no chip for B, and none of A's batches is presented as B's live action.
        assertTrue((timeline.before.values.flatten() + timeline.after.values.flatten() + timeline.tail)
            .none { batch -> activityDisplayBlocks(batch.steps, batch.working, batch.current).any { it.live } })
        // B's first step runs: B's own live chip appears.
        val withB = steps + step("s3", "uB", "B", ActivityState.RUNNING)
        val timelineB = activityTimeline(messages, withB, working = true)
        assertEquals("s3", timelineB.after.getValue("uB").single().steps.single().id)
        assertTrue(activityDisplayBlocks(timelineB.after.getValue("uB").single().steps, true, true).single().live)
    }

    @Test fun `mixed summary names action kinds without inventing a file count`() {
        val steps = listOf(step("python", "update"), step("edit", "update").copy(icon = ActivityIcon.FILE, title = "Edited files"),
            step("read", "update").copy(icon = ActivityIcon.FILE, title = "Read a file"))
        assertEquals("Ran 1 command · 1 file edit · 1 file read", activityGroupSummary(steps))
    }

    @Test fun `assistant updates split one long turn into separate action batches`() {
        val messages = listOf(message("first"), message("second"), message("third"))
        val steps = (0 until 48).map { step("$it", when { it < 20 -> "first"; it < 40 -> "second"; else -> "third" }) }
        val timeline = activityTimeline(messages, steps, true)
        assertEquals(listOf(20, 20, 8), timeline.after.values.map { it.single().steps.size })
        assertFalse(timeline.after.getValue("first").single().current)
        assertTrue(timeline.after.getValue("third").single().current)
        assertTrue(timeline.tail.isEmpty())
    }

    @Test fun `a new turn starts its own list and does not reopen the old summary`() {
        val messages = listOf(message("first", "old"), message("answer", "old", ChatPhase.FINAL_ANSWER), message("second", "new"))
        val timeline = activityTimeline(messages, listOf(step("a", "first", "old"), step("b", "second", "new", ActivityState.RUNNING)), true)
        assertFalse(timeline.after.getValue("first").single().working)
        assertTrue(timeline.after.getValue("second").single().current)
        assertEquals(1, timeline.after.getValue("second").single().steps.size)
    }

    @Test fun `old anchored and legacy orphan summaries never collect at the bottom`() {
        val steps = listOf(step("old", "evicted", "old"), step("legacy", null, "older"))
        val timeline = activityTimeline(listOf(message("latest", "new")), steps, true)
        assertTrue(timeline.before.isEmpty()); assertTrue(timeline.after.isEmpty()); assertTrue(timeline.tail.isEmpty())
        assertFalse(timeline.hasRunningSteps)
    }

    @Test fun `live batch moves from tail to its message without duplication`() {
        val steps = listOf(step("command", "streaming", state = ActivityState.RUNNING))
        val early = activityTimeline(emptyList(), steps, true)
        assertEquals(1, early.tail.size); assertTrue(early.hasRunningSteps)
        val arrived = activityTimeline(listOf(message("streaming")), steps, true)
        assertEquals(1, arrived.after.getValue("streaming").size); assertTrue(arrived.tail.isEmpty())
        assertTrue(activityTimeline(emptyList(), steps.map { it.copy(state = ActivityState.COMPLETED) }, true).tail.isEmpty())
    }

    @Test fun `same message id in another turn cannot anchor an action or suppress status`() {
        val timeline = activityTimeline(listOf(message("anchor", "different")), listOf(step("command", "anchor", state = ActivityState.RUNNING)), true)
        assertTrue(timeline.after.isEmpty()); assertTrue(timeline.tail.isEmpty()); assertFalse(timeline.hasRunningSteps)
    }

    @Test fun `completed current batch stays visible until the next update or final response`() {
        val steps = listOf(step("a", "update"), step("b", "update"))
        assertTrue(activityTimeline(listOf(message("update")), steps, true).after.getValue("update").single().current)
        assertFalse(activityTimeline(listOf(message("update"), message("answer", phase = ChatPhase.FINAL_ANSWER)), steps, false).after.getValue("update").single().current)
        val legacy = activityTimeline(listOf(message("answer", phase = ChatPhase.FINAL_ANSWER)), steps.map { it.copy(afterMessageId = null) }, false)
        assertEquals(2, legacy.before.getValue("answer").single().steps.size)
        assertTrue(legacy.tail.isEmpty())
    }
}
