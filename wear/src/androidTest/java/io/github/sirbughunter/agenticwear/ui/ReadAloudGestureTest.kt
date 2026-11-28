package io.github.sirbughunter.agenticwear.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.roundToInt
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ReadAloudGestureTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val message = ChatMessage("reading", "turn", ChatRole.ASSISTANT,
        "First sentence. Second sentence. Third sentence. Fourth sentence.", ChatPhase.FINAL_ANSWER, ChatMessageKind.MESSAGE)
    private val script = readAloudScriptOf(message)
    private val playback = mutableStateOf<ReadAloudPlayback?>(ReadAloudPlayback(message.id, script,
        ReadAloudProgress(0, 0, false, false, listOf(1000L, 1000L, 1000L, 1000L))))
    private val seeks = mutableListOf<Int>()
    private val timeline get() = ui.onNodeWithContentDescription("Tap or drag timeline to skip to a sentence")
    private fun show(controls: ReadAloudControls = ReadAloudControls()) {
        ui.setContent {
            ReadAloudSheet(message, playback, null, controls,
                onReadFrom = { _, index -> seeks += index }, onTogglePause = {}, onDismiss = {})
        }
        ui.waitForIdle()
    }
    @Test fun mediaButtonsChangeAndroidVolumeAndKeepTheExplicitChoiceWhenSpeechEnds() {
        val audio = ui.activity.getSystemService(android.media.AudioManager::class.java)
        val music = android.media.AudioManager.STREAM_MUSIC
        val original = audio.getStreamVolume(music)
        val maximum = audio.getStreamMaxVolume(music)
        org.junit.Assume.assumeTrue(!audio.isVolumeFixed && maximum >= 3)
        val controller = io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume(audio)
        try {
            audio.setStreamVolume(music, maximum - 1, 0)
            controller.begin(2f)
            show(ReadAloudControls(volume = 2f, mediaVolume = { controller }, showVolumeButtons = true))
            val plus = ui.onNodeWithContentDescription("Increase media volume")
            val start = (200f * (maximum - 1) / maximum).roundToInt()
            plus.performScrollTo().performTouchInput { click() }
            ui.waitUntil { audio.getStreamVolume(music) == maximum }
            ui.onNodeWithText("${start + 1}%").assertExists()
            ui.onNodeWithContentDescription("Decrease media volume").performScrollTo().performClick()
            ui.onNodeWithText("$start%").assertExists()
            repeat(200 - start) { plus.performClick() }
            ui.onNodeWithText("200%").assertExists()
            controller.restore()
            assertEquals(maximum, audio.getStreamVolume(music))
        } finally {
            controller.restore()
            audio.setStreamVolume(music, original, 0)
        }
    }
    @Test fun holdingEitherVolumeButtonAcceleratesAndStopsOnReleaseOrCancel() {
        var volume = 0
        val changes = mutableListOf<Int>()
        ui.setContent {
            ReadAloudMediaVolumeRow(true, true) { delta ->
                volume = (volume + delta).coerceIn(0, 200)
                changes += delta
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            for (direction in listOf(1, -1)) {
                val button = ui.onNodeWithContentDescription(if (direction > 0) "Increase media volume" else "Decrease media volume")
                val start = volume
                button.performTouchInput { down(center); cancel(0L) }
                assertEquals(start, volume)
                button.performTouchInput { down(center) }
                ui.mainClock.advanceTimeBy(3100)
                assertEquals(listOf(1, 2, 5, 10), changes.map { it * direction }.distinct())
                assertTrue(volume in 1..199)
                button.performTouchInput { if (direction == 1) up() else cancel(0L) }
                val released = changes.size
                ui.mainClock.advanceTimeBy(600)
                assertEquals(released, changes.size)
                changes.clear()
                volume = start
                button.performTouchInput { down(center) }
                ui.mainClock.advanceTimeBy(4000)
                assertEquals(if (direction > 0) 200 else 0, volume)
                button.performTouchInput { up() }
                changes.clear()
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun speakerLevelsMatchWhenApproachingFromQuietOrFullMedia() {
        val audio = ui.activity.getSystemService(android.media.AudioManager::class.java)
        val stream = android.media.AudioManager.STREAM_MUSIC
        val speaker = android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val output = audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).first { it.type == speaker }
        val maximum = audio.getStreamMaxVolume(stream)
        val original = audio.getStreamVolume(stream)
        org.junit.Assume.assumeTrue(!audio.isVolumeFixed && maximum >= 3)
        val controller = io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume(audio)
        fun outputDb(percent: Int, index: Int): Float {
            audio.setStreamVolume(stream, index, 0)
            ui.waitUntil { audio.getStreamVolume(stream) == index }
            val setting = percent / 100f * maximum / index
            val gain = controller.playbackGain(setting, output)
            val hardware = audio.getStreamVolumeDb(stream, index, speaker)
            return 20f * kotlin.math.log10(gain) + hardware - audio.getStreamVolumeDb(stream, maximum, speaker)
        }
        try {
            var previous = Float.NEGATIVE_INFINITY
            for ((percent, ceiling) in listOf(1 to -68f, 50 to -36f, 100 to -20f, 150 to -9f, 200 to 0f)) {
                val fromHigh = outputDb(percent, maximum)
                val fromLow = outputDb(percent, (percent * maximum + 199) / 200)
                assertEquals("$percent% should sound the same from either direction", fromHigh, fromLow, 0.05f)
                assertTrue("$percent% = $fromHigh dB", fromHigh <= ceiling + 0.05f && fromHigh > previous)
                android.util.Log.i("ReadAloudLevels", "$percent% = $fromHigh dB relative to maximum")
                previous = fromHigh
            }
            assertEquals(0f, previous, 0.05f)
            assertEquals(0f, controller.playbackGain(0f, output), 0f)
        } finally {
            audio.setStreamVolume(stream, original, 0)
        }
    }

    @Test fun touchVolumeButtonsAreHiddenByDefault() {
        val audio = ui.activity.getSystemService(android.media.AudioManager::class.java)
        val controller = io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume(audio)
        show(ReadAloudControls(mediaVolume = { controller }))
        ui.onNodeWithContentDescription("Increase media volume").assertDoesNotExist()
        ui.onNodeWithContentDescription("Decrease media volume").assertDoesNotExist()
    }
    @Test fun dragPreviewsWithoutSeekingAndCommitsExactlyOnceOnRelease() {
        show()
        timeline.performTouchInput { down(Offset(width * .15f, centerY)); moveTo(Offset(width * .8f, centerY), 200) }
        ui.waitForIdle()
        assertTrue(seeks.isEmpty())
        ui.onNodeWithText("Fourth sentence.").assertExists()
        timeline.performTouchInput { up() }
        ui.waitForIdle()
        assertEquals(listOf(3), seeks)
    }
    @Test fun cancellingADragDoesNotSeek() {
        show()
        timeline.performTouchInput { down(Offset(width * .15f, centerY)); moveTo(Offset(width * .8f, centerY), 200); cancel() }
        ui.waitForIdle()
        assertTrue(seeks.isEmpty())
        ui.onNodeWithText("First sentence.").assertExists()
    }
    @Test fun aTapStillSeeksOnce() {
        show()
        timeline.performTouchInput { click(Offset(width * .65f, centerY)) }
        ui.waitForIdle()
        assertEquals(listOf(2), seeks)
    }
    @Test fun incomingProgressDoesNotCancelTheFingerOrItsPreview() {
        show()
        timeline.performTouchInput { down(Offset(width * .15f, centerY)); moveTo(Offset(width * .8f, centerY), 200) }
        ui.runOnIdle {
            playback.value = playback.value!!.copy(progress = ReadAloudProgress(1, 500, false, false,
                listOf(1500L, 1200L, 1000L, 1000L)))
        }
        ui.onNodeWithText("Fourth sentence.").assertExists()
        assertTrue(seeks.isEmpty())
        timeline.performTouchInput { up() }
        ui.waitForIdle()
        assertEquals(listOf(3), seeks)
    }
    @Test fun verticalScrollOverTimelineDoesNotSeek() {
        show()
        timeline.performTouchInput { down(center); moveTo(center - Offset(0f, 80f), 200); up() }
        ui.waitForIdle()
        assertTrue(seeks.isEmpty())
    }
}
