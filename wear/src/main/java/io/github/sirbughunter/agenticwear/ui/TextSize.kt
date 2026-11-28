package io.github.sirbughunter.agenticwear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import io.github.sirbughunter.agenticwear.data.AppPreferences

/**
 * How large text is in the whole app. It multiplies the system font size, so smaller text fits more of a reply on
 * the round screen and the Watch's own font setting still applies on top.
 */
enum class TextSize(val label: String, val scale: Float, val description: String) {
    SMALLER("Smaller", 0.80f, "Fits the most text"),
    SMALL("Small", 0.90f, "More text on screen"),
    DEFAULT("Default", 1.00f, "The original size"),
    LARGE("Large", 1.12f, "Easier to read at a glance");

    companion object {
        /** Unknown or missing saved values fall back to [DEFAULT], never to something unreadable. */
        fun fromLabel(label: String?): TextSize = entries.firstOrNull { it.label == label } ?: DEFAULT

        /** The combined font scale, kept inside a range where the layouts still work. */
        fun effectiveFontScale(systemFontScale: Float, choice: TextSize): Float =
            (systemFontScale * choice.scale).coerceIn(0.6f, 1.6f)
    }
}

/** The current text size and how to change it; provided at the app root so Settings can update it live. */
class TextSizeController(initial: TextSize, private val persist: (TextSize) -> Unit) {
    var current by mutableStateOf(initial)
        private set

    fun choose(choice: TextSize) {
        current = choice
        persist(choice)
    }
}

val LocalTextSize = compositionLocalOf<TextSizeController?> { null }

/** Applies the saved text size to everything inside [content] and exposes it through [LocalTextSize]. */
@Composable
internal fun WithTextSize(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val controller = remember {
        val preferences = AppPreferences(context)
        TextSizeController(TextSize.fromLabel(preferences.textSize)) { preferences.textSize = it.label }
    }
    val base = LocalDensity.current
    CompositionLocalProvider(
        LocalTextSize provides controller,
        LocalDensity provides Density(base.density, TextSize.effectiveFontScale(base.fontScale, controller.current)),
    ) { content() }
}
