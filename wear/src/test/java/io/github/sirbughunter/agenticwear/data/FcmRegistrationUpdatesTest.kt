package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FcmRegistrationUpdatesTest {
    private val pair = Pairing("relay", "pair", "fixture", "key")

    @Test fun overlapSharesOneWriteCancellationCannotReorderRotationAndLaterRepairStillRuns() = runTest {
        val updates = FcmRegistrationUpdates(CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])))
        val entered = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val first = async { updates.update(pair, "a") { entered += "a"; release.await() } }
        runCurrent()
        val duplicate = async { updates.update(pair, "a") { fail("duplicate PUT") } }
        val rotated = async { updates.update(pair, "b") { entered += "b" } }
        runCurrent()
        first.cancel()
        assertEquals(listOf("a"), entered)
        release.complete(Unit)
        duplicate.await(); rotated.await()
        updates.update(pair, "b") { entered += "repair" }
        val failure = runCatching { updates.update(pair, "c") { error("offline") } }
        assertTrue(failure.isFailure)
        updates.update(pair, "c") { entered += "retry" }
        assertEquals(listOf("a", "b", "repair", "retry"), entered)
    }
}
