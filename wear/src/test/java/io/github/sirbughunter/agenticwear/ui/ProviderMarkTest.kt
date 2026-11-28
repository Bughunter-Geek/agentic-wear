package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderMarkTest {
    @Test fun `a Claude model shows the Claude mark and a Gemini model the Gemini mark`() {
        assertEquals(ProviderMark.CLAUDE, providerMarkFor("claude-fable-5-2", "claudeAgent"))
        assertEquals(ProviderMark.GEMINI, providerMarkFor("gemini-4-argon", "antigravity"))
        assertEquals(ProviderMark.GEMINI, providerMarkFor("Gemini-3.8-Flash", null))
    }
    @Test fun `the model wins over the provider that runs it`() {
        assertEquals(ProviderMark.CLAUDE, providerMarkFor("claude-opus-5-5", "antigravity"))
    }
    @Test fun `without a telling model the provider decides and Antigravity means Gemini`() {
        assertEquals(ProviderMark.GEMINI, providerMarkFor("gpt-oss-120b-medium", "antigravity"))
        assertEquals(ProviderMark.GEMINI, providerMarkFor("default", "Antigravity", "antigravity"))
        assertEquals(ProviderMark.CLAUDE, providerMarkFor("default", "Claude", "claudeAgent"))
        assertEquals(ProviderMark.CLAUDE, providerMarkFor(null, null, "claudeAgent"))
    }
    @Test fun `any other chat keeps the orb`() {
        assertNull(providerMarkFor("gpt-6.1-terra", "codex", "codex"))
        assertNull(providerMarkFor(null, null))
        assertNull(providerMarkFor("", ""))
    }
    @Test fun `the Claude spark turns for part of each cycle and then rests`() {
        assertEquals(0f, sparkTurnProgress(0f), 0f)
        assertEquals(.5f, sparkTurnProgress(2.2f * .19f), .001f)
        assertEquals(1f, sparkTurnProgress(1.5f), 0f)
        assertEquals(1f, sparkTurnProgress(2.1f), 0f)
    }
    @Test fun `most of the Claude spark's arms move at any time and every arm moves in the end`() {
        var busyTicks = 0
        val low = FloatArray(12) { 1f }; val high = FloatArray(12) { -1f }
        for (tick in 0 until 4_000) {
            val seconds = tick * .05f
            var movingArms = 0
            for (arm in 0 until 12) {
                val stretch = sparkStretch(arm, seconds)
                assertTrue(stretch in -1f..1f)
                low[arm] = minOf(low[arm], stretch); high[arm] = maxOf(high[arm], stretch)
                if (kotlin.math.abs(sparkStretch(arm, seconds + .1f) - stretch) > .01f) movingArms++
            }
            if (movingArms >= 7) busyTicks++
        }
        assertTrue("at least seven of twelve arms move nearly all the time", busyTicks > 4_000 * .95)
        for (arm in 0 until 12) assertTrue("arm $arm stretches and draws in", high[arm] - low[arm] > 1f)
    }
    @Test fun `the small Gemini star is absent during the light sweep and fades in and out smoothly at rest`() {
        var peak = 0f; var previous = starTwinkle(0f)
        for (tick in 1..2_600) {
            val seconds = tick * .01f
            val now = starTwinkle(seconds)
            assertTrue(now in 0f..1f)
            if (starSweepProgress(seconds) < 1f) assertEquals(0f, now, 0f)
            assertTrue("no jump between frames", kotlin.math.abs(now - previous) < .03f)
            peak = maxOf(peak, now); previous = now
        }
        assertTrue(peak > .99f)
    }
    @Test fun `a model switch sent from the Watch decides the mark until the chat reports another model`() {
        fun chat(instance: String, provider: String, model: String) = io.github.sirbughunter.agenticwear.model.AgentSession(
            id = "t3-1", title = "", updatedAtMillis = 0, status = io.github.sirbughunter.agenticwear.model.SessionStatus.entries.first(),
            ownedByWear = false, canAcceptDirectInput = true,
            t3 = io.github.sirbughunter.agenticwear.model.T3ChatInfo(instance, provider, model, model))
        val gemini = chat("antigravity", "Antigravity", "gemini-4-argon")
        val toClaude = SentT3Switch("t3-1", "antigravity", "gemini-4-argon",
            io.github.sirbughunter.agenticwear.model.T3Choice("claudeAgent", "Claude", "claude-fable-5-2", "Claude Fable 5.2"))
        assertEquals(ProviderMark.GEMINI, thinkingMarkFor(gemini, null))
        assertEquals(ProviderMark.CLAUDE, thinkingMarkFor(gemini, toClaude))
        // The chat has caught up, or was switched again elsewhere: its own report decides.
        assertEquals(ProviderMark.CLAUDE, thinkingMarkFor(chat("claudeAgent", "Claude", "claude-fable-5-2"), toClaude))
        assertEquals(ProviderMark.GEMINI, thinkingMarkFor(chat("antigravity", "Antigravity", "gemini-3.8-flash"), toClaude))
        // A switch sent for another chat never applies here.
        assertEquals(ProviderMark.GEMINI, thinkingMarkFor(gemini, toClaude.copy(threadId = "t3-2")))
        assertNull(thinkingMarkFor(null, toClaude))
    }
}
