package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.*
import org.junit.Test

class SessionListRefreshPolicyTest {
    @Test fun automaticSyncIsThrottledAcrossForegroundAndNavigationTriggers() {
        val cadence = SessionRefreshCadence()
        assertTrue(cadence.tryBegin(100_000L, explicit = false))
        assertFalse(cadence.tryBegin(100_010L, explicit = false))
        assertFalse(cadence.tryBegin(159_999L, explicit = false))
        assertTrue(cadence.tryBegin(160_000L, explicit = false))
        assertFalse(cadence.tryBegin(160_001L, explicit = false))
    }

    @Test fun explicitRefreshIsNeverThrottledAndResetsTheAutomaticClock() {
        val cadence = SessionRefreshCadence()
        assertTrue(cadence.tryBegin(1_000L, explicit = false))
        assertTrue(cadence.tryBegin(2_000L, explicit = true))
        assertTrue(cadence.tryBegin(2_001L, explicit = true))
        assertFalse(cadence.tryBegin(61_000L, explicit = false))
        assertTrue(cadence.tryBegin(62_001L, explicit = false))
    }

    @Test fun elapsedClockResetDoesNotBlockNextAutomaticRequest() {
        val cadence = SessionRefreshCadence()
        assertTrue(cadence.tryBegin(100_000L, explicit = false))
        assertTrue(cadence.tryBegin(1L, explicit = false))
    }

    @Test fun manualTapTakesOverQuietRefreshWithoutBackgroundPreemption() {
        assertTrue(canBeginSessionRefresh(active = false, explicit = false, activeExplicit = false))
        assertTrue(canBeginSessionRefresh(active = true, explicit = true, activeExplicit = false))
        assertFalse(canBeginSessionRefresh(active = true, explicit = false, activeExplicit = false))
        assertFalse(canBeginSessionRefresh(active = true, explicit = true, activeExplicit = true))
    }

    @Test fun anAlreadyInitializedEmptyListStaysQuietUntilExplicitRefresh() {
        assertTrue(showSessionRefreshIndicator(explicit = false, sessionsUpdatedAtMillis = 0L))
        assertFalse(showSessionRefreshIndicator(explicit = false, sessionsUpdatedAtMillis = 100L))
        assertTrue(showSessionRefreshIndicator(explicit = true, sessionsUpdatedAtMillis = 100L))
    }

    @Test fun sessionListUsesOnlyItsDedicatedRefreshErrorChannel() {
        assertNull(errorForSessionList(WearScreen.SESSIONS, "Chat could not load"))
        assertNull(errorForSessionList(WearScreen.ACTIVITY, "Chat could not load"))
        assertNull(errorForSessionList(WearScreen.ACTIVITY, "Send failed"))
        assertEquals("Chat could not load", errorForSessionList(WearScreen.CHAT, "Chat could not load"))
        assertNull(errorForSessionList(WearScreen.SESSIONS, "Relay request failed"))
        assertNull(errorForSessionList(WearScreen.SESSIONS, "Send failed"))
        assertEquals("Relay request failed", errorForSessionList(WearScreen.HOME, "Relay request failed"))
    }
}
