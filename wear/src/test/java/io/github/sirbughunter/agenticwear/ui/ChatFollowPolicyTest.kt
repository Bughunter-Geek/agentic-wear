package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFollowPolicyTest {
    private val initialMessage = ChatMessage(
        id = "assistant-1",
        turnId = "turn-1",
        role = ChatRole.ASSISTANT,
        text = "Working",
        phase = ChatPhase.COMMENTARY,
    )

    @Test
    fun `same-count streaming text revisions keep following the bottom`() {
        val previous = revision(messages = listOf(initialMessage), thinking = true)
        val current = revision(messages = listOf(initialMessage.copy(text = "Working on the fix")), thinking = true)

        assertTrue(shouldFollowChatRevision(false, true, previous, current))
    }

    @Test
    fun `active to idle revision keeps the final response at the bottom`() {
        val previous = revision(messages = listOf(initialMessage), thinking = true)
        val current = revision(
            messages = listOf(initialMessage.copy(text = "Done", phase = ChatPhase.FINAL_ANSWER)),
            thinking = false,
        )

        assertTrue(shouldFollowChatRevision(false, true, previous, current))
    }

    @Test
    fun `streaming revisions do not pull a reader back after scrolling away`() {
        val previous = revision(messages = listOf(initialMessage), thinking = true)
        val current = revision(messages = listOf(initialMessage.copy(text = "More detail")), thinking = true)

        assertFalse(shouldFollowChatRevision(false, false, previous, current))
    }

    private fun revision(messages: List<ChatMessage>, thinking: Boolean) = ChatFollowRevision(
        messages = messages,
        agentThinking = thinking,
        error = null,
        sendNotice = null,
    )
}

class ChatFollowIntentTest {
    private fun rev(vararg ids: String, status: String? = null) = ChatFollowRevision(
        ids.map { ChatMessage(it, "t", ChatRole.ASSISTANT, it, ChatPhase.FINAL_ANSWER) }, true, null, null, status)

    @Test
    fun `several rows appended at once still follow while following`() {
        val intent = ChatScrollIntent()
        assertTrue(shouldFollowChatRevision(false, intent.followLatest, rev("a"), rev("a", "b", "c", status = "Working")))
    }

    @Test
    fun `user scroll up stops following and returning to bottom resumes`() {
        val intent = ChatScrollIntent()
        intent.userInput(-50f)
        intent.settled(false)
        assertFalse(intent.followLatest)
        assertFalse(shouldFollowChatRevision(false, intent.followLatest, rev("a"), rev("a", "b")))
        intent.userInput(50f)
        intent.settled(true)
        assertTrue(shouldFollowChatRevision(false, intent.followLatest, rev("a"), rev("a", "b")))
    }

    @Test
    fun `tapping jump to newest follows again`() {
        val intent = ChatScrollIntent()
        intent.userInput(-50f)
        intent.jumpToLatest()
        assertTrue(shouldFollowChatRevision(false, intent.followLatest, rev("a"), rev("a", "b")))
    }

    @Test
    fun `no user scroll keeps the current intent`() {
        val intent = ChatScrollIntent()
        intent.userInput(-50f)
        intent.settled(false)
        intent.settled(true)
        assertFalse(intent.followLatest)
    }
}
