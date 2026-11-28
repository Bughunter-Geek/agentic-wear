package io.github.sirbughunter.agenticwear.ui

import android.media.MediaMetadataRetriever
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ScreenCaptureDurationTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun maskedClipRunsForOneMinuteAndCanStopEarly() {
        val body = mutableStateOf("Private message")
        val lateFrame = mutableStateOf(false)
        ui.setContent {
            Box(Modifier.fillMaxSize().background(if (lateFrame.value) Color.Red else Color.Black)) {
                CompositionLocalProvider(LocalPrivacyMask provides true) { MaskedTextBlock(body.value) }
            }
        }
        ui.activity.runOnUiThread { ui.activity.window.decorView.keepScreenOn = true }
        ui.onNodeWithText(captureSampleText(body.value)).assertIsDisplayed()
        for (full in listOf(false, true)) {
            val stop = CountDownLatch(1)
            val recorder = WatchClipRecorder(ui.activity, ui.activity, captureAudio = false) { stop.countDown() }
            ui.runOnIdle { recorder.start() }
            try {
                Thread.sleep(1_500)
                ui.runOnIdle { body.value += " plus more words" }
                ui.onNodeWithText(body.value).assertDoesNotExist()
                ui.onNodeWithText(captureSampleText(body.value)).assertIsDisplayed()
                if (full) {
                    Thread.sleep(50_000)
                    ui.runOnIdle { lateFrame.value = true }
                    // Advance the Compose test clock and verify the new surface before waiting for the recorder.
                    ui.waitForIdle()
                    val pixels = ui.onRoot().captureToImage().toPixelMap()
                    val center = pixels[pixels.width / 2, pixels.height / 2]
                    assertTrue("Test surface did not draw the late frame: $center", center.red > 0.8f && center.green < 0.2f)
                    assertTrue(stop.await(14, TimeUnit.SECONDS))
                }
                val clip = runBlocking { recorder.stop() }
                try {
                    val media = MediaMetadataRetriever()
                    try {
                        media.setDataSource(clip.file.absolutePath)
                        val duration = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                        assertTrue("Encoded clip lasted $duration ms", duration in (if (full) 57_000L..61_000L else 400L..6_000L))
                        if (full) {
                            val frame = requireNotNull(media.getFrameAtTime(57_000_000, MediaMetadataRetriever.OPTION_CLOSEST))
                            try { assertTrue("Late screen change missing", android.graphics.Color.red(frame.getPixel(frame.width / 2, frame.height / 2)) > 160) }
                            finally { frame.recycle() }
                        }
                        android.util.Log.i("CaptureDurationQA", "MP4: $duration ms, ${clip.byteLength} bytes")
                        assertNull(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
                        assertTrue(clip.byteLength in 512..WATCH_CAPTURE_MAX_TOTAL_BYTES)
                    } finally { media.release() }
                } finally { clip.cleanup() }
            } finally { recorder.cancel() }
        }
    }
}
