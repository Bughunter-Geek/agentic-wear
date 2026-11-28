package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import io.github.sirbughunter.agenticwear.model.ActivityIcon

/** Compact outline geometry matched to the supplied OpenAI UI references. */
@Composable
internal fun ActivityStepIcon(icon: ActivityIcon, modifier: Modifier = Modifier) {
    val ink = Aw.TextSecondary
    Canvas(modifier) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(width = 1.8f, cap = StrokeCap.Round)
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
                drawLine(ink, Offset(x1, y1), Offset(x2, y2), 1.8f, StrokeCap.Round)
            when (icon) {
                ActivityIcon.TERMINAL -> {
                    drawRoundRect(ink, Offset(2.5f, 3.5f), Size(19f, 17f), CornerRadius(3f), style = stroke)
                    line(7f, 8f, 10f, 11f); line(10f, 11f, 7f, 14f); line(12f, 15f, 17f, 15f)
                }
                ActivityIcon.SEARCH -> {
                    drawCircle(ink, 7.2f, Offset(10f, 10f), style = stroke)
                    line(15.2f, 15.2f, 21f, 21f)
                }
                ActivityIcon.WEB -> {
                    drawCircle(ink, 9f, Offset(12f, 12f), style = stroke)
                    drawOval(ink, Offset(8f, 3f), Size(8f, 18f), style = stroke)
                    line(3f, 12f, 21f, 12f)
                }
                ActivityIcon.FILE -> {
                    val book = Path().apply {
                        moveTo(12f, 5f); cubicTo(9f, 3f, 6f, 3f, 3f, 4f)
                        lineTo(3f, 20f); cubicTo(6f, 19f, 9f, 19f, 12f, 21f)
                        cubicTo(15f, 19f, 18f, 19f, 21f, 20f); lineTo(21f, 4f)
                        cubicTo(18f, 3f, 15f, 3f, 12f, 5f); close()
                    }
                    drawPath(book, ink, style = stroke); line(12f, 5f, 12f, 21f)
                }
                ActivityIcon.THINKING -> {
                    val cloud = Path().apply {
                        moveTo(7f, 17f); cubicTo(2f, 17f, 1f, 11f, 5f, 9f)
                        cubicTo(4f, 4f, 10f, 2f, 13f, 5f)
                        cubicTo(18f, 2f, 23f, 7f, 20f, 11f)
                        cubicTo(23f, 16f, 17f, 20f, 13f, 17f)
                        cubicTo(11f, 19f, 8f, 19f, 7f, 17f)
                    }
                    drawPath(cloud, ink, style = stroke)
                    drawCircle(ink, 1.4f, Offset(19f, 21f), style = stroke)
                }
                ActivityIcon.TOOL -> {
                    // General tool activity has no inferred tool-specific identity.
                    drawRoundRect(ink, Offset(3f, 7f), Size(18f, 14f), CornerRadius(3f), style = stroke)
                    drawRoundRect(ink, Offset(8f, 3f), Size(8f, 5f), CornerRadius(2f), style = stroke)
                    line(3f, 12f, 21f, 12f); line(12f, 11f, 12f, 15f)
                }
            }
        }
    }
}
