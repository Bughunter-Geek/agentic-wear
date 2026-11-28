package io.github.sirbughunter.agenticwear.notification

import io.github.sirbughunter.agenticwear.data.claimHandledEvent
import io.github.sirbughunter.agenticwear.model.AlertKind
import org.junit.Assert.*
import org.junit.Test

class FinalReplyNotificationTest {
    @Test fun finalReplyAlwaysUsesSystemNotificationAndPopSoundEvenWhenDisplayIsOff() {
        for (foreground in listOf(true, false)) for (interactive in listOf(true, false)) {
            val presentation = alertPresentation(true, true, foreground, AlertKind.COMPLETE, interactive)
            assertTrue("foreground=$foreground interactive=$interactive", presentation.postsNotification())
            assertEquals(AppSound.POP, alertSound(presentation, AlertKind.COMPLETE))
        }
    }

    @Test fun foregroundCompletionVibrationDoesNotDependOnOptionalPopSound() {
        val presentation = alertPresentation(true, true, true, AlertKind.COMPLETE)
        assertFalse(shouldPlayPop(false, android.app.NotificationManager.INTERRUPTION_FILTER_ALL))
        assertTrue(presentation.postsNotification())
    }

    @Test fun duplicateOrSuppressedCompletionCannotVibrateOrPopInAnyPowerState() {
        for (first in listOf(true, false)) for (notify in listOf(true, false)) {
            if (first && notify) continue
            for (foreground in listOf(true, false)) for (interactive in listOf(true, false)) {
                val p = alertPresentation(first, notify, foreground, AlertKind.COMPLETE, interactive)
                assertFalse(p.postsNotification())
                assertNull(alertSound(p, AlertKind.COMPLETE))
            }
        }
    }

    @Test fun screenOffRoutesActionableAlertsThroughSystemInsteadOfForegroundSound() {
        for (kind in listOf(AlertKind.PERMISSION, AlertKind.ERROR, AlertKind.QUESTION)) {
            val p = alertPresentation(true, true, true, kind, isInteractive = false)
            assertEquals(AlertPresentation.NOTIFY, p)
            assertNull(alertSound(p, kind))
        }
    }

    @Test fun receiptLookupKeepsItsOwnRequestQuietButAlertsForUnrelatedFinalReplies() {
        val quiet = setOf("saved-original", "other-old-check")
        assertFalse(shouldNotifyInboxPayload(true, "turn.error", "saved-original", quiet))
        assertFalse(shouldNotifyInboxPayload(true, "turn.error", "other-old-check", quiet))
        assertTrue(shouldNotifyInboxPayload(true, "terminal.completed", "new-turn", quiet))
        assertTrue(shouldNotifyInboxPayload(true, "terminal.completed", "", quiet)) // Native alerts need not carry a request ID.
        assertFalse(shouldNotifyInboxPayload(false, "terminal.completed", "new-turn", quiet))
    }

    @Test fun receiptFetchAndLaterPushPresentTheNewReplyExactlyOnce() {
        var persisted: String? = null
        fun present(requestId: String, eventId: String, quiet: Set<String>, kind: String = "terminal.completed"): AlertPresentation = alertPresentation(
            claimHandledEvent(eventId, { persisted }, { persisted = it }),
            shouldNotifyInboxPayload(true, kind, requestId, quiet),
            appInForeground = true, kind = AlertKind.COMPLETE, isInteractive = false,
        )
        assertFalse(present("saved", "saved-event", setOf("saved"), "turn.error").postsNotification())
        assertTrue(present("new", "new-event", setOf("saved")).postsNotification())
        assertFalse(present("new", "new-event", emptySet()).postsNotification())
        assertFalse(present("saved", "saved-event", emptySet()).postsNotification())
    }

    @Test fun realCompletionOfTheCheckedMessageStillAlerts() {
        val quiet = setOf("saved-original")
        for (kind in listOf("terminal.completed", "terminal.failed", "terminal.interrupted", "approval.request", "question.request")) {
            assertTrue(kind, shouldNotifyInboxPayload(true, kind, "saved-original", quiet))
        }
        assertTrue(shouldNotifyInboxPayload(true, "turn.error", "unrelated", quiet))
    }

    @Test fun liveDotSuppressionRemainsScopedToTheSpokenCompletion() {
        fun p(threadId: String) = alertPresentation(true,
            !suppressCompletionDuringDotCall(AlertKind.COMPLETE, threadId, "dot:lumen", "live"),
            true, AlertKind.COMPLETE, false)
        assertFalse(p("dot:lumen").postsNotification())
        assertTrue(p("local:work").postsNotification())
        assertTrue(p("cloud:work").postsNotification())
    }

    @Test fun delayedReplyDuringSleepRemainsEligibleAgainstOriginalSessionBoundary() {
        val sessionStarted = 1_000L
        val completedWhileAsleep = 5_000L
        val displayWoke = 10_000L
        assertTrue(shouldPostAlertNotification(true, completedWhileAsleep, sessionStarted))
        // Moving the cutoff forward on every onStart loses this exact reply.
        assertFalse(shouldPostAlertNotification(true, completedWhileAsleep, displayWoke))
        assertFalse(shouldPostAlertNotification(true, sessionStarted - 1, sessionStarted))
    }
}
