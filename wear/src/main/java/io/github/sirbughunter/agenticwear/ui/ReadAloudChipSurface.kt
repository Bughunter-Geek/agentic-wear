package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toIntSize

/** The chat as drawn, kept so a chip floating above it can show it blurred. Recorded only while [active]. */
internal class ChatBackdrop(val layer: GraphicsLayer) {
    var active by mutableStateOf(false)
    var origin by mutableStateOf(Offset.Zero)
}

@Composable
internal fun rememberChatBackdrop(): ChatBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { ChatBackdrop(layer) }
}

internal fun Modifier.recordBackdrop(backdrop: ChatBackdrop): Modifier =
    onGloballyPositioned { backdrop.origin = it.positionInRoot() }.drawWithContent {
        if (backdrop.active) {
            backdrop.layer.record { this@drawWithContent.drawContent() }
            drawLayer(backdrop.layer)
        } else drawContent()
    }

/** Reply text that is not being spoken, while a reading runs. */
internal fun readAloudDim(palette: AwPalette): Color = if (palette.isLight) palette.textTertiary else Color(0xFF777D7C)

/** The box behind the sentence being spoken. */
internal fun readAloudHighlight(theme: AwThemeId, amoled: Boolean, palette: AwPalette): Color = when {
    !palette.isLight && theme == AwThemeId.GRAPHITE && amoled -> Color(0xFF233650)
    palette.isLight -> palette.primary.copy(alpha = 0.22f).compositeOver(palette.bg)
    else -> palette.primary.copy(alpha = 0.30f).compositeOver(palette.surface)
}

/** The blur over the chat behind the chip: what lies there still looks like text, but cannot comfortably be read. */
private const val GLASS_DETAIL_BLUR_DP = 4.5f
/** The surroundings those words are measured against, wide enough to take in a message bubble or the spoken highlight. */
private const val GLASS_SURROUND_BLUR_DP = 14f
/** How much of such a broad surface still shows. The rest is taken out, so the glass keeps its colour over it. */
internal const val GLASS_SURFACE_SHOWN = .15f
/** How far dimmed text lifts the glass towards the text colour. */
internal const val GLASS_STRENGTH = .55f
/** The furthest the glass ever goes towards the text colour, so the chip's own clock and buttons stay on top. */
internal const val GLASS_CEILING = .34f

/** Each theme's glass over an empty chat: the same depth and strength everywhere, in the theme's own hue. */
internal fun chipGlassColor(theme: AwThemeId, amoled: Boolean, light: Boolean): Color = if (light) when (theme) {
    AwThemeId.GRAPHITE -> Color(0xFFD0D4DC)
    AwThemeId.PACIFIC -> Color(0xFFB7D7FF)
    AwThemeId.CRIMSON -> Color(0xFFFCC4C5)
    AwThemeId.EMBER -> Color(0xFFF8C9AD)
    AwThemeId.ROSE -> Color(0xFFF7C3D9)
    AwThemeId.SAGE -> Color(0xFFB2E2C4)
    AwThemeId.IRIS -> Color(0xFFD6CDFC)
    AwThemeId.GOLD -> Color(0xFFEFCEA6)
} else when (theme) {
    AwThemeId.GRAPHITE -> if (amoled) Color(0xFF3D3D3D) else Color(0xFF3A3E44)
    AwThemeId.PACIFIC -> Color(0xFF053D75)
    AwThemeId.CRIMSON -> Color(0xFF6B1E29)
    AwThemeId.EMBER -> Color(0xFF622D00)
    AwThemeId.ROSE -> Color(0xFF661F44)
    AwThemeId.SAGE -> Color(0xFF014E2D)
    AwThemeId.IRIS -> Color(0xFF422F71)
    AwThemeId.GOLD -> Color(0xFF5F3C01)
}

/**
 * What the chip does to the chat behind it. Two blurred copies, a [detail] one and a wide [surround] one, are added
 * after their matrices into 0.5 + (detail - most of surround) / 2; [resolve] turns that into the theme's glass, lifted
 * towards the text colour where something stands out from its surroundings. [limit] caps the result.
 * Matrices are 4x5 colour matrices with offsets in 0..255.
 */
internal class ChipGlass(val detail: FloatArray, val surround: FloatArray, val resolve: FloatArray, val limit: Color)

private val LUMA = floatArrayOf(0.213f, 0.715f, 0.072f)

internal fun applyColorMatrix(matrix: FloatArray, color: Color): Color {
    val input = floatArrayOf(color.red * 255f, color.green * 255f, color.blue * 255f, 255f)
    val out = FloatArray(3) { row ->
        ((0..3).sumOf { (matrix[row * 5 + it] * input[it]).toDouble() }.toFloat() + matrix[row * 5 + 4]).coerceIn(0f, 255f) / 255f
    }
    return Color(out[0], out[1], out[2])
}

/** Scales red, green and blue by [scale] and adds [offset]; alpha stays as it is. */
private fun levels(scale: Float, offset: Float) = FloatArray(20).also { matrix ->
    for (row in 0..2) { matrix[row * 5 + row] = scale; matrix[row * 5 + 4] = offset }
    matrix[18] = 1f
}

internal fun chipGlass(glass: Color, ground: Color, dim: Color, text: Color): ChipGlass {
    fun channels(color: Color) = floatArrayOf(color.red * 255f, color.green * 255f, color.blue * 255f)
    fun luma(color: Color) = channels(color).let { it[0] * LUMA[0] + it[1] * LUMA[1] + it[2] * LUMA[2] }
    // One unit of signal is dimmed reading text on the chat's background; negative in light themes, which suits both.
    val span = (luma(dim) - luma(ground)).takeIf { kotlin.math.abs(it) >= 1f } ?: 1f
    val resolve = FloatArray(20)
    for (row in 0..2) {
        val gain = GLASS_STRENGTH * (channels(text)[row] - channels(glass)[row]) / span
        for (column in 0..2) resolve[row * 5 + column] = 2f * gain * LUMA[column]
        // Chosen so that over the empty chat the glass is exactly [glass].
        resolve[row * 5 + 4] = channels(glass)[row] - gain * (255f + GLASS_SURFACE_SHOWN * luma(ground))
    }
    resolve[18] = 1f
    return ChipGlass(levels(.5f, 0f), levels(-.5f * (1f - GLASS_SURFACE_SHOWN), 127.5f), resolve,
        lerp(glass, text, GLASS_CEILING))
}

/** Clear glass that reads as floating: a soft shadow and the chat blurred through the theme's colour. */
@Composable
internal fun Modifier.floatingChip(backdrop: ChatBackdrop?, corner: Dp): Modifier {
    val blurred = rememberGraphicsLayer()
    var position by remember { mutableStateOf(Offset.Zero) }
    val palette = AwTheme.palette
    val ground = Aw.Bg
    val colour = chipGlassColor(AwTheme.theme, AwTheme.amoled, AwTheme.isLight)
    val glass = remember(colour, palette) { chipGlass(colour, palette.bg, readAloudDim(palette), palette.text) }
    val shadow = Color.Black.copy(alpha = if (AwTheme.isLight) .26f else .62f)
    val shape = RoundedCornerShape(corner)
    return drawWithCache {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = ground.toArgb()
            setShadowLayer(11.dp.toPx(), 0f, 4.dp.toPx(), shadow.toArgb())
        }
        val radius = corner.toPx()
        onDrawBehind { drawIntoCanvas { it.nativeCanvas.drawRoundRect(0f, 0f, size.width, size.height, radius, radius, paint) } }
    }
        .clip(shape)
        .onGloballyPositioned { position = it.positionInRoot() }
        .drawWithCache {
            fun blur(radiusDp: Float) = android.graphics.RenderEffect.createBlurEffect(radiusDp.dp.toPx(), radiusDp.dp.toPx(),
                android.graphics.Shader.TileMode.CLAMP)
            fun filtered(matrix: FloatArray, input: android.graphics.RenderEffect) =
                android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(matrix), input)
            val added = android.graphics.RenderEffect.createBlendModeEffect(
                filtered(glass.detail, blur(GLASS_DETAIL_BLUR_DP)), filtered(glass.surround, blur(GLASS_SURROUND_BLUR_DP)),
                android.graphics.BlendMode.PLUS)
            blurred.renderEffect = filtered(glass.resolve, added).asComposeRenderEffect()
            val sheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = .02f), Color.White.copy(alpha = .003f)))
            onDrawBehind {
                if (backdrop == null) drawRect(colour) else {
                    blurred.record(size = size.toIntSize()) {
                        drawRect(ground)
                        translate(backdrop.origin.x - position.x, backdrop.origin.y - position.y) { drawLayer(backdrop.layer) }
                    }
                    drawLayer(blurred)
                    // Light themes cap how dark the glass gets, dark themes how bright.
                    drawRect(glass.limit, blendMode = if (palette.isLight) BlendMode.Lighten else BlendMode.Darken)
                }
                drawRect(sheen)
            }
        }
}
