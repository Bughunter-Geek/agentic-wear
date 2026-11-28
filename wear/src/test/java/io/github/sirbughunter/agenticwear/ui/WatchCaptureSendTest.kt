package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.WatchCaptureReplies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchCaptureSendTest {
    @Test fun cancelDuringFirstPartStopsTransportAndBlocksFinalDispatch() = runTest {
        val attempt = WatchCaptureSend("Test chat")
        var closed = false
        val sent = mutableListOf<Int>()
        attempt.start(this) {
            for (part in 1..3) {
                WatchCaptureReplies.sendChunkAndAwaitReply(CompletableDeferred(), part == 3, send = {
                    attempt.beforeSendPart(part == 3)
                    sent += part
                    try { awaitCancellation() } finally { closed = true }
                }, fetch = { fail("Upload never finished") })
            }
        }
        runCurrent()
        assertFalse(attempt.cancel())
        runCurrent()
        assertEquals(listOf(1), sent)
        assertTrue(closed)
        assertThrows(CancellationException::class.java) { attempt.beforeSendPart(true) }
    }

    @Test fun cancelWhileFinalConfirmationIsPendingStopsWaitingAndPreservesUncertainty() = runTest {
        val attempt = WatchCaptureSend("Chosen chat")
        var pollCancelled = false
        attempt.start(this) {
            WatchCaptureReplies.sendChunkAndAwaitReply(CompletableDeferred(), true, send = {
                attempt.beforeSendPart(true)
            }, fetch = {
                try { awaitCancellation() } finally { pollCancelled = true }
            })
        }
        runCurrent()
        assertTrue(attempt.cancel())
        runCurrent()
        assertTrue(pollCancelled)
        assertTrue(attempt.cancel())
        assertEquals("Chosen chat", attempt.destination)
    }

    @Test fun cancelBeforeTheFirstWriteAlsoBlocksASinglePartCapture() {
        val attempt = WatchCaptureSend("Mac only")
        assertFalse(attempt.cancel())
        assertThrows(CancellationException::class.java) { attempt.beforeSendPart(true) }
    }
}
