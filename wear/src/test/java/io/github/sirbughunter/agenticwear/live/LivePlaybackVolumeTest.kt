package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.assertEquals
import org.junit.Test

class LivePlaybackVolumeTest {
    @Test fun draggingUsesTheDrawnTrackIncludingBothEndpoints() {
        assertEquals(0f, playbackGainAtPosition(0f, 80f), 0f)
        assertEquals(0.25f, playbackGainAtPosition(20f, 80f), 0f)
        assertEquals(0.5f, playbackGainAtPosition(40f, 80f), 0f)
        assertEquals(1f, playbackGainAtPosition(80f, 80f), 0f)
    }

    @Test fun reversingAfterLeavingTheTrackDoesNotAccumulateOvershoot() {
        assertEquals(1f, playbackGainAtPosition(140f, 80f), 0f)
        assertEquals(0.75f, playbackGainAtPosition(60f, 80f), 0f)
        assertEquals(0f, playbackGainAtPosition(-20f, 80f), 0f)
        assertEquals(0.25f, playbackGainAtPosition(20f, 80f), 0f)
    }

    @Test fun gainStaysWithinUnityAndNonFiniteValuesFallBackToUnity() {
        assertEquals(0f, clampPlaybackGain(-0.5f), 0f)
        assertEquals(0.4f, clampPlaybackGain(0.4f), 0f)
        assertEquals(1f, clampPlaybackGain(3f), 0f)
        assertEquals(1f, clampPlaybackGain(Float.NaN), 0f)
        assertEquals(1f, clampPlaybackGain(Float.POSITIVE_INFINITY), 0f)
    }

    @Test fun stepsMoveInTenthsAndNeverLeaveTheRange() {
        assertEquals(0.7f, stepPlaybackGain(0.8f, -1), 0f)
        assertEquals(0.3f, stepPlaybackGain(0.2f, 1), 0f)
        assertEquals(1f, stepPlaybackGain(0.95f, 3), 0f)
        assertEquals(0f, stepPlaybackGain(0.1f, -5), 0f)
        assertEquals(1f, stepPlaybackGain(1f, 1), 0f)
    }

    @Test fun remoteVolumeComposesChosenGainWithDuckingAndSuspension() {
        assertEquals(0.6, remotePlaybackVolume(suspended = false, ducked = false, gain = 0.6f), 1e-6)
        assertEquals(0.12, remotePlaybackVolume(suspended = false, ducked = true, gain = 0.6f), 1e-6)
        // Unity gain keeps the existing duck level.
        assertEquals(0.2, remotePlaybackVolume(suspended = false, ducked = true, gain = 1f), 1e-6)
        assertEquals(0.0, remotePlaybackVolume(suspended = true, ducked = false, gain = 1f), 0.0)
        assertEquals(0.0, remotePlaybackVolume(suspended = true, ducked = true, gain = 0.6f), 0.0)
    }

    @Test fun remoteVolumeNeverAmplifiesPastUnity() {
        assertEquals(1.0, remotePlaybackVolume(suspended = false, ducked = false, gain = 7f), 0.0)
        assertEquals(0.0, remotePlaybackVolume(suspended = false, ducked = false, gain = -2f), 0.0)
        assertEquals(2.5, remotePlaybackVolume(suspended = false, ducked = false, gain = 1f, maxVolume = 2.5), 1e-6)
        assertEquals(0.5, remotePlaybackVolume(suspended = false, ducked = true, gain = 1f, maxVolume = 2.5), 1e-6)
    }
}
