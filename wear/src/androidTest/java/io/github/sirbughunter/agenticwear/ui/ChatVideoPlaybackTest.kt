package io.github.sirbughunter.agenticwear.ui

import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import io.github.sirbughunter.agenticwear.data.ChatVideoReplies
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatVideoPlaybackTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun downloadedRecordingPlaysToCompletionAndCloseReleasesItsFile() {
        val source = AtomicReference<ByteArray>()
        val playback = AtomicReference<File>()
        val visible = mutableStateOf(false)
        ui.setContent {
            if (visible.value) ChatVideoViewer("chat", "clip", { thread, image, target ->
                val data = source.get()
                val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
                ChatVideoReplies.download(thread, image, target) { fields, reply ->
                    val offset = fields.getInt("offset")
                    val length = minOf(144 * 1024, data.size - offset)
                    val payload = JSONObject(fields.toString()).put("kind", "chat.video.ready")
                        .put("size", data.size).put("sha256", sha)
                        .put("dataBase64", Base64.encodeToString(data, offset, length, Base64.NO_WRAP))
                    ChatVideoReplies.receive(payload)
                    reply.await()
                    true
                }
                playback.set(target)
            }) { visible.value = false }
        }
        val recorder = WatchClipRecorder(ui.activity, ui.activity, captureAudio = false) {}
        ui.runOnIdle { recorder.start() }
        try {
            Thread.sleep(1_500)
            val media = runBlocking { recorder.stop() }
            try { source.set(media.file.readBytes()) } finally { media.cleanup() }
        } finally { recorder.cancel() }
        ui.runOnIdle { visible.value = true }
        // The existing player changes this action from Pause to Play on real decoder completion.
        ui.waitUntil(15_000) {
            ui.onAllNodes(androidx.compose.ui.test.hasContentDescription("Play clip")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(source.get().size.toLong(), playback.get().length())
        ui.onNodeWithContentDescription("Close clip").performClick()
        ui.waitUntil(3_000) { !playback.get().exists() }
    }
}
