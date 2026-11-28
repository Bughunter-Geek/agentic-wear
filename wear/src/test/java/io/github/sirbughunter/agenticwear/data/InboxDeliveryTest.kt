package io.github.sirbughunter.agenticwear.data

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InboxDeliveryTest {
    @Test fun `push is applied during a stalled fetch and fetched duplicate is not delivered twice`() = runTest {
        val inbox = InboxDelivery()
        val releaseFetch = CompletableDeferred<Unit>()
        val recent = RecentInboxMessages()
        var deliveries = 0
        fun deliver(id: String) { if (!recent.handled(id)) { deliveries++; recent.remember(id) } }
        val reader = async { inbox.fetchAndApply({ releaseFetch.await(); "message" }, ::deliver) }
        runCurrent()
        inbox.apply { deliver("message") }
        assertEquals(1, deliveries)
        assertFalse(reader.isCompleted)
        releaseFetch.complete(Unit); reader.await()
        assertEquals(1, deliveries)
    }

    @Test fun `HTTP readers remain serialized and cancellation releases the read slot`() = runTest {
        val inbox = InboxDelivery()
        val first = async { inbox.fetchAndApply({ awaitCancellation() }, { error("Cancelled") }) }
        runCurrent()
        var secondStarted = false
        val second = async { inbox.fetchAndApply({ secondStarted = true; 2 }, { it }) }
        runCurrent(); assertFalse(secondStarted)
        first.cancelAndJoin()
        assertEquals(2, second.await())
    }

    @Test fun `matching reply cancels a stalled poll immediately`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var pollCancelled = false
        val result = async { awaitInboxReply(reply, 35_000, {}, {
            try { awaitCancellation() } finally { pollCancelled = true }
        }) }
        runCurrent(); advanceTimeBy(200); reply.complete(Unit)
        assertTrue(result.await()); assertTrue(pollCancelled); assertEquals(200, currentTime)
    }

    @Test fun `brief DNS failure does not abandon the request before the radio recovers`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var fetches = 0
        assertTrue(awaitInboxReply(reply, 35_000, {}, {
            fetches++
            if (currentTime < 3_000) throw java.net.UnknownHostException("offline")
            reply.complete(Unit)
        }))
        assertTrue(fetches > 1); assertTrue(currentTime in 3_000..4_200)
    }

    @Test fun `deadline remains bounded when every poll stalls`() = runTest {
        assertFalse(awaitInboxReply(CompletableDeferred(), 35_000, {}, { awaitCancellation() }))
        assertEquals(35_000, currentTime)
    }

    @Test fun `persistent transport failure remains an error at the deadline`() = runTest {
        val original = IOException("offline")
        try {
            awaitInboxReply(CompletableDeferred(), 35_000, {}, { throw original })
            fail("Must report transport failure")
        } catch (actual: IOException) { assertSame(original, actual) }
        assertEquals(35_000, currentTime)
    }

    @Test fun `application or authentication error is not silently retried`() = runTest {
        val error = RelayException(401, "pairing rejected")
        try {
            awaitInboxReply(CompletableDeferred(), 35_000, {}, { throw error })
            fail("Must report authentication failure")
        } catch (actual: RelayException) { assertSame(error, actual) }
        assertEquals(0, currentTime)
    }

    @Test fun `received reply wins over a send failure before the waiter resumes`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var fetches = 0
        assertTrue(awaitInboxReply(reply, 35_000, send = {
            reply.complete(Unit)
            throw IOException("late send failure")
        }, fetch = { fetches++ }))
        assertEquals(0, fetches)
        assertEquals(0, currentTime)
    }

    @Test fun `received reply wins over a terminal fetch failure before the waiter resumes`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var fetches = 0
        assertTrue(awaitInboxReply(reply, 35_000, send = {}, fetch = {
            fetches++
            reply.complete(Unit)
            throw RelayException(401, "late poll failure")
        }))
        assertEquals(1, fetches)
        assertEquals(0, currentTime)
    }

    @Test fun `send failure without a matching reply is still reported`() = runTest {
        val failure = IOException("send failed")
        var fetches = 0
        try {
            awaitInboxReply(CompletableDeferred(), 35_000,
                send = { throw failure }, fetch = { fetches++ })
            fail("Must report send failure")
        } catch (actual: IOException) { assertPropagatedFailure(failure, actual) }
        assertEquals(0, fetches)
        assertEquals(0, currentTime)
    }

    @Test fun `caller cancellation wins even after a reply has been received`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var pollCancelled = false
        val result = async {
            awaitInboxReply(reply, 35_000, {}, {
                try { awaitCancellation() } finally { pollCancelled = true }
            })
        }
        runCurrent()
        reply.complete(Unit)
        result.cancel()
        result.join()
        assertTrue(result.isCancelled)
        assertTrue(pollCancelled)
        assertEquals(0, currentTime)
    }

    @Test fun `cancelling during send stops the sender and never starts polling`() = runTest {
        var sendCancelled = false
        var fetches = 0
        val result = async {
            awaitInboxReply(CompletableDeferred(), 35_000, send = {
                try { awaitCancellation() } finally { sendCancelled = true }
            }, fetch = { fetches++ })
        }
        runCurrent()
        result.cancelAndJoin()
        assertTrue(sendCancelled)
        assertEquals(0, fetches)
        assertEquals(0, currentTime)
    }

    @Test fun `poll cleanup failure cannot overturn a received reply`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var cleanedUp = false
        val result = async {
            awaitInboxReply(reply, 35_000, {}, {
                try { awaitCancellation() } finally {
                    cleanedUp = true
                    throw IllegalStateException("late cleanup failure")
                }
            })
        }
        runCurrent()
        reply.complete(Unit)
        assertTrue(result.await())
        assertTrue(cleanedUp)
        assertEquals(0, currentTime)
    }

    @Test fun `a rejected reply remains an error even when the poll later fails`() = runTest {
        val reply = CompletableDeferred<Unit>()
        val rejection = IllegalStateException("chat unavailable")
        try {
            awaitInboxReply(reply, 35_000, send = {
                reply.completeExceptionally(rejection)
                throw IOException("late send failure")
            }, fetch = { fail("No poll after rejection") })
            fail("Must report the correlated rejection")
        } catch (actual: IllegalStateException) { assertPropagatedFailure(rejection, actual) }
    }

    @Test fun `bounded read-aloud polling pause wakes sooner without affecting default backoff`() = runTest {
        val reply = CompletableDeferred<Unit>()
        var fetches = 0
        assertTrue(awaitInboxReply(reply, 10_000L, send = {}, fetch = {
            fetches++
            if (currentTime >= 400L) reply.complete(Unit)
        }, initialPauseMs = 60L, maxPauseMs = 150L))
        assertTrue(currentTime in 400L..550L)
        assertTrue(fetches >= 3)
    }

    private fun assertPropagatedFailure(expected: Throwable, actual: Throwable) {
        assertEquals("Failure type must be preserved", expected.javaClass, actual.javaClass)
        assertEquals("Failure message must be preserved", expected.message, actual.message)
        if (actual !== expected) {
            // Coroutine stacktrace recovery copies the throwable with the original as its cause.
            assertSame("Recovered failure must retain the original exception", expected, actual.cause)
        }
    }
}
