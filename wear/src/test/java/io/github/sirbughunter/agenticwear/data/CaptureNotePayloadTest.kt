package io.github.sirbughunter.agenticwear.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureNotePayloadTest {
    // The bridge's strict transcription.create schema accepts exactly these keys.
    private val bridgeKeys = setOf("version", "kind", "requestId", "audioBase64", "mimeType", "backend", "threadId",
        "previousText", "finalIntent", "localEdit")

    private fun keys(json: JSONObject) = json.keys().asSequence().toSet()

    @Test
    fun newVoiceNoteIsPlainFluidSpeechProDictation() {
        val json = JSONObject(captureNoteTranscriptionPayload("req-1", "QUFB", editBase = null))
        assertEquals(setOf("version", "kind", "requestId", "audioBase64", "mimeType", "threadId", "backend"), keys(json))
        assertTrue(json.isNull("threadId"))
        assertEquals("fluidvoice", json.getString("backend"))
        assertEquals("audio/aac", json.getString("mimeType"))
    }

    @Test
    fun spokenEditSendsTheNoteAsTheTextToEdit() {
        val json = JSONObject(captureNoteTranscriptionPayload("req-2", "QUFB", editBase = "  The dot hides the clock.  "))
        assertTrue(bridgeKeys.containsAll(keys(json)))
        assertEquals("The dot hides the clock.", json.getString("previousText"))
        assertTrue(json.getBoolean("localEdit"))
        assertFalse(json.has("finalIntent"))
    }

    @Test
    fun blankEditBaseIsANewNote() {
        val json = JSONObject(captureNoteTranscriptionPayload("req-3", "QUFB", editBase = "   "))
        assertFalse(json.has("previousText"))
        assertFalse(json.has("localEdit"))
    }
}
