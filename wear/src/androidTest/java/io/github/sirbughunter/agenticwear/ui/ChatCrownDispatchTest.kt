package io.github.sirbughunter.agenticwear.ui

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import io.github.sirbughunter.agenticwear.MainActivity
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatCrownDispatchTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun firstUnhandledCrownTurnScrollsHistoryAndLeavesTheOverlayInControl() {
        val chat = ChatSnapshot("scratch", "Crown QA", SessionStatus.IDLE, emptyList(), 1L,
            messages = (1..16).map { ChatMessage("m$it", "t$it", ChatRole.USER, "Message $it\nSecond line.", ChatPhase.UNKNOWN) })
        val state = WearUiState(screen = WearScreen.CHAT, selectedThreadId = chat.threadId, chat = chat)
        val overlay = mutableStateOf(false)
        lateinit var manager: FocusManager
        lateinit var history: LazyListState
        lateinit var overlayScroll: ScrollState
        ui.runOnUiThread {
            val activity = ui.activity
            activity.setContent {
                manager = LocalFocusManager.current
                history = rememberLazyListState()
                overlayScroll = rememberScrollState()
                CompositionLocalProvider(LocalCrownFocus provides activity.crownFocus, LocalMotionPaused provides true) {
                    ChatScreen(state, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                        palette = OrbPalette(Color.Gray, Color.Gray, Color.White, Color.White), listState = history)
                    AwDialog(visible = overlay.value, onDismiss = { overlay.value = false }) {
                        AwScrollColumn(scrollState = overlayScroll) { Spacer(Modifier.height(3000.dp)) }
                    }
                }
            }
        }
        ui.waitForIdle()
        fun position() = ui.runOnIdle { history.firstVisibleItemIndex to history.firstVisibleItemScrollOffset }
        val start = position()
        ui.runOnIdle { manager.clearFocus(force = true) }
        ui.onNode(hasScrollAction()).assertIsNotFocused()
        turnCrown(2f)
        ui.waitUntil(3_000) { history.canScrollForward }
        assertTrue("The first crown event must move the history", position() != start)

        ui.runOnIdle { overlay.value = true }
        ui.waitForIdle()
        val behind = position()
        turnCrown(-2f)
        ui.waitUntil(3_000) { overlayScroll.value > 0 }
        assertEquals("The overlay owns the crown", behind, position())
        ui.runOnIdle { manager.clearFocus(force = true) }
        turnCrown(2f)
        ui.waitForIdle()
        assertEquals("An unfocused overlay must still shield the chat underneath", behind, position())
    }

    private fun turnCrown(detents: Float) {
        ui.runOnUiThread {
            val now = SystemClock.uptimeMillis()
            val pointer = MotionEvent.PointerProperties().apply { id = 0 }
            val axes = MotionEvent.PointerCoords().apply { setAxisValue(MotionEvent.AXIS_SCROLL, detents) }
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pointer), arrayOf(axes),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_ROTARY_ENCODER, 0)
            try { ui.activity.dispatchGenericMotionEvent(event) } finally { event.recycle() }
        }
    }
}
