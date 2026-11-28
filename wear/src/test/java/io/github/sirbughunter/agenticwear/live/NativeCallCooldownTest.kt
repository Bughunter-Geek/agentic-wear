package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeCallCooldownTest {
    @Test fun noPreviousCallDoesNotBlockStartup() { assertEquals(0L, nativeCallCooldownRemainingMs(null, 100)) }
    @Test fun immediateAndShortGapRestartsRemainBlocked() {
        assertEquals(2_000L, nativeCallCooldownRemainingMs(100L, 100L))
        assertEquals(1_000L, nativeCallCooldownRemainingMs(100L, 1100L))
        assertEquals(500L, nativeCallCooldownRemainingMs(100L, 1600L))
    }
    @Test fun cooldownUsesElapsedTimeAndExpiresAtTheExactBoundary() {
        assertEquals(1L, nativeCallCooldownRemainingMs(100L, 2099L))
        assertEquals(0L, nativeCallCooldownRemainingMs(100L, 2100L))
        assertEquals(0L, nativeCallCooldownRemainingMs(100L, 12100L))
    }
    @Test fun rebootOrInvalidStoredTimestampDoesNotCreateAStuckCountdown() {
        assertEquals(0L, nativeCallCooldownRemainingMs(50000L, 100L))
        assertEquals(0L, nativeCallCooldownRemainingMs(-1L, 100L))
    }
    @Test fun countdownRoundsUpAndNeverClaimsReadyBeforeExpiry() {
        assertEquals(2, nativeCallCooldownSeconds(2000))
        assertEquals(2, nativeCallCooldownSeconds(1999))
        assertEquals(2, nativeCallCooldownSeconds(1500))
        assertEquals(1, nativeCallCooldownSeconds(1000))
        assertEquals(1, nativeCallCooldownSeconds(1))
        assertEquals(0, nativeCallCooldownSeconds(0))
    }
}
