package io.github.sirbughunter.agenticwear.voice

import org.junit.Assert.*
import org.junit.Test

class ReadAloudReplyTest {
    @Test fun preservesEveryFormattedCharacterBeyondBothOldLimits() {
        val markdown = "# Reply\n" + (1..6000).joinToString(" ") { "word$it" } + " final sentinel"
        val plain = speechPlainText(markdown, maxChars = Int.MAX_VALUE)
        val chunks = readAloudTextChunks(plain).toList()
        assertTrue(plain.length > 12000)
        assertTrue(chunks.all { it.isNotBlank() && it.length <= 480 })
        assertEquals(plain, chunks.joinToString(""))
        assertTrue(chunks.last().endsWith("final sentinel"))
    }

    @Test fun handlesUnbrokenTextAndSurrogatesAtTheBoundary() {
        for (text in listOf("x".repeat(480) + " " + "y".repeat(1000), "x".repeat(960), "x".repeat(479) + "😀" + "z".repeat(1000), "😀".repeat(10000))) {
            val chunks = readAloudTextChunks(text).toList()
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.isNotBlank() && it.length in 1..480 })
            assertTrue(chunks.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
        }
        assertFalse(readAloudTextChunks("").iterator().hasNext())
    }

    @Test fun legacyStartingPointUsesTheSameBoundariesWithoutReformattingOrInsertingSpaces() {
        val plain = "x".repeat(1000) + " last words"
        val chunks = readAloudTextChunks(plain).toList()
        assertEquals(plain.substring(chunks.first().length), readAloudTextChunks(plain).drop(1).joinToString(""))
    }
}
