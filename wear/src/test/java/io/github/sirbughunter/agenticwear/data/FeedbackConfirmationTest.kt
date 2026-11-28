package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.FeedbackRating
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FeedbackConfirmationTest {
    @Test fun `matching pushed acceptance ends a stalled inbox fetch immediately`() = runTest {
        val confirmations = FeedbackConfirmation()
        var persisted: String? = null
        var fetchCancelled = false
        val waiting = async {
            confirmations.await("request", "chat", "item", FeedbackRating.LIKED,
                register = { persisted = "pending" },
                sendAndPoll = { reply -> awaitInboxReply(reply, FeedbackConfirmation.FEEDBACK_POLL_TIMEOUT_MS,
                    send = {}, fetch = {
                        try { awaitCancellation() } finally { fetchCancelled = true }
                    }) },
            )
        }
        runCurrent()
        assertEquals("pending", persisted)
        assertFalse(confirmations.accept("request", "chat", "other", FeedbackRating.LIKED) { fail("Wrong item") })
        assertFalse(confirmations.accept("request", "other-chat", "item", FeedbackRating.LIKED) { fail("Wrong chat") })
        assertFalse(confirmations.accept("request", "chat", "item", FeedbackRating.DISLIKED) { fail("Wrong rating") })
        assertFalse(waiting.isCompleted)
        assertTrue(confirmations.accept("request", "chat", "item", FeedbackRating.LIKED) { persisted = "accepted" })
        waiting.await()
        assertEquals("accepted", persisted)
        assertTrue(fetchCancelled)
        assertEquals(0L, currentTime)
    }

    @Test fun `34 second deadline includes blocked send network setup and inbox mutex waits`() = runTest {
        val confirmations = FeedbackConfirmation()
        val waiting = async {
            runCatching {
                confirmations.await("request", "chat", "item", FeedbackRating.LIKED,
                    register = {}, sendAndPoll = { awaitCancellation() })
            }.exceptionOrNull()
        }
        runCurrent()
        advanceTimeBy(33_999)
        runCurrent()
        assertFalse(waiting.isCompleted)
        advanceTimeBy(1)
        val error = waiting.await()
        assertEquals(FeedbackConfirmation.FEEDBACK_UNCONFIRMED_MESSAGE, error?.message)
        assertEquals(34_000L, currentTime)
    }

    @Test fun `correlated rejection beats a blocked fetch with its real error`() = runTest {
        val confirmations = FeedbackConfirmation()
        val waiting = async {
            runCatching {
                confirmations.await("request", "chat", "item", FeedbackRating.DISLIKED,
                    register = {}, sendAndPoll = { reply -> awaitInboxReply(reply, 33_500, {}, { awaitCancellation() }) })
            }.exceptionOrNull()
        }
        runCurrent()
        assertFalse(confirmations.reject("wrong-id", "chat", "wrong", { fail("Wrong request") }))
        assertFalse(confirmations.reject("request", "wrong-chat", "wrong", { fail("Wrong chat") }))
        assertTrue(confirmations.reject("request", "chat", "Upstream rejected this rating", {}))
        assertEquals("Upstream rejected this rating", waiting.await()?.message)
        assertEquals(0L, currentTime)
    }

    @Test fun `caller cancellation releases ownership and stops pending network work`() = runTest {
        val confirmations = FeedbackConfirmation()
        var cancelled = false
        val waiting = async {
            confirmations.await("first", "chat", "item", FeedbackRating.LIKED,
                register = {}, sendAndPoll = {
                    try { awaitCancellation() } finally { cancelled = true }
                })
        }
        runCurrent()
        waiting.cancelAndJoin()
        assertTrue(cancelled)
        confirmations.await("second", "chat", "item", FeedbackRating.LIKED,
            register = {}, sendAndPoll = { true })
        assertEquals(0L, currentTime)
    }

    @Test fun `late authenticated acceptance may be persisted after the waiter timed out`() = runTest {
        val confirmations = FeedbackConfirmation()
        var persisted: String? = null
        val waiting = async {
            runCatching {
                confirmations.await("late", "chat", "item", FeedbackRating.LIKED,
                    register = { persisted = "pending" }, sendAndPoll = { awaitCancellation() })
            }.exceptionOrNull()
        }
        assertEquals(FeedbackConfirmation.FEEDBACK_UNCONFIRMED_MESSAGE, waiting.await()?.message)
        assertEquals("pending", persisted)
        assertTrue(confirmations.accept("late", "chat", "item", FeedbackRating.LIKED) { persisted = "accepted" })
        assertEquals("accepted", persisted)
    }
}
