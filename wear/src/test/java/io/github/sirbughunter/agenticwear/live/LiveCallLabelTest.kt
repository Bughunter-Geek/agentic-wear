package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.*
import org.junit.Test

class LiveCallLabelTest {
    private val working = LiveVoiceState(phase = "live", taskPhase = "working", taskDetail = "Editing files")
    @Test fun onlyWorkingTextShimmers() {
        assertTrue(working.labelShimmers())
        assertTrue(working.copy(taskDetail = "").labelShimmers())
        assertFalse(working.copy(outputLevel = .5f).labelShimmers())
        assertFalse(working.copy(mediaActivity = "speaking").labelShimmers())
        assertFalse(working.copy(inputLevel = .5f).labelShimmers())
        assertFalse(working.copy(mediaActivity = "listening").labelShimmers())
        assertFalse(working.copy(taskPhase = "").labelShimmers())
    }
    @Test fun strayMuteAndPlaybackStartsStopTheService() {
        assertTrue(LiveVoiceService.ignoresCallControl(null, false))
        assertFalse(LiveVoiceService.ignoresCallControl("call", false))
        assertFalse(LiveVoiceService.ignoresCallControl(null, true))
    }
}
