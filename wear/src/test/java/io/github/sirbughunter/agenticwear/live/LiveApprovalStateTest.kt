package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.*
import org.junit.Test

class LiveApprovalStateTest {
    private val pending = LiveVoiceState(phase = "live", taskPhase = "approval", approvalId = "a",
        approvalDetail = "Exact tool parameters", canApprove = true)

    @Test fun eligibleRequestAppearsDuringAnExistingCall() {
        val next = LiveVoiceState(phase = "live").withTaskApproval("approval", "Permission requested", "a", "Exact tool parameters", true, null)
        assertEquals("a", next.decisionRequestId())
        assertEquals("Exact tool parameters", next.approvalDetail)
        assertEquals("live", next.phase)
    }
    @Test fun repeatedPendingSnapshotsCannotReenableASentDecision() {
        val next = pending.copy(deciding = true).withTaskApproval("approval", "Permission requested", "a", "Exact tool parameters", true, null)
        assertTrue(next.deciding)
        assertNull(next.decisionRequestId())
    }
    @Test fun resolvedOrVanishedRequestClearsWithoutEndingTheCall() {
        for ((phase, resolved) in listOf("working" to "a", "interrupted" to null)) {
            val next = pending.copy(deciding = true).withTaskApproval(phase, "No longer pending", null, "", false, resolved)
            assertNull(next.approvalId)
            assertFalse(next.deciding)
            assertFalse(next.canApprove)
            assertEquals("live", next.phase)
        }
    }
    @Test fun aNewRequestHasItsOwnDecisionAndDetails() {
        val next = pending.copy(deciding = true).withTaskApproval("approval", "Permission requested", "b", "New request", true, null)
        assertEquals("b", next.decisionRequestId())
        assertEquals("New request", next.approvalDetail)
    }
    @Test fun reconnectAndRefreshCannotForgetAnUnconfirmedDecision() {
        val next = pending.copy(deciding = true).withConnection(false).withConnection(true)
            .withTaskApproval("approval", "Permission requested", "a", "Request", true, null)
        assertTrue(next.deciding)
        assertNull(next.decisionRequestId())
    }
    @Test fun displayOnlyOrDisconnectedRequestsNeverGainControls() {
        assertNull(pending.withTaskApproval("approval", "Review on desktop", "a", "Request", false, null).decisionRequestId())
        assertNull(pending.copy(phase = "reconnecting").withTaskApproval("approval", "Request", "a", "Request", true, null).decisionRequestId())
    }
    @Test fun resolvingADifferentRequestCannotDismissTheCurrentOne() {
        val next = pending.withTaskApproval("approval", "Permission requested", null, "", true, "old")
        assertEquals("a", next.decisionRequestId())
    }

    @Test fun conversationScopeSurvivesRefreshAndClearsWithItsRequest() {
        val next = pending.withTaskApproval("approval", "Permission", "a", "Conversation access", true, null, "conversation")
        assertEquals("conversation", next.approvalScope)
        assertEquals("a", next.decisionRequestId())
        val refreshed = next.copy(deciding = true).withTaskApproval("approval", "Permission", "a", "Conversation access", true, null, "conversation")
        assertNull(refreshed.decisionRequestId())
        assertEquals("conversation", refreshed.approvalScope)
        assertNull(refreshed.withTaskApproval("interrupted", "Resolved", null, "", false, null).approvalScope)
    }
    @Test fun unknownScopeCannotExposeAnApprovalAction() {
        assertNull(pending.withTaskApproval("approval", "Permission", "a", "Unknown scope", true, null, "always").decisionRequestId())
    }
}
