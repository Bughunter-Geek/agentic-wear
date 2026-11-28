package io.github.sirbughunter.agenticwear.data

import org.junit.Assert.*
import org.junit.Test

class SessionSnapshotOrderTest {
    @Test fun delayedCatalogCannotRemoveNewlyDiscoveredChat() {
        var current = 0L
        val accepted = listOf(100L, 130L, 110L, 140L).filter { incoming ->
            shouldApplySessionSnapshot(current, incoming).also { if (it) current = incoming }
        }
        assertEquals(listOf(100L, 130L, 140L), accepted)
    }
    @Test fun reorderedInboxAndPushUseBridgeClockNotWatchClock() {
        val fromPush = sessionSnapshotTime(120L, 125L)
        val delayedInbox = sessionSnapshotTime(110L, 126L)
        assertFalse(shouldApplySessionSnapshot(fromPush, delayedInbox))
        assertTrue(shouldApplySessionSnapshot(fromPush, fromPush))
    }
    @Test fun missingOrInvalidGenerationUsesAuthenticatedEnvelope() {
        assertEquals(123L, sessionSnapshotTime(0L, 123L))
        assertEquals(123L, sessionSnapshotTime(-10L, 123L))
        assertEquals(123L, sessionSnapshotTime(10_000L, 123L))
    }
    @Test fun resetAcceptsFirstSnapshotFromNewPair() {
        assertTrue(shouldApplySessionSnapshot(0L, 5L))
    }
}
