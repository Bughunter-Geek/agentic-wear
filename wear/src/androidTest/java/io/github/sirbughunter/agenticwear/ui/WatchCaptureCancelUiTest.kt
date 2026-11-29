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
                onUploadCapture = { _, _, _, _, _, _, _, _, beforeSend, progress ->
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
                onUploadCapture = { _, thread, _, _, _, selected, _, _, _, _ ->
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

    @Test fun addedCapturesAreHeldAndThenSentTogether() {
        val uploads = CopyOnWriteArrayList<Triple<String, String?, CaptureBundle>>()
        io.github.sirbughunter.agenticwear.data.AppPreferences(ui.activity).captureAttachmentLimit = 4
        ui.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                WatchCaptureOverlay(
                state = WearUiState(isPaired = true, watchCaptureEnabled = true,
                    watchCaptureDefaultThreadId = "t3:test", watchCaptureDefaultThreadTitle = "Test"),
                privacyMaskEnabled = false,
                onDotAngleChanged = {}, onPrepareVoiceNote = {},
                onUploadCapture = { media, thread, _, _, _, _, _, bundle, _, _ ->
                    uploads.add(Triple(media.captureId, thread, bundle))
                    if (bundle.hold) Result.success(io.github.sirbughunter.agenticwear.data.WatchCaptureReplyResult(false, null, null))
                    else awaitCancellation()
                },
                )
            }
        }
        fun take() {
            ui.onNodeWithContentDescription("Capture screen dot").performTouchInput { click() }
            ui.waitUntil(10_000) { ui.onAllNodesWithText("Send").fetchSemanticsNodes().isNotEmpty() }
        }
        take()
        repeat(2) { ui.onNodeWithContentDescription("Add another screenshot or clip").performScrollTo().performClick(); take() }
        ui.onNodeWithText("3 attachments", substring = true).assertExists()
        // Closing asks before three captures are lost.
        ui.onNodeWithContentDescription("Discard capture").performScrollTo().performClick()
        ui.onNodeWithText("Keep them").performClick()
        ui.onNodeWithContentDescription("View 3 attachments").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Remove attachment 2").performScrollTo().performClick()
        ui.onNodeWithText("Done").performScrollTo().performClick()
        ui.onNodeWithText("Send").performScrollTo().performClick()
        ui.waitUntil(5_000) { uploads.size == 2 }
        val (first, last) = uploads[0] to uploads[1]
        org.junit.Assert.assertEquals(null, first.second)
        org.junit.Assert.assertTrue(first.third.hold)
        org.junit.Assert.assertEquals("t3:test", last.second)
        org.junit.Assert.assertEquals(listOf(first.first), last.third.attachmentIds)
    }

    @Test fun aRetryDoesNotUploadCapturesTheMacAlreadyHolds() {
        val uploads = CopyOnWriteArrayList<Pair<String, CaptureBundle>>()
        val failedOnce = AtomicBoolean(false)
        io.github.sirbughunter.agenticwear.data.AppPreferences(ui.activity).captureAttachmentLimit = 15
        ui.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                WatchCaptureOverlay(
                state = WearUiState(isPaired = true, watchCaptureEnabled = true,
                    watchCaptureDefaultThreadId = "t3:test", watchCaptureDefaultThreadTitle = "Test"),
                privacyMaskEnabled = false,
                onDotAngleChanged = {}, onPrepareVoiceNote = {},
                onUploadCapture = { media, _, _, _, _, _, _, bundle, _, _ ->
                    uploads.add(media.captureId to bundle)
                    // The second held capture fails once, as a dropped connection would.
                    if (bundle.hold && uploads.size == 2 && failedOnce.compareAndSet(false, true))
                        Result.failure(java.io.IOException("Connection lost"))
                    else if (bundle.hold) Result.success(io.github.sirbughunter.agenticwear.data.WatchCaptureReplyResult(false, null, null))
                    else awaitCancellation()
                },
                )
            }
        }
        fun take() {
            ui.onNodeWithContentDescription("Capture screen dot").performTouchInput { click() }
            ui.waitUntil(10_000) { ui.onAllNodesWithText("Send").fetchSemanticsNodes().isNotEmpty() }
        }
        take()
        repeat(5) { ui.onNodeWithContentDescription("Add another screenshot or clip").performScrollTo().performClick(); take() }
        ui.onNodeWithText("6 attachments", substring = true).assertExists()
        ui.onNodeWithText("Send").performScrollTo().performClick()
        ui.waitUntil(5_000) { uploads.size == 2 }
        ui.onNodeWithText("Retry").performScrollTo().performClick()
        // First, the failed second one, then the rest: the first is not sent twice.
        ui.waitUntil(5_000) { uploads.size == 7 }
        org.junit.Assert.assertEquals(1, uploads.count { it.first == uploads[0].first })
        org.junit.Assert.assertEquals(uploads[1].first, uploads[2].first)
        org.junit.Assert.assertEquals(5, uploads.last().second.attachmentIds.size)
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
