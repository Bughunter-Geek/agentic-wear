package io.github.sirbughunter.agenticwear.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureNoteReadAloudWindowTest {
    @Test fun delayedRepliesStaySilentAndNewRepliesCanBeReadDuringTranscription() {
        val window = CaptureNoteReadAloudWindow()
        assertTrue(window.allowsArrival(9))
        assertTrue(window.claim("note"))
        assertFalse(window.allowsArrival(10))
        assertTrue(window.claim("note"))
        window.finish("note", 20)
        assertFalse(window.allowsArrival(15))
        assertFalse(window.allowsArrival(20))
        assertTrue(window.allowsArrival(21))
    }

    @Test fun aLateFinishCannotUnmuteTheNextRecording() {
        val window = CaptureNoteReadAloudWindow()
        assertTrue(window.claim("first"))
        assertFalse(window.claim("second"))
        window.finish("first", 20)
        assertTrue(window.claim("second"))
        window.finish("first", 22)
        assertFalse(window.allowsArrival(23))
        window.finish("second", 24)
        assertTrue(window.allowsArrival(25))
    }
}
