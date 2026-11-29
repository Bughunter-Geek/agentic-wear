package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import io.github.sirbughunter.agenticwear.voice.nextParagraphSentence
import io.github.sirbughunter.agenticwear.voice.paragraphBoundaryFractions
import io.github.sirbughunter.agenticwear.voice.paragraphNumber
import io.github.sirbughunter.agenticwear.voice.paragraphStarts
import io.github.sirbughunter.agenticwear.voice.previousParagraphSentence
import io.github.sirbughunter.agenticwear.voice.readAloudScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudTempoAndParagraphTest {
    @Test fun normalizesFormatsAndLabelsTempoAcrossFullHalfToThreeRange() {
        assertEquals(0.5f, normalizeReadAloudSpeed(0.1f), 0.0001f)
        assertEquals(3.0f, normalizeReadAloudSpeed(9.9f), 0.0001f)
        assertEquals(1.0f, normalizeReadAloudSpeed(Float.NaN), 0.0001f)
        assertEquals(2.4f, normalizeReadAloudSpeed(2.36f), 0.0001f)

        assertEquals("0.5×", formatReadAloudSpeedCompact(0.5f))
        assertEquals("1×", formatReadAloudSpeedCompact(1.0f))
        assertEquals("2.4×", formatReadAloudSpeedCompact(2.4f))
        assertEquals("3×", formatReadAloudSpeedCompact(3.0f))
        assertEquals("1.0×", formatReadAloudSpeedMeter(1.0f))
        assertEquals("3.0×", formatReadAloudSpeedMeter(3.0f))

        assertEquals("Slow", readAloudPaceLabel(0.5f))
        assertEquals("Normal", readAloudPaceLabel(1.0f))
        assertEquals("Brisk", readAloudPaceLabel(1.5f))
        assertEquals("Fast", readAloudPaceLabel(2.0f))
        assertEquals("Ultra", readAloudPaceLabel(3.0f))
    }

    @Test fun piecewiseMeterSpacingAndMagneticDetentsWorkCleanly() {
        assertEquals(0.0f, readAloudSpeedToFraction(0.5f), 0.001f)
        assertEquals(0.25f, readAloudSpeedToFraction(1.0f), 0.001f)
        assertEquals(0.50f, readAloudSpeedToFraction(1.5f), 0.001f)
        assertEquals(0.75f, readAloudSpeedToFraction(2.0f), 0.001f)
        assertEquals(1.0f, readAloudSpeedToFraction(3.0f), 0.001f)

        // Near stops: magnetically locks onto the exact predefined stop.
        val snapTwo = readAloudFractionToMeter(0.73f)
        assertEquals(2.0f, snapTwo.speed, 0.0001f)
        assertEquals(2.0f, snapTwo.snappedStop ?: -1f, 0.0001f)
        assertEquals(0.75f, snapTwo.visualFraction, 0.001f)

        // Between stops (halfway between 2.0x and 3.0x = 2.5x): smooth continuous output without snap.
        val smoothMid = readAloudFractionToMeter(0.875f)
        assertEquals(2.5f, smoothMid.speed, 0.0001f)
        assertNull(smoothMid.snappedStop)
    }

    @Test fun paragraphNavigationAndTimelineBoundaryFractionsMatchParagraphs() {
        val script = readAloudScript(
            "Para one first. Para one second.\n\nPara two first.\n\nPara three last."
        )
        assertEquals(listOf(0, 2, 3), script.paragraphStarts())
        assertEquals(1, script.paragraphNumber(0))
        assertEquals(1, script.paragraphNumber(1))
        assertEquals(2, script.paragraphNumber(2))
        assertEquals(3, script.paragraphNumber(3))

        assertEquals(2, script.nextParagraphSentence(0))
        assertEquals(2, script.nextParagraphSentence(1))
        assertEquals(3, script.nextParagraphSentence(2))
        assertNull(script.nextParagraphSentence(3))

        val durations = listOf(2_000L, 2_000L, 3_000L, 3_000L)
        val progress = ReadAloudProgress(2, 0L, waiting = false, paused = false, durationsMs = durations)
        // At start of para 2: goes to start of para 1 (0).
        assertEquals(0, script.previousParagraphSentence(2, 400L, progress))
        // Well into para 2 (>2 s): restarts para 2 (sentence 2).
        assertEquals(2, script.previousParagraphSentence(2, 2_300L, progress))
        // At very start of para 1: disabled (null); past 1.5 s: restarts para 1 (0).
        assertNull(script.previousParagraphSentence(0, 200L, progress))
        assertEquals(0, script.previousParagraphSentence(0, 1_800L, progress))

        val boundaries = script.paragraphBoundaryFractions(progress)
        assertEquals(2, boundaries.size)
        assertEquals(0.4f, boundaries[0], 0.01f)
        assertEquals(0.7f, boundaries[1], 0.01f)
        assertTrue(boundaries[0] < boundaries[1])
    }

    @Test fun everyPointOfAListIsItsOwnStepWhetherOrNotBlankLinesSeparateThem() {
        val script = readAloudScript(
            "Here is the list:\n• First point. It has two sentences.\nand a wrapped line\n• Second point\n\n" +
                "1. Numbered one\n2) Numbered two\n│ • Quoted point\nPlain 2024 was a year."
        )
        val starts = script.paragraphStarts().map { script.sentences[it].spoken }
        assertEquals(listOf("Here is the list:", "First point.", "Second point", "1. Numbered one", "2) Numbered two",
            "Quoted point"), starts)
        // The wrapped line stays with its point, so one skip passes exactly one point.
        assertEquals("Second point", script.sentences[script.nextParagraphSentence(1)!!].spoken)
    }

    @Test fun dragVisualFractionTracksSubPixelFingerAndClampsLimits() {
        val midRaw = 0.8623f
        val midPoint = readAloudFractionToMeter(midRaw)
        assertEquals(midRaw, readAloudDragVisualFraction(midRaw, midPoint), 0.0001f)

        val nearTwo = 0.732f
        val twoPoint = readAloudFractionToMeter(nearTwo)
        assertEquals(0.75f, readAloudDragVisualFraction(nearTwo, twoPoint), 0.0001f)

        // Fast overshoots above 3.0x or below 0.5x clamp strictly to the user speed bounds.
        assertEquals(1.0f, readAloudDragVisualFraction(1.7f, readAloudFractionToMeter(1.7f)), 0.0001f)
        assertEquals(0.0f, readAloudDragVisualFraction(-0.5f, readAloudFractionToMeter(-0.5f)), 0.0001f)
        assertEquals(0.5f, readAloudDragVisualFraction(Float.NaN, readAloudFractionToMeter(Float.NaN)), 0.0001f)
    }

    @Test fun resolveHighlightedSentenceHandlesGrowthHydrationAndBounds() {
        val exactText = "First sentence. Second sentence."
        val exactScript = readAloudScript(exactText)
        val exactPlayback = ReadAloudPlayback(
            "m1",
            exactScript,
            ReadAloudProgress(1, 0L, waiting = false, paused = false, durationsMs = emptyList()),
        )
        assertEquals(exactScript.sentences[1], resolveHighlightedSentence(exactPlayback, "m1", exactScript, exactText.length))
        assertNull(resolveHighlightedSentence(exactPlayback, "other", exactScript, exactText.length))

        // Streaming reply growth: playback held 2 sentences while displayed text grew to 3.
        val grownText = "First sentence. Second sentence. Third sentence."
        val grownScript = readAloudScript(grownText)
        assertEquals(grownScript.sentences[1], resolveHighlightedSentence(exactPlayback, "m1", grownScript, grownText.length))

        // Truncated preview hydrated into full message where a leading sentence shifted or split.
        val shiftedText = "Intro added. Extra split. First sentence. Second sentence."
        val shiftedScript = readAloudScript(shiftedText)
        val shifted = resolveHighlightedSentence(exactPlayback, "m1", shiftedScript, shiftedText.length)
        assertEquals("Second sentence.", shifted?.spoken)

        // Prefix match when streaming finalized the last sentence slightly.
        val partialPlayback = ReadAloudPlayback(
            "m1",
            readAloudScript("First sentence. Second sent"),
            ReadAloudProgress(1, 0L, waiting = false, paused = false, durationsMs = emptyList()),
        )
        val prefixed = resolveHighlightedSentence(partialPlayback, "m1", exactScript, exactText.length)
        assertEquals("Second sentence.", prefixed?.spoken)

        // Safe when displayedLength is temporarily shorter than resolved sentence end.
        assertNull(resolveHighlightedSentence(exactPlayback, "m1", grownScript, 10))
    }
}
