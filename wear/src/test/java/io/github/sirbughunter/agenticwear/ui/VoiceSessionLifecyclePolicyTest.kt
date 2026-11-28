package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionLifecyclePolicyTest {
    @Test
    fun bridgeRecordingSurvivesActivityStop() {
        assertFalse(shouldCancelRecordingWhenActivityStops(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO))
    }

    @Test
    fun phononRecordingSurvivesActivityStop() {
        assertFalse(shouldCancelRecordingWhenActivityStops(TranscriptionEngine.BRIDGE_PHONON))
    }

    @Test
    fun explicitBridgeChoicesRouteToTheirNamedBackend() {
        org.junit.Assert.assertEquals("fluidvoice", TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO.bridgeBackend)
        org.junit.Assert.assertEquals("bark", TranscriptionEngine.BRIDGE_BARK_CLEAN.bridgeBackend)
        org.junit.Assert.assertEquals("phonon", TranscriptionEngine.BRIDGE_PHONON.bridgeBackend)
        org.junit.Assert.assertNull(TranscriptionEngine.DEVICE_SPEECH.bridgeBackend)
    }

    @Test
    fun activityBoundDeviceSpeechStopsWithActivity() {
        assertTrue(shouldCancelRecordingWhenActivityStops(TranscriptionEngine.DEVICE_SPEECH))
    }
}
