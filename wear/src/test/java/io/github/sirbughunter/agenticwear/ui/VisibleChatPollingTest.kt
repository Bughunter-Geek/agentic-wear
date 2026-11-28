package io.github.sirbughunter.agenticwear.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VisibleChatPollingTest {
    @Test fun lateRequestsStayIdleForTwelveHoursAndResumeImmediatelyOnce() = runTest {
        var selected: String? = "a"
        val launches = mutableListOf<Pair<String, Boolean>>()
        var reads = 0
        val polling = VisibleChatPolling({ selected }) { thread, immediate ->
            launches += thread to immediate
            backgroundScope.launch {
                if (immediate) reads++
                while (true) { delay(1_000); reads++ }
            }
        }
        polling.foreground()
        polling.request("a", false)
        runCurrent()
        advanceTimeBy(1_001)
        assertEquals(1, reads)
        polling.background()
        repeat(20) { polling.request("a", true); polling.refresh() }
        advanceTimeBy(12 * 60 * 60_000L)
        runCurrent()
        assertEquals(1, reads)
        polling.foreground()
        polling.foreground()
        polling.request("a", false)
        runCurrent()
        assertEquals(2, reads)
        polling.background()
        selected = "b"
        polling.request("b", false)
        polling.request("a", true)
        polling.foreground()
        runCurrent()
        assertEquals(listOf("a" to false, "a" to true, "b" to true), launches)
        polling.stop()
        selected = null
        polling.request("b", true)
        polling.background()
        polling.foreground()
        assertEquals(3, launches.size)
    }
}
