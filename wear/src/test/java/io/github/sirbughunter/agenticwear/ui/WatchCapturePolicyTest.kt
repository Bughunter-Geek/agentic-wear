package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.WatchCaptureReplies
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.SessionStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class WatchCapturePolicyTest {
    private fun session(id: String, title: String, source: String = "t3") = AgentSession(
        id = id,
        title = title,
        updatedAtMillis = 1_000L,
        status = SessionStatus.IDLE,
        ownedByWear = true,
        canAcceptDirectInput = true,
        source = source,
    )

    @Test
    fun feedbackDestinationMatches() {
        val fb = feedbackCaptureDestination()
        assertTrue(isFeedbackDestination(fb))
        assertFalse(isFeedbackDestination(WatchCaptureDestination("t3:1", "Other", false)))
        assertFalse(isFeedbackDestination(null))
    }

    @Test
    fun videoSizeAlignsToSixteenWithinWatchBounds() {
        assertEquals(384, watchCaptureVideoSize(454, 454))
        assertEquals(320, watchCaptureVideoSize(330, 325))
        assertEquals(256, watchCaptureVideoSize(200, 200))
    }

    @Test
    fun defaultChunksBoundRadioWritesAndPreserveLargeClips() {
        for (size in listOf(35_847, 540_001, 800_000, WATCH_CAPTURE_MAX_TOTAL_BYTES)) {
            val data = ByteArray(size) { (it % 251).toByte() }
            val chunks = splitCaptureChunks(data)
            if (size <= 960_000) assertTrue(chunks.all { it.size <= 96_000 })
            assertTrue(chunks.size in 1..WATCH_CAPTURE_MAX_CHUNKS)
            var offset = 0
            for (part in chunks) {
                org.junit.Assert.assertArrayEquals(data.copyOfRange(offset, offset + part.size), part)
                offset += part.size
            }
            assertEquals(size, offset)
        }
    }

    @Test
    fun splitCaptureChunksProducesOrderedSlicesAndShaMatches() {
        val data = ByteArray(1_200_000) { (it % 251).toByte() }
        val chunks = splitCaptureChunks(data, chunkSize = 540_000)
        assertEquals(3, chunks.size)
        assertEquals(540_000, chunks[0].size)
        assertEquals(540_000, chunks[1].size)
        assertEquals(120_000, chunks[2].size)
        assertEquals(64, sha256Hex(data).length)
    }

    @Test
    fun destinationsPreferOpenChatAndOfferSavedFallbackAlternate() {
        val open = session("t3:open", "Smoothness")
        val fixes = session("t3:fixes", "Watch Fixes")
        val (primary, alternate) = resolveWatchCaptureDestinations(
            screen = WearScreen.CHAT,
            openThreadId = open.id,
            openChatTitle = open.title,
            defaultThreadId = fixes.id,
            defaultThreadTitle = fixes.title,
            sessions = listOf(open, fixes),
        )
        assertEquals(open.id, primary.threadId)
        assertTrue(primary.isCurrentChat)
        assertEquals(fixes.id, alternate?.threadId)
        assertFalse(alternate?.isCurrentChat ?: true)
    }

    @Test
    fun destinationsHideDuplicateAlternateWhenOpenMatchesFallback() {
        val fixes = session("t3:fixes", "Watch Fixes")
        val (primary, alternate) = resolveWatchCaptureDestinations(
            screen = WearScreen.CHAT,
            openThreadId = fixes.id,
            openChatTitle = fixes.title,
            defaultThreadId = fixes.id,
            defaultThreadTitle = fixes.title,
            sessions = listOf(fixes),
        )
        assertEquals(fixes.id, primary.threadId)
        assertNull(alternate)
    }

    @Test
    fun settingsCaptureUsesSavedFallbackAndFormatsDurationAndSize() {
        val fixes = session("t3:fixes", "Watch Fixes")
        val (primary, alternate) = resolveWatchCaptureDestinations(
            screen = WearScreen.SETTINGS,
            openThreadId = "t3:other",
            openChatTitle = "Other",
            defaultThreadId = fixes.id,
            defaultThreadTitle = fixes.title,
            sessions = listOf(fixes),
        )
        assertEquals(fixes.id, primary.threadId)
        assertFalse(primary.isCurrentChat)
        assertNull(alternate)
        assertEquals("0:20", formatCaptureDuration(20_000L))
        assertEquals("92 KB", formatCaptureSize(94_208))
        assertEquals("1.5 MB", formatCaptureSize(1_572_864))
    }

    @Test
    fun noteTranscriptionConsumesMatchingRepliesAndIgnoresOtherDictation() = runBlocking {
        val unrelated = JSONObject()
            .put("version", 1)
            .put("kind", "transcription.ready")
            .put("requestId", "regular-dictation-1")
            .put("text", "Unrelated dictation")
        assertFalse(WatchCaptureReplies.tryReceiveTranscription(unrelated))

        val matchingJob = async {
            WatchCaptureReplies.awaitTranscription("note-req-1") { _ ->
                assertFalse(WatchCaptureReplies.tryReceiveTranscription(unrelated))
                val matching = JSONObject()
                    .put("version", 1)
                    .put("kind", "transcription.ready")
                    .put("requestId", "note-req-1")
                    .put("text", "  Button overlaps status dot  ")
                assertTrue(WatchCaptureReplies.tryReceiveTranscription(matching))
                true
            }
        }
        val note = matchingJob.await()
        assertEquals("Button overlaps status dot", note.text)
        assertEquals(null, note.notice)
        assertTrue(note.choices.isEmpty())

        var capturedError: String? = null
        val errorJob = async {
            try {
                WatchCaptureReplies.awaitTranscription("note-err-1") { _ ->
                    val err = JSONObject()
                        .put("version", 1)
                        .put("kind", "transcription.error")
                        .put("requestId", "note-err-1")
                        .put("message", "Open FluidVoice and select Fluid Speech Pro.")
                    assertTrue(WatchCaptureReplies.tryReceiveTranscription(err))
                    true
                }
            } catch (error: IOException) {
                capturedError = error.message
            }
        }
        errorJob.await()
        assertEquals("Open FluidVoice and select Fluid Speech Pro.", capturedError)
    }

    @Test
    fun spokenEditRepliesKeepTheMacNoticeAndAtMostFiveChoices() = runBlocking {
        val unchanged = async {
            WatchCaptureReplies.awaitTranscription("note-edit-1") { _ ->
                assertTrue(WatchCaptureReplies.tryReceiveTranscription(JSONObject()
                    .put("version", 1).put("kind", "transcription.ready").put("requestId", "note-edit-1")
                    .put("text", "The dot is hidden.").put("revised", true)
                    .put("editNotice", "  No matching text. Try a more specific edit.  ")))
                true
            }
        }.await()
        assertEquals("The dot is hidden.", unchanged.text)
        assertEquals("No matching text. Try a more specific edit.", unchanged.notice)

        val ambiguous = async {
            WatchCaptureReplies.awaitTranscription("note-edit-2") { _ ->
                val choices = org.json.JSONArray()
                listOf("A b a", " ", "a B a", "a b A", "4", "5", "6").forEach { choices.put(it) }
                assertTrue(WatchCaptureReplies.tryReceiveTranscription(JSONObject()
                    .put("version", 1).put("kind", "transcription.ready").put("requestId", "note-edit-2")
                    .put("text", "a b a").put("revised", true)
                    .put("editNotice", "Which occurrence? Choose a preview below.").put("editChoices", choices)))
                true
            }
        }.await()
        // Only the first five entries are read, and a blank entry is never offered as a version.
        assertEquals(listOf("A b a", "a B a", "a b A", "4"), ambiguous.choices)
        assertEquals("a b a", ambiguous.text)
    }

    @Test
    fun noteCancellationCancelsPendingWaitOnlyForMatchingRequest() = runBlocking {
        var cancelled = false
        val job = async {
            try {
                WatchCaptureReplies.awaitTranscription("note-cancel-1") { reply ->
                    WatchCaptureReplies.cancelTranscription("unrelated-req")
                    assertFalse(reply.isCancelled)
                    WatchCaptureReplies.cancelTranscription("note-cancel-1")
                    assertTrue(reply.isCancelled)
                    false
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
            } catch (_: IOException) {
                cancelled = true
            }
        }
        job.await()
        assertTrue(cancelled)
        assertFalse(WatchCaptureReplies.tryReceiveTranscription(
            JSONObject().put("version", 1).put("kind", "transcription.ready").put("requestId", "note-cancel-1").put("text", "late"),
        ))
    }

    @Test
    fun dotDragTracksFingerSmoothlyAroundFullCircleWithoutCoordinateFeedbackDrift() {
        val cx = 227f
        val cy = 227f
        val rimRadiusPx = 185f
        var angleDeg = -32f
        val grabOffsetX = 4f
        val grabOffsetY = -3f

        for (step in 1..72) {
            val expectedAngle = -32f + step * 5f
            val expectedRad = Math.toRadians(expectedAngle.toDouble())
            val fingerScreenX = cx + rimRadiusPx * cos(expectedRad).toFloat() + grabOffsetX
            val fingerScreenY = cy + rimRadiusPx * sin(expectedRad).toFloat() + grabOffsetY

            angleDeg = computeWatchCaptureDotAngleFromFinger(
                fingerScreenX = fingerScreenX,
                fingerScreenY = fingerScreenY,
                grabOffsetX = grabOffsetX,
                grabOffsetY = grabOffsetY,
                centerX = cx,
                centerY = cy,
                currentAngleDeg = angleDeg,
            )

            val normalizedExpected = normalizeWatchCaptureDotAngleDeg(expectedAngle)
            var diff = abs(angleDeg - normalizedExpected)
            if (diff > 180f) diff = 360f - diff
            assertTrue("Step $step angle drift too large: $diff deg", diff < 0.01f)
        }

        // Verify NaN / center-crossing safety never produces NaN or wild angle flips
        val nanAngle = computeWatchCaptureDotAngleFromFinger(Float.NaN, Float.POSITIVE_INFINITY, 0f, 0f, cx, cy, Float.NaN)
        assertTrue(nanAngle.isFinite())
        val centerAngle = computeWatchCaptureDotAngleFromFinger(cx + 2f, cy - 1f, 0f, 0f, cx, cy, 45f)
        assertEquals(45f, centerAngle, 0.001f)
    }
}
