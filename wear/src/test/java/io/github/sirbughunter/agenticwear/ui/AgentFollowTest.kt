package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.AgentActivity
import io.github.sirbughunter.agenticwear.model.AgentActivityStatus
import org.junit.Assert.*
import org.junit.Test

class AgentFollowTest {
    private val working = ChatFollowRevision(emptyList(), true, null, null,
        agents = listOf(AgentActivity("child", "Subagent", "Delegated task", AgentActivityStatus.RUNNING, 1)))
    private val finished = working.copy(agents = working.agents.map { it.copy(status = AgentActivityStatus.COMPLETED, updatedAtMillis = 2) })
    @Test fun `agent status updates follow when user is reading newest content`() {
        assertTrue(shouldFollowChatRevision(false, true, working, finished))
    }
    @Test fun `agent status never pulls user away from earlier messages or ongoing gesture`() {
        assertFalse(shouldFollowChatRevision(false, false, working, finished))
        assertFalse(shouldFollowChatRevision(false, true, working, finished, scrolling = true))
    }
}
