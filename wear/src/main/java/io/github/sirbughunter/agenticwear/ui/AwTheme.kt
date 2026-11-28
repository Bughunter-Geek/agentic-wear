package io.github.sirbughunter.agenticwear.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.live.LiveVoiceColour
import kotlin.math.roundToInt

/**
 * App themes. Each is a hue plus an accent; its background and surfaces follow Pacific Dusk's lightness steps in that hue,
 * so every theme has a deep tinted background. AMOLED black puts any theme on pure black with today's Graphite surface
 * steps. Light mode gives each theme a light version in the same hue, with a darker accent that stays readable on it.
 * Graphite on AMOLED black is exactly the original look and stays the default.
 */
internal enum class AwThemeId(
    val label: String,
    val hue: Float,
    val saturation: Float,
    val accent: Color,
    val onAccent: Color,
    val accentText: Color,
    val accentSoft: Color,
    val orb: Color,
    val lightAccent: Color,
    val lightAccentText: Color,
) {
    GRAPHITE("Graphite", 0f, 0f, Color(0xFFF4F4F4), Color(0xFF0A0A0A), Color(0xFFF4F4F4), Color(0x1FFFFFFF), Color(0xFF00B7A0),
        Color(0xFF1F1F1F), Color(0xFF1F1F1F)),
    PACIFIC("Pacific Dusk", 218f, 1f, Color(0xFF5EA2F2), Color(0xFF0A1320), Color(0xFF8CBCF6), Color(0x2E5EA2F2), Color(0xFF4B8FE6),
        Color(0xFF1D63DC), Color(0xFF1652BA)),
    CRIMSON("Crimson", 350f, 1f, Color(0xFFF0566A), Color(0xFF1A0507), Color(0xFFFF8F9C), Color(0x2EF0566A), Color(0xFFE8475C),
        Color(0xFFD12A44), Color(0xFFB0203A)),
    EMBER("Ember", 24f, .9f, Color(0xFFFF8F3F), Color(0xFF1F0E02), Color(0xFFFFAD73), Color(0x2EFF8F3F), Color(0xFFFF8A3D),
        Color(0xFFC8580C), Color(0xFFA84A0A)),
    ROSE("Rose", 328f, 1f, Color(0xFFFF86C0), Color(0xFF2A0718), Color(0xFFFFA6D1), Color(0x2EFF86C0), Color(0xFFF472B6),
        Color(0xFFD63A8A), Color(0xFFB82D74)),
    SAGE("Sage", 148f, .75f, Color(0xFF6FD39B), Color(0xFF04170C), Color(0xFF8FE0B2), Color(0x2B6FD39B), Color(0xFF3FBF8A),
        Color(0xFF188553), Color(0xFF146C43)),
    IRIS("Iris", 255f, 1f, Color(0xFFA78BFA), Color(0xFF120A2B), Color(0xFFC0ABFF), Color(0x30A78BFA), Color(0xFF9A64EC),
        Color(0xFF7048E8), Color(0xFF5B35D0)),
    GOLD("Gold", 42f, .8f, Color(0xFFD9B46A), Color(0xFF1A1205), Color(0xFFE6C88A), Color(0x2ED9B46A), Color(0xFFD4A94F),
        Color(0xFF9A6C16), Color(0xFF7F5A10));

    companion object {
        fun fromLabel(value: String?): AwThemeId = entries.firstOrNull { it.label == value } ?: GRAPHITE
    }
}

/** Build 371 shipped Light as its own blue theme; it now means Pacific Dusk with Light mode on. */
internal const val LEGACY_LIGHT_THEME_LABEL = "Light"

/** The stored theme and Light mode, with build 371's standalone Light theme mapped onto the toggle. */
internal fun resolveStoredTheme(label: String?, light: Boolean): Pair<AwThemeId, Boolean> =
    if (label == LEGACY_LIGHT_THEME_LABEL) AwThemeId.PACIFIC to true else AwThemeId.fromLabel(label) to light

internal data class AwPalette(
    val bg: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val surfaceHigh: Color,
    val line: Color,
    val lineStrong: Color,
    val text: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val primary: Color,
    val onPrimary: Color,
    val accentText: Color,
    val accentSoft: Color,
    val isLight: Boolean = false,
)

/** The original look, byte for byte: Graphite on AMOLED black. */
internal val GraphiteAmoledPalette = AwPalette(
    bg = Color(0xFF000000), surface = Color(0xFF141414), surfaceRaised = Color(0xFF1C1C1C), surfaceHigh = Color(0xFF262626),
    line = Color(0x14FFFFFF), lineStrong = Color(0x38FFFFFF),
    text = Color(0xFFF4F4F4), textSecondary = Color(0xFFA6A6A6), textTertiary = Color(0xFF8C8C8C),
    primary = Color(0xFFF4F4F4), onPrimary = Color(0xFF0A0A0A), accentText = Color(0xFFF4F4F4), accentSoft = Color(0x1FFFFFFF),
)

/** Light version of [theme]: pale surfaces in its hue, dark text, and its darker light-mode accent. */
internal fun lightPalette(theme: AwThemeId): AwPalette {
    val h = theme.hue
    fun s(percent: Float) = (percent * theme.saturation).roundToInt() / 100f
    fun hsl(sat: Float, lightness: Float) = Color.hsl(h, sat, lightness / 100f)
    val text = hsl(s(40f), 10f)
    return AwPalette(
        bg = hsl(s(32f), 96.5f),
        surface = hsl(s(30f), 91.5f),
        surfaceRaised = hsl(s(27f), 87f),
        surfaceHigh = hsl(s(24f), 82f),
        line = text.copy(alpha = .12f),
        lineStrong = text.copy(alpha = .26f),
        text = text,
        textSecondary = hsl(s(18f), 32f),
        textTertiary = hsl(s(14f), 40f),
        primary = theme.lightAccent,
        onPrimary = Color.White,
        accentText = theme.lightAccentText,
        accentSoft = theme.lightAccent.copy(alpha = .13f),
        isLight = true,
    )
}

internal fun awPalette(theme: AwThemeId, amoled: Boolean, light: Boolean = false): AwPalette {
    if (light) return lightPalette(theme)
    if (theme == AwThemeId.GRAPHITE && amoled) return GraphiteAmoledPalette
    if (theme == AwThemeId.GRAPHITE) {
        return AwPalette(
            bg = Color(0xFF1A1D22),
            surface = Color(0xFF242830),
            surfaceRaised = Color(0xFF2E343E),
            surfaceHigh = Color(0xFF383F4C),
            line = Color(0x1FFFFFFF),
            lineStrong = Color(0x42FFFFFF),
            text = Color(0xFFF4F6FA),
            textSecondary = Color(0xFFB3B9C4),
            textTertiary = Color(0xFF939AA7),
            primary = theme.accent,
            onPrimary = theme.onAccent,
            accentText = theme.accentText,
            accentSoft = theme.accentSoft,
        )
    }
    val h = theme.hue
    fun s(percent: Float) = (percent * theme.saturation).roundToInt() / 100f
    fun hsl(sat: Float, lightness: Float, alpha: Float = 1f) = Color.hsl(h, sat, lightness / 100f, alpha)
    val surfaceL = if (amoled) floatArrayOf(9.0f, 13.0f, 17.5f) else floatArrayOf(18.5f, 23.5f, 28.5f)
    val surfaceS = if (amoled) floatArrayOf(30f, 28f, 25f) else floatArrayOf(40f, 36f, 32f)
    val text = hsl(s(55f), 96f)
    return AwPalette(
        bg = if (amoled) Color.Black else hsl(s(46f), 12.5f),
        surface = hsl(s(surfaceS[0]), surfaceL[0]),
        surfaceRaised = hsl(s(surfaceS[1]), surfaceL[1]),
        surfaceHigh = hsl(s(surfaceS[2]), surfaceL[2]),
        line = hsl(s(60f), 75f, if (amoled) 0.13f else 0.19f),
        lineStrong = text.copy(alpha = if (amoled) 0.24f else 0.28f),
        text = text,
        textSecondary = hsl(s(28f), if (amoled) 66f else 74f),
        textTertiary = hsl(s(22f), if (amoled) 56f else 64f),
        primary = theme.accent,
        onPrimary = theme.onAccent,
        accentText = theme.accentText,
        accentSoft = theme.accentSoft,
    )
}

/** The palette every [Aw] token reads; snapshot state, so a theme change recomposes what is on screen. */
internal object AwTheme {
    var theme by mutableStateOf(AwThemeId.GRAPHITE)
        private set
    var amoled by mutableStateOf(true)
        private set
    var orbMatchesTheme by mutableStateOf(false)
        private set
    var light by mutableStateOf(false)
        private set
    var palette by mutableStateOf(GraphiteAmoledPalette)
        private set
    val isLight: Boolean get() = palette.isLight

    fun load(preferences: AppPreferences) {
        val stored = preferences.appTheme
        val (resolvedTheme, resolvedLight) = resolveStoredTheme(stored, preferences.lightMode)
        if (stored == LEGACY_LIGHT_THEME_LABEL) {
            preferences.appTheme = resolvedTheme.label
            preferences.lightMode = resolvedLight
        }
        theme = resolvedTheme
        light = resolvedLight
        amoled = preferences.amoledBlack
        orbMatchesTheme = preferences.orbMatchesTheme
        palette = awPalette(theme, amoled, light)
    }

    fun choose(
        preferences: AppPreferences,
        theme: AwThemeId = this.theme,
        amoled: Boolean = this.amoled,
        orbMatchesTheme: Boolean = this.orbMatchesTheme,
        light: Boolean = this.light,
    ) {
        preferences.appTheme = theme.label
        preferences.amoledBlack = amoled
        preferences.orbMatchesTheme = orbMatchesTheme
        preferences.lightMode = light
        this.theme = theme
        this.amoled = amoled
        this.orbMatchesTheme = orbMatchesTheme
        this.light = light
        palette = awPalette(theme, amoled, light)
    }
}

/** The orb's palette: the theme's own colour with "Match theme" on, otherwise the chosen orb colour (Teal by default). */
internal fun appOrbPalette(preferences: AppPreferences, colourLabel: String = preferences.liveVoiceColour): OrbPalette =
    if (preferences.orbMatchesTheme) orbPaletteOf(resolveStoredTheme(preferences.appTheme, false).first.orb)
    else LiveVoiceColour.fromLabel(colourLabel).orbPalette()
