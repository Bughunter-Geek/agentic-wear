package io.github.sirbughunter.agenticwear.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeCallReadinessTest {
    private data class Catalog(val native: Boolean = true, val ready: Boolean = false)

    @Test fun aRecentDotRetryWaitsForObservedReadiness() = runTest {
        var probes = 0
        var waiting = 0
        val result = awaitNativeCallReadiness(Catalog(), true, { it.native }, { it.ready },
            { Catalog(ready = ++probes == 7) }, { waiting++ })
        assertTrue(result.ready)
        assertEquals(7, probes)
        assertEquals(1, waiting)
        assertEquals(10_500L, currentTime)
    }

    @Test fun readyOrUnrelatedCallsDoNotWaitOrProbe() = runTest {
        for ((catalog, recent) in listOf(Catalog(ready = true) to true, Catalog(native = false) to true, Catalog(ready = true) to false, Catalog(native = false) to false)) {
            assertEquals(catalog, awaitNativeCallReadiness(catalog, recent, { it.native }, { it.ready },
                { error("Unexpected probe") }, { error("Unexpected wait") }))
        }
    }

    @Test fun aMissingReplyHasABoundedWaitAndCannotClaimReady() = runTest {
        val result = awaitNativeCallReadiness(Catalog(), true, { it.native }, { it.ready },
            { awaitCancellation() }, {})
        assertFalse(result.ready)
        assertEquals(12_000L, currentTime)
    }

    @Test fun failedStartupWithoutRecentSuccessfulCallStillChecksFreshReadiness() = runTest {
        var probes = 0
        var waiting = 0
        val result = awaitNativeCallReadiness(Catalog(), false, { it.native }, { it.ready },
            { Catalog(ready = ++probes == 2) }, { waiting++ })
        assertTrue(result.ready)
        assertEquals(2, probes)
        assertEquals(1, waiting)
        assertEquals(3000L, currentTime)
    }

    @Test fun unavailableFirstAttemptStopsAfterEightSecondsWithoutClaimingReady() = runTest {
        var probes = 0
        val result = awaitNativeCallReadiness(Catalog(), false, { it.native }, { it.ready },
            { probes++; Catalog() }, {})
        assertFalse(result.ready)
        assertEquals(5, probes)
        assertEquals(8000L, currentTime)
    }

    @Test fun readinessFailuresExplainTheObservedCauseWithoutBlamingTheRelay() {
        assertTrue(nativeDotUnavailableMessage("previous-call-closing").contains("previous call"))
        val peerMessage = nativeDotUnavailableMessage("browser-peer-present")
        assertTrue(peerMessage.contains("not released a voice connection"))
        assertTrue(peerMessage.contains("foreground"))
        assertTrue(nativeDotUnavailableMessage("selection-mismatch").contains("could not be verified"))
        assertTrue(nativeDotUnavailableMessage("receiver-disconnected").contains("receiver is disconnected"))
        assertTrue(nativeDotUnavailableMessage("stale-observation").contains("has not reported"))
        assertTrue(nativeDotUnavailableMessage("start-control-unavailable").contains("call control is not ready"))
        assertTrue(nativeDotUnavailableMessage("unknown").contains("No call was started"))
    }

    @Test fun cancellationCannotContinueIntoAnotherProbe() = runTest {
        var probes = 0
        var returned = false
        val job = launch {
            awaitNativeCallReadiness(Catalog(), true, { it.native }, { it.ready },
                { probes++; awaitCancellation() }, {})
            returned = true
        }
        advanceTimeBy(1600)
        job.cancelAndJoin()
        advanceUntilIdle()
        assertEquals(1, probes)
        assertFalse(returned)
    }

    @Test fun lossOfNativeTargetStopsTheReadinessWait() = runTest {
        val result = awaitNativeCallReadiness(Catalog(), true, { it.native }, { it.ready },
            { Catalog(native = false) }, {})
        assertFalse(result.native)
        assertEquals(1500L, currentTime)
    }

    @Test fun onlyRecentSameBootEndTimesQualify() {
        assertFalse(recentlyEndedNativeCall(null, 1000))
        assertFalse(recentlyEndedNativeCall(2000, 1000))
        assertFalse(recentlyEndedNativeCall(-1, 1000))
        assertTrue(recentlyEndedNativeCall(1000, 31_000))
        assertFalse(recentlyEndedNativeCall(1000, 121_000))
    }
}
