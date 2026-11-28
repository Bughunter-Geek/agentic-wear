package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VisibleSessionInboxTest {
    @Test fun `visible list receives quiet updates without opening a conversation and cancels on leave`() = runTest {
        var reads = 0
        val job = launch { pollVisibleSessionInbox { reads++ } }
        runCurrent(); advanceTimeBy(5_000); runCurrent(); assertEquals(1, reads)
        advanceTimeBy(5_000); runCurrent(); assertEquals(2, reads)
        job.cancelAndJoin(); advanceTimeBy(60_000); assertEquals(2, reads)
    }

    @Test fun `offline list backs off and a successful read restores normal cadence`() = runTest {
        val attempts = mutableListOf<Long>()
        val job = launch { pollVisibleSessionInbox {
            attempts += currentTime
            if (attempts.size < 4) throw IllegalStateException("offline")
        } }
        runCurrent(); advanceTimeBy(70_001); runCurrent()
        assertEquals(listOf(5_000L, 15_000L, 35_000L, 65_000L, 70_000L), attempts)
        job.cancelAndJoin()
    }

    @Test fun `leaving the list cancels an in progress read`() = runTest {
        var cancelled = false
        val job = launch { pollVisibleSessionInbox {
            try { awaitCancellation() } finally { cancelled = true }
        } }
        runCurrent(); advanceTimeBy(5_000); runCurrent()
        job.cancelAndJoin(); assertTrue(cancelled)
    }
}
