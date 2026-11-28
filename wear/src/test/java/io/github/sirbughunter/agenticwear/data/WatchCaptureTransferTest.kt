package io.github.sirbughunter.agenticwear.data

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchCaptureTransferTest {
    @Test fun interruptedFirstPartCanBeRetriedAndSlowPartsHaveAFullReceiptWindow() = runTest {
        val capture = "same-video"
        val sent = mutableListOf<Int>()
        suspend fun part(request: String, index: Int, interrupt: Boolean = false): WatchCaptureReplies.ChunkOutcome =
            WatchCaptureReplies.awaitChunk(request, capture, index) { reply ->
                WatchCaptureReplies.sendChunkAndAwaitReply(reply, index == 1, send = {
                    sent += index
                    delay(35_000)
                    if (interrupt) throw IOException("link interrupted")
                }, fetch = {
                    delay(if (index == 0) 12_000 else 40_000)
                    val payload = JSONObject().put("requestId", request).put("captureId", capture)
                    if (index == 0) payload.put("kind", "watch.capture.ack").put("chunkIndex", 0)
                    else payload.put("kind", "watch.capture.ready").put("threadId", "test-chat").put("delivered", true)
                    WatchCaptureReplies.receive(payload)
                })
            }
        try {
            part("first-attempt", 0, interrupt = true)
            fail("An interrupted prefix cannot acknowledge delivery")
        } catch (expected: IOException) {
            assertEquals("link interrupted", expected.message)
        }
        assertTrue(part("retry-prefix", 0).ack)
        assertEquals("test-chat", part("retry-final", 1).ready?.threadId)
        assertEquals(listOf(0, 0, 1), sent)
    }

    @Test fun stalledUploadAndMissingReceiptEachHaveTheirOwnDeadline() = runTest {
        val reply = CompletableDeferred<Unit>()
        try {
            WatchCaptureReplies.sendChunkAndAwaitReply(reply, false, { awaitCancellation() }, { fail("No poll before acceptance") })
            fail("A stalled upload must end")
        } catch (expected: IOException) {
            assertEquals("Watch capture upload timed out", expected.message)
        }
        assertEquals(90_000L, currentTime)
        assertFalse(WatchCaptureReplies.sendChunkAndAwaitReply(reply, false, { delay(30_000) }, { awaitCancellation() }))
        assertEquals(135_000L, currentTime)
    }

    @Test fun pushedReceiptFinishesEvenWhenTheUploadResponseStalls() = runTest {
        val reply = CompletableDeferred<Unit>()
        val working = CompletableDeferred<Unit>()
        var cancelled = false
        val transfer = async {
            WatchCaptureReplies.sendChunkAndAwaitReply(reply, true, {
                working.complete(Unit)
                try { awaitCancellation() } finally { cancelled = true }
            }, { fail("Already acknowledged") })
        }
        working.await()
        reply.complete(Unit)
        assertTrue(transfer.await())
        assertTrue(cancelled)
    }
}
