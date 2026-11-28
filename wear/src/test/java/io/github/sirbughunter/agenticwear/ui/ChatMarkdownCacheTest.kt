package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import org.junit.Assert.*
import org.junit.Test

class ChatMarkdownCacheTest {
    private val cache = ChatMarkdownCache()
    private fun render(text: String, accent: Color = Color.Cyan, size: TextUnit = 12.sp) =
        cache.render(text, Color.White, accent, Color.DarkGray, size)

    @Test fun returningToARowReusesItsFormattingAndChangesGetFreshSpans() {
        val text = "## Title\n[Read](https://example.com)\n```\ncode &amp;\n```"
        val original = render(text)
        assertSame(original, render(text))
        assertEquals(markdownToAnnotatedString(text), original)
        assertTrue(original.getStringAnnotations(READ_ALOUD_CODE, 0, original.length).isNotEmpty())
        assertNotEquals(original, render(text, accent = Color.Red))
        assertNotEquals(original, render(text, size = 18.sp))
        assertEquals("Updated", render("Updated").text)
    }

    @Test fun leastRecentlyUsedRowsAndExcessTextAreEvicted() {
        val first = render("first")
        val oldest = render("oldest")
        repeat(22) { render("entry $it") }
        assertSame(first, render("first"))
        render("one more")
        assertNotSame(oldest, render("oldest"))
        val large = "a".repeat(6000)
        val initialLarge = render(large)
        render("b".repeat(6000))
        render("c".repeat(6000))
        assertNotSame(initialLarge, render(large))
        val tooLarge = "d".repeat(17000)
        assertNotSame(render(tooLarge), render(tooLarge))
    }
}
