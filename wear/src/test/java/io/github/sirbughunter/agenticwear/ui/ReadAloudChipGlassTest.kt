package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ReadAloudChipGlassTest {
    private class Look(val theme: AwThemeId, val amoled: Boolean, val light: Boolean) {
        val name = "$theme amoled=$amoled light=$light"
        val palette = awPalette(theme, amoled, light)
        val colour = chipGlassColor(theme, amoled, light)
        val dim = readAloudDim(palette)
        val glass = chipGlass(colour, palette.bg, dim, palette.text)

        /** The chip's colour where the blurred chat is [detail] and its wider surroundings are [surround]. */
        fun over(detail: Color, surround: Color = detail): Color {
            val a = applyColorMatrix(glass.detail, detail)
            val b = applyColorMatrix(glass.surround, surround)
            val seen = applyColorMatrix(glass.resolve, Color(minOf(1f, a.red + b.red), minOf(1f, a.green + b.green),
                minOf(1f, a.blue + b.blue)))
            fun capped(value: Float, limit: Float) = if (light) maxOf(value, limit) else minOf(value, limit)
            return Color(capped(seen.red, glass.limit.red), capped(seen.green, glass.limit.green),
                capped(seen.blue, glass.limit.blue))
        }

        /** The surfaces reply text can lie on: the chat, a message of yours and the spoken highlight. */
        val surfaces = listOf(palette.bg, palette.surfaceHigh, readAloudHighlight(theme, amoled, palette))
    }

    private val looks = AwThemeId.entries.flatMap { theme ->
        listOf(Look(theme, true, false), Look(theme, false, false), Look(theme, false, true))
    }

    /** The largest difference between two colours in any channel. */
    private fun apart(first: Color, second: Color) =
        maxOf(abs(first.red - second.red), abs(first.green - second.green), abs(first.blue - second.blue))

    @Test fun overAnEmptyChatEveryThemeShowsItsOwnGlassColour() {
        for (look in looks) assertTrue(look.name, apart(look.colour, look.over(look.palette.bg)) <= 0.03f)
    }

    @Test fun aMessageBubbleOrTheHighlightKeepsTheGlassItsColour() {
        for (look in looks) for (surface in look.surfaces) {
            val change = apart(look.colour, look.over(surface))
            assertTrue("${look.name}: a broad surface changed the glass by $change", change <= 0.08f)
        }
    }

    @Test fun wordsShowThroughWhateverTheyLieOn() {
        // Dimmed text lies only on the chat itself; a bubble and the highlight carry full text.
        for (look in looks) for ((surface, ink) in listOf(look.palette.bg to look.dim) +
            look.surfaces.map { it to look.palette.text }) {
            // A blurred letter covers about half of a patch; its surroundings are still mostly the surface.
            val letter = lerp(surface, ink, .5f)
            val around = lerp(surface, ink, .15f)
            val change = apart(look.over(letter, around), look.over(around, around))
            assertTrue("${look.name}: words barely show on $surface: $change", change >= 0.07f)
        }
    }

    @Test fun nothingBehindTheChipTakesItPastItsCeiling() {
        for (look in looks) {
            for (detail in listOf(look.palette.text, Color.White, Color.Black, look.palette.primary)) {
                for (surround in listOf(look.palette.bg, Color.Black, Color.White)) {
                    val seen = look.over(detail, surround)
                    for ((value, cap) in listOf(seen.red to look.glass.limit.red, seen.green to look.glass.limit.green,
                        seen.blue to look.glass.limit.blue)) {
                        if (look.light) assertTrue("${look.name} too dark: $value", value >= cap - 0.001f)
                        else assertTrue("${look.name} too bright: $value", value <= cap + 0.001f)
                    }
                }
            }
            val (high, low) = listOf(look.palette.text.luminance(), look.glass.limit.luminance()).sortedDescending()
            assertTrue("${look.name} controls must stay readable", (high + 0.05f) / (low + 0.05f) >= 3f)
        }
    }
}
