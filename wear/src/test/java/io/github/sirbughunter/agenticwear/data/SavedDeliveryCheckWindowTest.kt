package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SavedDeliveryCheckWindowTest {
    @Test fun `foreground waits through recent background check then checks only once`() = runTest {
        var checks = 0
        val job = async {
            if (awaitSavedDeliveryCheckWindow({ false }, { currentTime >= 15_000L })) checks++
        }
        runCurrent()
        advanceTimeBy(14_999L)
        assertEquals(0, checks)
        job.await()
        assertEquals(15_000L, currentTime)
        assertEquals(1, checks)
    }

    @Test fun `receipt arriving during spacing avoids another check`() = runTest {
        var receipt = false
        var claims = 0
        val job = async { awaitSavedDeliveryCheckWindow({ receipt }, { claims++; false }) }
        runCurrent()
        advanceTimeBy(1_000L)
        receipt = true
        assertFalse(job.await())
        assertTrue(claims > 0)
        assertEquals(1_000L, currentTime)
    }

    @Test fun `cancelling wait cannot dispatch a later check`() = runTest {
        var checks = 0
        val job = launch {
            if (awaitSavedDeliveryCheckWindow({ false }, { currentTime >= 15_000L })) checks++
        }
        runCurrent()
        advanceTimeBy(1_000L)
        job.cancelAndJoin()
        advanceUntilIdle()
        assertEquals(0, checks)
    }

    @Test fun `unavailable check remains bounded and does not imply acceptance`() = runTest {
        val failure = runCatching { awaitSavedDeliveryCheckWindow({ false }, { false }) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(20_000L, currentTime)
        assertTrue(failure!!.message!!.contains("no copy was sent"))
    }
}
