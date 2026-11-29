package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingBeatTest {
    @Test fun `each mark keeps its own beat and the orb its breath`() {
        assertEquals(2.2f, thinkingBeatSeconds(ProviderMark.CLAUDE), 0f)
        assertEquals(2.6f, thinkingBeatSeconds(ProviderMark.GEMINI), 0f)
        assertEquals(ORB_THINKING_BREATH_S, thinkingBeatSeconds(null), 0f)
    }

    @Test fun `the Thinking light crosses the label while the mark moves and rests with it`() {
        val beat = 2.2f
        assertEquals(-.25f, beatShimmerPosition(0f, beat)!!, 1e-4f)
        assertEquals(.5f, beatShimmerPosition(beat * .3f, beat)!!, 1e-3f)
        assertNull(beatShimmerPosition(beat * .61f, beat))
        assertNull(beatShimmerPosition(beat * .99f, beat))
        assertNotNull(beatShimmerPosition(beat * 3f + .01f, beat))
    }

    @Test fun `the light sets off together with the Claude spark's turn`() {
        for (cycle in 0..3) {
            val start = cycle * thinkingBeatSeconds(ProviderMark.CLAUDE) + .05f
            assertTrue(sparkTurnProgress(start) > 0f)
            assertNotNull(beatShimmerPosition(start, thinkingBeatSeconds(ProviderMark.CLAUDE)))
        }
    }
}
