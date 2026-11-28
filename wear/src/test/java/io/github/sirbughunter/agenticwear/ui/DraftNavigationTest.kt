package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DraftNavigationTest {
    @Test fun `completed dictation opens review despite earlier unconfirmed send`() {
        for (screen in listOf(null, WearScreen.HOME, WearScreen.CHAT)) {
            assertEquals(WearScreen.TRANSCRIPT, restoredDraftScreen(true, true, true, false, screen))
        }
    }
    @Test fun `active send stays in chat instead of reopening submitted draft`() {
        assertEquals(WearScreen.CHAT, restoredDraftScreen(true, true, true, true, WearScreen.CHAT))
    }
    @Test fun `unconfirmed delivery remains reachable when there is no draft`() {
        assertEquals(WearScreen.CHAT, restoredDraftScreen(true, false, true, false, null))
    }
    @Test fun `pairing remains required and ordinary dictation opens review`() {
        assertEquals(WearScreen.PAIR, restoredDraftScreen(false, true, true, false, null))
        assertEquals(WearScreen.TRANSCRIPT, restoredDraftScreen(true, true, false, false, WearScreen.HOME))
    }

    @Test fun leavingANewDraftOffersKeepOrDiscard() {
        val ask = draftLeaveQuestion(isNew = true)
        org.junit.Assert.assertEquals("Discard", ask.discard)
        org.junit.Assert.assertEquals("Don't keep", draftLeaveQuestion(isNew = false).discard)
    }

    @Test fun steeringAndQueuedMessagesAreLabelled() {
        org.junit.Assert.assertEquals("Steering", userDeliveryLabel("steer"))
        org.junit.Assert.assertEquals("Queued", userDeliveryLabel("queued"))
        org.junit.Assert.assertNull(userDeliveryLabel(null))
        org.junit.Assert.assertNull(userDeliveryLabel("other"))
    }
}
