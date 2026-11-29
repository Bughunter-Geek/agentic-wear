package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.update.UpdateStage
import org.junit.Assert.assertEquals
import org.junit.Test

class TempoAndUpdateRowTest {
    @Test fun `main speed stops click strongly, also when a swipe jumps past them`() {
        assertEquals(TempoHaptic.STOP, readAloudTempoHaptic(.9f, 1f))
        assertEquals(TempoHaptic.STOP, readAloudTempoHaptic(1.1f, 1f))
        assertEquals(TempoHaptic.STOP, readAloudTempoHaptic(1.4f, 1.7f))
        assertEquals(TempoHaptic.STOP, readAloudTempoHaptic(2.1f, 1.8f))
        assertEquals(TempoHaptic.STOP, readAloudTempoHaptic(2.9f, 3f))
    }

    @Test fun `levels between stops tick and an unchanged speed stays quiet`() {
        assertEquals(TempoHaptic.TICK, readAloudTempoHaptic(1f, 1.1f))
        assertEquals(TempoHaptic.TICK, readAloudTempoHaptic(2.4f, 2.3f))
        assertEquals(TempoHaptic.NONE, readAloudTempoHaptic(1f, 1f))
        assertEquals(TempoHaptic.NONE, readAloudTempoHaptic(1.7f, 1.7f))
    }

    @Test fun `the update row names the offered build`() {
        assertEquals("Build 408 available", updateRowTitle(UpdateStage.AVAILABLE, 408))
        assertEquals("Install build 408", updateRowTitle(UpdateStage.READY, 408))
        assertEquals("Update available", updateRowTitle(UpdateStage.AVAILABLE, null))
        assertEquals("You're up to date", updateRowTitle(UpdateStage.CURRENT, null))
    }
}
