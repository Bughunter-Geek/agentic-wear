package io.github.sirbughunter.agenticwear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.TextUnit

/** Keeps recently scrolled-off formatting for this chat. Text edits and theme changes use new keys. */
internal class ChatMarkdownCache {
    private data class Key(val text: String, val color: Color, val accent: Color, val background: Color, val size: TextUnit)
    private val recent = LinkedHashMap<Key, AnnotatedString>(16, .75f, true)
    private var characters = 0

    fun render(text: String, color: Color, accent: Color, background: Color, size: TextUnit): AnnotatedString {
        val key = Key(text, color, accent, background, size)
        recent[key]?.let { return it }
        val rendered = markdownToAnnotatedString(text, color, accent, background, size)
        val cost = text.length + rendered.length
        if (cost > MAX_CHARACTERS) return rendered
        while (recent.size >= MAX_ENTRIES || characters + cost > MAX_CHARACTERS) {
            val entries = recent.entries.iterator()
            val oldest = entries.next()
            characters -= oldest.key.text.length + oldest.value.length
            entries.remove()
        }
        recent[key] = rendered
        characters += cost
        return rendered
    }

    private companion object {
        const val MAX_ENTRIES = 24
        const val MAX_CHARACTERS = 32 * 1024
    }
}

internal val LocalChatMarkdownCache = staticCompositionLocalOf<ChatMarkdownCache?> { null }

@Composable
internal fun rememberChatMarkdown(text: String, color: Color, accent: Color, background: Color, size: TextUnit): AnnotatedString {
    val cache = LocalChatMarkdownCache.current
    return remember(cache, text, color, accent, background, size) {
        cache?.render(text, color, accent, background, size) ?: markdownToAnnotatedString(text, color, accent, background, size)
    }
}
