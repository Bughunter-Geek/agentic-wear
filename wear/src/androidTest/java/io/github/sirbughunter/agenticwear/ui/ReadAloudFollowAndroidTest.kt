package io.github.sirbughunter.agenticwear.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import io.github.sirbughunter.agenticwear.model.*
import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ReadAloudFollowAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val body = (1..80).joinToString("\n") { "Reading sentence $it stays visible." }
    private val message = ChatMessage("reading", "turn", ChatRole.ASSISTANT, body, ChatPhase.FINAL_ANSWER)
    private val script = readAloudScriptOf(message)
    private var data by mutableStateOf(WearUiState(demo = true, isPaired = true, screen = WearScreen.CHAT,
        selectedThreadId = "chat", error = "A trailing error must not shift the reading row index.",
        chat = ChatSnapshot("chat", "Read aloud", SessionStatus.IDLE, emptyList(), 1,
            messages = listOf(message) + (1..5).map { n -> ChatMessage("later$n", "turn$n", ChatRole.USER,
                (1..15).joinToString("\n") { "Later message $n line $it." }, ChatPhase.UNKNOWN) })))
    private val playback = mutableStateOf<ReadAloudPlayback?>(null)
    private lateinit var list: LazyListState
    private lateinit var scope: CoroutineScope
    private fun show() {
        ui.setContent {
            list = rememberLazyListState(); scope = rememberCoroutineScope()
            CompositionLocalProvider(LocalMotionPaused provides true) {
                ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                    palette = OrbPalette(Color.DarkGray, Color.Gray, Color.White, Color.White), listState = list,
                    readAloudPlayback = playback)
            }
        }
        ui.waitForIdle()
    }
    private fun read(sentence: Int) {
        ui.runOnIdle {
            data = data.copy(speakingMessageId = message.id)
            playback.value = ReadAloudPlayback(message.id, script,
                ReadAloudProgress(sentence, 0, false, false, emptyList()))
        }
        ui.waitForIdle()
    }
    private fun assertOpeningLineInsideSafeArea(sentence: Int) {
        val target = ui.onNodeWithText(body, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val line = layout.getLineForOffset(script.sentences[sentence].start)
        val y = target.fetchSemanticsNode().positionInRoot.y
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        val density = ui.activity.resources.displayMetrics.density
        assertTrue("spoken line must clear the top fade", y + layout.getLineTop(line) >= root.top + 42 * density - 3)
        assertTrue("spoken line must clear Reply and player overlays", y + layout.getLineBottom(line) <= root.bottom - 100 * density + 3)
    }
    @Test fun startingAnOffscreenReplyFocusesItsSentenceAboveTheControls() {
        show()
        ui.onNodeWithText(body, useUnmergedTree = true).assertDoesNotExist()
        read(40)
        assertOpeningLineInsideSafeArea(40)
    }
    @Test fun nextSentenceFollowsButProgressTicksDoNotFightManualBrowsing() {
        show(); read(40)
        ui.runOnIdle { scope.launch { list.scrollBy(90f) } }
        ui.waitForIdle()
        val anchor = ui.runOnIdle { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
        ui.runOnIdle { playback.value = playback.value!!.copy(progress = playback.value!!.progress.copy(positionMs = 800)) }
        ui.waitForIdle()
        assertEquals(anchor, ui.runOnIdle { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset })
        read(52)
        assertOpeningLineInsideSafeArea(52)
    }
}
