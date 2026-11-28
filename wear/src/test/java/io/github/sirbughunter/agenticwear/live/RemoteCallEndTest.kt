package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteCallEndTest {
    @Test fun `an orderly channel close over connected media is a normal hang-up`() {
        assertEquals("ended", channelCloseStatus("connected", channelOpened = true))
    }
    @Test fun `a channel that closes without an established call stays a failure`() {
        assertEquals("failed", channelCloseStatus("connected", channelOpened = false))
        assertEquals("failed", channelCloseStatus("connecting", channelOpened = true))
        assertEquals("failed", channelCloseStatus("failed", channelOpened = true))
        assertEquals("failed", channelCloseStatus("disconnected", channelOpened = true))
    }
    @Test fun `session closed ends an established call unless the server reports a problem`() {
        assertEquals("ended", sessionClosedStatus("client_request", established = true))
        assertEquals("ended", sessionClosedStatus("agent_ended", established = true))
        assertEquals("ended", sessionClosedStatus(null, established = true))
        assertEquals("failed", sessionClosedStatus("server_error", established = true))
        assertEquals("failed", sessionClosedStatus("session_timeout", established = true))
        assertEquals("failed", sessionClosedStatus("client_request", established = false))
    }
    @Test fun `a normal remote end records no failed-call alert`() {
        assertNull(liveVoiceFailureAlert("call", "thread", "Lumen", null, "REMOTE_CLOSED", 1L))
    }
}
