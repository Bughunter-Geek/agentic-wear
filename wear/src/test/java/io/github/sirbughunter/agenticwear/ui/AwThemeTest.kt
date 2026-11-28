package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AwThemeTest {
    // The default (Graphite on AMOLED black) must stay the original palette exactly.
    @Test fun graphiteOnAmoledBlackIsTheOriginalLook() {
        val p = awPalette(AwThemeId.GRAPHITE, amoled = true)
        assertEquals(Color(0xFF000000), p.bg)
        assertEquals(Color(0xFF141414), p.surface)
        assertEquals(Color(0xFF1C1C1C), p.surfaceRaised)
        assertEquals(Color(0xFF262626), p.surfaceHigh)
        assertEquals(Color(0x14FFFFFF), p.line)
        assertEquals(Color(0x38FFFFFF), p.lineStrong)
        assertEquals(Color(0xFFF4F4F4), p.text)
        assertEquals(Color(0xFFA6A6A6), p.textSecondary)
        assertEquals(Color(0xFF8C8C8C), p.textTertiary)
        assertEquals(Color(0xFFF4F4F4), p.primary)
        assertEquals(Color(0xFF0A0A0A), p.onPrimary)
        assertFalse(p.isLight)
    }

    @Test fun amoledBlackPutsEveryThemeOnPureBlackAndTintedKeepsItsColour() {
        for (theme in AwThemeId.entries) {
            val amoledPalette = awPalette(theme, amoled = true)
            val tintedPalette = awPalette(theme, amoled = false)
            assertEquals(theme.label, Color.Black, amoledPalette.bg)
            assertNotEquals(theme.label, Color.Black, tintedPalette.bg)
            assertFalse(theme.label, tintedPalette.isLight)
            assertEquals(theme.label, theme.accent, tintedPalette.primary)
        }
    }

    @Test fun pacificDuskFollowsItsT3Colours() {
        val p = awPalette(AwThemeId.PACIFIC, amoled = false)
        // Richly tinted blue background and elevated lighter blue surface.
        assertTrue(p.bg.blue > p.bg.red && p.bg.blue > 0.14f)
        assertTrue(p.surface.blue > p.surface.red && p.surface.blue > p.bg.blue)
        assertFalse(p.isLight)
    }

    @Test fun lightThemeIsBrightWithDarkTextAndTintedThemesStandOutFromBlack() {
        fun contrast(a: Color, b: Color): Float {
            val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
            return (hi + .05f) / (lo + .05f)
        }
        for (theme in AwThemeId.entries) {
            // AMOLED black does not apply to the light version.
            val light = awPalette(theme, amoled = true, light = true)
            assertEquals(theme.label, light, awPalette(theme, amoled = false, light = true))
            assertTrue(theme.label, light.isLight)
            assertTrue(theme.label, minOf(light.bg.red, light.bg.green, light.bg.blue) > 0.9f)
            assertTrue(theme.label, contrast(light.text, light.bg) >= 12f)
            assertTrue(theme.label, contrast(light.textTertiary, light.bg) >= 4.5f)
            assertEquals(theme.label, theme.lightAccent, light.primary)
            assertTrue(theme.label, contrast(light.onPrimary, light.primary) >= 4f)
            assertTrue(theme.label, contrast(light.accentText, light.bg) >= 4.5f)
        }

        for (theme in AwThemeId.entries) {
            val p = awPalette(theme, amoled = false)
            assertTrue(theme.label, maxOf(p.bg.red, p.bg.green, p.bg.blue) >= 0.12f)
        }
    }

    @Test fun dotNameComesFromTheDotChat() {
        val now = System.currentTimeMillis()
        fun chat(id: String, title: String, source: String?) = io.github.sirbughunter.agenticwear.model.AgentSession(
            id, title, now, io.github.sirbughunter.agenticwear.model.SessionStatus.IDLE, false, false, source = source)
        assertEquals("Lumen", dotDisplayName(listOf(chat("a", "Watch work", "codex"), chat("dot:1", "Lumen", "dot"))))
        assertEquals(null, dotDisplayName(listOf(chat("a", "Watch work", "codex"))))
        assertEquals(null, dotDisplayName(listOf(chat("dot:1", "A very long dot chat title", "dot"))))
    }

    @Test fun build371LightThemeBecomesPacificDuskWithLightModeOn() {
        assertEquals(AwThemeId.PACIFIC to true, resolveStoredTheme("Light", light = false))
        assertEquals(AwThemeId.ROSE to true, resolveStoredTheme("Rose", light = true))
        assertEquals(AwThemeId.ROSE to false, resolveStoredTheme("Rose", light = false))
        assertEquals(AwThemeId.GRAPHITE to false, resolveStoredTheme(null, light = false))
    }

    @Test fun unknownOrMissingThemeLabelsFallBackToGraphite() {
        assertEquals(AwThemeId.GRAPHITE, AwThemeId.fromLabel(null))
        assertEquals(AwThemeId.GRAPHITE, AwThemeId.fromLabel("Neon"))
        assertEquals(AwThemeId.ROSE, AwThemeId.fromLabel("Rose"))
    }
}
