package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.SessionStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionRecencyClockTest {
    @Test fun minuteLabelChangesAtTheOpenBoundaryNotAMinuteAfterListEntry() = runTest {
        val opened = 1_000_000L
        val session = AgentSession("chat", "Chat", 0, SessionStatus.IDLE, false, true)
        val labels = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sessionRecencyClock(opened, 0) { opened + 45_000 + testScheduler.currentTime }.collect { now ->
                labels.add(sessionRecencyLabel(session, opened, now))
            }
        }
        assertEquals(listOf("Opened on Watch just now"), labels)
        advanceTimeBy(14_999)
        runCurrent()
        assertEquals(1, labels.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("Opened on Watch 1m ago", labels.last())
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("Opened on Watch 2m ago", labels.last())
    }

    @Test fun resumingRefreshesAgeWithoutWaitingForTheOldTimer() = runTest {
        val opened = 1_000_000L
        val observed = mutableListOf<Long>()
        val clock = sessionRecencyClock(opened, 0) { opened + testScheduler.currentTime }
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { clock.collect { observed.add(it) } }
        job.cancel()
        runCurrent()
        advanceTimeBy(125_000)
        assertEquals(1, observed.size)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { clock.collect { observed.add(it) } }
        assertEquals(opened + 125_000, observed.last())
    }

    @Test fun usesTheSameTimestampAndUnitsAsTheCaptionWithoutBusyTicking() {
        val now = 10_000_000L
        assertEquals(60_000L, nextSessionRecencyChange(now, now - 10_000, now))
        assertEquals(1L, nextSessionRecencyChange(now - 59_999, 0, now))
        assertEquals(3_600_000L, nextSessionRecencyChange(now - 3_600_000, 0, now))
        assertEquals(86_400_000L, nextSessionRecencyChange(1, 0, 86_400_001))
        assertEquals(50_000L, nextSessionRecencyChange(null, now - 10_000, now))
        assertNull(nextSessionRecencyChange(null, 0, now))
        assertEquals(10L, nextSessionRecencyChange(now + 10, now - 100, now))
    }
}
