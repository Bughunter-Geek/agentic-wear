package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text

private val ADD_SIZE = 36.dp
/** How far each capture behind the newest one peeks out. */
private val PEEK = 8.dp
private const val SHOWN_BEHIND = 2

/** The attached captures as a stack, newest on top, with a plus beside it while another still fits. */
@Composable
internal fun CaptureAttachmentRow(captures: List<CapturedWatchMedia>, size: Dp, canAdd: Boolean, offersMore: Boolean,
    enabled: Boolean, onOpen: () -> Unit, onAdd: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // Balances the plus, so the stack stays in the middle of the round screen.
        if (offersMore) Spacer(Modifier.size(ADD_SIZE))
        CaptureStack(captures, size, enabled, onOpen)
        if (offersMore) {
            if (canAdd) Box(
                Modifier.size(ADD_SIZE).clip(CircleShape).background(Aw.SurfaceRaised)
                    .border(1.dp, Aw.Working.copy(alpha = .6f), CircleShape)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onAdd)
                    .semantics { contentDescription = "Add another screenshot or clip" },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Add, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(18.dp)) }
            else Spacer(Modifier.size(ADD_SIZE))
        }
    }
}

@Composable
private fun CaptureStack(captures: List<CapturedWatchMedia>, size: Dp, enabled: Boolean, onOpen: () -> Unit) {
    val behind = (captures.size - 1).coerceIn(0, SHOWN_BEHIND)
    val newest = captures.last()
    val label = when {
        captures.size > 1 -> "View ${captures.size} attachments"
        newest.kind == WatchCaptureKind.VIDEO -> "Play captured clip"
        else -> "View captured screenshot"
    }
    Box(
        Modifier.size(width = size + PEEK * behind, height = size + PEEK * behind / 2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) { contentDescription = label },
    ) {
        for (depth in behind downTo 0) {
            val item = captures[captures.lastIndex - depth]
            CaptureThumbnail(item, size, play = depth == 0, Modifier
                .offset(x = PEEK * (behind - depth), y = PEEK * (behind - depth) / 2)
                .graphicsLayer { alpha = 1f - .22f * depth })
        }
        if (captures.size > 1) Box(
            Modifier.align(Alignment.BottomEnd).size(18.dp).clip(CircleShape).background(Aw.Primary),
            contentAlignment = Alignment.Center,
        ) { Text("${captures.size}", fontSize = 9.5.sp, fontWeight = FontWeight.Bold, color = Aw.OnPrimary) }
    }
}

@Composable
private fun CaptureThumbnail(media: CapturedWatchMedia, size: Dp, play: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(CircleShape).background(Aw.Surface).border(1.5.dp, Aw.LineStrong, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        media.preview?.let { bitmap ->
            Image(bitmap = bitmap, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        if (play && media.kind == WatchCaptureKind.VIDEO) Box(
            Modifier.size(22.dp).clip(CircleShape).background(Color.Black.copy(alpha = .55f)),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp)) }
    }
}

/** Every attached capture, oldest first: tap one to look at it, or remove it. */
@Composable
internal fun CaptureAttachmentList(captures: List<CapturedWatchMedia>, onView: (CapturedWatchMedia) -> Unit,
    onRemove: (CapturedWatchMedia) -> Unit, onDone: () -> Unit) {
    AwScrollColumn(topPadding = 30.dp, bottomPadding = 36.dp, spacing = 7.dp) {
        AwScreenTitle("${captures.size} attachments")
        captures.forEachIndexed { index, media ->
            AwRowCard(onClick = { onView(media) }, horizontalPadding = 8.dp) {
                CaptureThumbnail(media, 34.dp, play = false)
                AwRowText(
                    if (media.kind == WatchCaptureKind.VIDEO) "Clip · ${formatCaptureDuration(media.durationMs)}" else "Screenshot",
                    "${index + 1} · ${formatCaptureSize(media.byteLength)}",
                    Modifier.weight(1f),
                )
                Box(
                    Modifier.size(34.dp).clip(CircleShape).clickable(role = Role.Button) { onRemove(media) }
                        .semantics { contentDescription = "Remove attachment ${index + 1}" },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Rounded.Close, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(15.dp)) }
            }
        }
        AwPillButton("Done", onDone)
    }
}
