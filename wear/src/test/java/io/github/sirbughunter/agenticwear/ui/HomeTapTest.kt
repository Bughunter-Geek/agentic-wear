package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeTapTest {
    @Test fun `a chat that can be called starts a call and a T3 Code chat opens`() {
        assertEquals(HomeTap.CALL, homeTap(null, "codex-1", callActive = false, callTaskId = ""))
        assertEquals(HomeTap.CALL, homeTap("dot", "dot:lumen", callActive = false, callTaskId = ""))
        assertEquals(HomeTap.CALL, homeTap(null, null, callActive = false, callTaskId = ""))
        assertEquals(HomeTap.OPEN_CHAT, homeTap("t3", "t3:abc", callActive = false, callTaskId = ""))
    }
    @Test fun `a running call is returned to only from the chat it belongs to`() {
        assertEquals(HomeTap.RETURN_TO_CALL, homeTap(null, "codex-1", callActive = true, callTaskId = "codex-1"))
        assertEquals(HomeTap.RETURN_TO_CALL, homeTap(null, "codex-1", callActive = true, callTaskId = ""))
        assertEquals(HomeTap.RETURN_TO_CALL, homeTap(null, null, callActive = true, callTaskId = "codex-1"))
        assertEquals(HomeTap.OPEN_CHAT, homeTap(null, "codex-2", callActive = true, callTaskId = "codex-1"))
        assertEquals(HomeTap.OPEN_CHAT, homeTap("t3", "t3:abc", callActive = true, callTaskId = "codex-1"))
    }
    @Test fun `the label under the figure names what the tap does`() {
        val idle = WearUiState()
        assertEquals(HomeLabelKind.TALK, homeLabelKind(idle, HomeTap.CALL))
        assertEquals(HomeLabelKind.OPEN, homeLabelKind(idle, HomeTap.OPEN_CHAT))
        assertEquals(HomeLabelKind.CALL, homeLabelKind(idle, HomeTap.RETURN_TO_CALL))
    }
}
