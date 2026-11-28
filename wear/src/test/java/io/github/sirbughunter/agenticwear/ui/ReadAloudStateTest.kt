package io.github.sirbughunter.agenticwear.ui
import org.junit.Assert.*
import org.junit.Test
import io.github.sirbughunter.agenticwear.voice.*
class ReadAloudStateTest {
    @Test fun betaVersionIncludesItsPrereleaseNumber() {
        assertEquals("2.0.0 Beta 1", displayVersionLabel("2.0.0-beta.1", "Beta", false))
    }

    @Test fun sentenceOffsetsAndSeekingUseRenderedText() {
        val script = readAloudScript("Hello there. Next sentence!")
        assertEquals(2, script.size)
        assertEquals(1, script.sentenceAt(13))
        val progress = ReadAloudProgress(1, 250, false, false, listOf(1000L, 2000L))
        assertEquals(3000L, script.totalMs(progress))
        assertEquals(1250L, script.positionMs(progress))
        assertEquals(1, script.sentenceAtMs(1000, progress))
        assertTrue(script.isExact(progress))
        assertFalse(script.isExact(null))
    }
    @Test fun longSentencesRemainBoundedAndCodeIsOmitted() {
        val script = readAloudScript("word ".repeat(300))
        assertTrue(script.texts.all { it.length <= READ_ALOUD_SENTENCE_CHARS })
        val code = readAloudScript("secret code\nNext.", listOf(0..10))
        assertEquals("Code omitted.", code.texts.first())
        assertEquals("Next.", code.texts.last())
    }

    @Test fun chipSwipeEndsReadingOnlyWhenPulledFarOrFlungThatWay() {
        assertFalse(readAloudChipSwipeEnds(0f, 100f, 5000f, 600f))
        assertFalse(readAloudChipSwipeEnds(30f, 100f, 100f, 600f))
        assertTrue(readAloudChipSwipeEnds(40f, 100f, 0f, 600f))
        assertTrue(readAloudChipSwipeEnds(-45f, 100f, 0f, 600f))
        assertTrue(readAloudChipSwipeEnds(10f, 100f, 900f, 600f))
        assertTrue(readAloudChipSwipeEnds(-10f, 100f, -900f, 600f))
        // Flung back toward the start: the chip returns instead of ending the reading.
        assertFalse(readAloudChipSwipeEnds(20f, 100f, -900f, 600f))
    }

    @Test fun previewsOnlyShowEllipsisWhenTruncated() {
        assertEquals("A short section", readAloudPreview("A  short\nsection"))
        assertEquals("hello…", readAloudPreview("hello world", 5))
    }
    @Test fun sheetCaptionNamesTheVoiceUnlessSomethingIsStillLoading() {
        assertEquals("Paradee · Mac", readAloudCaption(null))
        assertEquals("Preparing voice on Mac…", readAloudCaption("Preparing voice on Mac…"))
        assertEquals("Waiting for Mac audio…", readAloudCaption("Waiting for Mac audio…"))
        assertEquals("Paradee · Mac", readAloudCaption("Reading aloud · Paradee on Mac"))
        assertEquals("Watch voice", readAloudCaption("Mac unavailable · Watch voice"))
    }
    @Test fun speedChipCyclesThroughEverySpeedAndRecoversFromAnUnknownOne() {
        assertEquals(listOf(1.0f, 1.5f, 2.0f, 3.0f, 0.5f), READ_ALOUD_SPEEDS.map(::nextReadAloudSpeed))
        assertEquals(0.5f, nextReadAloudSpeed(1.1f))
    }
    @Test fun inboxReloadKeepsActiveSpeechAndControls() {
        val active = WearUiState(speakingMessageId = "reply", readAloudStatus = "Reading", readAloudSpeed = 1.5f, readAloudVolume = 2.0f)
        val merged = mergeReloadState(active, active, WearUiState(), active.screen, false, false, null)
        assertEquals("reply", merged.speakingMessageId)
        assertEquals("Reading", merged.readAloudStatus)
        assertEquals(1.5f, merged.readAloudSpeed)
        assertEquals(2.0f, merged.readAloudVolume)
    }
    private fun pcmOf(samples: List<Int>): ByteArray = ByteArray(samples.size * 2).also { out ->
        samples.forEachIndexed { i, s -> out[2 * i] = (s and 0xff).toByte(); out[2 * i + 1] = ((s shr 8) and 0xff).toByte() } }
    private fun samplesOf(pcm: ByteArray): List<Int> = (0 until pcm.size / 2).map { ((pcm[2 * it + 1].toInt() shl 8) or (pcm[2 * it].toInt() and 0xff)).toShort().toInt() }
    private fun sine(amplitude: Int, count: Int) = (0 until count).map { (amplitude * kotlin.math.sin(2 * Math.PI * 220 * it / 24000.0)).toInt() }

    @Test fun readAloudLimiterLeavesSpeechBelowTheCeilingUntouched() {
        // Raw Paradee speech level (~-24 dBFS RMS): only the makeup gain applies, 2 ms later, with no bending.
        val input = sine(2146, 4800)
        for (volume in listOf(0.5f, 1.0f, 1.6f)) {
            val out = samplesOf(io.github.sirbughunter.agenticwear.voice.ReadAloudLimiter().process(pcmOf(input), volume))
            for (i in 48 until input.size) assertEquals(Math.round(input[i - 48] / 32768.0 * 2.4 * volume * 32767).toDouble(), out[i].toDouble(), 1.0)
        }
    }

    @Test fun readAloudAudioPassesTheLimiterOnceWhenThePlayerTakesPartsOrNothing() = kotlinx.coroutines.runBlocking {
        // Watch 279-285: a full player made the writer re-run the same slice through the limiter, mangling the voice.
        val input = pcmOf(sine(12000, 24000))
        val expected = io.github.sirbughunter.agenticwear.voice.ReadAloudLimiter().process(input, 1.6f)
        val limiter = io.github.sirbughunter.agenticwear.voice.ReadAloudLimiter()
        val played = java.io.ByteArrayOutputStream()
        var calls = 0
        var idles = 0
        io.github.sirbughunter.agenticwear.voice.writeProcessedPcm(input, process = { limiter.process(it, 1.6f) },
            write = { bytes, offset, size ->
                calls++
                val take = when (calls % 3) { 0 -> 0; 1 -> minOf(size, 1000); else -> size }
                played.write(bytes, offset, take); take
            }, idle = { idles++ }, written = {})
        assertArrayEquals(expected, played.toByteArray())
        assertTrue(idles > 0)
    }

    @Test fun readAloudLimiterHoldsLoudPeaksAtTheCeilingAcrossPackets() {
        val input = sine(16000, 24000)   // far above the ceiling at Max
        val whole = samplesOf(io.github.sirbughunter.agenticwear.voice.ReadAloudLimiter().process(pcmOf(input), 2.0f))
        val limiter = io.github.sirbughunter.agenticwear.voice.ReadAloudLimiter()
        val parts = input.chunked(4096).flatMap { samplesOf(limiter.process(pcmOf(it), 2.0f)) }
        assertEquals(whole, parts)
        val ceiling = (io.github.sirbughunter.agenticwear.voice.READ_ALOUD_CEILING * 32767).toInt()
        assertTrue(whole.all { kotlin.math.abs(it) <= ceiling * 1.01 })
        assertTrue(whole.drop(2400).maxOf { kotlin.math.abs(it) } > ceiling * 0.97)
        // Louder settings stay louder until they reach the ceiling.
        val quiet = sine(2146, 4800)
        val peaks = listOf(0.5f, 1.0f, 1.6f, 2.0f).map { v -> samplesOf(io.github.sirbughunter.agenticwear.voice.ReadAloudLimiter().process(pcmOf(quiet), v)).maxOf { kotlin.math.abs(it) } }
        assertEquals(peaks.sorted(), peaks)
        assertTrue(peaks.zipWithNext().all { (a, b) -> a < b })
    }
    @Test fun appSoundsPlayAtMatchedQuieterLevels() {
        // Level of the sounding part of each clip, in dBFS, plus its playback level: all within 2 dB of -20.
        val measured = mapOf(io.github.sirbughunter.agenticwear.notification.AppSound.POP to -9.7,
            io.github.sirbughunter.agenticwear.notification.AppSound.SEND to -17.6,
            io.github.sirbughunter.agenticwear.notification.AppSound.ERROR to -15.1)
        for ((sound, level) in measured) {
            val played = level + 20 * kotlin.math.log10(io.github.sirbughunter.agenticwear.notification.appSoundVolume(sound).toDouble())
            assertTrue("$sound at $played dBFS", played in -21.5..-18.5)
        }
    }
    @Test fun privateChannelSummarySaysWhatEachStateDelivers() {
        assertEquals("You get private test builds only", privateChannelSummary(true))
        assertEquals("You get public releases only", privateChannelSummary(false))
    }
    @Test fun displayVersionLabelFormatsPrivateAndAlphaCleanly() {
        assertEquals("2.0 Private", displayVersionLabel("2.0-private", "Private", isPrivate = true))
        assertEquals("2.0.1 Private", displayVersionLabel("2.0.1-private", "Private", isPrivate = true))
        assertEquals("2.0 Private", displayVersionLabel("2.0", "Private", isPrivate = true))
        assertEquals("2.0 Alpha 1", displayVersionLabel("2.0-alpha.1", "Alpha", isPrivate = false))
        assertEquals("2.0.1 Alpha 1", displayVersionLabel("2.0.1-alpha.1", "Alpha", isPrivate = false))
    }
    @Test fun lateReloadCannotResurrectStoppedOrReplacedSpeech() {
        val before = WearUiState(speakingMessageId = "old", readAloudStatus = "Reading")
        val stopped = before.copy(speakingMessageId = null, readAloudStatus = null)
        assertNull(mergeReloadState(before, stopped, before, before.screen, false, false, null).speakingMessageId)
        val replaced = before.copy(speakingMessageId = "new", readAloudStatus = "Preparing")
        val merged = mergeReloadState(before, replaced, before, before.screen, false, false, null)
        assertEquals("new", merged.speakingMessageId)
        assertEquals("Preparing", merged.readAloudStatus)
    }
    @Test fun sheetControlsCarryTheChosenVolume() {
        var chosen = 1.0f
        val controls = ReadAloudControls(volume = 2.0f, setVolume = { chosen = it })
        assertEquals(2.0f, controls.volume, 0.001f)
        controls.setVolume(0.5f)
        assertEquals(0.5f, chosen, 0.001f)
    }

    @Test fun readAloudStreamVolumeAdjustsBothDirectionsUpdatesLiveAndRestoresSafely() {
        var current = 15
        val controller = io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume(
            readMax = { 15 },
            readCurrent = { current },
            writeCurrent = { current = it },
        )
        val quietTarget = io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(15, 0.5f)
        val normalTarget = io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(15, 1.0f)
        val loudTarget = io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(15, 1.6f)
        val maxTarget = io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(15, 2.0f)
        assertTrue(quietTarget in 1 until normalTarget)
        assertTrue(normalTarget < loudTarget && loudTarget < maxTarget && maxTarget == 15)
        assertTrue(io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(10, 2.0f) >
            io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(10, 1.6f))

        // Raising up to Max and then lowering down to Quiet must actually lower the stream volume.
        controller.begin(2.0f)
        assertEquals(maxTarget, current)
        controller.updateIfActive(0.5f)
        assertEquals(quietTarget, current)
        // Restoring returns to the user's original pre-playback stream volume.
        controller.restore()
        assertEquals(15, current)

        // If the user manually changes hardware volume during playback, restore preserves the user's change.
        controller.begin(1.6f)
        assertEquals(loudTarget, current)
        current = 11
        controller.restore()
        assertEquals(11, current)

        for (ceiling in listOf(0, 3)) {
            current = ceiling
            controller.begin(2.0f)
            assertEquals(ceiling, current)
            controller.restore()
        }
    }

    @Test fun explicitMediaStepsPersistAcrossTierChangesAndRespectMuteAndFixedVolume() {
        var current = 15
        var fixed = false
        val controller = io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume({ 15 }, { current }, { current = it }, { fixed })
        controller.begin(1f)
        val limited = current
        assertEquals(limited + 1, controller.stepMediaVolume(1)?.current)
        assertEquals(limited, controller.stepMediaVolume(-1)?.current)
        controller.updateIfActive(2f)
        controller.restore()
        assertEquals(limited, current)
        current = 0
        controller.begin(2f)
        assertEquals(0, current)
        assertEquals(1, controller.stepMediaVolume(1)?.current)
        controller.restore()
        assertEquals(1, current)
        fixed = true
        assertNull(controller.stepMediaVolume(1))
        assertEquals(1, current)
        assertEquals(13, io.github.sirbughunter.agenticwear.voice.targetReadAloudStreamVolume(15, 2f, maxFraction = 0.88f))
    }

    @Test fun systemTtsVolumeGainSeparatesQuietNormalAndBoostedTiers() {
        // Mac audio and Android fallback use the same attenuation for speech.
        val controller = ReadAloudStreamVolume({ 15 }, { 15 }, {}, { true })
        val gains = listOf(0f, 0.01f, 0.5f, 1f, 1.5f, 2f).map { controller.playbackGain(it) }
        assertEquals(0f, gains.first(), 0f)
        assertEquals(1f, gains.last(), 0f)
        assertTrue(gains.zipWithNext().all { (a, b) -> a < b })
        assertEquals(1f, readAloudTrackGain(2f), 0f)
        assertEquals(readAloudTrackGain(1f), readAloudTrackGain(Float.NaN), 0f)
    }

    @Test fun readAloudSampleResourceMatchesEachPresetTier() {
        assertEquals(io.github.sirbughunter.agenticwear.R.raw.read_aloud_sample_quiet,
            io.github.sirbughunter.agenticwear.voice.readAloudSampleResId(0.5f))
        assertEquals(io.github.sirbughunter.agenticwear.R.raw.read_aloud_sample_normal,
            io.github.sirbughunter.agenticwear.voice.readAloudSampleResId(1.0f))
        assertEquals(io.github.sirbughunter.agenticwear.R.raw.read_aloud_sample_normal,
            io.github.sirbughunter.agenticwear.voice.readAloudSampleResId(Float.NaN))
        assertEquals(io.github.sirbughunter.agenticwear.R.raw.read_aloud_sample_loud,
            io.github.sirbughunter.agenticwear.voice.readAloudSampleResId(1.6f))
        assertEquals(io.github.sirbughunter.agenticwear.R.raw.read_aloud_sample_max,
            io.github.sirbughunter.agenticwear.voice.readAloudSampleResId(2.0f))
    }

    @Test fun callingToneVolumeAdaptsToReadAloudPresetAndLivePlaybackGain() {
        val q = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(0.5f, 1f)
        val n = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(1.0f, 1f)
        val l = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(1.6f, 1f)
        val m = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(2.0f, 1f)
        assertTrue(q > 0f && q < n && n < l && l < m && m <= 1f)
        assertEquals(0f, io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(2.0f, 0f), 0f)
        assertEquals(n * 0.5f, io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(1.0f, 0.5f), 0.001f)
    }

    @Test fun leavingTheChatCancelsTheVolumeSampleButStayingDoesNot() {
        assertTrue(shouldStopReadAloudPreview(WearScreen.CHAT, WearScreen.SESSIONS))
        assertTrue(shouldStopReadAloudPreview(WearScreen.CHAT, WearScreen.HOME))
        assertTrue(shouldStopReadAloudPreview(WearScreen.CHAT, WearScreen.ALERT))
        assertFalse(shouldStopReadAloudPreview(WearScreen.CHAT, WearScreen.CHAT))
        assertFalse(shouldStopReadAloudPreview(WearScreen.SETTINGS, WearScreen.SESSIONS))
        assertFalse(shouldStopReadAloudPreview(WearScreen.SESSIONS, WearScreen.CHAT))
    }

    @Test fun callingToneNormalMatchesSpeechAndScalesSmoothly() {
        val q = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(0.5f, 1f)
        val n = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(1.0f, 1f)
        val mid = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(1.3f, 1f)
        val l = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(1.6f, 1f)
        val m = io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume(2.0f, 1f)
        assertTrue(n >= 0.55f)
        assertTrue(q < n && n < mid && mid < l && l < m && m == 1f)
    }

    @Test fun crownStepsStayOnTheVolumeGridAndInsideItsRange() {
        for (maximum in listOf(1, 7, 15, 25, 100)) {
            var media = io.github.sirbughunter.agenticwear.voice.MediaVolumeLevel(0, maximum)
            var voice = 1f
            for (step in listOf(1, -1)) {
                val expectedRange = if (step == 1) 1..200 else 199 downTo 0
                for (expected in expectedRange) {
                    adjustReadAloudLevel(voice, media, step, { voice = it }, {
                        media = media.copy(current = media.current + it)
                        media
                    })
                    assertEquals("media=$media", expected, readAloudPercent(voice, media))
                    assertTrue(voice in 0f..2f && media.current in 0..maximum)
                }
            }
        }
    }

    @Test fun trackGainMatchesFixedLimiterHeadroomAcrossVolumeRange() {
        val limited = samplesOf(ReadAloudLimiter().process(pcmOf(sine(14000, 4800)), READ_ALOUD_LIMITER_VOLUME))
        val sumSquares = limited.sumOf { it.toDouble() * it }
        for ((percent, expectedDb) in listOf(1 to -68f, 50 to -36f, 100 to -20f, 150 to -9f, 200 to 0f)) {
            val gain = readAloudTrackGain(percent / 100f)
            val energy = limited.sumOf { val value = it * gain.toDouble(); value * value }
            assertEquals("percent=$percent", expectedDb.toDouble(), 10 * kotlin.math.log10(energy / sumSquares), 0.01)
            assertTrue(gain <= 1f)
        }
    }

    @Test fun samePercentProducesTheSameOutputAcrossDifferentHardwareSteps() {
        val curve = floatArrayOf(Float.NEGATIVE_INFINITY, -57f, -50f, -44f, -38f, -34f,
            -30f, -26f, -22f, -19f, -16f, -12f, -9f, -6f, -3f, 0f)
        var lastDb = Float.NEGATIVE_INFINITY
        for (percent in 1..200) {
            var result: Float? = null
            for (hardware in ((percent * 15 + 199) / 200)..15) {
                val level = MediaVolumeLevel(hardware, 15)
                val voice = percent / 100f * 15f / hardware
                val gain = readAloudTrackGain(voice, level, curve)
                val db = 20f * kotlin.math.log10(gain) + curve[hardware]
                if (result != null) assertEquals("percent=$percent hardware=$hardware", result, db, 0.001f)
                result = db
                assertTrue(gain in 0f..1f)
            }
            assertTrue("percent=$percent", result!! > lastDb)
            lastDb = result
        }
        assertEquals(0f, lastDb, 0.0001f)
        assertEquals(0f, readAloudTrackGain(2f, MediaVolumeLevel(0, 15), curve), 0f)
    }

    @Test fun rotaryVolumeSupportsMultiStepSpinsAndPreservesRemainder() {
        var volume = 1f
        fun spin(remainder: Float, pixels: Float) = readAloudCrownRemainder(remainder, pixels, { steps ->
            adjustReadAloudLevel(volume, null, steps, { volume = it }, { error("Fixed route") })
        }, { up -> if (up) volume >= 2f else volume <= 0f })
        val remainder = spin(0f, 30f)
        assertEquals(1.02f, volume, 0.001f)
        assertEquals(6f, remainder, 0.001f)
        assertEquals(0f, spin(remainder, 6f), 0.001f)
        assertEquals(1.03f, volume, 0.001f)
        volume = 1.99f
        assertEquals(0f, spin(5f, 40f), 0.001f)
        assertEquals(2f, volume, 0.001f)
        volume = 0.01f
        assertEquals(0f, spin(-4f, -40f), 0.001f)
        assertEquals(0f, volume, 0.001f)
    }

    @Test fun crownAndButtonsReachFullMediaAndMuteFromAnExistingVoiceSetting() {
        var voice = 2f
        var media = 7
        fun adjust(steps: Int) = adjustReadAloudLevel(voice,
            io.github.sirbughunter.agenticwear.voice.MediaVolumeLevel(media, 15), steps,
            { voice = it }, { media += it; io.github.sirbughunter.agenticwear.voice.MediaVolumeLevel(media, 15) })
        adjust(1)
        assertEquals(8, media)
        adjust(200)
        assertEquals(15, media)
        adjust(-1)
        assertEquals(199, readAloudPercent(voice, io.github.sirbughunter.agenticwear.voice.MediaVolumeLevel(media, 15)))
        adjust(-200)
        assertEquals(0, media)
        assertEquals(0f, voice, 0.001f)
        repeat(200) { adjust(1) }
        assertEquals(15, media)
        assertEquals(2f, voice, 0.001f)
    }

    @Test fun fineGainKeepsTheChosenMediaLevelAcrossPlaybackAndRespectsExternalChanges() {
        var current = 15
        val controller = io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume({ 15 }, { current }, { current = it })
        controller.begin(1f)
        val start = current
        controller.useFineGain()
        controller.updateIfActive(0.15f)
        controller.restore()
        assertEquals(start, current)
        current = 4
        controller.begin(2f)
        controller.restore()
        assertEquals(4, current)
    }

    @Test fun fixedVolumeRoutesUseVoiceGainForEitherInput() {
        var voice = 1f
        adjustReadAloudLevel(voice, null, 2, { voice = it }, { error("Fixed media volume") })
        assertEquals(1.02f, voice, 0.001f)
    }
}
