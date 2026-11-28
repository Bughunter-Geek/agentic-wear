package io.github.sirbughunter.agenticwear.ui

import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GridSecondsClockTest {
    @Test fun twoSubscribersReceiveEveryOriginalGridValueAndFinalDetachStopsTheClock() = runTest {
        val frames = BroadcastFrameClock()
        val scope = CoroutineScope(backgroundScope.coroutineContext + frames)
        val clock = GridSecondsClock(scope)
        var expected = 0f
        val reference = scope.launch {
            var last = 0L
            while (true) last = awaitGridFrame(last) { expected = (it % 1_000_000_000_000L) / 1_000_000_000f }
        }
        clock.attach(); clock.attach()
        var changes = 0
        var previous = 0f
        for (frame in 1..120) {
            if (frame == 61) clock.detach()
            advanceTimeBy(17); runCurrent()
            frames.sendFrame(frame * 16_666_667L)
            runCurrent()
            assertEquals(expected, clock.seconds.value, 0f)
            if (previous != expected) changes++
            previous = expected
        }
        assertTrue(changes in 59..62)
        reference.cancel(); clock.detach(); runCurrent()
        assertFalse(frames.hasAwaiters)
        assertEquals(0f, clock.seconds.value, 0f)
        clock.attach(); runCurrent()
        assertTrue(frames.hasAwaiters)
        clock.detach()
    }
}
