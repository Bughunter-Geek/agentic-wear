package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path

// Only size and desaturated palette affect these four objects. Fog positions,
// halo, speech energy, rim width, transform and both clocks still update normally.
internal class OrbCache(private val deep: Color, private val base: Color, private val light: Color) {
    class Paint(val clip: Path, val fill: Brush, val rim: Brush, val vignette: Brush)
    private var lastSize = Size.Unspecified
    private lateinit var paint: Paint
    fun forSize(size: Size): Paint {
        if (size == lastSize) return paint
        val r = size.minDimension / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        paint = Paint(
            Path().apply { addOval(Rect(c, r)) },
            Brush.radialGradient(0f to deep, .46f to base, 1f to light,
                center = Offset(c.x, c.y + r * 1.18f), radius = r * 2.25f),
            Brush.sweepGradient(0f to light.copy(alpha = .1f), .45f to light.copy(alpha = .12f),
                .625f to light.copy(alpha = .42f), .8f to light.copy(alpha = .12f),
                1f to light.copy(alpha = .1f), center = c),
            Brush.radialGradient(0f to Color.Transparent, .6f to Color.Transparent,
                1f to Color.Black.copy(alpha = .07f), center = c, radius = r)
        )
        lastSize = size
        return paint
    }
}
