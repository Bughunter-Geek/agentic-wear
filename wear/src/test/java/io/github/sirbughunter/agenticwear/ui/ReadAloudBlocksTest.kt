package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import io.github.sirbughunter.agenticwear.voice.readAloudScript
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadAloudBlocksTest {
    private fun message(id: String, text: String, role: ChatRole = ChatRole.ASSISTANT,
        kind: ChatMessageKind = ChatMessageKind.MESSAGE, truncated: Boolean = false) =
        ChatMessage(id, "turn", role, text, ChatPhase.UNKNOWN, kind = kind, truncated = truncated)
    private fun blocks(messages: List<ChatMessage>, id: String) =
        readAloudBlocks(messages, id, readAloudScript(messages.first { it.id == id }.text)) { readAloudScript(it.text) }

    @Test fun theChipStepsByParagraphAndCrossesIntoTheNextMessageOfTheSameReply() {
        val chat = listOf(message("a1", "One. Two.\n\nThree."), message("a2", "Four."), message("u", "Go.", ChatRole.USER),
            message("a3", "Five."))
        fun playing(id: String, sentence: Int, positionMs: Long = 0L) = ReadAloudPlayback(id,
            readAloudScript(chat.first { it.id == id }.text),
            ReadAloudProgress(sentence, positionMs, waiting = false, paused = false, durationsMs = listOf(4_000L, 4_000L, 4_000L)))
        fun forward(playback: ReadAloudPlayback) =
            readAloudSkipForward(playback, chat) { readAloudScript(it.text) }?.let { it.messageId to it.sentence }
        assertEquals("a1" to 2, forward(playing("a1", 0)))
        assertEquals("a2" to 0, forward(playing("a1", 2)))
        assertEquals(null, forward(playing("a2", 0)))
        fun back(playback: ReadAloudPlayback) =
            readAloudSkipBack(playback, chat) { readAloudScript(it.text) }.let { it.messageId to it.sentence }
        // Under way in the second paragraph: restart it. Just begun: the paragraph before.
        assertEquals("a1" to 2, back(playing("a1", 2, 2_500L)))
        assertEquals("a1" to 0, back(playing("a1", 2, 300L)))
        // From the start of a message: the last paragraph of the one before it in this reply.
        assertEquals("a1" to 2, back(playing("a2", 0, 300L)))
        assertEquals("a2" to 0, back(playing("a2", 0, 2_000L)))
        // Never past your own message, and the reply's first paragraph just starts again.
        assertEquals("a3" to 0, back(playing("a3", 0)))
        assertEquals("a1" to 0, back(playing("a1", 0)))
    }

    @Test fun aReadingRunsThroughEveryLaterBlockOfTheReplyAndStopsAtTheUser() {
        val chat = listOf(message("u1", "Go.", ChatRole.USER), message("a1", "One. Two."), message("p", "Allow?", kind = ChatMessageKind.PERMISSION),
            message("a2", "Three."), message("empty", "---"), message("a3", "Four. Five. Six."), message("u2", "Thanks.", ChatRole.USER), message("a4", "Later."))
        assertEquals(listOf("a1" to 0, "a2" to 2, "a3" to 3), blocks(chat, "a1").map { it.messageId to it.first })
        assertEquals(listOf("a2" to 0, "a3" to 1), blocks(chat, "a2").map { it.messageId to it.first })
        assertEquals(listOf("a4" to 0), blocks(chat, "a4").map { it.messageId to it.first })
    }

    @Test fun automaticPathsShareClaimsAcrossRefreshesAndManualReplayStillWorks() {
        val chat = listOf(message("first", "An update."), message("second", "Another update."), message("final", "Done."))
        val history = ReadAloudHistory()
        val middle = blocks(chat, "second").take(1)
        assertEquals(1, history.claim("chat", middle, manual = false).size)
        assertEquals(listOf("first" to 0, "final" to 1),
            history.claim("chat", blocks(chat, "first"), manual = false).map { it.messageId to it.first })
        assertEquals(emptyList<ReadAloudBlock>(), history.claim("chat", middle, manual = false))
        assertEquals(1, history.claim("chat", middle, manual = true).size)
        assertEquals(1, history.claim("another-chat", middle, manual = false).size)
        history.rewritten("chat", "second", 1)
        assertEquals(1, history.resumeAt("chat", "second"))
        assertEquals(1, history.claim("chat", middle, manual = false).size)
        assertEquals(emptyList<ReadAloudBlock>(), history.claim("chat", middle, manual = false))
        history.forget("chat", "second")
        assertEquals(1, history.claim("chat", middle, manual = false).size)
    }

    @Test fun reopenedActivityRetainsAutoClaimsAndAShortenedFinalDoesNotRepeatItsLastSentence() {
        val pairing = PairedReadAloudHistory()
        val first = pairing.forBinding("pair-one")
        val block = blocks(listOf(message("a", "One.")), "a")
        assertEquals(1, first.claim("chat", block, manual = false).size)
        val reopened = pairing.forBinding("pair-one")
        assertEquals(0, reopened.claim("chat", block, manual = false).size)
        reopened.rewritten("chat", "a", 1)
        assertEquals(null, reopened.firstUnspoken("chat", "a", 1))
        assertEquals(0, reopened.claim("chat", block, manual = false).size)
        assertEquals(1, reopened.claim("chat", block, manual = true).size)
        assertEquals(1, pairing.forBinding("pair-two").claim("chat", block, manual = false).size)
    }

    @Test fun aBlockThatHasNotLoadedEndsTheReadingBeforeIt() {
        val chat = listOf(message("a1", "One."), message("a2", "Two, cut", truncated = true), message("a3", "Three."))
        assertEquals(listOf("a1"), blocks(chat, "a1").map { it.messageId })
        assertEquals(listOf("gone"), readAloudBlocks(chat, "gone", readAloudScript("Kept.")) { readAloudScript(it.text) }.map { it.messageId })
    }

    @Test fun progressOfTheWholeReadingIsShownAsProgressOfTheBlockBeingRead() {
        val chat = listOf(message("a1", "One. Two."), message("a2", "Three. Four."))
        val reading = blocks(chat, "a1")
        val whole = ReadAloudProgress(3, 400L, waiting = false, paused = false, durationsMs = listOf(1000L, 2000L, 3000L))
        assertEquals("a1", reading.blockAt(1).messageId)
        val block = reading.blockAt(whole.sentence)
        assertEquals("a2", block.messageId)
        assertEquals(whole.copy(sentence = 1, durationsMs = listOf(3000L, null)), block.progressOf(whole))
        assertEquals(listOf(1000L, 2000L), reading.first().progressOf(whole.copy(sentence = 0)).durationsMs)
    }
}
