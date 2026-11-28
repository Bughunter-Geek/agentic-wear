package io.github.sirbughunter.agenticwear.model

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.data.shouldAcceptChatSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSnapshotMergeTest {
    @Test fun `older complete inbox fills newer latest-only preview without accepting stale controls`() {
        val full = snap(listOf("first", "middle", "latest"), at = 100)
            .copy(messages = listOf(msg("first"), msg("middle"), msg("latest", "A long final answer").copy(canControl = true)))
        val preview = snap(emptyList(), partial = true, at = 200).copy(status = SessionStatus.ACTIVE,
            messages = listOf(msg("latest", "A long").copy(truncated = true, resolved = true, canControl = false)))
        val merged = mergeChatSnapshot(preview, full)
        assertEquals(listOf("first", "middle", "latest"), ids(merged))
        assertEquals("A long final answer", merged.messages.last().text)
        assertTrue(merged.hasReadyHistory)
        assertFalse(merged.messages.last().canControl)
        assertEquals(SessionStatus.ACTIVE, merged.status)
        assertEquals(200L, merged.generatedAtMillis)
    }

    @Test fun `older complete inbox cannot certify a newer turn absent from that window`() {
        val full = snap(listOf("first", "middle"), at = 100)
        val preview = snap(listOf("middle", "brand-new"), partial = true, at = 200)
            .copy(messages = listOf(msg("middle", "mid").copy(truncated = true), msg("brand-new")))
        val merged = mergeChatSnapshot(preview, full)
        assertEquals(listOf("first", "middle", "brand-new"), ids(merged))
        assertFalse(merged.hasReadyHistory)
    }
    @Test fun `repeated inline and full deliveries never shorten known text`() {
        val text = "Keep the result honest if the hypothesis is negative. Avoid idle resource load or extra emulator creation."
        val full = snap(listOf("a")).copy(messages = listOf(msg("a", text)))
        val inline = full.copy(partial = true, messages = listOf(msg("a", text.take(42) + "\n[…continues on desktop]")))
        var stored = full
        repeat(5) {
            stored = mergeChatSnapshot(stored, inline).copy(partial = false)
            assertEquals(text, stored.messages.single().text)
            stored = mergeChatSnapshot(stored, full)
            assertEquals(text, stored.messages.single().text)
        }
    }

    @Test fun `keeping full text never restores stale permission metadata`() {
        val text = "Allow this exact operation with this longer explanation."
        val prior = msg("a", text).copy(canControl = true, resolved = false)
        val incoming = prior.copy(text = text.take(20) + "\n[…continues on desktop]", canControl = false, resolved = true)
        val result = mergeChatSnapshot(snap(emptyList()).copy(messages = listOf(prior)),
            snap(emptyList(), partial = true).copy(messages = listOf(incoming))).messages.single()
        assertEquals(text, result.text)
        assertFalse(result.canControl)
        assertTrue(result.resolved)
    }

    @Test fun `real edits and newly streamed text still replace prior text`() {
        val full = snap(listOf("a")).copy(messages = listOf(msg("a", "Old complete text")))
        val edit = full.copy(partial = true, messages = listOf(msg("a", "New correct text")))
        assertEquals("New correct text", mergeChatSnapshot(full, edit).messages.single().text)
        val clippedEdit = edit.copy(messages = listOf(msg("a", "New\n[…continues on desktop]")))
        assertEquals(clippedEdit.messages, mergeChatSnapshot(full, clippedEdit).messages)
        val shortFull = full.copy(messages = listOf(msg("a", "Short")))
        assertEquals(shortFull, mergeChatSnapshot(full, shortFull))
    }

    @Test fun `a push from another turn cannot reuse text by id alone`() {
        val full = snap(listOf("a")).copy(messages = listOf(msg("a", "Shared prefix but different turn")))
        val preview = full.copy(partial = true, messages = listOf(msg("a", "Shared prefix\n[…continues on desktop]").copy(turnId = "new-turn")))
        assertEquals(preview.messages, mergeChatSnapshot(full, preview).messages)
    }
    @Test fun `newer browser queue replaces old observation including an empty or loading queue`() {
        val prior = snap(listOf("history"), at = 100).copy(browserQueue = listOf(
            BrowserQueueItem("browser-queue:doc:1", "First", BrowserQueueState.BLOCKED)))
        val newQueue = snap(listOf("history"), at = 200).copy(browserQueue = listOf(
            BrowserQueueItem("browser-queue:doc:2", "Second", BrowserQueueState.QUEUED)))
        assertEquals(newQueue.browserQueue, mergeChatSnapshot(prior, newQueue).browserQueue)
        assertEquals(newQueue.browserQueue, mergeChatSnapshot(newQueue, prior).browserQueue)
        val emptied = mergeChatSnapshot(newQueue, snap(listOf("history"), at = 300).copy(browserQueue = emptyList()))
        assertEquals(emptyList<BrowserQueueItem>(), emptied.browserQueue)
        val loading = mergeChatSnapshot(newQueue, snap(emptyList(), at = 301).copy(historyLoading = true))
        assertEquals(newQueue.browserQueue, loading.browserQueue)
        assertEquals(listOf("history"), ids(loading))
        assertEquals(newQueue.browserQueue, mergeChatSnapshot(newQueue,
            prior.copy(partial = true)).browserQueue)
        val inline = snap(listOf("history"), partial = true, at = 201)
        assertEquals(newQueue.browserQueue, mergeChatSnapshot(newQueue, inline).browserQueue)
        assertEquals(emptyList<BrowserQueueItem>(), mergeChatSnapshot(newQueue,
            inline.copy(browserQueue = emptyList())).browserQueue)
    }

    @Test fun `browser composer row never confirms a Watch request even with matching text and identity`() {
        val original = SubmittedTurn("watch-id", "t", "same text", 1L, SubmissionPhase.UNCERTAIN)
        val snapshot = snap(emptyList(), at = 200).copy(browserQueue = listOf(
            BrowserQueueItem("browser-queue:doc:1", "same text", BrowserQueueState.SENDING, "watch-id")))
        assertEquals(original, original.reconcile(snapshot))
        assertTrue(snapshot.messages.isEmpty())
    }

    @Test fun approvalKeepsItsPlaceAndControlsRequireAFreshOffer() {
        val card = msg("permit").copy(kind = ChatMessageKind.PERMISSION, approvalId = "approval", canControl = true)
        val active = snap(emptyList()).copy(status = SessionStatus.ACTIVE, messages = listOf(msg("start"), card, msg("step")))
        val omitted = active.copy(generatedAtMillis = 2, messages = listOf(msg("start"), msg("step"), msg("next")))
        var visible = active
        for (update in listOf(omitted, omitted.copy(partial = true), omitted.copy(historyLoading = true))) {
            visible = mergeChatSnapshot(visible, update)
            assertEquals(listOf("start", "permit", "step", "next"), ids(visible))
            val cached = visible.messages[1]
            assertFalse(cached.canControl)
            assertEquals(true, cached.lastOfferedControls)
            visible = requireNotNull(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(visible)))
        }
        val reoffered = mergeChatSnapshot(visible, active.copy(generatedAtMillis = 3))
        assertEquals(card, reoffered.messages[1])
        val idleHeartbeat = omitted.copy(status = SessionStatus.IDLE, messages = listOf(msg("step").copy(phase = ChatPhase.COMMENTARY)))
        assertTrue("An idle refresh alone must not retire the card", "permit" in ids(mergeChatSnapshot(visible, idleHeartbeat)))
        val lateIdle = omitted.copy(status = SessionStatus.IDLE, messages = listOf(msg("final")))
        assertTrue("An older completion must not retire a newer approval", "permit" in ids(mergeChatSnapshot(reoffered, lateIdle)))
        val completed = lateIdle.copy(generatedAtMillis = 4)
        assertFalse("permit" in ids(mergeChatSnapshot(reoffered, completed)))
        assertFalse("permit" in ids(mergeChatSnapshot(active, omitted.copy(threadId = "another"))))
    }

    @Test fun aResolvedApprovalStaysReadOnlyWhenAPendingSnapshotArrivesLate() {
        val pending = msg("permit").copy(kind = ChatMessageKind.PERMISSION, approvalId = "approval", canControl = true)
        val active = snap(emptyList()).copy(status = SessionStatus.ACTIVE, messages = listOf(pending))
        val decided = active.copy(messages = listOf(pending.copy(resolved = true, canControl = false)))
        val stale = mergeChatSnapshot(decided, active.copy(generatedAtMillis = 2)).messages.single()
        assertTrue(stale.resolved)
        assertFalse(stale.canControl)
        val different = pending.copy(approvalId = "other-approval", turnId = "other-turn")
        assertEquals(different, mergeChatSnapshot(decided, active.copy(messages = listOf(different))).messages.single())
    }

    @Test fun t3QuestionStaysVisibleAcrossShortPushesButOnlyTheLiveOfferCanBeAnswered() {
        val before = msg("before")
        val ask = msg("terra", "Which Terra?").copy(phase = ChatPhase.COMMENTARY, resolved = true,
            questions = listOf(ChatQuestion("Which Terra?", listOf("6.1", "Other"))), questionItemId = "t3-input:one")
        val after = msg("after")
        val full = snap(emptyList()).copy(status = SessionStatus.ACTIVE, messages = listOf(before, ask, after))
        val pushed = full.copy(partial = true, generatedAtMillis = 2, messages = listOf(after))
        val retained = mergeChatSnapshot(full, pushed)
        assertEquals(listOf("before", "terra", "after"), ids(retained))
        val cached = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(retained))!!
        val loading = mergeChatSnapshot(cached, pushed.copy(historyLoading = true, generatedAtMillis = 3))
        val row = loading.messages.single { it.id == "terra" }
        assertTrue(row.showsPendingQuestion)
        assertFalse(row.needsAnswer)
        assertTrue(row.isAnsweredLocally(setOf("t3-input:one")))
        assertFalse(ChatDisplayPolicy.startsCollapsed(row, true))
        val live = mergeChatSnapshot(loading, full.copy(generatedAtMillis = 4))
        assertTrue(live.messages[1].needsAnswer)
        val answered = mergeChatSnapshot(live, full.copy(generatedAtMillis = 5,
            messages = listOf(before, ask.copy(answered = true, questionItemId = null), after)))
        assertFalse(mergeChatSnapshot(answered, full.copy(generatedAtMillis = 6)).messages[1].showsPendingQuestion)
        val replacement = ask.copy(questionItemId = "t3-input:two")
        assertTrue(mergeChatSnapshot(answered, full.copy(generatedAtMillis = 7,
            messages = listOf(before, replacement, after))).messages[1].needsAnswer)
        assertFalse(mergeChatSnapshot(loading, full.copy(generatedAtMillis = 8, messages = listOf(after)))
            .messages.any { it.showsPendingQuestion })
        assertFalse(mergeChatSnapshot(loading, pushed.copy(threadId = "another")).messages.any { it.showsPendingQuestion })
    }

    private fun msg(id: String, text: String = id) = ChatMessage(id, "turn", ChatRole.ASSISTANT, text, ChatPhase.FINAL_ANSWER)
    private fun snap(ids: List<String>, partial: Boolean = false, at: Long = 1, thread: String = "t", title: String = "T") =
        ChatSnapshot(thread, title, SessionStatus.IDLE, emptyList(), at, messages = ids.map { msg(it) }, partial = partial)
    private fun ids(s: ChatSnapshot) = s.messages.map { it.id }

    @Test
    fun `approval route survives storage but unknown routes remain unknown`() {
        val json = JSONObject().put("version", 1).put("kind", "chat.snapshot").put("threadId", "t")
            .put("status", "active").put("approvalRoute", "computer")
        val incoming = PayloadCodec.decodeChatSnapshot(json)!!
        assertEquals("computer", incoming.approvalRoute)
        assertEquals("computer", PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(incoming))!!.approvalRoute)
        assertEquals(null, PayloadCodec.decodeChatSnapshot(json.put("approvalRoute", "untrusted"))!!.approvalRoute)
        assertEquals("computer", mergeChatSnapshot(incoming, snap(emptyList(), at = incoming.generatedAtMillis - 1)).approvalRoute)
        assertEquals(null, mergeChatSnapshot(incoming, snap(emptyList(), at = incoming.generatedAtMillis)).approvalRoute)
    }

    @Test
    fun `overlap keeps current up to first shared id then appends incoming`() {
        val merged = mergeChatSnapshot(snap(listOf("a", "b", "c", "d")), snap(listOf("c", "d", "e"), partial = true, title = "New"))
        assertEquals(listOf("a", "b", "c", "d", "e"), ids(merged))
        assertEquals("New", merged.title)
    }

    @Test
    fun `no overlap appends and dedupes and caps at one hundred twenty newest`() {
        assertEquals(listOf("a", "b", "x", "y"), ids(mergeChatSnapshot(snap(listOf("a", "b")), snap(listOf("x", "y", "x"), partial = true))))
        val current = snap((1..120).map { "m$it" })
        val merged = mergeChatSnapshot(current, snap(listOf("n1", "n2"), partial = true))
        assertEquals(120, merged.messages.size)
        assertEquals(listOf("n1", "n2"), ids(merged).takeLast(2))
        assertEquals("m3", merged.messages.first().id)
    }

    @Test
    fun `non-partial or other thread replaces`() {
        val full = snap(listOf("x"))
        assertEquals(listOf("x"), ids(mergeChatSnapshot(snap(listOf("a", "b")), full)))
        assertEquals(listOf("x"), ids(mergeChatSnapshot(snap(listOf("a"), thread = "other"), snap(listOf("x"), partial = true))))
        assertEquals(listOf("x"), ids(mergeChatSnapshot(null, snap(listOf("x"), partial = true))))
    }

    @Test
    fun `partial flag decodes and same generatedAt full snapshot is accepted`() {
        val json = JSONObject().put("version", 1).put("kind", "chat.snapshot").put("threadId", "t").put("partial", true)
        assertTrue(PayloadCodec.decodeChatSnapshot(json)!!.partial)
        assertFalse(PayloadCodec.decodeChatSnapshot(json.put("partial", false))!!.partial)
        assertTrue(shouldAcceptChatSnapshot("t", null, 500, "t", null, 500))
    }

    @Test
    fun `model selection hidden for dot and cloud only`() {
        assertFalse(supportsModelSelection("dot"))
        assertFalse(supportsModelSelection("cloud"))
        assertTrue(supportsModelSelection(null))
        assertTrue(supportsModelSelection("automation"))
    }
    @Test fun `loading snapshot preserves same chat history without stale answer controls`() {
        val saved = snap(listOf("a", "b")).copy(messages = listOf(msg("a").copy(canControl = true), msg("b").copy(answered = false)))
        val loading = snap(emptyList(), at = 2).copy(historyLoading = true, status = SessionStatus.NOT_LOADED)
        val merged = mergeChatSnapshot(saved, loading)
        assertEquals(listOf("a", "b"), ids(merged))
        assertTrue(merged.historyLoading)
        assertTrue(merged.messages.all { !it.canControl && it.answered })
        assertEquals(emptyList<String>(), ids(mergeChatSnapshot(saved, loading.copy(threadId = "other"))))
        assertEquals(listOf("new"), ids(mergeChatSnapshot(merged, snap(listOf("new"), at = 3))))
        assertEquals(emptyList<String>(), ids(mergeChatSnapshot(saved, snap(emptyList(), at = 3))))
        val roundTrip = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(merged))!!
        assertTrue(roundTrip.historyLoading)
    }

    @Test fun `metadata previews cannot replace richer full text or resurrect controls`() {
        val full = snap(listOf("a"), at = 100).copy(messages = listOf(msg("a", "A complete answer").copy(canControl = true)))
        val preview = full.copy(generatedAtMillis = 200, partial = true, status = SessionStatus.ACTIVE,
            messages = listOf(full.messages.single().copy(text = "A complete", truncated = true, canControl = false, resolved = true)))
        val merged = mergeChatSnapshot(full, preview)
        assertEquals("A complete answer", merged.messages.single().text)
        assertFalse(merged.messages.single().truncated)
        assertFalse(merged.messages.single().canControl)
        assertTrue(merged.messages.single().resolved)
        assertFalse(merged.partial)
        assertEquals(SessionStatus.ACTIVE, merged.status)
    }

    @Test fun `same generation full inbox replaces preview in either delivery order`() {
        val full = snap(listOf("a", "b"), at = 100).copy(messages = listOf(msg("a", "Question"), msg("b", "A complete answer")))
        val preview = full.copy(partial = true, messages = listOf(full.messages.last().copy(text = "A complete", truncated = true)))
        val afterPreview = mergeChatSnapshot(mergeChatSnapshot(null, preview), full)
        val afterFull = mergeChatSnapshot(full, preview)
        for (stored in listOf(afterPreview, afterFull)) {
            assertEquals(full.messages, stored.messages)
            assertTrue(stored.hasReadyHistory)
        }
    }

    @Test fun `newer full inbox replaces preview including a shorter real edit`() {
        val preview = snap(listOf("a"), partial = true, at = 100)
            .copy(messages = listOf(msg("a", "Long preview that was corrected").copy(truncated = true)))
        val full = snap(listOf("a"), at = 200).copy(messages = listOf(msg("a", "Correct")))
        assertEquals(full, mergeChatSnapshot(preview, full))
        assertEquals(full, mergeChatSnapshot(full, preview))
    }

    @Test fun `older full fills only compatible previews without acknowledging newer history or controls`() {
        val preview = snap(listOf("a", "new"), partial = true, at = 200).copy(status = SessionStatus.ACTIVE,
            messages = listOf(msg("a", "Long").copy(truncated = true, resolved = true), msg("new", "New turn").copy(turnId = "new-turn")))
        val old = snap(listOf("a"), at = 100).copy(messages = listOf(msg("a", "Long complete answer").copy(canControl = true)))
        val merged = mergeChatSnapshot(preview, old)
        assertEquals(listOf("a", "new"), ids(merged))
        assertEquals("Long complete answer", merged.messages.first().text)
        assertTrue(merged.messages.first().resolved)
        assertFalse(merged.messages.first().canControl)
        assertEquals(200L, merged.generatedAtMillis)
        assertEquals(SessionStatus.ACTIVE, merged.status)
        assertTrue(merged.partial)
        assertFalse(merged.hasReadyHistory)
    }

    @Test fun `truncation metadata never merges different turns roles or rewritten prefixes`() {
        val full = snap(listOf("a"), at = 100).copy(messages = listOf(msg("a", "Old complete answer")))
        for (message in listOf(msg("a", "New"), msg("a", "Old").copy(turnId = "other"), msg("a", "Old").copy(role = ChatRole.USER))) {
            val preview = full.copy(generatedAtMillis = 200, partial = true, messages = listOf(message.copy(truncated = true)))
            assertEquals(preview.messages, mergeChatSnapshot(full, preview).messages)
        }
    }

    @Test fun `a recent full browser window keeps its proven older prefix`() {
        val full = snap(listOf("a", "b", "c"), at = 100).copy(messages = listOf(msg("a").copy(canControl=true), msg("b"),msg("c")))
        val recent = snap(listOf("b", "c", "d"), at = 200)
        val stored = mergeChatSnapshot(full,recent)
        assertEquals(listOf("a","b","c","d"),ids(stored))
        assertFalse(stored.messages.first().canControl)
        assertTrue(stored.hasReadyHistory)
    }

    @Test fun `unchanged newer heartbeat preview does not restart full history loading`() {
        val full=snap(listOf("a","b","c"),at=100)
        val preview=snap(listOf("b","c"),partial=true,at=200).copy(status=SessionStatus.ACTIVE)
        val stored=mergeChatSnapshot(full,preview)
        assertEquals(listOf("a","b","c"),ids(stored))
        assertTrue(stored.hasReadyHistory)
        assertEquals(SessionStatus.ACTIVE,stored.status)
    }

    @Test fun `a preview of an older visible window cannot remove newer cached messages`() {
        val full=snap(listOf("a","b","c"),at=100)
        val stored=mergeChatSnapshot(full,snap(listOf("b"),partial=true,at=200))
        assertEquals(listOf("a","b","c"),ids(stored))
        assertTrue(stored.hasReadyHistory)
    }

}
