package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionListRefresherTest {
    @Test fun `a matching push completes immediately without redundant fetching`() = runTest {
        val refresh = SessionListRefresher()
        assertTrue(refresh.refresh("one", send = { refresh.received("one") }, fetch = { error("Already received") }))
        assertEquals(0L, currentTime)
    }

    @Test fun `stale unrelated and unsolicited snapshots cannot confirm this request`() = runTest {
        val refresh = SessionListRefresher()
        refresh.received("one")
        var fetches = 0
        assertFalse(refresh.refresh("one", send = {}, fetch = {
            fetches++; refresh.received("previous"); refresh.received(null)
        }))
        assertTrue(fetches > 1)
        assertEquals(SESSION_LIST_REFRESH_TIMEOUT_MS, currentTime)
    }

    @Test fun `another inbox reader can deliver a late matching snapshot`() = runTest {
        val refresh = SessionListRefresher()
        launch { delay(3_500); refresh.received("one") }
        assertTrue(refresh.refresh("one", send = {}, fetch = {}))
        assertEquals(3_500L, currentTime)
    }

    @Test fun `a slow complete desktop inventory is acknowledged without a false retry error`() = runTest {
        val refresh = SessionListRefresher()
        launch { delay(28_850); refresh.received("large-inventory") }
        assertTrue(refresh.refresh("large-inventory", send = {}, fetch = {}))
        assertEquals(28_850L, currentTime)
    }

    @Test fun `fetch failure is surfaced and pending request is released`() = runTest {
        val refresh = SessionListRefresher()
        try {
            refresh.refresh("one", send = {}, fetch = { throw IllegalStateException("offline") })
            fail("Must surface failure")
        } catch (expected: IllegalStateException) { assertEquals("offline", expected.message) }
        assertTrue(refresh.refresh("one", send = { refresh.received("one") }, fetch = {}))
    }

    @Test fun `cancelled refresh cannot confirm a later attempt`() = runTest {
        val refresh = SessionListRefresher()
        val first = async { refresh.refresh("one", send = {}, fetch = {}) }
        runCurrent(); first.cancelAndJoin()
        refresh.received("one")
        assertFalse(refresh.refresh("one", send = {}, fetch = {}))
    }

    @Test fun `concurrent request responses are not interchangeable`() = runTest {
        val refresh = SessionListRefresher()
        val first = async { refresh.refresh("one", send = {}, fetch = {}) }
        val second = async { refresh.refresh("two", send = {}, fetch = {}) }
        runCurrent(); refresh.received("two"); runCurrent()
        assertTrue(second.await()); assertFalse(first.isCompleted)
        refresh.received("one"); assertTrue(first.await())
    }
}
