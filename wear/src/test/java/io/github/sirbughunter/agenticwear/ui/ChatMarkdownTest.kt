package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownTest {
    @Test fun `renders spaces from the rich text composer in numbered messages`() {
        assertEquals("1. Relay integration? \n2. Fix back animations. ",
            markdownToAnnotatedString("1. Relay integration?&#x20;\n2. Fix back animations.&#32;").text)
    }

    @Test fun `decodes named and unicode entities once outside code`() {
        assertEquals("A & B < C > D \"yes\" 'ok' \u00a0 🙂",
            markdownToAnnotatedString("A &amp; B &lt; C &gt; D &quot;yes&quot; &apos;ok&apos; &nbsp; &#x1F642;").text)
        assertEquals("&#x20; &unknown; &#xZZ; &#x20",
            markdownToAnnotatedString("&amp;#x20; &unknown; &#xZZ; &#x20").text)
    }

    @Test fun `keeps code examples and escaped entities literal`() {
        assertEquals("&#x20;\n&amp; &#32;\n&#x20;",
            markdownToAnnotatedString("`&#x20;`\n```html\n&amp; &#32;\n```\n\\&#x20;").text)
    }

    @Test fun `encoded emphasis markers do not become formatting`() {
        val rendered = markdownToAnnotatedString("&#42;literal&#42; [A &amp; B](https://example.com)")
        assertEquals("*literal* A & B", rendered.text)
        assertEquals(1, rendered.spanStyles.size) // Only the actual Markdown link is styled.
    }

    @Test fun `invalid unicode entities cannot crash a message`() {
        assertEquals("� � �", markdownToAnnotatedString("&#0; &#xD800; &#1114112;").text)
    }

    @Test
    fun `renders common Markdown without exposing control markers`() {
        val rendered = markdownToAnnotatedString(
            """
            ## Result

            This is **bold**, *italic*, and `code`.

            - First
            - [Second](https://example.com)
            """.trimIndent(),
        )

        assertEquals(
            "Result\n\nThis is bold, italic, and code.\n\n• First\n• Second",
            rendered.text,
        )
        assertFalse(rendered.text.contains("**"))
        assertFalse(rendered.text.contains("https://"))
        assertTrue(rendered.spanStyles.isNotEmpty())
    }

    @Test
    fun `keeps fenced code line breaks while removing the fence`() {
        val rendered = markdownToAnnotatedString(
            """
            ```kotlin
            val answer = 42
            println(answer)
            ```
            """.trimIndent(),
        )

        assertEquals("val answer = 42\nprintln(answer)", rendered.text)
        assertFalse(rendered.text.contains("```"))
    }
    @Test fun `list paragraphs have hanging indents and preserve nesting`() {
        val rendered = markdownToAnnotatedString("- Parent with a long wrapped sentence\n  - Child\n    12. Grandchild")
        assertEquals("• Parent with a long wrapped sentence\n• Child\n12. Grandchild", rendered.text)
        val indents = rendered.paragraphStyles.map { it.item.textIndent!! }
        assertEquals(3, indents.size)
        assertTrue(indents.all { it.firstLine.value > 0 && it.restLine.value > it.firstLine.value })
        assertTrue(indents[1].firstLine.value > indents[0].firstLine.value)
        assertTrue(indents[2].firstLine.value > indents[1].firstLine.value)
    }

    @Test fun `list indentation does not leak into prose or fenced code`() {
        val rendered = markdownToAnnotatedString("- Item\n\nPlain text\n```\n  - code\n```")
        assertEquals(1, rendered.paragraphStyles.size)
        assertTrue(rendered.paragraphStyles.single().end <= rendered.text.indexOf("Plain text"))
        assertTrue(rendered.text.contains("  - code"))
    }

    @Test fun `multi digit ordered markers reserve a wider hanging indent`() {
        val rendered = markdownToAnnotatedString("1. First\n100. Last")
        val indents = rendered.paragraphStyles.map { it.item.textIndent!! }
        assertEquals(indents[0].firstLine, indents[1].firstLine)
        assertTrue(indents[1].restLine.value > indents[0].restLine.value)
    }

}
