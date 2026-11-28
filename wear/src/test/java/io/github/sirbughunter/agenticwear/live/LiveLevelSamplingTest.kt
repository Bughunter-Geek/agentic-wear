package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLevelSamplingTest {
    @Test
    fun `gate tracks multiple surfaces and deactivates only when last surface hides`() {
        val gate = LiveLevelSamplingGate()
        assertFalse(gate.active.value)

        gate.setVisible("home_orb", true)
        assertTrue(gate.active.value)

        gate.setVisible("live_activity", true)
        assertTrue(gate.active.value)

        gate.setVisible("home_orb", false)
        assertTrue(gate.active.value)

        gate.setVisible("live_activity", false)
        assertFalse(gate.active.value)

        gate.setVisible("home_orb", true)
        gate.clear()
        assertFalse(gate.active.value)
    }

    @Test
    fun `voice diagnostics wouldObserve matches observe transitions without mutating counters`() {
        val diagnostics = VoiceAudioDiagnostics()
        assertFalse(diagnostics.wouldObserve("speaking"))
        diagnostics.configure(companion = true, nativeCloud = false)

        assertTrue(diagnostics.wouldObserve("speaking"))
        assertFalse(diagnostics.wouldObserve("ready"))
        // Still true after non-mutating check
        assertTrue(diagnostics.wouldObserve("speaking"))

        val started = diagnostics.observe("speaking", speaking = false, input = 0f, output = 0.5f)
        requireNotNull(started)
        assertFalse(diagnostics.wouldObserve("speaking"))
        assertTrue(diagnostics.wouldObserve("ready"))

        val stopped = diagnostics.observe("ready", speaking = true, input = 0f, output = 0f)
        requireNotNull(stopped)
        assertFalse(diagnostics.wouldObserve("ready"))
        assertTrue(diagnostics.wouldObserve("listening"))
    }
}
