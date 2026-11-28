package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.*
import org.junit.Test

class LiveAudioFocusPolicyTest {
    @Test fun notificationDuckingPreservesTheMicrophoneAndRegainRestoresOutput() {
        val policy = LiveAudioFocusPolicy()
        assertEquals(LiveAudioFocusAction.DUCK, policy.change(LiveAudioFocusSignal.DUCK))
        assertTrue(policy.ducked)
        assertFalse(policy.effectiveMute(false))
        assertEquals(LiveAudioFocusAction.RESUME, policy.change(LiveAudioFocusSignal.GAIN))
        assertFalse(policy.ducked)
        assertFalse(policy.effectiveMute(false))
        assertEquals(LiveAudioFocusAction.NONE, policy.change(LiveAudioFocusSignal.GAIN))
    }

    @Test fun muteChoiceDuringAnInterruptionSurvivesFocusRegain() {
        val policy = LiveAudioFocusPolicy()
        policy.change(LiveAudioFocusSignal.TRANSIENT_LOSS)
        assertTrue(policy.effectiveMute(false))
        policy.change(LiveAudioFocusSignal.GAIN)
        assertTrue(policy.effectiveMute(true))
        assertFalse(policy.effectiveMute(false))
    }

    @Test fun permanentLossAndLateGainCannotResumeAnEndedCall() {
        val policy = LiveAudioFocusPolicy()
        policy.change(LiveAudioFocusSignal.TRANSIENT_LOSS)
        assertEquals(LiveAudioFocusAction.END, policy.change(LiveAudioFocusSignal.PERMANENT_LOSS))
        assertEquals(LiveAudioFocusAction.NONE, policy.change(LiveAudioFocusSignal.GAIN))
        val ended = LiveAudioFocusPolicy()
        ended.close()
        assertEquals(LiveAudioFocusAction.NONE, ended.change(LiveAudioFocusSignal.TRANSIENT_LOSS))
        assertEquals(LiveAudioFocusAction.NONE, ended.change(LiveAudioFocusSignal.GAIN))
    }

    @Test fun repeatedTemporaryLossCannotExtendTheMinuteLimit() {
        val policy = LiveAudioFocusPolicy()
        assertEquals(LiveAudioFocusAction.SUSPEND, policy.change(LiveAudioFocusSignal.TRANSIENT_LOSS, 1000L))
        assertEquals(LiveAudioFocusAction.NONE, policy.change(LiveAudioFocusSignal.TRANSIENT_LOSS, 30_000L))
        assertFalse(policy.suspensionExpired(60_999L))
        assertTrue(policy.suspensionExpired(61_000L))
        policy.change(LiveAudioFocusSignal.GAIN, 61_000L)
        assertFalse(policy.suspensionExpired(100_000L))
    }

    @Test fun duckingCannotReleaseAnExistingFullSuspension() {
        val policy = LiveAudioFocusPolicy()
        policy.change(LiveAudioFocusSignal.TRANSIENT_LOSS)
        assertEquals(LiveAudioFocusAction.NONE, policy.change(LiveAudioFocusSignal.DUCK))
        assertTrue(policy.suspended)
        assertTrue(policy.effectiveMute(false))
        assertEquals(LiveAudioFocusAction.RESUME, policy.change(LiveAudioFocusSignal.GAIN))
    }
}
