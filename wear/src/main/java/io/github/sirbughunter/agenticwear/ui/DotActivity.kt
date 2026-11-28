package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole

private val SEARCH_WORDS = Regex("""\b(search\w*|look(ing)? (it |this |that )?up|brows\w*|googl\w*|the web|online|sources?)\b""")
private val CODE_WORDS = Regex("""```|`[^`\n]+`|\b(code|coding|files?|edit\w*|patch\w*|implement\w*|refactor\w*|build\w*|compil\w*|tests?|testing|run(ning)?|scripts?|commit\w*|functions?|bugs?|fix\w*|repo\w*|debug\w*|deploy\w*)\b""")

/** What a busy Dot is doing, from its latest progress update in the running turn: look-ups search, code work types, the rest thinks. */
internal fun dotActivity(messages: List<ChatMessage>): DotMood {
    val turn = messages.lastOrNull()?.turnId ?: return DotMood.THINKING
    val update = messages.lastOrNull { it.turnId == turn && it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.COMMENTARY }
        ?.text?.lowercase() ?: return DotMood.THINKING
    return when {
        SEARCH_WORDS.containsMatchIn(update) -> DotMood.SEARCHING
        CODE_WORDS.containsMatchIn(update) -> DotMood.WORKING
        else -> DotMood.THINKING
    }
}

internal fun DotMood.activityLabel(): String = when (this) {
    DotMood.WORKING -> "Working"
    DotMood.SEARCHING -> "Searching"
    else -> "Thinking"
}
