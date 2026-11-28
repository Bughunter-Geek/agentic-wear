package io.github.sirbughunter.agenticwear.data

import org.junit.Assert.*
import org.junit.Test

class PushInboxCoverageTest {
    private val pair = Pairing("relay", "pair", "fixture", "key")

    @Test fun onlyAnEmptyReadAfterArrivalAndADurableSuccessorCanCoverAnEarlierWorker() {
        val coverage = PushInboxCoverage("process")
        val first = coverage.issue()
        val beforeSecond = coverage.beforeFetch()
        val second = coverage.issue()
        coverage.committed(first)
        coverage.empty(pair, beforeSecond)
        assertFalse(coverage.canSkipOnStart("process", first, pair))
        coverage.committed(second)
        assertTrue(coverage.canSkipOnStart("process", first, pair))
        val third = coverage.issue().also(coverage::committed)
        assertFalse(coverage.canSkipOnStart("process", second, pair))
        coverage.empty(pair, coverage.beforeFetch())
        assertTrue(coverage.canSkipOnStart("process", second, pair))
        assertFalse(coverage.canSkipOnStart(null, first, pair))
        assertFalse(coverage.canSkipOnStart("process", 0, pair))
        assertFalse(coverage.canSkipOnStart("process", first, null))
        assertFalse(coverage.canSkipOnStart("process", first, pair.copy(bridgePublicKey = "new")))
        assertFalse(coverage.canSkipOnStart("process", first, pair.copy(relayUrl = "new")))
        assertFalse(PushInboxCoverage("restarted").canSkipOnStart("process", first, pair))
        assertFalse(coverage.canSkipOnStart("process", third, pair))
        assertFalse("Late workers still do the trailing read", coverage.canSkipOnStart("process", first, pair))
    }

    @Test fun repeatedBurstsKeepTheirTrailingReadAndEveryMissingEnvelope() {
        val coverage = PushInboxCoverage("process")
        repeat(720) {
            val tickets = List(6) { coverage.issue().also(coverage::committed) }
            // A real GET after these pushes has found no messages. One inline envelope was missing.
            coverage.empty(pair, coverage.beforeFetch())
            val skipped = tickets.mapIndexed { index, ticket ->
                coverage.canSkipOnStart("process", ticket, if (index == 2) null else pair)
            }
            assertEquals(listOf(true, true, false, true, true, false), skipped)
        }
    }

    @Test fun aNewReadInvalidatesPriorProofUntilItActuallyReturnsAnEmptyArray() {
        val coverage = PushInboxCoverage("process")
        val first = coverage.issue().also(coverage::committed)
        val second = coverage.issue().also(coverage::committed)
        coverage.empty(pair, coverage.beforeFetch())
        assertTrue(coverage.canSkipOnStart("process", first, pair))
        coverage.beforeFetch()
        assertFalse(coverage.canSkipOnStart("process", first, pair))
        assertFalse(coverage.canSkipOnStart("process", second, pair))
    }
}
