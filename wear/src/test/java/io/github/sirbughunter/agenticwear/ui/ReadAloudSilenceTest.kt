package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudSilenceTest {
    @Test fun `a swiped away turn stays quiet while other turns and chats read`() {
        val silence = ReadAloudSilence()
        silence.silence("chat", listOf("turn-1"))
        assertFalse(silence.allows("chat", "turn-1"))
        assertTrue(silence.allows("chat", "turn-2"))
        assertTrue(silence.allows("other", "turn-1"))
    }

    @Test fun `reading by hand brings the turn back and blank turns are never silenced`() {
        val silence = ReadAloudSilence()
        silence.silence("chat", listOf("turn-1", ""))
        silence.lift("chat", "turn-1")
        assertTrue(silence.allows("chat", "turn-1"))
        assertTrue(silence.allows("chat", ""))
    }
}
