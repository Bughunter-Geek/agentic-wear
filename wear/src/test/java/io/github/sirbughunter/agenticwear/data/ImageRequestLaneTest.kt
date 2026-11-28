package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ImageRequestLaneTest {
    @Test fun activeTransferFinishesThenViewersAndPreviewsEachKeepTheirOrder() = runBlocking {
        val lane = ImageRequestLane()
        val finish = CompletableDeferred<Unit>()
        val visits = mutableListOf<String>()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            lane.run(viewer = false) { visits += "active"; finish.await(); visits += "finished" }
        }
        fun queue(name: String, viewer: Boolean) = launch(start = CoroutineStart.UNDISPATCHED) {
            lane.run(viewer) { visits += name }
        }
        val previews = listOf(queue("p1", false), queue("p2", false))
        val abandoned = queue("abandoned", true)
        val viewers = listOf(queue("v1", true), queue("v2", true))
        abandoned.cancelAndJoin()
        assertEquals(listOf("active"), visits)
        finish.complete(Unit)
        (listOf(owner) + previews + viewers).joinAll()
        assertEquals(listOf("active", "finished", "v1", "v2", "p1", "p2"), visits)
    }

    @Test fun cancellationAfterHandoffAndAFailedOwnerReleaseTheSlot() = runBlocking {
        val lane = ImageRequestLane()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) { lane.run(false) { awaitCancellation() } }
        var entered = false
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { lane.run(true) { entered = true } }
        val remaining = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                lane.run(false) { throw IllegalStateException("failed transfer") }
            } catch (failure: IllegalStateException) {
                assertEquals("failed transfer", failure.message)
            }
        }
        owner.cancel()
        cancelled.cancel()
        joinAll(owner, cancelled, remaining)
        assertFalse(entered)
        assertEquals("next", lane.run(true) { "next" })
    }
}
