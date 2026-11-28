package io.github.sirbughunter.agenticwear.data

import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.model.*
import io.github.sirbughunter.agenticwear.model.SessionStatus
import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatReadCoordinatorTest {
    @Test fun `DNS failure remains visible then its late correlated full history recovers during a newer refresh`() = runTest {
        val fixture = Fixture()
        val failed = async {
            runCatching {
                fixture.reads.read(fixture.preferences, "read", "chat", {}, {
                    throw java.net.UnknownHostException("DNS unavailable")
                })
            }
        }
        runCurrent()
        advanceTimeBy(SESSION_LIST_REFRESH_TIMEOUT_MS)
        runCurrent()
        assertTrue(failed.await().exceptionOrNull() is java.net.UnknownHostException)
        assertEquals("DNS unavailable", fixture.preferences.lastError)
        assertTrue(fixture.preferences.isChatOpeningError("chat", "DNS unavailable"))
        fixture.reads.refresh(fixture.preferences, "background", "chat", currentTime) { }
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = System.currentTimeMillis() + 1_000L))
        assertTrue(fixture.preferences.chatSnapshot!!.hasReadyHistory)
        assertNull(fixture.preferences.lastError)
        assertEquals("background", fixture.preferences.pendingChatRequestId)
    }
    @Test fun `background refresh cannot replace a foreground read after five seconds`() = runTest {
        val fixture = Fixture()
        val receiver = AppPreferences(fixture.memory.value)
        var pollCancelled = false
        val result = async {
            fixture.reads.read(fixture.preferences, "foreground", "chat", {}, {
                try { awaitCancellation() } finally { pollCancelled = true }
            })
        }
        runCurrent()
        advanceTimeBy(6_000)
        var refreshSent = false
        fixture.reads.refresh(receiver, "background", "chat", currentTime) { refreshSent = true }
        assertFalse(refreshSent)
        assertEquals("foreground", fixture.preferences.pendingChatRequestId)
        fixture.reads.receiveSnapshot(receiver, snapshot("foreground"))
        assertEquals("foreground", result.await()?.requestId)
        assertTrue(pollCancelled)
        assertNull(fixture.preferences.pendingChatRequestId)
        assertEquals(6_000, currentTime)
    }

    @Test fun `foreground ownership lasts until the ready waiter has resumed`() = runTest {
        val fixture = Fixture()
        val result = async { fixture.reads.read(fixture.preferences, "one", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("one"))
        assertFalse(result.isCompleted)
        var sends = 0
        fixture.reads.refresh(fixture.preferences, "too-early", "chat", 6_000) { sends++ }
        assertEquals(0, sends)
        assertEquals("one", result.await()?.requestId)
        fixture.reads.refresh(fixture.preferences, "next", "chat", 6_000) { sends++ }
        assertEquals(1, sends)
        assertEquals("next", fixture.preferences.pendingChatRequestId)
    }

    @Test fun `supersession cancels the old poll and its late cleanup preserves the new read`() = runTest {
        val fixture = Fixture()
        val cancelling = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val old = async {
            fixture.reads.read(fixture.preferences, "old", "chat", {}, {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) {
                        cancelling.complete(Unit)
                        releaseCleanup.await()
                    }
                }
            })
        }
        runCurrent()
        val latest = async { fixture.reads.read(fixture.preferences, "latest", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        assertTrue(cancelling.isCompleted)
        assertEquals("latest", fixture.preferences.pendingChatRequestId)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("old"))
        fixture.reads.receiveError(fixture.preferences, "old", "chat", "stale error")
        assertFalse(latest.isCompleted)
        assertNull(fixture.preferences.chatSnapshot)
        assertNull(fixture.preferences.lastError)
        releaseCleanup.complete(Unit)
        old.join()
        assertTrue(old.isCancelled)
        assertEquals("latest", fixture.preferences.pendingChatRequestId)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("latest"))
        assertEquals("latest", latest.await()?.requestId)
        assertEquals(0, currentTime)
    }

    @Test fun `supersession before poller dispatch prevents the old send`() = runTest {
        val fixture = Fixture()
        val sent = mutableListOf<String>()
        val old = async {
            fixture.reads.read(fixture.preferences, "old", "chat", { sent.add("old") }, { awaitCancellation() })
        }
        val latest = async {
            fixture.reads.read(fixture.preferences, "latest", "chat", { sent.add("latest") }, { awaitCancellation() })
        }
        runCurrent()
        assertTrue(old.isCancelled)
        assertEquals(listOf("latest"), sent)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("latest"))
        assertEquals("latest", latest.await()?.requestId)
    }

    @Test fun `foreground supersession stops obsolete send but lets the background caller continue`() = runTest {
        val fixture = Fixture()
        var sendCancelled = false
        var nextLoopStep = false
        val background = async {
            fixture.reads.refresh(fixture.preferences, "background", "chat", 0) {
                try { awaitCancellation() } finally { sendCancelled = true }
            }
            nextLoopStep = true
        }
        runCurrent()
        val foreground = async {
            fixture.reads.read(fixture.preferences, "foreground", "chat", {}, { awaitCancellation() })
        }
        runCurrent()
        background.await()
        assertFalse(background.isCancelled)
        assertTrue(sendCancelled)
        assertTrue(nextLoopStep)
        assertEquals("foreground", fixture.preferences.pendingChatRequestId)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("foreground"))
        assertNotNull(foreground.await())
    }

    @Test fun `external cancellation of the background caller still stops its loop`() = runTest {
        val fixture = Fixture()
        var sendCancelled = false
        var nextLoopStep = false
        val background = async {
            fixture.reads.refresh(fixture.preferences, "background", "chat", 0) {
                try { awaitCancellation() } finally { sendCancelled = true }
            }
            nextLoopStep = true
        }
        runCurrent()
        background.cancelAndJoin()
        assertTrue(background.isCancelled)
        assertTrue(sendCancelled)
        assertFalse(nextLoopStep)
        assertNull(fixture.preferences.pendingChatRequestId)
    }

    @Test fun `external cancellation racing internal supersession is not swallowed`() = runTest {
        val fixture = Fixture()
        val cleanupStarted = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        var nextLoopStep = false
        val background = async {
            fixture.reads.refresh(fixture.preferences, "background", "chat", 0) {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) {
                        cleanupStarted.complete(Unit)
                        finishCleanup.await()
                    }
                }
            }
            nextLoopStep = true
        }
        runCurrent()
        val foreground = async {
            fixture.reads.read(fixture.preferences, "foreground", "chat", {}, { awaitCancellation() })
        }
        runCurrent()
        assertTrue(cleanupStarted.isCompleted)
        background.cancel()
        finishCleanup.complete(Unit)
        background.join()
        assertTrue(background.isCancelled)
        assertFalse(nextLoopStep)
        assertEquals("foreground", fixture.preferences.pendingChatRequestId)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("foreground"))
        assertNotNull(foreground.await())
    }

    @Test fun `loading acknowledgement waits for ready history and respects thread correlation`() = runTest {
        val fixture = Fixture()
        val result = async { fixture.reads.read(fixture.preferences, "read", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read").copy(threadId = "another-chat"))
        fixture.reads.receiveError(fixture.preferences, "read", "another-chat", "wrong thread")
        assertNull(fixture.preferences.lastReadyChatRequestId)
        assertNull(fixture.preferences.lastError)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", loading = true))
        runCurrent()
        assertFalse(result.isCompleted)
        assertEquals("read", fixture.preferences.pendingChatRequestId)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 200))
        assertFalse(result.await()!!.historyLoading)
        assertNull(fixture.preferences.pendingChatRequestId)
    }

    @Test fun `older correlated acknowledgement preserves newer ready content`() = runTest {
        val fixture = Fixture()
        val result = async { fixture.reads.read(fixture.preferences, "read", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 200).copy(title = "Newer"))
        runCurrent()
        assertFalse(result.isCompleted)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = 100, loading = true))
        val ready = result.await()!!
        assertEquals("Newer", ready.title)
        assertEquals(200, ready.generatedAtMillis)
        assertFalse(ready.historyLoading)
        assertEquals("read", fixture.preferences.lastReadyChatRequestId)
    }

    @Test fun `picker refresh retains capabilities through correlated persisted chat read`() = runTest {
        val fixture = Fixture()
        val now = 1_800_000_000_000L
        val originalScope = CloudPickerScope("chat", "chatgpt.com", null,
            "00000000-0000-4000-8000-000000000001", "Fixture model")
        val oldEffort = CloudEffortChoice("high", "High", 1)
        val currentEffort = oldEffort.copy(index = 3)
        val originalCapabilities = CloudCapabilities(CloudCapabilityRef("revision-1", originalScope),
            now - 60_000, now - 60_000, now - 60_000, true, true,
            listOf("Fixture model"), listOf(oldEffort))
        val freshCapabilities = originalCapabilities.copy(
            ref = CloudCapabilityRef("revision-2", originalScope.copy(sourceId = "00000000-0000-4000-8000-000000000002")),
            observedAt = now, modelsObservedAt = now, effortsObservedAt = now,
            efforts = listOf(currentEffort))
        val requested = CloudSelectionRequest("chat", originalCapabilities.ref, "Fixture model", oldEffort)
        val stale = CloudModelInfo("Fixture model", originalCapabilities.models, 1, "High", emptyList(), originalCapabilities)
        val fresh = CloudModelInfo("Fixture model", freshCapabilities.models, 3, "High", emptyList(), freshCapabilities)
        val draft = Transcript("draft", "Keep this exact draft", "chat")
        fixture.preferences.transcript = draft

        val prepared = async {
            prepareCloudSelection(stale, requested, "chat", { now }) { exactThreadId ->
                assertEquals("chat", exactThreadId)
                fixture.reads.read(fixture.preferences, "picker-refresh", exactThreadId,
                    send = {}, fetch = { awaitCancellation() })?.cloud
            }
        }
        runCurrent()
        assertFalse(prepared.isCompleted)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("picker-refresh", now).copy(cloud = fresh))
        val verified = prepared.await()

        assertEquals(freshCapabilities, AppPreferences(fixture.memory.value).chatSnapshot?.cloud?.capabilities)
        assertEquals(freshCapabilities.ref, verified.capability)
        assertEquals(currentEffort, verified.effort)
        assertEquals("Fixture model", verified.model)
        assertEquals(oldEffort, requested.effort)
        assertEquals(draft, fixture.preferences.transcript)
    }

    @Test fun `matching error ends the read and cancels polling`() = runTest {
        val fixture = Fixture()
        var cancelled = false
        val result = async {
            runCatching {
                fixture.reads.read(fixture.preferences, "read", "chat", {}, {
                    try { awaitCancellation() } finally { cancelled = true }
                })
            }
        }
        runCurrent()
        fixture.reads.receiveError(fixture.preferences, "read", "chat", "missing history")
        assertEquals("missing history", result.await().exceptionOrNull()?.message)
        assertTrue(cancelled)
        assertNull(fixture.preferences.pendingChatRequestId)
        assertEquals("missing history", fixture.preferences.lastError)
    }

    @Test fun `deadline releases foreground ownership so a later refresh can proceed`() = runTest {
        val fixture = Fixture()
        var cancelled = false
        val result = async {
            fixture.reads.read(fixture.preferences, "read", "chat", {}, {
                try { awaitCancellation() } finally { cancelled = true }
            })
        }
        runCurrent()
        advanceTimeBy(SESSION_LIST_REFRESH_TIMEOUT_MS)
        runCurrent()
        assertNull(result.await())
        assertTrue(cancelled)
        assertNull(fixture.preferences.pendingChatRequestId)
        var sent = false
        fixture.reads.refresh(fixture.preferences, "next", "chat", currentTime) { sent = true }
        assertTrue(sent)
        assertEquals("next", fixture.preferences.pendingChatRequestId)
    }

    @Test fun `clearing chat state cancels an active sender and releases its pending read`() = runTest {
        val fixture = Fixture()
        var cancelled = false
        val result = async {
            fixture.reads.read(fixture.preferences, "read", "chat", {
                try { awaitCancellation() } finally { cancelled = true }
            }, { fail("No polling before send completes") })
        }
        runCurrent()
        fixture.reads.clear(fixture.preferences)
        result.join()
        assertTrue(result.isCancelled)
        assertTrue(cancelled)
        assertNull(fixture.preferences.pendingChatRequestId)
        assertNull(fixture.preferences.chatSnapshot)
    }

    @Test fun `another chat's newer timestamp cannot reject this chat's matching reply`() = runTest {
        val fixture = Fixture()
        fixture.preferences.chatSnapshot = snapshot(null, at = 500).copy(threadId = "previous-chat")
        val result = async { fixture.reads.read(fixture.preferences, "read", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = 100))
        assertEquals("chat", result.await()?.threadId)
        assertEquals(100L, fixture.preferences.chatSnapshot?.generatedAtMillis)
        assertNull(fixture.preferences.pendingChatRequestId)
    }

    @Test fun `native push displays while DNS fails but only full history completes the read`() = runTest {
        val fixture = Fixture()
        var failedPolls = 0
        val result = async {
            fixture.reads.read(fixture.preferences, "read", "chat", {}, {
                failedPolls++; throw java.net.UnknownHostException("fixture")
            })
        }
        runCurrent(); advanceTimeBy(1000); runCurrent()
        assertTrue(failedPolls > 1)
        val preview = checkNotNull(PayloadCodec.decodeChatSnapshot(org.json.JSONObject("""
            {"version":1,"kind":"chat.snapshot","requestId":"read","threadId":"chat","title":"Chat",
             "status":"idle","generatedAt":100,"partial":true,"paragraphs":[],"messages":[
             {"id":"native-answer","turnId":"turn","role":"assistant","kind":"message","phase":"final_answer",
              "text":"Visible from push","canControl":false,"resolved":true}]}
        """)))
        fixture.reads.receiveSnapshot(fixture.preferences, preview)
        runCurrent()
        assertFalse(result.isCompleted)
        assertEquals("Visible from push", fixture.preferences.chatSnapshot?.messages?.single()?.text)
        assertTrue(fixture.preferences.chatSnapshot!!.partial)
        assertNull(fixture.preferences.lastReadyChatRequestId)
        assertEquals("read", fixture.preferences.pendingChatRequestId)
        assertEquals(1000L, currentTime)
        val full = preview.copy(partial = false, messages = listOf(preview.messages.single().copy(text = "Complete history from inbox")))
        fixture.reads.receiveSnapshot(fixture.preferences, full)
        assertEquals("Complete history from inbox", result.await()?.messages?.single()?.text)
        assertFalse(fixture.preferences.chatSnapshot!!.partial)
    }

    @Test fun `late complete history recovers only its owned opening error`() = runTest {
        val fixture = Fixture()
        fixture.preferences.pendingChatRequestId = "read"
        fixture.reads.receiveError(fixture.preferences, "read", "chat", "Opening failed", 150)
        assertEquals("Opening failed", fixture.preferences.lastError)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 160).copy(partial = true))
        assertEquals("Opening failed", fixture.preferences.lastError)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 170))
        assertNull(fixture.preferences.lastError)
        assertTrue(fixture.preferences.chatSnapshot!!.hasReadyHistory)
    }

    @Test fun `late history never clears a subsequent send or feedback error even with identical text`() {
        val fixture = Fixture()
        fixture.preferences.pendingChatRequestId = "read"
        fixture.reads.receiveError(fixture.preferences, "read", "chat", "Same error", 150)
        // Every non-opening writer revokes ownership, including another preferences instance.
        val feedbackWriter = AppPreferences(fixture.memory.value)
        feedbackWriter.lastError = "Same error"
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 170))
        assertEquals("Same error", fixture.preferences.lastError)
    }

    @Test fun `older and other chat payloads cannot clear a failed open`() {
        val fixture = Fixture()
        fixture.preferences.pendingChatRequestId = "read"
        fixture.reads.receiveError(fixture.preferences, "read", "chat", "Opening failed", 150)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 140))
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 170).copy(threadId = "other"))
        assertEquals("Opening failed", fixture.preferences.lastError)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = 150))
        assertNull(fixture.preferences.lastError)
    }

    @Test fun `a partial acknowledgement cannot reuse cached full history from an older request`() = runTest {
        val fixture = Fixture()
        fixture.preferences.chatSnapshot = snapshot(null, at = 100)
        val result = async { fixture.reads.read(fixture.preferences, "read", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = 200).copy(partial = true))
        runCurrent()
        assertFalse(result.isCompleted)
        assertNull(fixture.preferences.lastReadyChatRequestId)
        val cached = AppPreferences(fixture.memory.value).chatSnapshot!!
        assertTrue(cached.partial)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = 200))
        assertTrue(result.await()!!.hasReadyHistory)
    }

    @Test fun `stale correlated full cannot mark a newer partial generation ready`() = runTest {
        val fixture = Fixture()
        val result = async { fixture.reads.read(fixture.preferences, "read", "chat", {}, { awaitCancellation() }) }
        runCurrent()
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 200).copy(partial = true))
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot("read", at = 100))
        runCurrent()
        assertFalse(result.isCompleted)
        assertTrue(fixture.preferences.chatSnapshot!!.partial)
        fixture.reads.receiveSnapshot(fixture.preferences, snapshot(null, at = 200))
        assertTrue(result.await()!!.hasReadyHistory)
    }

    @Test fun `running event host time survives preferences restoration`() {
        val fixture = Fixture()
        val now = System.currentTimeMillis()
        fixture.preferences.changeSubmittedTurns { listOf(io.github.sirbughunter.agenticwear.model.SubmittedTurn(
            "send", "chat", "Original draft", now).progress(
            io.github.sirbughunter.agenticwear.model.SubmissionPhase.RUNNING, turn = "turn", observedAtMillis = now + 10)) }
        val restored = AppPreferences(fixture.memory.value).submittedTurns.single()
        assertEquals(now + 10, restored.statusObservedAtMillis)
        assertEquals("Original draft", restored.text)
    }

    @Test fun `canonical history frees its exact pending ciphertext without dropping a newer draft or selection`() {
        val f = Fixture(); val p = f.preferences
        val draft = Transcript("new-draft", "Different text", "other")
        p.transcript = draft; p.selectedThreadId = "other"
        p.changeSubmittedTurns { listOf(SubmittedTurn("send", "chat", "Hello", System.currentTimeMillis(), SubmissionPhase.UNCERTAIN)) }
        p.savePendingTurnDelivery(PendingTurnDelivery("send", "encrypted", "fingerprint"))
        val message = ChatMessage("native", "turn", ChatRole.USER, "Hello", ChatPhase.UNKNOWN, watchRequestId = "send")
        assertEquals("send", p.reconcileTurnDelivery(snapshot(null).copy(status = SessionStatus.IDLE, messages = listOf(message))))
        assertNull(p.pendingTurnRequestId); assertNull(p.pendingTurnEnvelope); assertNull(p.pendingTurnFingerprint)
        assertEquals("send", p.lastAcceptedTurnRequestId); assertEquals("chat", p.lastAcceptedThreadId)
        assertEquals(SubmissionPhase.ACCEPTED, p.submittedTurns.single().phase)
        assertEquals("other", p.selectedThreadId); assertEquals(draft, p.transcript)
    }
    @Test fun `identical text or another chat cannot confirm an uncertain request`() {
        val p = Fixture().preferences
        p.changeSubmittedTurns { listOf(SubmittedTurn("send", "chat", "Hello", System.currentTimeMillis(), SubmissionPhase.UNCERTAIN)) }
        p.savePendingTurnDelivery(PendingTurnDelivery("send", "encrypted", "fingerprint"))
        val message = ChatMessage("native", "turn", ChatRole.USER, "Hello", ChatPhase.UNKNOWN)
        assertNull(p.reconcileTurnDelivery(snapshot(null).copy(messages = listOf(message))))
        assertNull(p.reconcileTurnDelivery(snapshot(null).copy(threadId = "other", messages = listOf(message.copy(watchRequestId = "send")))))
        assertEquals("send", p.pendingTurnRequestId)
    }
    @Test fun `a parked request reconciles without clearing the active delivery in another chat`() {
        val p = Fixture().preferences
        p.changeSubmittedTurns { listOf(SubmittedTurn("send", "chat", "Hello", System.currentTimeMillis(), SubmissionPhase.UNCERTAIN)) }
        p.savePendingTurnDelivery(PendingTurnDelivery("send", "encrypted", "fingerprint"))
        assertTrue(p.selectPendingTurnDelivery("other") { false })
        p.changeSubmittedTurns { it + SubmittedTurn("other-send", "other", "New text", System.currentTimeMillis()) }
        p.savePendingTurnDelivery(PendingTurnDelivery("other-send", "other-encrypted", "other-fingerprint"))
        val message = ChatMessage("native", "turn", ChatRole.USER, "Hello", ChatPhase.UNKNOWN, watchRequestId = "send")
        assertNull(p.reconcileTurnDelivery(snapshot(null).copy(messages = listOf(message))))
        assertEquals("other-send", p.pendingTurnRequestId)
        assertTrue(p.selectPendingTurnDelivery("chat") { false }); assertNull(p.pendingTurnRequestId)
    }

    @Test fun `different prompts in one chat preserve every uncertain ciphertext and identical retry restores its identity after restart`() {
        val f = Fixture(); val p = f.preferences
        val now = System.currentTimeMillis()
        p.changeSubmittedTurns { listOf(SubmittedTurn("first", "chat", "First", now, SubmissionPhase.UNCERTAIN)) }
        p.savePendingTurnDelivery(PendingTurnDelivery("first", "encrypted-first", "hash-first"))
        assertTrue(p.selectPendingTurnDelivery("chat", { false }, "hash-second"))
        assertNull(p.pendingTurnRequestId)
        p.changeSubmittedTurns { it + SubmittedTurn("second", "chat", "Second", now + 1, SubmissionPhase.UNCERTAIN) }
        p.savePendingTurnDelivery(PendingTurnDelivery("second", "encrypted-second", "hash-second"))
        val restored = AppPreferences(f.memory.value)
        assertTrue(restored.selectPendingTurnDelivery("chat", { false }, "hash-third"))
        assertNull(restored.pendingTurnRequestId)
        assertTrue(restored.selectPendingTurnDelivery("chat", { false }, "hash-first"))
        assertEquals("first", restored.pendingTurnRequestId); assertEquals("encrypted-first", restored.pendingTurnEnvelope)
        assertTrue(restored.selectPendingTurnDelivery("chat", { false }, "hash-second"))
        assertEquals("second", restored.pendingTurnRequestId); assertEquals("encrypted-second", restored.pendingTurnEnvelope)
    }
    @Test fun `a different prompt waits for an actively checked receipt and preserves the current ciphertext`() {
        val p = Fixture().preferences
        p.changeSubmittedTurns { listOf(SubmittedTurn("active", "chat", "First", System.currentTimeMillis())) }
        p.savePendingTurnDelivery(PendingTurnDelivery("active", "encrypted", "original"))
        assertFalse(p.selectPendingTurnDelivery("chat", { true }, "different"))
        assertEquals("active", p.pendingTurnRequestId); assertEquals("encrypted", p.pendingTurnEnvelope)
    }
    @Test fun `legacy per-chat parked delivery migrates without another send or identity change`() {
        val f = Fixture(); val p = f.preferences
        f.memory.value.edit().putString("parked_turn_deliveries", """{"chat":{"id":"legacy","envelope":"exact-original","fingerprint":"legacy-hash"}}""").commit()
        assertTrue(p.selectPendingTurnDelivery("chat", { false }, "different-hash")); assertNull(p.pendingTurnRequestId)
        assertTrue(p.selectPendingTurnDelivery("chat", { false }, "legacy-hash"))
        assertEquals("legacy", p.pendingTurnRequestId); assertEquals("exact-original", p.pendingTurnEnvelope)
    }

    @Test fun storedHistoryIsSharedAcrossReadersAndTracksTheExactPersistedRevision() {
        val fixture = Fixture()
        val writer = fixture.preferences
        val reader = AppPreferences(fixture.memory.value)
        writer.selectedThreadId = "chat"
        val source = snapshot(null).copy(title = "First")
        fixture.reads.receiveSnapshot(writer, source)
        val initial = reader.chatSnapshot!!
        assertEquals(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(source)), initial)
        assertSame(initial, writer.chatSnapshot)
        fixture.reads.receiveSnapshot(writer, source.copy(title = "Renamed", generatedAtMillis = 200))
        assertEquals("Renamed", reader.chatSnapshot!!.title)
        assertNotSame(initial, reader.chatSnapshot)
        // A preference written by an older app or restored directly still wins over a warmed value.
        fixture.memory.value.edit().putString("chat_snapshot", PayloadCodec.chatSnapshotToJson(source.copy(threadId = "other"))).apply()
        assertEquals("other", reader.chatSnapshot!!.threadId)
        fixture.memory.value.edit().putString("chat_snapshot", "invalid").apply()
        assertNull(reader.chatSnapshot)
        writer.chatSnapshot = null
        assertNull(reader.chatSnapshot)
    }

    private class Fixture {
        val memory = ChatReadPreferences()
        val preferences = AppPreferences(memory.value).apply { selectedThreadId = "chat" }
        val reads = ChatReadCoordinator()
    }

    private fun snapshot(requestId: String?, at: Long = 100, loading: Boolean = false) =
        ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), at,
            requestId = requestId, historyLoading = loading)
}

/** Real AppPreferences serialization over a small in-memory SharedPreferences contract. */
private class ChatReadPreferences {
    private val strings = mutableMapOf<String, String?>()
    val value: SharedPreferences = proxy(SharedPreferences::class.java) { method, args ->
        when (method) {
            "getString" -> synchronized(strings) { if (strings.containsKey(args[0])) strings[args[0]] else args[1] }
            "edit" -> editor()
            else -> error("Unexpected preferences operation: $method")
        }
    }

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, String?>()
        lateinit var editor: SharedPreferences.Editor
        editor = proxy(SharedPreferences.Editor::class.java) { method, args ->
            when (method) {
                "putString" -> { changes[args[0] as String] = args[1] as String?; editor }
                "remove" -> { changes[args[0] as String] = null; editor }
                "apply", "commit" -> {
                    synchronized(strings) { strings.putAll(changes) }
                    if (method == "commit") true else null
                }
                else -> error("Unexpected editor operation: $method")
            }
        }
        return editor
    }

    private fun <T : Any> proxy(type: Class<T>, invoke: (String, Array<out Any?>) -> Any?): T =
        checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            invoke(method.name, args ?: emptyArray())
        }))
}
