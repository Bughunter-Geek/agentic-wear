package io.github.sirbughunter.agenticwear.ui

import android.graphics.BitmapFactory
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Shows a feedback capture exactly as it will be posted: the screenshot to zoom into, or the clip to play. */
@Composable
internal fun FeedbackCaptureViewer(media: CapturedWatchMedia, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            if (media.kind == WatchCaptureKind.VIDEO) CaptureClipPlayer(media.file, close)
            else CaptureScreenshot(media, close)
        }
    }
}

@Composable
private fun CaptureScreenshot(media: CapturedWatchMedia, close: () -> Unit) {
    val bitmap by produceState<ImageBitmap?>(null, media.file) {
        value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(media.file.absolutePath)?.asImageBitmap() }
    }
    val shown = bitmap
    if (shown != null) {
        ZoomableWatchImage(shown, "Captured screenshot", close)
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Loading screenshot…", color = Color.White)
            ViewerButton("Close", "Close screenshot", Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), action = close)
        }
    }
}

@Composable
internal fun CaptureClipPlayer(file: java.io.File, close: () -> Unit) {
    var player by remember { mutableStateOf<VideoView?>(null) }
    var playing by remember { mutableStateOf(true) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                VideoView(context).apply {
                    setVideoPath(file.absolutePath)
                    setOnPreparedListener { start() }
                    setOnCompletionListener { playing = false }
                    player = this
                }
            },
            // The clip is square; on a round screen it fits inside the circle's bounds.
            modifier = Modifier.aspectRatio(1f).clickable {
                val view = player ?: return@clickable
                if (view.isPlaying) view.pause() else view.start()
                playing = view.isPlaying
            },
            onRelease = { it.stopPlayback() },
        )
        Row(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ViewerButton(if (playing) "Pause" else "Play", if (playing) "Pause clip" else "Play clip") {
                val view = player ?: return@ViewerButton
                if (view.isPlaying) view.pause() else view.start()
                playing = view.isPlaying
            }
            ViewerButton("Close", "Close clip", action = close)
        }
    }
}
