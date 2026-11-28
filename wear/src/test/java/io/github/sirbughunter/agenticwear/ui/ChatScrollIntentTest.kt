package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.*
import org.junit.Test

class ChatScrollIntentTest {
    @Test fun firstCrownOrFingerDeltaStopsFollowingBeforeAnimationStarts() {
        val intent = ChatScrollIntent()
        intent.userInput(-1f)
        assertFalse(intent.followLatest)
        // A cancellation/settle at the old bottom must not undo upward reading intent.
        intent.settled(atLatest = true)
        assertFalse(intent.followLatest)
    }

    @Test fun restingNearBottomDoesNotEnableFollowingAgain() {
        val intent = ChatScrollIntent()
        intent.userInput(-50f)
        intent.settled(false)
        repeat(10) { intent.settled(true) }
        assertFalse(intent.followLatest)
    }

    @Test fun onlyActuallyReachingBottomWhileMovingDownResumesFollowing() {
        val intent = ChatScrollIntent()
        intent.userInput(-10f)
        intent.settled(false)
        intent.userInput(8f)
        intent.settled(false)
        assertFalse(intent.followLatest)
        intent.userInput(2f)
        intent.settled(true)
        assertTrue(intent.followLatest)
    }

    @Test fun userCanInterruptJumpWithoutBeingPulledBackByItsCompletion() {
        val intent = ChatScrollIntent()
        intent.userInput(-20f)
        intent.jumpToLatest()
        assertTrue(intent.followLatest)
        intent.userInput(-1f)
        intent.settled(true)
        assertFalse(intent.followLatest)
    }

    @Test fun revisionsCannotCancelAnActiveScrollEvenDuringFirstPositioning() {
        val revision = ChatFollowRevision(emptyList(), false, null, null)
        assertFalse(shouldFollowChatRevision(true, true, null, revision, scrolling = true))
        assertFalse(shouldFollowChatRevision(false, true, null, revision, scrolling = true))
        assertFalse(shouldFollowChatRevision(true, false, null, revision, scrolling = false))
    }
}
