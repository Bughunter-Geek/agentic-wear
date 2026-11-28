package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.Transcript
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertNull
import org.json.JSONObject

class TurnDeliveryOutboxTest {
    @Test fun `only the exact unresolved browser queue produces progress`() {
        val delivery = SavedTurnDelivery("req", "chat", "cipher", "fingerprint", 1)
        val submitted = io.github.sirbughunter.agenticwear.model.SubmittedTurn("req", "chat", "text", 1)
        val payload = JSONObject().put("kind", "turn.error").put("requestId", "req").put("threadId", "chat")
            .put("deliveryUncertain", true).put("browserQueueState", "sending")
        assertEquals(io.github.sirbughunter.agenticwear.model.SubmissionPhase.SENDING, browserQueueProgress(payload, delivery, submitted)?.phase)
        payload.put("browserQueueState", "queued")
        assertEquals(io.github.sirbughunter.agenticwear.model.SubmissionPhase.QUEUED, browserQueueProgress(payload, delivery, submitted)?.phase)
        payload.put("browserQueueState", "blocked"); assertNull(browserQueueProgress(payload, delivery, submitted))
        payload.put("browserQueueState", "uncertain"); assertNull(browserQueueProgress(payload, delivery, submitted))
        payload.put("browserQueueState", "queued").put("threadId", "other"); assertNull(browserQueueProgress(payload, delivery, submitted))
        payload.put("threadId", "chat").put("requestId", "other"); assertNull(browserQueueProgress(payload, delivery, submitted))
        payload.put("requestId", "req").put("deliveryUncertain", false); assertNull(browserQueueProgress(payload, delivery, submitted))
        payload.put("deliveryUncertain", true).put("deferred", true); assertNull(browserQueueProgress(payload, delivery, submitted))
        payload.put("deferred", false); assertNull(browserQueueProgress(payload, null, submitted))
    }
    @Test
    fun `matching late acceptance records delivery without returning to another selected chat`() {
        assertFalse(shouldPresentTurnReceipt("chat-open-now", "chat-sent-earlier", "chat-sent-earlier",
            false, null, null, null))
    }

    @Test
    fun `normal acceptance stays in the chat where the send began`() {
        assertTrue(shouldPresentTurnReceipt("selected", "selected", "selected",
            false, null, null, null))
    }

    @Test
    fun `new session acceptance may select the newly created session`() {
        assertTrue(shouldPresentTurnReceipt(null, null, "new-session", false,
            null, null, null))
    }

    @Test
    fun `a new review protects the draft even when the text is identical`() {
        val original = Transcript("original-draft", "Same text", "selected")
        val newer = Transcript("newer-draft", "Same text", "selected")
        assertFalse(shouldPresentTurnReceipt("selected", "selected", "selected", false,
            newer, original, null))
    }

    @Test
    fun `unmodified source draft can be dismissed by its own acceptance`() {
        val source = Transcript("source", "Submitted text", "selected")
        assertTrue(shouldPresentTurnReceipt("selected", "selected", "selected", false,
            source, source, null))
        assertFalse(shouldPresentTurnReceipt("selected", "selected", "selected", false,
            source, null, null))
    }

    @Test
    fun `revision in progress cannot be lost to an older acknowledgement`() {
        val source = Transcript("original", "Submitted text", "selected")
        assertFalse(shouldPresentTurnReceipt("selected", "selected", "selected", false,
            null, source, source))
    }

    @Test
    fun `deferred new session error only owns the accepted session`() {
        assertTrue(shouldPresentTurnReceipt("new-session", null, "new-session", true,
            null, null, null))
        assertFalse(shouldPresentTurnReceipt("other-session", null, "new-session", true,
            null, null, null))
    }

    @Test
    fun `uncertain preparation retains exact durable ciphertext and request UUID`() {
        var stored: PendingTurnDelivery? = null
        var encryptions = 0
        fun prepare() = prepareTurnDelivery(
            stored?.requestId, stored?.envelope, stored?.fingerprint, "same-prompt",
            createEnvelope = { encryptions++; "ciphertext-$it" },
            persist = { stored = it },
        )
        val first = prepare()
        // Simulate an ambiguous network exception after preparation, before ack.
        assertEquals(first, stored)
        val retry = prepare()
        assertEquals(first, retry)
        assertEquals(1, encryptions)
    }

    @Test
    fun `old encrypted request uses only read-only check while fresh delivery may submit`() = runTest {
        val original = PendingTurnDelivery("old-id", "encrypted-envelope-from-two-days-ago", "same-fingerprint")
        val reused = prepareTurnDelivery(original.requestId, original.envelope, original.fingerprint,
            "same-fingerprint", { error("Old request must never be encrypted again") },
            { error("Old request must never be replaced") })
        var checks = 0
        val recovered = dispatchPreparedTurn(reused = true,
            sendInitial = { error("Old/expired ciphertext must never go through initial send") },
            checkExisting = { checks++; reused.requestId })
        assertEquals("old-id", recovered)
        assertEquals(original, reused)
        assertEquals(1, checks)

        var firstSends = 0
        val created = dispatchPreparedTurn(reused = false,
            sendInitial = { firstSends++; "new-id" },
            checkExisting = { error("A new request must use its initial delivery") })
        assertEquals("new-id", created)
        assertEquals(1, firstSends)
    }

    @Test
    fun `edited prompt cannot replace an unacknowledged delivery`() {
        val error = runCatching {
            prepareTurnDelivery("original-id", "original-ciphertext", "original", "edited",
                createEnvelope = { error("Must not encrypt another prompt") },
                persist = { error("Must not replace pending prompt") })
        }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("edited prompt has not been sent"))
    }

    @Test
    fun `persistence failure prevents a deliverable request from escaping`() {
        val error = runCatching {
            prepareTurnDelivery(null, null, null, "prompt", { "ciphertext" }, { error("Disk failed") })
        }.exceptionOrNull()
        assertEquals("Disk failed", error?.message)
    }
}
