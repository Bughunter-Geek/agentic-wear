package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.*
import org.junit.Test

class RelayRefreshRecoveryTest {
    private class Home {
        val recovery = RelayRefreshRecovery()
        var savedError: String? = "Relay request failed"
        var visibleError: String? = savedError
        fun clear() {
            if (isRelayRequestFailure(savedError)) savedError = null
            if (isRelayRequestFailure(visibleError)) visibleError = null
        }
        fun fail(attempt: Long) = recovery.complete(attempt) {
            savedError = "Relay request failed"
            visibleError = savedError
        }
        fun success(attempt: Long) = recovery.complete(attempt, ::clear)
    }

    @Test fun `successful foreground refresh retires persisted and visible error`() {
        val home = Home()
        home.fail(home.recovery.begin())
        home.success(home.recovery.begin())
        assertNull(home.savedError)
        assertNull(home.visibleError)
    }

    @Test fun `late old failure cannot overwrite a newer successful refresh`() {
        val home = Home()
        val old = home.recovery.begin()
        home.success(home.recovery.begin())
        home.fail(old)
        assertNull(home.savedError)
        assertNull(home.visibleError)
    }

    @Test fun `connected call retires an outstanding failed refresh`() {
        val home = Home()
        val old = home.recovery.begin()
        home.recovery.connected(home::clear)
        home.fail(old)
        assertNull(home.savedError)
        assertNull(home.visibleError)
    }

    @Test fun `reconnect success retires failures begun during reconnect`() {
        val home = Home()
        home.recovery.connected(home::clear)
        val reconnectRefresh = home.recovery.begin()
        home.recovery.connected(home::clear)
        home.fail(reconnectRefresh)
        assertNull(home.savedError)
    }

    @Test fun `a genuinely newer refresh failure remains visible`() {
        val home = Home()
        home.recovery.connected(home::clear)
        home.fail(home.recovery.begin())
        assertEquals("Relay request failed", home.visibleError)
    }

    @Test fun `an old success cannot erase a newer failure`() {
        val home = Home()
        val old = home.recovery.begin()
        home.fail(home.recovery.begin())
        home.success(old)
        assertEquals("Relay request failed", home.savedError)
    }

    @Test fun `connectivity recovery preserves an unrelated submission error`() {
        val home = Home()
        home.savedError = "The request failed. Review your preserved message before sending again."
        home.visibleError = home.savedError
        home.recovery.connected(home::clear)
        assertEquals(home.savedError, home.visibleError)
        assertNotNull(home.savedError)
        assertFalse(isRelayRequestFailure(null))
    }
}
