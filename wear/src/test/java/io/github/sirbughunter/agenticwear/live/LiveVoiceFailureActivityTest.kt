package io.github.sirbughunter.agenticwear.live

import io.github.sirbughunter.agenticwear.model.AlertKind
import org.junit.Assert.*
import org.junit.Test

class LiveVoiceFailureActivityTest {
    @Test fun `failed startup is a scoped timestamped error`() {
        val row = requireNotNull(liveVoiceFailureAlert(
            "call-42", "dot:local", "Local task", " Signaling\n timed out ", "OTHER", 1234L,
        ))
        assertEquals(AlertKind.ERROR, row.kind)
        assertEquals("live-voice-error:call-42", row.eventId)
        assertEquals("dot:local", row.threadId)
        assertEquals("Live voice failed · Local task", row.title)
        assertEquals("Signaling timed out", row.detail)
        assertEquals(1234L, row.occurredAtMillis)
    }

    @Test fun `user stop and task removal cannot create error rows`() {
        assertNull(liveVoiceFailureAlert("call-1", "chat", "Chat", null, "USER", 1))
        assertNull(liveVoiceFailureAlert("call-1", "chat", "Chat", "Remote closed", "USER", 1))
        assertNull(liveVoiceFailureAlert("call-1", "chat", "Chat", "Closed", "TASK_REMOVED", 1))
        assertNull(liveVoiceFailureAlert(null, "chat", "Chat", "Error", "OTHER", 1))
    }

    @Test fun `teardown and failure refer to one call identity`() {
        val failed = requireNotNull(liveVoiceFailureAlert("c1", "cloud-1", "Bark", "ICE failed", "MEDIA_FAILED", 100))
        val tornDown = requireNotNull(liveVoiceFailureAlert("c1", "cloud-1", "Bark", "Service stopped", "SERVICE_DESTROYED", 101))
        val next = requireNotNull(liveVoiceFailureAlert("c2", "cloud-1", "Bark", "ICE failed", "MEDIA_FAILED", 102))
        assertEquals(failed.eventId, tornDown.eventId)
        assertNotEquals(failed.eventId, next.eventId)
        assertEquals("cloud-1", tornDown.threadId)
    }

    @Test fun `preflight failure without an assigned chat remains readable and bounded`() {
        val row = requireNotNull(liveVoiceFailureAlert("preflight-1", "", "", "problem ".repeat(150), "PREFLIGHT", 42))
        assertEquals("Live voice call failed", row.title)
        assertEquals("", row.threadId)
        assertTrue(row.detail.length <= 300)
        assertFalse(row.detail.contains('\n'))
    }
    @Test fun `normal native endings are quiet but remote failures remain errors`() {
        for (reason in listOf("Call ended", "Cloud voice call ended", "Voice connection ended")) {
            assertNull(liveVoiceFailureAlert("call", "chat", "Chat", reason, "REMOTE_CLOSED", 1))
        }
        assertNotNull(liveVoiceFailureAlert("call", "chat", "Chat", "Cloud voice companion disconnected", "REMOTE_CLOSED", 1))
    }

}
