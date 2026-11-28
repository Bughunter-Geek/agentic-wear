package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.assertEquals
import org.junit.Test

class QuestionMessageTextTest {
    private val title = "Can you see this question and both answer options correctly on your Watch?"
    private val options = listOf("Yes, the question and options appear correctly", "No, something is missing or incorrect")
    private val fallback = (listOf(title) + options.map { "- $it" }).joinToString("\n")
    private val message = ChatMessage(id = "question", turnId = "turn", role = ChatRole.ASSISTANT,
        text = fallback, phase = ChatPhase.FINAL_ANSWER, questions = listOf(ChatQuestion(title, options)), questionItemId = "question")

    @Test fun `native title and option fallback is replaced by the live card`() {
        assertEquals("", questionMessageBody(message))
    }
    @Test fun `polled title placeholder does not precede the live card`() {
        assertEquals("", questionMessageBody(message.copy(text = title)))
        val reopening = WearUiState(selectedThreadId = "chat", openingChatThreadId = "chat")
        org.junit.Assert.assertTrue(isChatHistoryLoading(reopening))
        // History refresh hides controls without bringing the duplicate text back.
        assertEquals("", questionMessageBody(message))
    }
    @Test fun `distinct explanatory text is retained`() {
        val text = "Choose carefully. This changes the next step."
        assertEquals(text, questionMessageBody(message.copy(text = text)))
        val withIntroduction = "$text\n\n$fallback"
        assertEquals(text, questionMessageBody(message.copy(text = withIntroduction)))
        assertEquals(text, questionMessageBody(message.copy(text = "$fallback\n\n$text")))
    }
    @Test fun `answered canceled and locally hidden cards retain readable history`() {
        assertEquals(fallback, questionMessageBody(message.copy(answered = true)))
        assertEquals(fallback, questionMessageBody(message.copy(questions = emptyList())))
    }
    @Test fun `free text questions without options are not duplicated`() {
        val free = message.copy(text = title, questions = listOf(ChatQuestion(title, emptyList())))
        assertEquals("", questionMessageBody(free))
    }
    @Test fun `wire whitespace differences do not create a second representation`() {
        assertEquals("", questionMessageBody(message.copy(text = "  " + fallback.replace("\n", "\r\n  ") + "  ")))
    }
    @Test fun `other questions stay readable when the card only renders the first`() {
        val multiple = message.copy(questions = message.questions + ChatQuestion("Second question?", listOf("A", "B")))
        assertEquals(fallback, questionMessageBody(multiple))
    }
    @Test fun `ordinary text and user messages are never removed`() {
        assertEquals(fallback, questionMessageBody(message.copy(questions = emptyList())))
        assertEquals(fallback, questionMessageBody(message.copy(role = ChatRole.USER)))
        val code = "```\n$fallback\n```"
        assertEquals(code, questionMessageBody(message.copy(text = code)))
    }
}
