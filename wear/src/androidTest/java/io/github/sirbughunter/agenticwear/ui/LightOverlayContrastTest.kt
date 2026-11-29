package io.github.sirbughunter.agenticwear.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import io.github.sirbughunter.agenticwear.data.AppPreferences
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LightOverlayContrastTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun clockActivityAndFeedbackUseTheSelectedSurfaceAfterChangingTheme() {
        val prefs = AppPreferences(ui.activity)
        val previousTheme = AwTheme.theme
        val previousLight = AwTheme.light
        val working = mutableStateOf(false)
        val banner = "Feedback · tap shot / hold clip · ✕"
        try {
            ui.runOnUiThread { AwTheme.choose(prefs, theme = AwThemeId.GOLD, light = false) }
            ui.setContent {
                Box(Modifier.fillMaxSize().background(Aw.Bg)) {
                    AwTimeText(working.value)
                    WatchCaptureOverlay(
                        state = WearUiState(), feedbackCaptureMode = true,
                        onDotAngleChanged = {}, onPrepareVoiceNote = {},
                        onUploadCapture = { _, _, _, _, _, _, _, _, _, _ -> error("Unexpected capture") },
                    )
                }
            }
            ui.runOnIdle { AwTheme.choose(prefs, light = true) }
            val palette = awPalette(AwThemeId.GOLD, amoled = false, light = true)
            fun checkClock(withActivity: Boolean) {
                val pixels = ui.onRoot().captureToImage().toPixelMap()
                val limit = (22 * ui.activity.resources.displayMetrics.density).toInt().coerceAtMost(pixels.height)
                val counts = mutableMapOf<Int, Int>()
                for (y in 0 until limit) for (x in pixels.width / 4 until 3 * pixels.width / 4) {
                    val rgb = pixels[x, y].toArgb()
                    counts[rgb] = counts.getOrDefault(rgb, 0) + 1
                }
                assertTrue("Clock pill", counts.getOrDefault(palette.surface.toArgb(), 0) > 50)
                assertTrue("Clock text", counts.getOrDefault(palette.text.toArgb(), 0) > 3)
                if (withActivity) assertTrue("Working text", counts.getOrDefault(palette.accentText.toArgb(), 0) > 3)
            }
            checkClock(false)
            ui.runOnIdle { working.value = true }
            checkClock(true)
            val label = ui.onNodeWithText(banner).captureToImage().toPixelMap()
            val labelColours = mutableSetOf<Int>()
            for (y in 0 until label.height) for (x in 0 until label.width) labelColours.add(label[x, y].toArgb())
            assertTrue("Feedback surface", palette.surface.toArgb() in labelColours)
            assertTrue("Feedback text", palette.text.toArgb() in labelColours)

            fun contrast(a: Color, b: Color): Float {
                val x = a.luminance()
                val y = b.luminance()
                return (maxOf(x, y) + .05f) / (minOf(x, y) + .05f)
            }
            for (theme in AwThemeId.entries) {
                for (light in listOf(false, true)) for (amoled in listOf(false, true)) {
                    val p = awPalette(theme, amoled, light)
                    assertTrue(theme.label, contrast(p.text, p.surface) >= 4.5f)
                    assertTrue(theme.label, contrast(p.accentText, p.surface) >= 4.5f)
                }
            }
        } finally {
            ui.runOnUiThread { AwTheme.choose(prefs, theme = previousTheme, light = previousLight) }
        }
    }
}
