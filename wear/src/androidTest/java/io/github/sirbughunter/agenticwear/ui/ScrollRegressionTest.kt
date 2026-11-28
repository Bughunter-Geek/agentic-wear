package io.github.sirbughunter.agenticwear.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.SwipeToDismissBoxState
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.foundation.rotary.RotaryScrollableBehavior
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.*
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ScrollRegressionTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val palette = OrbPalette(Color.DarkGray, Color.Gray, Color.White, Color.White)

    @Test fun openingWaitsForCompleteLatestTurnBeforePositioningHistory() {
        val old = ChatMessage("old", "one", ChatRole.ASSISTANT, "Previous reply", ChatPhase.FINAL_ANSWER)
        val prompt = ChatMessage("user", "two", ChatRole.USER, "What else do we need to complete?", ChatPhase.UNKNOWN)
        val answer = ChatMessage("new", "two", ChatRole.ASSISTANT,
            (1..18).joinToString("\n") { "Latest reply, line $it." }, ChatPhase.COMMENTARY)
        val cached = ChatSnapshot("chat", "Engineering", SessionStatus.ACTIVE, emptyList(), 1, messages = listOf(old))
        var data by mutableStateOf(beginOpeningChat(WearUiState(chat = cached), "chat"))
        lateinit var list: LazyListState
        ui.mainClock.autoAdvance = false
        ui.setContent {
            list = rememberLazyListState()
            ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                palette = palette, listState = list)
        }
        val skeleton = ui.onNodeWithContentDescription("Loading conversation")
        fun stillOpening(): Int {
            ui.mainClock.advanceTimeBy(400)
            skeleton.assertIsDisplayed()
            ui.onNodeWithText(old.text, substring = true).assertDoesNotExist()
            ui.onNode(hasContentDescription("You said:", substring = true)).assertDoesNotExist()
            return skeleton.fetchSemanticsNode().id
        }
        val placeholderId = stillOpening()
        val placeholder = openingFrame("skeleton")
        for (length in listOf(12, 22)) {
            ui.runOnIdle {
                data = data.copy(chat = cached.copy(partial = true, generatedAtMillis = 2,
                    messages = listOf(old, prompt.copy(text = prompt.text.take(length), truncated = true),
                        answer.copy(text = answer.text.take(length), truncated = true))))
            }
            assertEquals("The same placeholder survives each clipped preview", placeholderId, stillOpening())
        }
        val full = cached.copy(generatedAtMillis = 3, messages = listOf(old, prompt, answer))
        ui.runOnIdle { data = finishOpeningChat(data, full) }
        ui.mainClock.advanceTimeBy(32)
        fun bottomOffset() = ui.runOnIdle {
            assertFalse("The chat is above its actual bottom", list.canScrollForward)
            assertTrue(list.layoutInfo.visibleItemsInfo.any { it.key == "chat-bottom" })
            list.layoutInfo.visibleItemsInfo.single { it.key == answer.id }.offset
        }
        val first = bottomOffset()
        val start = openingFrame("start")
        ui.mainClock.advanceTimeBy(260)
        val during = openingFrame("during")
        assertEquals(first, bottomOffset())
        ui.mainClock.advanceTimeBy(720)
        val end = openingFrame("settled")
        assertEquals(first, bottomOffset())
        // Only sample the conversation, above Reply and below the top fade.
        fun ink(frame: android.graphics.Bitmap): Int {
            var value = 0
            for (y in frame.height / 4 until frame.height * 3 / 5 step 2) {
                for (x in frame.width / 5 until frame.width * 4 / 5 step 2) {
                    value += android.graphics.Color.red(frame.getPixel(x, y))
                }
            }
            return value
        }
        // A long history evicts the placeholder item immediately. Its lines must still be visible
        // at the start of the handoff, before the first letters have faded in.
        assertTrue("Gap after skeleton: before=${ink(placeholder)}, after=${ink(start)}",
            ink(start) >= ink(placeholder) * 0.75)
        val levels = listOf(start, during, end).map(::ink)
        assertTrue("Message ink must fade in through an intermediate frame: $levels",
            levels[0] < levels[1] && levels[1] < levels[2])
        assertFalse("The skeleton must have its own rendered frame", placeholder.sameAs(end))
        skeleton.assertDoesNotExist()
    }

    // Optional frame evidence from the same deterministic clock and the actual Watch composables.
    private fun openingFrame(name: String): android.graphics.Bitmap {
        val frame = ui.onRoot().captureToImage().asAndroidBitmap()
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("openingFrames") == "true") {
            val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
            context.cacheDir.resolve("opening-$name.png").outputStream().use {
                frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        return frame
    }


    @Test fun slowOpenAllowsReadingTheSavedCopyAndSurfacesFailure() {
        val old = ChatMessage("old", "one", ChatRole.ASSISTANT, "Saved response", ChatPhase.FINAL_ANSWER)
        val cached = ChatSnapshot("chat", "Engineering", SessionStatus.IDLE, emptyList(), 1, messages = listOf(old))
        var data by mutableStateOf(beginOpeningChat(WearUiState(chat = cached), "chat"))
        ui.mainClock.autoAdvance = false
        ui.setContent {
            ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> }, palette = palette)
        }
        ui.mainClock.advanceTimeBy(5_100)
        ui.onNodeWithText("View saved chat").performClick()
        ui.mainClock.advanceTimeBy(650)
        ui.onNodeWithText(old.text, substring = true).assertIsDisplayed()
        ui.runOnIdle { data = finishOpeningChat(chatReadFailureState(data, "chat", "The Watch is offline"), null) }
        ui.mainClock.advanceTimeBy(900)
        ui.onNodeWithContentDescription("Loading conversation").assertDoesNotExist()
        ui.onNodeWithText("Retry", ignoreCase = true).assertExists()
    }



    @Test fun aSendKeepsItsBubbleDuringTheEntrance() {
        val draft = SubmittedTurn("draft", "chat", "Test send motion", 1L)
        val delivery = draft.copy(requestId = "delivery")
        val initial = ChatSnapshot("chat", "Motion", SessionStatus.ACTIVE, emptyList(), 1L)
        var data by mutableStateOf(WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", chat = initial, sendingDraft = draft))
        ui.mainClock.autoAdvance = false
        ui.setContent {
            ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> }, palette = palette)
        }
        ui.mainClock.advanceTimeBy(96)
        val bubble = ui.onNodeWithContentDescription("You said: Test send motion")
        val first = bubble.fetchSemanticsNode().id
        ui.runOnIdle { data = preparedChatSend(data, draft.requestId, delivery.requestId, listOf(delivery)) }
        ui.mainClock.advanceTimeBy(32)
        assertEquals(first, bubble.fetchSemanticsNode().id)
        val row = ChatMessage("host", "turn", ChatRole.USER, draft.text, ChatPhase.UNKNOWN, watchRequestId = delivery.requestId)
        ui.runOnIdle { data = data.copy(chat = initial.copy(messages = listOf(row))) }
        ui.mainClock.advanceTimeBy(32)
        assertEquals(first, bubble.fetchSemanticsNode().id)
        ui.mainClock.advanceTimeBy(500)
        bubble.assertIsDisplayed()
    }

    @Test fun deliveryCollapsesAndSpokenReplyKeepsItsPlaceWhenTheTurnFinishes() {
        val prompt = ChatMessage("prompt", "turn", ChatRole.USER, "Please reply with test successful. ".repeat(5),
            ChatPhase.UNKNOWN, watchRequestId = "request")
        val answer = ChatMessage("answer", "turn", ChatRole.ASSISTANT, "test successful", ChatPhase.COMMENTARY, settled = true)
        val send = SubmittedTurn("request", "chat", prompt.text, 100L, SubmissionPhase.ACCEPTED, nativeTurnId = "turn")
        val initial = ChatSnapshot("chat", "Animation", SessionStatus.IDLE, emptyList(), 99L, messages = listOf(prompt))
        var data by mutableStateOf(WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat",
            chat = initial, submittedTurns = listOf(send)))
        val playback = mutableStateOf<ReadAloudPlayback?>(null)
        lateinit var list: LazyListState
        ui.mainClock.autoAdvance = false
        ui.setContent {
            list = rememberLazyListState()
            ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                palette = palette, listState = list, clockActivityVisible = true, readAloudPlayback = playback)
        }
        ui.mainClock.advanceTimeBy(800)
        fun receiptHeight() = ui.runOnIdle { list.layoutInfo.visibleItemsInfo.first { it.key == "submission-status" }.size }
        val originalHeight = receiptHeight()
        fun promptTop() = ui.runOnIdle { list.layoutInfo.visibleItemsInfo.first { it.key == "watch-local-request" }.offset }
        val originalTop = promptTop()
        assertTrue(originalHeight > 0)
        val older = ChatMessage("old", "older", ChatRole.ASSISTANT, "Earlier reply. ".repeat(30), ChatPhase.FINAL_ANSWER)
        val working = initial.copy(status = SessionStatus.ACTIVE, generatedAtMillis = 200, messages = listOf(older, prompt))
        ui.runOnIdle { data = data.copy(chat = working) }
        ui.mainClock.advanceTimeBy(112)
        assertEquals(originalHeight, receiptHeight())
        assertEquals("Hydrating earlier history must keep the outgoing bubble anchored", originalTop, promptTop())
        ui.mainClock.advanceTimeBy(400)
        assertEquals(originalTop, promptTop())

        ui.runOnIdle {
            data = data.copy(chat = working.copy(messages = listOf(prompt, answer)), speakingMessageId = answer.id)
            playback.value = ReadAloudPlayback(answer.id, readAloudScriptOf(answer),
                io.github.sirbughunter.agenticwear.voice.ReadAloudProgress(0, 0, waiting = true, paused = false, durationsMs = emptyList()))
        }
        ui.mainClock.advanceTimeBy(64)
        ui.onNodeWithText("Buffering…").assertDoesNotExist()
        ui.mainClock.advanceTimeBy(850)
        val text = ui.onNodeWithText(answer.text, useUnmergedTree = true)
        val player = ui.onNodeWithText("Buffering…", useUnmergedTree = true)
        text.assertIsDisplayed()
        player.assertIsDisplayed()
        ui.onNodeWithContentDescription("Read aloud").assertExists()
        val before = text.fetchSemanticsNode().boundsInRoot
        assertTrue("The reply must clear the player", before.bottom <= player.fetchSemanticsNode().boundsInRoot.top)
        ui.runOnIdle {
            data = data.copy(chat = working.copy(status = SessionStatus.IDLE, generatedAtMillis = 300,
                messages = listOf(prompt, answer.copy(phase = ChatPhase.FINAL_ANSWER))))
        }
        ui.mainClock.advanceTimeBy(500)
        assertEquals("Finalizing the same spoken answer must not move it", before.top,
            text.fetchSemanticsNode().boundsInRoot.top, 2f)
        ui.onNodeWithText("Reply not received", substring = true).assertDoesNotExist()
    }

    @Test fun queuedReceiptKeepsTheOutgoingBubbleInPlace() {
        val send = SubmittedTurn("wrist", "chat", "A longer queued message. ".repeat(5), 100L)
        val previous = ChatMessage("old", "old-turn", ChatRole.ASSISTANT, "Earlier reply ".repeat(30), ChatPhase.COMMENTARY)
        val question = ChatMessage("question", "old-turn", ChatRole.ASSISTANT, "Which recording?", ChatPhase.FINAL_ANSWER,
            questions = listOf(ChatQuestion("Which?", listOf("One", "Two"))), questionItemId = "q")
        val oldPrompt = ChatMessage("prior-user", "prior", ChatRole.USER, "Older queue recording", ChatPhase.UNKNOWN)
        val chat = ChatSnapshot("chat", "Queue", SessionStatus.ACTIVE, emptyList(), 101L, messages = listOf(previous, question, oldPrompt))
        var state by mutableStateOf(WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat",
            chat = chat, submittedTurns = listOf(send)))
        ui.mainClock.autoAdvance = false
        ui.setContent {
            ChatScreen(state, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                palette = palette, clockActivityVisible = true)
        }
        ui.mainClock.advanceTimeBy(800)
        val bubble = ui.onNodeWithContentDescription("You said: ${send.text.trim()}", substring = true)
        val original = bubble.fetchSemanticsNode()
        val top = original.positionInRoot.y
        val native = ChatMessage("native", "new", ChatRole.USER, send.text, ChatPhase.UNKNOWN, watchRequestId = "wrist")
        // The bridge acknowledges queueing before its history contains this send.
        ui.runOnIdle { state = state.copy(chat = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = 200),
            submittedTurns = listOf(send.copy(phase = SubmissionPhase.ACCEPTED, nativeMessageId = "native"))) }
        ui.mainClock.advanceTimeBy(200)
        assertEquals(original.id, bubble.fetchSemanticsNode().id)
        assertEquals(top, bubble.fetchSemanticsNode().positionInRoot.y, 2f)
        for ((delivery, phase) in listOf("queued" to SubmissionPhase.QUEUED, "steer" to SubmissionPhase.RUNNING)) {
            ui.runOnIdle {
                state = state.copy(chat = chat.copy(partial = delivery == "queued", messages = listOf(previous, question, oldPrompt, native.copy(delivery = delivery))),
                    submittedTurns = listOf(send.copy(phase = phase, nativeMessageId = native.id)))
            }
            for (ms in listOf(32L, 112L, 400L)) {
                ui.mainClock.advanceTimeBy(ms)
                val current = bubble.fetchSemanticsNode()
                assertEquals(original.id, current.id)
                assertEquals("Bubble moved during $delivery", top, current.positionInRoot.y, 2f)
            }
            ui.onNodeWithText(if (delivery == "queued") "Queued" else "Steering").assertIsDisplayed()
        }
    }

    @Test fun sentMessageStaysInViewThroughClippedAndFullHistory() {
        val body = "There are some issues, I believe. I'll make a recording so you can see."
        val delivery = SubmittedTurn("wrist", "chat", body, 100L, phase = SubmissionPhase.ACCEPTED)
        val older = ChatMessage("old-user", "previous", ChatRole.USER, "Testing the animation", ChatPhase.UNKNOWN)
        val progress = ChatMessage("old-progress", "previous", ChatRole.ASSISTANT,
            "Reviewing the previous message. ".repeat(12), ChatPhase.COMMENTARY)
        val answer = ChatMessage("old-answer", "previous", ChatRole.ASSISTANT, "Thanks for testing it.", ChatPhase.FINAL_ANSWER)
        val native = ChatMessage("native", "current", ChatRole.USER, body, ChatPhase.UNKNOWN, watchRequestId = "wrist")
        val initial = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 100L, messages = listOf(older, progress))
        var data by mutableStateOf(WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat",
            chat = initial, submittedTurns = listOf(delivery)))
        ui.mainClock.autoAdvance = false
        ui.setContent {
            ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> }, palette = palette)
        }
        ui.mainClock.advanceTimeBy(750)
        val bubble = ui.onNodeWithContentDescription("You said: $body")
        bubble.assertIsDisplayed()
        val original = bubble.fetchSemanticsNode().id
        fun show(next: ChatSnapshot) {
            ui.runOnIdle { data = data.copy(chat = mergeChatSnapshot(data.chat, next)) }
            ui.mainClock.advanceTimeByFrame()
            bubble.assertIsDisplayed()
            assertEquals(original, bubble.fetchSemanticsNode().id)
        }
        show(initial.copy(generatedAtMillis = 110L, status = SessionStatus.IDLE, partial = true, messages = listOf(answer)))
        show(initial.copy(generatedAtMillis = 120L, partial = true,
            messages = listOf(answer, native.copy(text = "There are some", truncated = true))))
        ui.mainClock.advanceTimeBy(450)
        bubble.assertIsDisplayed()
        show(initial.copy(generatedAtMillis = 130L, messages = listOf(older, progress, answer, native)))
    }

    @Test fun anApprovalKeepsItsNodeThroughRefreshAndDecision() {
        val card = ChatMessage("card", "turn", ChatRole.ASSISTANT, "Read build status?", ChatPhase.UNKNOWN,
            kind = ChatMessageKind.PERMISSION, approvalId = "request", canControl = true)
        val active = ChatSnapshot("chat", "Motion", SessionStatus.ACTIVE, emptyList(), 1L, messages = listOf(card))
        var chat by mutableStateOf(active)
        ui.setContent {
            ChatScreen(WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", chat = chat, approvalMode = ApprovalMode.ALLOW_CONTROLS),
                {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> }, palette = palette)
        }
        val title = ui.onNodeWithText("Read build status?", useUnmergedTree = true)
        val first = title.fetchSemanticsNode().id
        fun update(next: ChatSnapshot) {
            ui.runOnIdle { chat = mergeChatSnapshot(chat, next) }
            ui.waitForIdle()
            assertEquals(first, title.fetchSemanticsNode().id)
        }
        val missing = active.copy(messages = emptyList())
        update(missing)
        ui.onNodeWithText("Allow", useUnmergedTree = false).assertIsNotEnabled()
        update(active)
        ui.onNodeWithText("Allow", useUnmergedTree = false).assertIsEnabled()
        update(active.copy(messages = listOf(card.copy(resolved = true, canControl = false))))
        update(missing)
        ui.onNodeWithText("Resolved", useUnmergedTree = true).assertExists()
    }

    @Test fun draftCrownScrollReturnsAfterClosingErrorDetails() {
        lateinit var scroll: ScrollState
        val draft = Transcript("draft", "Saved test draft", "chat")
        val state = WearUiState(screen = WearScreen.TRANSCRIPT, selectedThreadId = "chat", transcript = draft,
            error = "The desktop queue needs attention. Delivery is unconfirmed; your message is saved.",
            showErrorDetails = true)
        ui.setContent {
            scroll = androidx.compose.foundation.rememberScrollState()
            TranscriptScreen(state = state, onBack = {}, onTextChanged = {}, onSend = {}, onSendSaved = {},
                onRevise = {}, onOriginal = {}, onUndo = {}, onRetry = {}, onModel = {}, onEffort = {},
                onApprovalMode = {}, onRefreshSessions = {}, onStartNewSession = {}, scrollState = scroll)
        }
        ui.onNodeWithText("Close").performClick()
        ui.mainClock.advanceTimeBy(600)
        ui.waitForIdle()
        val area = ui.onNodeWithTag("draft-review-scroll")
        area.assertIsFocused()
        val before = ui.runOnIdle { scroll.value }
        area.performRotaryScrollInput { rotateToScrollVertically(48f); advanceEventTime(40) }
        ui.waitForIdle()
        assertTrue("Crown input should scroll the draft after closing the error", ui.runOnIdle { scroll.value > before })
    }
    // The model and approval pickers are overlays with their own crown-scrolling column. Closing one used to leave nothing focused.
    @Test fun draftCrownScrollReturnsAfterChangingApprovals() {
        lateinit var scroll: ScrollState
        val draft = Transcript("draft", (1..40).joinToString("\n") { "Saved test draft line $it" }, "chat")
        val state = WearUiState(screen = WearScreen.TRANSCRIPT, selectedThreadId = "chat", transcript = draft)
        ui.setContent {
            scroll = androidx.compose.foundation.rememberScrollState()
            TranscriptScreen(state = state, onBack = {}, onTextChanged = {}, onSend = {}, onSendSaved = {},
                onRevise = {}, onOriginal = {}, onUndo = {}, onRetry = {}, onModel = {}, onEffort = {},
                onApprovalMode = {}, onRefreshSessions = {}, onStartNewSession = {}, scrollState = scroll)
        }
        ui.onNode(hasContentDescription("approvals. Change", substring = true)).performScrollTo().performClick()
        ui.mainClock.advanceTimeBy(600); ui.waitForIdle()
        ui.onNodeWithText(ApprovalMode.ALLOW_CONTROLS.label).performClick()
        ui.mainClock.advanceTimeBy(1_500); ui.waitForIdle()
        val area = ui.onNodeWithTag("draft-review-scroll")
        area.assertIsFocused()
        val before = ui.runOnIdle { scroll.value }
        area.performRotaryScrollInput { rotateToScrollVertically(48f); advanceEventTime(40) }
        ui.waitForIdle()
        assertTrue("Crown input should scroll the draft after changing approvals", ui.runOnIdle { scroll.value > before })
    }

    // Indices can shift when a notice is inserted above us; the message key and
    // within-message offset are the actual reading anchor.
    private fun LazyListState.readingAnchor() =
        layoutInfo.visibleItemsInfo.first { it.index == firstVisibleItemIndex }.key to firstVisibleItemScrollOffset

    private fun fixture() = WearUiState(
        demo = true, isPaired = true, screen = WearScreen.CHAT, selectedThreadId = "test-chat",
        chat = ChatSnapshot("test-chat", "Reading test", SessionStatus.IDLE, emptyList(), 1,
            messages = (1..6).map { n -> ChatMessage("m$n", "turn$n", ChatRole.USER,
                (1..12).joinToString("\n") { "Message $n, line $it. Keep this reading position." }, ChatPhase.UNKNOWN) }),
    )

    @Test fun streamingDuringFingerDragAndAfterReleaseKeepsTheReadingAnchor() {
        var data by mutableStateOf(fixture())
        lateinit var list: LazyListState
        ui.setContent {
            list = rememberLazyListState()
            CompositionLocalProvider(LocalMotionPaused provides true) {
                ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                    palette = palette, listState = list)
            }
        }
        val node = ui.onNode(hasScrollAction())
        node.performTouchInput {
            down(Offset(centerX, height * .25f))
            moveBy(Offset(0f, height * .3f), 160)
        }
        val anchor = ui.runOnIdle { list.readingAnchor() }
        assertTrue(ui.runOnIdle { list.canScrollForward })
        repeat(4) { i ->
            ui.runOnIdle {
                data = data.copy(chat = data.chat!!.copy(messages = data.chat!!.messages +
                    ChatMessage("stream$i", "new-turn", ChatRole.ASSISTANT, "New update $i", ChatPhase.FINAL_ANSWER)))
            }
            ui.runOnIdle { assertEquals(anchor, list.readingAnchor()) }
        }
        node.performTouchInput { advanceEventTime(500); up() }
        ui.waitForIdle()
        val settled = ui.runOnIdle { list.readingAnchor() }
        ui.runOnIdle { data = data.copy(sendNotice = "Status changed while reading") }
        ui.runOnIdle { assertEquals(settled, list.readingAnchor()) }
        ui.mainClock.advanceTimeBy(1_500)
        ui.onNodeWithContentDescription("Jump to latest message").assertDoesNotExist()
    }

    @Test fun jumpFadesAtRestReturnsOnCrownInputAndReachesEndOfTallMessage() {
        lateinit var list: LazyListState
        val data = fixture()
        ui.setContent {
            list = rememberLazyListState()
            ChatScreen(data, {}, {}, onRateMessage = { _, _ -> }, onPermissionResponse = { _, _, _ -> },
                palette = palette, listState = list)
        }
        val node = ui.onNode(hasScrollAction())
        node.performTouchInput { swipeDown(durationMillis = 500) }
        val jump = ui.onNodeWithContentDescription("Jump to latest message")
        jump.assertExists()
        ui.mainClock.advanceTimeBy(1_500)
        jump.assertDoesNotExist()
        node.performRotaryScrollInput { rotateToScrollVertically(-48f) }
        jump.assertExists().performClick()
        ui.waitForIdle()
        ui.runOnIdle { assertFalse("Jump must reach the actual end of the long message", list.canScrollForward) }
    }

    @Test fun longLatestJumpLaysOutOnlyTheStartAndEndOfTheHistory() {
        lateinit var list: LazyListState
        lateinit var scope: kotlinx.coroutines.CoroutineScope
        val jump = LatestChatJump()
        val composed = mutableSetOf<Int>()
        ui.setContent {
            list = rememberLazyListState()
            scope = rememberCoroutineScope()
            AwLazyColumn(state = list) {
                items(80) { row ->
                    SideEffect { composed.add(row) }
                    Text("Message $row", Modifier.fillMaxWidth().height(if (row % 2 == 0) 300.dp else 80.dp))
                }
                item { Spacer(Modifier.height(0.dp)) }
            }
        }
        ui.runOnIdle { scope.launch { jump.scrollToBottom(list, animated = true) } }
        ui.waitForIdle()
        ui.runOnIdle {
            assertFalse(list.canScrollForward)
            assertFalse(jump.running)
            assertEquals(1f, jump.opacity, 0f)
            assertTrue("A long jump must skip composing intermediate history", composed.none { it in 12..67 })
        }
    }

    @Test fun crownDistanceAndVelocityOwnerSurviveRepeatedRecomposition() {
        lateinit var list: LazyListState
        lateinit var behavior: RotaryScrollableBehavior
        var tick by mutableIntStateOf(0)
        ui.setContent {
            list = rememberLazyListState()
            behavior = rememberAwRotaryBehavior(list)
            AwLazyColumn(state = list, bottomPadding = (60 + tick % 2).dp) {
                item { Column(Modifier.height(4000.dp)) { Text("Crown test $tick") } }
            }
        }
        val initialBehavior = ui.runOnIdle { behavior }
        val node = ui.onNode(hasScrollAction())
        var previous = ui.runOnIdle { list.firstVisibleItemScrollOffset }
        repeat(12) { i ->
            ui.runOnIdle { tick = i + 1 }
            node.performRotaryScrollInput { rotateToScrollVertically(48f); advanceEventTime(40) }
            ui.waitForIdle()
            ui.runOnIdle {
                assertSame("Recomposition must retain crown velocity state", initialBehavior, behavior)
                val current = list.firstVisibleItemScrollOffset
                assertEquals("Every equal crown input should move an equal distance", 48f, (current - previous).toFloat(), 3f)
                previous = current
            }
        }
    }

    @Test fun dismissedScreenNeverResetsEvenWhenNavigationWaitsAndRecomposes() {
        lateinit var state: SwipeToDismissBoxState
        var dismissed = 0
        var revision by mutableIntStateOf(0)
        var visit by mutableIntStateOf(0)
        ui.setContent {
            key(visit) {
                state = rememberSwipeToDismissBoxState()
                AwSwipeScreen(onDismissed = { dismissed++; true }, userSwipeEnabled = true, state = state) { background ->
                    Box(Modifier.fillMaxSize().background(if (background) Color.Black else Color.Blue)) {
                        Text(if (background) "Home" else "Chats $revision")
                    }
                }
            }
        }
        ui.onRoot().performTouchInput { swipeRight(durationMillis = 250) }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(1, dismissed)
            assertEquals(SwipeToDismissValue.Dismissed, state.currentValue)
            assertTrue(state.offset > 0f)
            revision++
        }
        ui.runOnIdle { assertEquals(SwipeToDismissValue.Dismissed, state.currentValue); visit++ }
        ui.runOnIdle { assertEquals(SwipeToDismissValue.Default, state.currentValue) }
    }
    @Test fun rejectedDraftSwipeRestoresTheSameScreen() {
        lateinit var state: SwipeToDismissBoxState
        var attempts = 0
        ui.setContent {
            state = rememberSwipeToDismissBoxState()
            AwSwipeScreen(onDismissed = { attempts++; false }, userSwipeEnabled = true, state = state) { background ->
                Box(Modifier.fillMaxSize().background(if (background) Color.Black else Color.Blue)) {
                    Text(if (background) "Chat" else "Draft remains")
                }
            }
        }
        ui.onRoot().performTouchInput { swipeRight(durationMillis = 250) }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(1, attempts)
            assertEquals(SwipeToDismissValue.Default, state.currentValue)
        }
    }

}
