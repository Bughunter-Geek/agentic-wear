package io.github.sirbughunter.agenticwear

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatReadingWindowTest {
    @Test fun chatEntryGetsAMinuteAndNewTextRenewsIt() {
        val window = ChatReadingWindow()
        window.update("chat-a", true, 1_000L)
        assertEquals(60_000L, window.remainingMillis(1_000L))
        window.update("chat-a", true, 10_000L)
        assertEquals(1L, window.remainingMillis(60_999L))
        window.onNewContent(50_000L)
        assertEquals(60_000L, window.remainingMillis(50_000L))
        assertEquals(0L, window.remainingMillis(110_000L))
    }

    @Test fun waitingForTheAgentKeepsItAwakeButNotForeverWithoutATouch() {
        val window = ChatReadingWindow()
        window.update("chat-a", true, 0L)
        assertEquals(9L * 60_000L, window.remainingMillis(60_000L, working = true))
        assertEquals(0L, window.remainingMillis(60_000L, working = false))
        assertEquals(0L, window.remainingMillis(CHAT_WAITING_LIMIT_MS, working = true))
        // New text never stretches past ten minutes without a touch.
        window.onNewContent(CHAT_WAITING_LIMIT_MS - 1_000L)
        assertEquals(0L, window.remainingMillis(CHAT_WAITING_LIMIT_MS))
        window.onInteraction(CHAT_WAITING_LIMIT_MS + 5_000L)
        assertEquals(CHAT_WAITING_LIMIT_MS, window.remainingMillis(CHAT_WAITING_LIMIT_MS + 5_000L, working = true))
    }

    @Test fun TouchOrCrownInteractionRestartsTheReadingWindow() {
        val window = ChatReadingWindow()
        window.update("chat-a", true, 0L)
        window.onInteraction(15_000L)
        assertEquals(60_000L, window.remainingMillis(15_000L))
        assertEquals(0L, window.remainingMillis(75_000L))
        window.onInteraction(80_000L)
        assertEquals(60_000L, window.remainingMillis(80_000L))
    }

    @Test fun LeavingChatImmediatelyReleasesAndInteractionsElsewhereDoNotKeepItAwake() {
        val window = ChatReadingWindow()
        window.update("chat-a", true, 0L)
        window.update(null, true, 1_000L)
        window.onInteraction(2_000L)
        window.onNewContent(2_000L)
        assertEquals(0L, window.remainingMillis(2_000L, working = true))
    }

    @Test fun PauseFocusLossOrAmbientReleasesAndReturningGetsAFreshWindow() {
        val window = ChatReadingWindow()
        window.update("chat-a", true, 0L)
        window.update("chat-a", false, 1_000L)
        window.onInteraction(2_000L)
        assertEquals(0L, window.remainingMillis(2_000L))
        window.update("chat-a", false, 5_000L)
        assertEquals(0L, window.remainingMillis(5_000L))
        window.update("chat-a", true, 10_000L)
        assertEquals(60_000L, window.remainingMillis(10_000L))
    }

    @Test fun SwitchingChatsStartsANewBoundedWindow() {
        val window = ChatReadingWindow()
        window.update("chat-a", true, 0L)
        window.update("chat-b", true, 15_000L)
        assertEquals(60_000L, window.remainingMillis(15_000L))
        assertEquals(0L, window.remainingMillis(75_000L))
    }
}
