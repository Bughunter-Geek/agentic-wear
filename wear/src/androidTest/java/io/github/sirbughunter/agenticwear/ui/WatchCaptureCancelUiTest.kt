package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import kotlinx.coroutines.awaitCancellation
import org.junit.Rule
import org.junit.Test
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class WatchCaptureCancelUiTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun tapCancelDuringUpload(final: Boolean) {
        val stopped = AtomicBoolean(false)
        ui.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                WatchCaptureOverlay(
                state = WearUiState(isPaired = true, watchCaptureEnabled = true),
                privacyMaskEnabled = false,
                onDotAngleChanged = {},
                onPrepareVoiceNote = {},
                onUploadCapture = { _, _, _, _, _, _, beforeSend, progress ->
                    beforeSend(final)
                    progress(if (final) 2 else 1, 2)
                    try { awaitCancellation() } finally { stopped.set(true) }
                },
                )
            }
        }
        ui.onNodeWithContentDescription("Capture screen dot").performTouchInput { click() }
        try {
            ui.waitUntil(10_000) { ui.onAllNodesWithText("Send").fetchSemanticsNodes().isNotEmpty() }
        } catch (failure: Throwable) {
            throw AssertionError(ui.onRoot().printToString(), failure)
        }
        ui.onNodeWithText("Send").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Cancel upload").performScrollTo().performTouchInput { click() }
        ui.waitUntil(5_000) { stopped.get() }
    }

    private fun selectCaptureAction(label: String, action: FollowUpAction) {
        val sends = CopyOnWriteArrayList<FollowUpAction>()
        ui.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                WatchCaptureOverlay(
                state = WearUiState(isPaired = true, watchCaptureEnabled = true,
                    watchCaptureDefaultThreadId = "t3:test", watchCaptureDefaultThreadTitle = "Test"),
                privacyMaskEnabled = false,
                onDotAngleChanged = {}, onPrepareVoiceNote = {},
                onUploadCapture = { _, thread, _, _, _, selected, _, _ ->
                    org.junit.Assert.assertEquals("t3:test", thread)
                    sends.add(selected)
                    awaitCancellation()
                },
                )
            }
        }
        ui.onNodeWithContentDescription("Capture screen dot").performTouchInput { click() }
        try {
            ui.waitUntil(10_000) { ui.onAllNodesWithText("Send").fetchSemanticsNodes().isNotEmpty() }
        } catch (failure: Throwable) {
            throw AssertionError(ui.onRoot().printToString(), failure)
        }
        ui.onNodeWithText("Send").performScrollTo().performTouchInput { longClick() }
        ui.onNodeWithText("Steer now").assertExists()
        ui.onNodeWithText("Queue next").assertExists()
        org.junit.Assert.assertTrue(sends.isEmpty())
        ui.onNodeWithText(label).performClick()
        ui.waitUntil { sends.isNotEmpty() }
        org.junit.Assert.assertEquals(listOf(action), sends.toList())
    }

    @Test fun holdSendThenQueue() = selectCaptureAction("Queue next", FollowUpAction.QUEUE)
    @Test fun holdSendThenSteer() = selectCaptureAction("Steer now", FollowUpAction.STEER)

    @Test fun tapXOnFirstPartDismissesReviewAndStopsUpload() {
        tapCancelDuringUpload(final = false)
        ui.onNodeWithContentDescription("Capture screen dot").assertExists()
        ui.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test fun tapXOnFinalPartShowsDestinationCheckAndNoRetry() {
        tapCancelDuringUpload(final = true)
        ui.onNodeWithText("Delivery unconfirmed").assertExists()
        ui.onNodeWithText("Retry").assertDoesNotExist()
        ui.onNodeWithText("Done").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Capture screen dot").assertExists()
    }
}
