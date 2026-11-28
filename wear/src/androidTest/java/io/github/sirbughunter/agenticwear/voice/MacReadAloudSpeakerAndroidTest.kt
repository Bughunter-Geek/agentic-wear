package io.github.sirbughunter.agenticwear.voice

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.sirbughunter.agenticwear.MainActivity
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList

/** Real AudioTrack with a controlled chunk source; Mac model quality is tested separately. */
class MacReadAloudSpeakerAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun source(): MacSpeechSource = object : MacSpeechSource {
        override suspend fun <T> connected(block: suspend () -> T): T = block()
        override suspend fun stop(streamId: String) {}
        override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk {
            kotlinx.coroutines.delay(50)
            if (sequence > 0) return ReadAloudChunk(byteArrayOf(), true)
            val frames = if (text == "Ready.") 2400 else 36000
            val pcm = ByteArray(frames * 2)
            for (i in 0 until frames) {
                val value = (kotlin.math.sin(i * 2 * Math.PI * 440 / 24000) * 1000).toInt()
                pcm[2*i] = value.toByte(); pcm[2*i+1] = (value shr 8).toByte()
            }
            return ReadAloudChunk(pcm,false)
        }
    }

    @Test fun pauseLongerThanTheAudioStallTimeoutResumesAndFinishesOnce() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source())
            val moving = CountDownLatch(1)
            val done = CountDownLatch(1)
            val outcomes = CopyOnWriteArrayList<String>()
            try {
                onMain {
                    speaker.read(listOf("First sentence.", "Last sentence."), 0,
                        { outcomes.add("done"); done.countDown() }, { reason, _ -> outcomes.add(reason.name); done.countDown() }, {},
                        progress = { if (!it.paused && it.positionMs >= 200) moving.countDown() })
                }
                assertTrue(moving.await(8, TimeUnit.SECONDS))
                onMain { speaker.pause() }
                assertFalse(done.await(5500, TimeUnit.MILLISECONDS))
                onMain { speaker.resume() }
                assertTrue(done.await(12, TimeUnit.SECONDS))
                assertEquals(listOf("done"), outcomes.toList())
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun stalledStartupCancelsAndOffersFallbackWithoutLatePlayback() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val cancelled = CountDownLatch(1)
            val source = object : MacSpeechSource {
                override suspend fun <T> connected(block: suspend () -> T): T = block()
                override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk {
                    try { kotlinx.coroutines.delay(30000); error("must cancel") }
                    finally { cancelled.countDown() }
                }
                override suspend fun stop(streamId: String) {}
            }
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source)
            val done = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            try {
                onMain { speaker.speak("Delayed fixture", { events.add("done"); done.countDown() },
                    { events.add(it.name); done.countDown() }, {}) }
                assertFalse("A stalled start gets time to recover", done.await(35, TimeUnit.SECONDS))
                assertTrue("Startup exceeded bounded wait", done.await(18, TimeUnit.SECONDS))
                assertEquals(listOf("UNAVAILABLE"), events.toList())
                assertEquals(0L, cancelled.count)
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun firstPacketPlaysAtOnceAndEverySentenceIsStillReadAfterWaiting() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val fetched = java.util.concurrent.atomic.AtomicInteger()
            val source = object : MacSpeechSource {
                override val supportsBatches = true
                override suspend fun <T> connected(block: suspend () -> T): T = block()
                override suspend fun stop(streamId: String) {}
                override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk = error("batch required")
                override suspend fun batchChunk(streamId: String, sequence: Int, texts: List<String>?): ReadAloudChunk {
                    kotlinx.coroutines.delay(400)
                    fetched.incrementAndGet()
                    return ReadAloudChunk(ByteArray(12000), false, final = sequence == 3, batch = true,
                        sentenceEnds = (1..sequence+1).map { it * 12000L })
                }
            }
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source)
            val completed = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            val progress = CopyOnWriteArrayList<ReadAloudProgress>()
            try {
                onMain { speaker.read(listOf("One.", "Two.", "Three.", "Four."), 0,
                    { events.add("done"); completed.countDown() }, { reason, _ -> events.add(reason.name); completed.countDown() },
                    { if (it.startsWith("Reading")) events.add("started-after-${fetched.get()}") }, progress = { progress.add(it) }) }
                assertTrue(completed.await(10, TimeUnit.SECONDS))
                // The first words do not wait for a reserve; packets slower than their audio only pause the reading.
                assertEquals(listOf("started-after-1", "done"), events.toList())
                val playing = progress.dropWhile { it.waiting }
                assertTrue(playing.isNotEmpty())
                assertEquals(listOf(0, 1, 2, 3), playing.map { it.sentence }.distinct())
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun aReplyStillBeingWrittenWaitsForMoreAndEndsOnlyWhenSealed() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source())
            val done = CountDownLatch(1)
            val outcomes = CopyOnWriteArrayList<String>()
            val played = CopyOnWriteArrayList<Int>()
            try {
                // Each sentence is 1.5 s of audio in this source.
                onMain {
                    speaker.read(listOf("One."), 0, { outcomes.add("done"); done.countDown() }, { reason, _ -> outcomes.add(reason.name); done.countDown() }, {},
                        progress = { if (!it.waiting) played.add(it.sentence) }, textComplete = false)
                }
                // The first sentence plays, then the reading waits for the rest of the reply instead of finishing.
                assertFalse(done.await(4, TimeUnit.SECONDS))
                onMain { speaker.append(listOf("Two.", "Three.")) }
                assertFalse(done.await(1500, TimeUnit.MILLISECONDS))
                onMain { speaker.seal() }
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertEquals(listOf("done"), outcomes.toList())
                assertEquals(listOf(0, 1, 2), played.distinct())
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun completionWaitsForAudibleDrainAtSlowSpeed() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source())
            val done = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            val start = android.os.SystemClock.elapsedRealtime()
            try {
                onMain { speaker.speak("A full reading", { events.add("done"); done.countDown() },
                    { events.add("failed"); done.countDown() }, {}, speed = 0.75f) }
                assertFalse("Queued PCM is not completed playback", done.await(700, TimeUnit.MILLISECONDS))
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertEquals(listOf("done"), events.toList())
                assertTrue(android.os.SystemClock.elapsedRealtime() - start >= 1800)
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun tenCancelledOrReplacedReadsNeverCompleteTheWrongMessage() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val errors = CopyOnWriteArrayList<String>()
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source())
            try {
                repeat(10) { round ->
                    val events = CopyOnWriteArrayList<String>()
                    val completed = CountDownLatch(1)
                    val replace = {
                        speaker.stop()
                        speaker.speak("The reply is ready.", { events.add("new-done"); completed.countDown() },
                            { events.add("new-failed"); completed.countDown() }, {})
                    }
                    var replacementScheduled = false
                    onMain {
                        speaker.speak("This is the earlier reply. " .repeat(20), { events.add("old-done") }, { events.add("old-failed") }, { label ->
                            if (round % 2 == 1 && label.startsWith("Reading") && !replacementScheduled) {
                                replacementScheduled = true
                                Handler(Looper.getMainLooper()).postDelayed({ replace() }, 150)
                            }
                        })
                        if (round % 2 == 0) Handler(Looper.getMainLooper()).postDelayed({ replace() }, 50)
                    }
                    assertTrue("Round $round did not complete: $events", completed.await(90, TimeUnit.SECONDS))
                    Thread.sleep(100)
                    assertEquals("Unexpected callback in round $round; diagnostics=$errors", listOf("new-done"), events.toList())
                }
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun aNewSpeakerCanReplaceOneWhichIsStillReleasingTheModel() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val errors = CopyOnWriteArrayList<String>()
            val old = MacReadAloudSpeaker(instrumentation.targetContext, source())
            val replacement = MacReadAloudSpeaker(instrumentation.targetContext, source())
            val events = CopyOnWriteArrayList<String>()
            val done = CountDownLatch(1)
            var scheduled = false
            try {
                onMain {
                    old.speak("This first reading will be replaced. ".repeat(10), { events.add("old-done") }, { events.add("old-failed") }, { label ->
                        if (label.startsWith("Reading") && !scheduled) {
                            scheduled = true
                            old.shutdown()
                            replacement.speak("Ready.", { events.add("new-done"); done.countDown() },
                                { events.add("new-failed"); done.countDown() }, {})
                        }
                    })
                }
                assertTrue("Replacement timed out: $events $errors", done.await(90, TimeUnit.SECONDS))
                assertEquals("Unexpected callback: $errors", listOf("new-done"), events.toList())
                assertTrue(errors.isEmpty())
            } finally { onMain { old.shutdown(); replacement.shutdown() } }
        }
    }

    @Test fun unavailableMacFailsBeforePlaybackWithTheFallbackReason() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val failing = object : MacSpeechSource {
                override suspend fun <T> connected(block: suspend () -> T): T = block()
                override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk = throw java.io.IOException("fixture unavailable")
                override suspend fun stop(streamId: String) {}
            }
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, failing)
            val events = CopyOnWriteArrayList<String>()
            val completed = CountDownLatch(1)
            try {
                onMain { speaker.speak("Unavailable Mac", { events.add("done"); completed.countDown() },
                    { reason -> events.add(reason.name); completed.countDown() }, { if (it.startsWith("Reading")) events.add("playing") }) }
                assertTrue(completed.await(55, TimeUnit.SECONDS))
                assertEquals(listOf("UNAVAILABLE"), events.toList())
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun unavailableMacFallsBackToTheActualWatchVoice() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val failing = object : MacSpeechSource {
                override suspend fun <T> connected(block: suspend () -> T): T = block()
                override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk = throw java.io.IOException("fixture unavailable")
                override suspend fun stop(streamId: String) {}
            }
            val speaker = ReplySpeaker(instrumentation.targetContext)
            val field = ReplySpeaker::class.java.getDeclaredField("macVoice").apply { isAccessible = true }
            field.set(speaker, MacReadAloudSpeaker(instrumentation.targetContext, failing))
            val events = CopyOnWriteArrayList<String>()
            val completed = CountDownLatch(1)
            try {
                onMain { speaker.speakOnMac("The Watch voice is ready.", { events.add("done"); completed.countDown() },
                    { events.add("failed"); completed.countDown() }, { events.add(it) }) }
                assertTrue("Fallback did not finish: $events", completed.await(65, TimeUnit.SECONDS))
                assertTrue("Fallback was not explained: $events", events.contains("Mac unavailable · Watch voice"))
                assertEquals("The system voice did not start and finish: $events", "done", events.last())
            } finally { onMain { speaker.shutdown() } }
        }
    }

    @Test fun lostRouteFinishesBufferedMacSentenceThenHandsOffOnlyUnreadText() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val handedOff = CountDownLatch(1)
            val opening = CountDownLatch(1)
            val source = object : MacSpeechSource {
                override val supportsBatches = true
                override suspend fun <T> connected(block: suspend () -> T) = block()
                override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk = error("expected batch")
                override suspend fun batchChunk(streamId: String, sequence: Int, texts: List<String>?): ReadAloudChunk {
                    if (sequence == 0 && texts?.firstOrNull() == "First sentence.") {
                        return ReadAloudChunk(ByteArray(48000), done = false, batch = true, sentenceEnds = listOf(48000L))
                    }
                    opening.countDown()
                    throw java.io.IOException("Disconnected after the first Mac sentence")
                }
                override suspend fun stop(streamId: String) {}
            }
            var next = -1
            var reason = ""
            var usedMac = false
            lateinit var speaker: ReplySpeaker
            val began = android.os.SystemClock.elapsedRealtime()
            try {
                onMain {
                    val context = instrumentation.targetContext
                    speaker = ReplySpeaker(context)
                    // Inject only the packet source in the debug test process; both playback paths are the app's.
                    ReplySpeaker::class.java.getDeclaredField("macVoice").apply { isAccessible = true }.set(speaker, MacReadAloudSpeaker(context, source))
                    speaker.readReply(listOf("First sentence.", "Second sentence."), 0,
                        done = { reason = "unexpected end"; handedOff.countDown() },
                        failed = { reason = "interrupted=$it"; handedOff.countDown() },
                        status = { if (it.contains("Paradee on Mac")) usedMac = true },
                        progress = { if (it.watchVoice) { next = it.sentence; handedOff.countDown() } })
                }
                assertTrue("Second packet was requested", opening.await(6, TimeUnit.SECONDS))
                assertFalse("Premature fallback", handedOff.await(40, TimeUnit.SECONDS))
                assertTrue("Expected Watch handoff", handedOff.await(15, TimeUnit.SECONDS))
                assertTrue("Mac player started", usedMac)
                assertEquals("Fallback position ($reason)", 1, next)
                assertTrue("Recovery window", android.os.SystemClock.elapsedRealtime() - began >= 45_000L)
            } finally {
                onMain { speaker.shutdown() }
            }
        }
    }

    @Test fun losingAudioFocusStopsMacVoiceAndReportsOneInterruption() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val errors = CopyOnWriteArrayList<String>()
            val speaker = MacReadAloudSpeaker(instrumentation.targetContext, source())
            val audio = instrumentation.targetContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val interrupted = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            val contender = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setOnAudioFocusChangeListener({ }, Handler(Looper.getMainLooper())).build()
            var requested = false
            var granted = false
            try {
                onMain {
                    speaker.speak("This reading should stop when another audio session takes focus. ".repeat(5),
                        { events.add("done"); interrupted.countDown() }, { reason -> events.add(reason.name); interrupted.countDown() }, { label ->
                            if (label.startsWith("Reading") && !requested) {
                                requested = true
                                Handler(Looper.getMainLooper()).postDelayed({ granted = audio.requestAudioFocus(contender) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }, 100)
                            }
                        })
                }
                assertTrue(interrupted.await(90, TimeUnit.SECONDS))
                Thread.sleep(150)
                assertTrue("Never reached playback; diagnostics=$errors", requested)
                assertTrue("Competing audio focus was not granted", granted)
                assertTrue("Unexpected speech failure: $errors", errors.isEmpty())
                assertEquals(listOf("INTERRUPTED"), events.toList())
            } finally { onMain { audio.abandonAudioFocusRequest(contender); speaker.shutdown() } }
        }
    }
}
