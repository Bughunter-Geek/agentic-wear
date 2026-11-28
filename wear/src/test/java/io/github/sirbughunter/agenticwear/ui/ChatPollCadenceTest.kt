package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatPollCadenceTest {
    @Test fun fastAndIdleCadence() {
        assertEquals(ChatPollCadence(1_000, 2_000), chatPollCadence(fast = true, ambient = false, failures = 0))
        assertEquals(ChatPollCadence(3_000, 15_000), chatPollCadence(fast = false, ambient = false, failures = 0))
    }
    @Test fun ambientSlowsEverything() {
        assertEquals(ChatPollCadence(3_000, 20_000), chatPollCadence(fast = true, ambient = true, failures = 0))
        assertEquals(ChatPollCadence(15_000, 60_000), chatPollCadence(fast = false, ambient = true, failures = 0))
    }
    @Test fun failuresBackOffExponentiallyAndCap() {
        assertEquals(2_000L, chatPollCadence(true, false, 1).pollMs)
        assertEquals(8_000L, chatPollCadence(true, false, 3).pollMs)
        assertEquals(15_000L, chatPollCadence(true, false, 10).pollMs)
        assertEquals(12_000L, chatPollCadence(false, false, 2).pollMs)
        assertEquals(15_000L, chatPollCadence(false, true, 5).pollMs)
    }
}
