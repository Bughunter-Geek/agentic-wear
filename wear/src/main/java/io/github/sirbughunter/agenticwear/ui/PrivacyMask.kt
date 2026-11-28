package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text

internal val LocalPrivacyMask = staticCompositionLocalOf { false }

/** Covers the pixels of sensitive content without changing its size, focus, input or scroll position. */
@Composable
internal fun Modifier.maskCaptureContent(): Modifier {
    if (!LocalPrivacyMask.current) return this
    val tint = Aw.SurfaceHigh
    return drawWithContent { drawRoundRect(tint, cornerRadius = CornerRadius(4.dp.toPx())) }
}

internal fun defaultWatchCapturePrivacyMask(isPublicTrack: Boolean): Boolean = isPublicTrack

// Only the amount of text and paragraph breaks affect the sample. Appending a chunk leaves its prefix intact.
private const val SAMPLE_PASSAGE = "The morning light came through the window. A little bird landed on the garden wall. After a moment it flew across the quiet street. "

internal fun captureSampleText(text: String): String = buildString(text.length) {
    var offset = 0
    for (character in text) {
        if (character == '\n') {
            append('\n')
            offset = 0
        } else {
            append(SAMPLE_PASSAGE[offset])
            offset = (offset + 1) % SAMPLE_PASSAGE.length
        }
    }
}

@Composable
internal fun MaskedTextBlock(
    text: String,
    modifier: Modifier = Modifier,
    lineHeight: Dp = 10.dp,
    maxLines: Int = 6,
    singleLine: Boolean = false,
    centered: Boolean = false,
    color: Color = Aw.TextSecondary,
) {
    Text(remember(text) { captureSampleText(text) }, modifier = modifier,
        fontSize = (lineHeight.value + 2).sp, lineHeight = (lineHeight.value + 5).sp,
        maxLines = if (singleLine) 1 else maxLines, overflow = TextOverflow.Ellipsis, color = color,
        textAlign = if (centered) TextAlign.Center else TextAlign.Start)
}

@Composable
internal fun MaskedMediaPlaceholder(modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Aw.SurfaceRaised)
            .border(1.dp, Aw.Line, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Icon(Icons.Rounded.Lock, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(15.dp))
        Text("Hidden image", style = AwType.Caption.copy(color = Aw.TextSecondary))
    }
}
