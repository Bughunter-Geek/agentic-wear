package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.DictationTraceLog
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.data.recordingTranscriptionPayload
import io.github.sirbughunter.agenticwear.data.forDestination
import io.github.sirbughunter.agenticwear.data.watchTimings
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationCaptureTest {
    @After fun reset() = DictationTraceLog.clear()

    private fun entry(sentAt: Long) = DictationTraceLog.Entry("req", sentAt, voiceEdit = false, stopToUploadMs = 400, uploadMs = 900)

    @Test fun sendingToAnotherChatRequiresApprovalForThatExactDestination() {
        val trace = entry(50).copy(sourceThreadId = "chat-a")
        assertEquals(trace, trace.forDestination("chat-a", false))
        assertEquals(trace, trace.forDestination(null, false))
        assertNull(trace.forDestination("chat-b", false))
        assertEquals("chat-b", trace.forDestination("chat-b", true)?.confirmedDestination)
        assertNull(trace.copy(sourceThreadId = null).forDestination("chat-b", false))
    }


    @Test fun captureCarriesARecentDictationOnlyInPrivateUnmaskedNonFeedbackCaptures() {
        val capturedAt = 10_000_000L
        // Sent after the capture (captured while recording) or within three minutes before it.
        assertEquals("req", dictationForCapture(entry(capturedAt + 2_000), capturedAt, false, false)?.requestId)
        assertEquals("req", dictationForCapture(entry(capturedAt - 179_000), capturedAt, false, false)?.requestId)
        assertNull(dictationForCapture(entry(capturedAt - 181_000), capturedAt, false, false))
        assertNull(dictationForCapture(entry(capturedAt), capturedAt, privacyMasked = true, feedback = false))
        assertNull(dictationForCapture(entry(capturedAt), capturedAt, privacyMasked = false, feedback = true))
        assertNull(dictationForCapture(null, capturedAt, false, false))
    }

    @Test fun logMeasuresEachWatchStageOnce() {
        DictationTraceLog.sent("r1", voiceEdit = true, stopAt = 1_000L, uploadStartedAt = 1_300L, now = 2_100L)
        DictationTraceLog.ready(now = 4_600L)
        DictationTraceLog.ready(now = 9_000L)
        DictationTraceLog.shown(now = 4_750L)
        val latest = DictationTraceLog.latest()!!
        assertEquals("r1", latest.requestId)
        assertTrue(latest.voiceEdit)
        assertEquals("stop→upload start 300 ms · upload 800 ms · sent→result 2500 ms · result→shown 150 ms", latest.watchTimings())
        // Only characters the Mac's schema accepts.
        assertTrue(Regex("^[A-Za-z0-9 _.,:;()→·+/-]+$").matches(latest.watchTimings()))
    }

    @Test fun logKeepsWhatTheMacReturnedForTheMatchingDictationOnly() {
        DictationTraceLog.sent("r2", voiceEdit = false, stopAt = null, uploadStartedAt = 10L, now = 20L)
        DictationTraceLog.received("other", heard = "x", result = "y")
        assertNull(DictationTraceLog.latest()!!.result)
        DictationTraceLog.received("r2", heard = "um fix the login bug and update the readme", result = "Can you\n- fix the login bug\n- update the README")
        val entry = DictationTraceLog.latest()!!
        assertEquals("um fix the login bug and update the readme", entry.heard)
        assertEquals("Can you\n- fix the login bug\n- update the README", entry.result)
        // Heard text equal to the result is not repeated.
        DictationTraceLog.received("r2", heard = "Same.", result = "Same.")
        assertNull(DictationTraceLog.latest()!!.heard)
    }

    @Test fun logKeepsTheDraftBeforeAVoiceEditAndAFailure() {
        DictationTraceLog.sent("r3", voiceEdit = true, stopAt = null, uploadStartedAt = 10L, now = 20L, before = "Fix the bug.")
        DictationTraceLog.failed("r3", "")
        val entry = DictationTraceLog.latest()!!
        assertEquals("Fix the bug.", entry.before)
        assertEquals("Transcription failed", entry.error)
    }

    @Test fun transcriptionAsksForATraceOnlyWhenRequested() {
        val traced = JSONObject(PayloadCodec.encode(recordingTranscriptionPayload("p", "audio", null, null, "fluidvoice", polishDictation = true, trace = true)))
        assertTrue(traced.getBoolean("trace"))
        assertFalse(JSONObject(PayloadCodec.encode(recordingTranscriptionPayload("p", "audio", null, null, "fluidvoice"))).has("trace"))
    }
}
