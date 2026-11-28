package io.github.sirbughunter.agenticwear.notification

import io.github.sirbughunter.agenticwear.model.AlertKind
import org.junit.Assert.*
import org.junit.Test

class LiveCallNotificationPolicyTest {
    @Test fun spokenCompletionIsSuppressedOnlyForTheSameLiveDot() {
        assertTrue(suppressCompletionDuringDotCall(AlertKind.COMPLETE, "dot:fixture", "dot:fixture", "live"))
        assertTrue(suppressCompletionDuringDotCall(AlertKind.COMPLETE, "dot:fixture", "dot:fixture", "reconnecting"))
        assertFalse(suppressCompletionDuringDotCall(AlertKind.COMPLETE, "dot:other", "dot:fixture", "live"))
        assertFalse(suppressCompletionDuringDotCall(AlertKind.COMPLETE, "local:fixture", "local:fixture", "live"))
        for (phase in listOf("idle", "creating", "connecting", "ending", "error")) {
            assertFalse(suppressCompletionDuringDotCall(AlertKind.COMPLETE, "dot:fixture", "dot:fixture", phase))
        }
    }

    @Test fun questionsPermissionsAndErrorsRemainActionableDuringTheCall() {
        for (kind in listOf(AlertKind.QUESTION, AlertKind.PERMISSION, AlertKind.ERROR)) {
            assertFalse(suppressCompletionDuringDotCall(kind, "dot:fixture", "dot:fixture", "live"))
        }
    }

    @Test fun notificationDiagnosticsNameLiveCallSuppressionWithoutChangingDuplicateOrDisabledDecisions() {
        assertEquals(AlertDecision.SUPPRESSED_LIVE_CALL, alertDecision(true, true, 1000L, null, true))
        assertEquals(AlertDecision.DUPLICATE, alertDecision(false, true, 1000L, null, true))
        assertEquals(AlertDecision.SUPPRESSED_NOTIFY_OFF, alertDecision(true, false, 1000L, null, true))
    }
}
