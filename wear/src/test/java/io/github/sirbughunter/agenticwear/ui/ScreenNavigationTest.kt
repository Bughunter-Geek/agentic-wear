package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.*
import org.junit.Test

class ScreenNavigationTest {
    private val home = ScreenNavigation(listOf(WearScreen.HOME))

    @Test fun settingsReturnsToChatsWithReverseMotion() {
        val settings = home.moveTo(WearScreen.SESSIONS).moveTo(WearScreen.SETTINGS)
        assertFalse(settings.backwards)
        assertEquals(WearScreen.SESSIONS, settings.parent)
        val back = settings.moveTo(settings.parent)
        assertTrue(back.backwards)
        assertEquals(listOf(WearScreen.HOME, WearScreen.SESSIONS), back.path)
        assertEquals(WearScreen.SESSIONS, settings.parent) // outgoing content retains its backdrop
    }

    @Test fun swipeSuppressesOnlyTheTransitionItCompleted() {
        val chats = home.moveTo(WearScreen.SESSIONS)
        val returned = chats.moveTo(WearScreen.HOME, swiped = true)
        assertTrue(returned.fromSwipe)
        val immediatelyReopened = returned.moveTo(WearScreen.SESSIONS)
        assertFalse(immediatelyReopened.fromSwipe)
        assertFalse(immediatelyReopened.backwards)
    }

    @Test fun rapidBackThenForwardKeepsTheCorrectParent() {
        val chat = home.moveTo(WearScreen.SESSIONS).moveTo(WearScreen.CHAT)
        val back = chat.moveTo(WearScreen.SESSIONS)
        assertTrue(back.backwards)
        val reopened = back.moveTo(WearScreen.CHAT)
        assertFalse(reopened.backwards)
        assertEquals(WearScreen.SESSIONS, reopened.parent)
    }

    @Test fun returningHomeClearsIntermediateScreens() {
        val settings = home.moveTo(WearScreen.SESSIONS).moveTo(WearScreen.SETTINGS)
        assertEquals(home.path, settings.moveTo(WearScreen.HOME).path)
    }

    @Test fun backAfterSendingSkipsTheEmptyComposer() {
        val sent = home.moveTo(WearScreen.TRANSCRIPT).moveTo(WearScreen.CHAT, composerDone = true)
        assertEquals(listOf(WearScreen.HOME, WearScreen.CHAT), sent.path)
        val fromChat = home.moveTo(WearScreen.CHAT).moveTo(WearScreen.REPLY).moveTo(WearScreen.TRANSCRIPT).moveTo(WearScreen.CHAT, composerDone = true)
        assertEquals(WearScreen.HOME, fromChat.parent)
    }

    @Test fun anUnsentDraftKeepsItsPlaceInHistory() {
        val settings = home.moveTo(WearScreen.TRANSCRIPT).moveTo(WearScreen.SETTINGS, composerDone = false)
        assertEquals(WearScreen.TRANSCRIPT, settings.parent)
    }
}
