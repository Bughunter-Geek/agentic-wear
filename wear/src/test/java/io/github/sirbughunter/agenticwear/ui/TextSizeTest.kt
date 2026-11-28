package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSizeTest {
    @Test fun savedLabelsRoundTripAndUnknownOnesFallBackToDefault() {
        TextSize.entries.forEach { assertEquals(it, TextSize.fromLabel(it.label)) }
        assertEquals(TextSize.DEFAULT, TextSize.fromLabel(null))
        assertEquals(TextSize.DEFAULT, TextSize.fromLabel("Huge"))
        assertEquals(TextSize.DEFAULT, TextSize.fromLabel(""))
    }

    @Test fun choicesGrowFromSmallerToLargeAndDefaultKeepsTheOriginalSize() {
        val scales = TextSize.entries.map { it.scale }
        assertEquals(scales.sorted(), scales)
        assertEquals(1.0f, TextSize.DEFAULT.scale, 0f)
        assertTrue(TextSize.SMALLER.scale < TextSize.SMALL.scale && TextSize.SMALL.scale < 1.0f)
    }

    @Test fun theSystemFontSettingStillAppliesOnTopAndTheResultStaysUsable() {
        assertEquals(1.0f, TextSize.effectiveFontScale(1.0f, TextSize.DEFAULT), 1e-6f)
        assertEquals(0.9f, TextSize.effectiveFontScale(1.0f, TextSize.SMALL), 1e-6f)
        assertEquals(1.1f, TextSize.effectiveFontScale(1.1f, TextSize.DEFAULT), 1e-6f)
        // extreme combinations are clamped
        assertEquals(0.6f, TextSize.effectiveFontScale(0.5f, TextSize.SMALLER), 1e-6f)
        assertEquals(1.6f, TextSize.effectiveFontScale(1.6f, TextSize.LARGE), 1e-6f)
    }
}
