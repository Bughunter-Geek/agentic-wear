package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.data.cleanDraftText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftTextAndWaveformTest {
    @Test fun aPolishedListKeepsItsLines() {
        val json = JSONObject().put("version", 1).put("kind", "transcription.ready").put("requestId", "r1")
            .put("text", "Can you\r\n- fix  the login bug\n- update the README   \n\n\n\n- add a test")
            .put("rawText", "um can you fix the login bug")
        val transcript = PayloadCodec.decodeTranscript(json)!!
        assertEquals("Can you\n- fix the login bug\n- update the README\n\n- add a test", transcript.text)
        assertEquals("um can you fix the login bug", transcript.rawText)
        assertEquals("one line", cleanDraftText("  one \t line  ", 100))
    }

    @Test fun listLinesShowAsBulletsWithoutChangingLengthOrOtherDashes() {
        val draft = "Can you\n- fix the login bug\n- update the README - the install part\nnot-a-list - here"
        val shown = draftBullets(draft)
        assertEquals("Can you\n• fix the login bug\n• update the README - the install part\nnot-a-list - here", shown)
        assertEquals(draft.length, shown.length)
    }

    @Test fun liveBarsFollowTheLevelFromTheCentreAndSettle() {
        val silent = liveBarTargets(0f, 1)
        assertTrue(silent.all { it == 0f })
        val loud = liveBarTargets(1f, 5)
        assertTrue("centre is tallest", loud[3] >= loud.max() - 0.2f && loud[3] > loud[0] && loud[3] > loud[6])
        assertTrue(loud.all { it in 0f..1f })
        // Easing reaches its target in a bounded number of frames, then stops changing (no endless redraws).
        var bar = 0f
        var frames = 0
        while (bar != 0.8f && frames < 100) { bar = easeBar(bar, 0.8f); frames++ }
        assertEquals(0.8f, bar, 0f)
        assertTrue("rise took $frames frames", frames < 20)
        while (bar != 0f && frames < 200) { bar = easeBar(bar, 0f); frames++ }
        assertEquals(0f, bar, 0f)
        assertEquals(0f, easeBar(0f, 0f), 0f)
    }

    @Test fun barsComeToRestSmoothlyWithinASecondWhenRecordingEnds() {
        // From full height, at 60 frames a second, every frame lower than the last and resting in under a second.
        var bar = 1f
        var frames = 0
        while (bar != 0f && frames < 120) {
            val next = easeBar(bar, 0f)
            assertTrue("never jumps up", next <= bar)
            bar = next
            frames++
        }
        assertEquals(0f, bar, 0f)
        assertTrue("came to rest in $frames frames", frames <= 60)
    }
}
