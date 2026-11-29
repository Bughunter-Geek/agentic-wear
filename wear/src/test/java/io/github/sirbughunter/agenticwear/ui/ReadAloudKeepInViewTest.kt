package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudKeepInViewTest {
    @Test fun `a sentence pushed above or below the clear area counts as hidden`() {
        assertFalse(readingLineHidden(100f, 160f, 84f, 200f))
        assertFalse(readingLineHidden(81f, 203f, 84f, 200f))
        assertTrue(readingLineHidden(40f, 90f, 84f, 200f))
        assertTrue(readingLineHidden(190f, 250f, 84f, 200f))
    }

    @Test fun `the chat rests at its end while the spoken line stays clear there, else the line is centred`() {
        assertEquals(30f, readingScrollDistance(150f, 170f, 84f, 200f, 30f), 0f)
        // Resting at the end would push this line above the clear area, so it is centred instead.
        assertEquals(-42f, readingScrollDistance(90f, 110f, 84f, 200f, 60f), 0f)
        assertEquals(108f, readingScrollDistance(240f, 260f, 84f, 200f, null), 0f)
    }

    @Test fun `the reader's own scrolling is counted so a correction yields to it`() {
        val intent = ChatScrollIntent()
        val before = intent.inputs
        intent.userInput(0f)
        assertEquals(before, intent.inputs)
        intent.userInput(-12f)
        assertEquals(before + 1, intent.inputs)
    }
}
