package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun ChatVideoViewer(thread: String, image: String, load: suspend (String, String, File) -> Unit, close: () -> Unit) {
    val directory = LocalContext.current.cacheDir
    var attempt by remember(thread, image) { mutableIntStateOf(0) }
    var file by remember(thread, image, attempt) { mutableStateOf<File?>(null) }
    var failed by remember(thread, image, attempt) { mutableStateOf(false) }
    LaunchedEffect(thread, image, attempt) {
        var temp: File? = null
        try {
            withContext(Dispatchers.IO) {
                val target = File.createTempFile("chat-playback-", ".mp4", directory)
                temp = target
                load(thread, image, target)
            }
            file = temp
            awaitCancellation()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } finally {
            temp?.delete()
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val clip = file
            if (clip != null) CaptureClipPlayer(clip, close)
            else {
                if (failed) Text("Video unavailable · Retry", Modifier.clickable { attempt++ }, color = Color.White)
                else Text("Loading video…", color = Color.White)
                ViewerButton("Close", "Close video", Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), action = close)
            }
        }
    }
}
