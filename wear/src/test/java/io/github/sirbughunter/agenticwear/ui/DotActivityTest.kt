package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import org.junit.Assert.assertEquals
import org.junit.Test

class DotActivityTest {
    private fun update(text: String, turn: String = "t2") = ChatMessage("u-$text", turn, ChatRole.ASSISTANT, text, ChatPhase.COMMENTARY)
    private val ask = ChatMessage("q", "t2", ChatRole.USER, "Can you help?", ChatPhase.UNKNOWN)

    @Test fun noProgressUpdateMeansThinking() = assertEquals(DotMood.THINKING, dotActivity(listOf(ask)))
    @Test fun codeWorkTypes() = assertEquals(DotMood.WORKING, dotActivity(listOf(ask, update("Editing `Main.kt` and running the tests"))))
    @Test fun lookUpsSearch() = assertEquals(DotMood.SEARCHING, dotActivity(listOf(ask, update("Searching the web for the release date"))))
    @Test fun plainReasoningThinks() = assertEquals(DotMood.THINKING, dotActivity(listOf(ask, update("Weighing both options for you"))))
    @Test fun anOlderTurnsUpdateDoesNotCount() =
        assertEquals(DotMood.THINKING, dotActivity(listOf(update("Fixing the build", turn = "t1"), ask)))
}
