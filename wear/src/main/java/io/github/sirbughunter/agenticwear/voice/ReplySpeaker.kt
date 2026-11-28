package io.github.sirbughunter.agenticwear.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** One-shot system text-to-speech on media volume; call [shutdown] when done. */
class ReplySpeaker(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var macVoice: MacReadAloudSpeaker? = null
    private val applicationContext = context.applicationContext
    private var readAloudSpeed = 1f
    fun setReadAloudSpeed(speed: Float) {
        readAloudSpeed = io.github.sirbughunter.agenticwear.ui.normalizeReadAloudSpeed(speed)
        macVoice?.setSpeed(readAloudSpeed)
        tts?.setSpeechRate(readAloudSpeed)
    }
    internal val streamVolume = ReadAloudStreamVolume(applicationContext)
    private var readAloudVolume = 1f
    fun setReadAloudVolume(volume: Float) {
        readAloudVolume = if (volume.isFinite()) volume.coerceIn(0f, 2f) else 1f
        macVoice?.setVolume(readAloudVolume) ?: streamVolume.updateIfActive(readAloudVolume)
    }
    private var ready = false
    private var initializationFailed = false
    private val playback = SpeechPlaybackGate()
    private var onStarted: (() -> Unit)? = null
    private var startTimeout: Runnable? = null
    private var queued: (() -> Unit)? = null
    private var onDone: (() -> Unit)? = null
    private var onError: (() -> Unit)? = null
    private var replyGeneration = 0L
    private var utteranceCounter = 0

    private fun ensureSystemEngine() {
        if (tts != null || initializationFailed) return
        tts = TextToSpeech(applicationContext) { status ->
            main.post {
                ready = status == TextToSpeech.SUCCESS
                initializationFailed = !ready
                val engine = tts
                if (ready && engine != null) {
                    engine.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            main.post {
                                if (playback.started(utteranceId)) {
                                    startTimeout?.let(main::removeCallbacks); startTimeout = null
                                    onStarted?.also { onStarted = null }?.invoke()
                                }
                            }
                        }
                        override fun onDone(utteranceId: String?) { main.post { finish(utteranceId, error = false) } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { main.post { finish(utteranceId, error = true) } }
                        override fun onError(utteranceId: String?, errorCode: Int) { main.post { finish(utteranceId, error = true) } }
                    })
                    queued?.also { queued = null }?.invoke()
                } else {
                    queued = null
                    finish(currentUtterance, error = true)
                }
            }
        }
    }

    private var currentUtterance: String? = null

    private fun finish(utteranceId: String?, error: Boolean) {
        val played = playback.finish(utteranceId) ?: return
        currentUtterance = null
        queued = null
        streamVolume.restore()
        val callback = if (error || !played) onError else onDone
        clearCallbacks()
        callback?.invoke()
    }

    private fun clearCallbacks() {
        startTimeout?.let(main::removeCallbacks); startTimeout = null
        onDone = null; onError = null; onStarted = null
    }

    /** Speaks [text]; [done] runs when finished, [failed] if speech cannot run. A newer call replaces the old one silently. */
    fun speak(text: String, done: () -> Unit, failed: () -> Unit, started: () -> Unit = {}, speed: Float = 1f, volume: Float = readAloudVolume) {
        stop()
        speakSystem(text, done, failed, started, speed, volume)
    }

    private fun speakSystem(text: String, done: () -> Unit, failed: () -> Unit, started: () -> Unit = {}, speed: Float = readAloudSpeed, volume: Float = readAloudVolume) {
        stopPlayback()
        setReadAloudVolume(volume)
        streamVolume.begin(readAloudVolume)
        val id = "reply-${++utteranceCounter}"
        currentUtterance = id
        playback.begin(id)
        onDone = done
        onError = failed
        onStarted = started
        ensureSystemEngine()
        if (initializationFailed) { finish(id, error = true); return }
        // A missing engine/voice or stalled synthesis must not look like audible speech forever.
        startTimeout = Runnable { finish(id, error = true) }.also { main.postDelayed(it, 10_000L) }
        val start = {
            try {
                tts?.setSpeechRate(speed)
                val gain = streamVolume.playbackGain(readAloudVolume)
                val params = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, gain) }
                val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, id)
                if (result != TextToSpeech.SUCCESS) finish(id, error = true)
            } catch (_: RuntimeException) { finish(id, error = true) }
        }
        if (ready) start() else queued = start
    }

    /** Plain text read from its start; the chat uses [readReply] with its own sentences. */
    fun speakOnMac(text: String, done: () -> Unit, failed: () -> Unit, status: (String) -> Unit, speed: Float = 1f, volume: Float = readAloudVolume) {
        val plain = speechPlainText(text, maxChars = Int.MAX_VALUE)
        readReply(readAloudTextChunks(plain).toList(), 0, done, { _ -> failed() }, status, {}, speed, volume)
    }

    private class WatchReading(val texts: List<String>, var index: Int) {
        var paused = false
        /** At the end of a reply that is still being written, waiting for its next sentence. */
        var waitingForText = false
        var play: () -> Unit = {}
    }
    private var watchReading: WatchReading? = null
    /** The sentences of the current reading; it grows while the reply is written (see [appendToReading]). */
    private var readingTexts: java.util.concurrent.CopyOnWriteArrayList<String>? = null
    @Volatile private var readingTextComplete = true

    /**
     * Reads [sentences] from [from] on the Mac voice; each is one bounded synthesis. If the Mac
     * cannot deliver the next sentence after recovery, the Watch voice continues there.
     * [canContinue] runs on main before every Mac text request and every fallback utterance.
     */
    /** [failed] says whether the reading was interrupted (a call, another sound or a voice session took over) rather than failing. */
    internal fun readReply(sentences: List<String>, from: Int, done: () -> Unit, failed: (interrupted: Boolean) -> Unit, status: (String) -> Unit,
        progress: (ReadAloudProgress) -> Unit, speed: Float = 1f, volume: Float = readAloudVolume,
        canContinue: () -> Boolean = { true },
        /** False while the reply is still being written: [appendToReading] adds sentences, [sealReading] ends it. */
        textComplete: Boolean = true,
    ) {
        stop()
        val texts = java.util.concurrent.CopyOnWriteArrayList(sentences)
        readingTexts = texts
        readingTextComplete = textComplete
        val token = replyGeneration
        if (from !in sentences.indices) { failed(false); return }
        setReadAloudSpeed(speed)
        setReadAloudVolume(volume)
        fun allowed(): Boolean = canContinue() &&
            io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase !in
                setOf("creating", "connecting", "live", "reconnecting")
        val engine = macVoice ?: MacReadAloudSpeaker(applicationContext, streamVolume = streamVolume).also { macVoice = it }
        engine.read(sentences, from, done, { reason, nextSentence ->
            if (token == replyGeneration) {
                if (reason == MacReadAloudFailure.UNAVAILABLE && allowed()) {
                    status("Mac unavailable · Watch voice")
                    readOnWatch(texts, nextSentence, token, done, failed, progress, ::allowed)
                } else failed(reason == MacReadAloudFailure.INTERRUPTED || !allowed())
            }
        }, status, progress, speed = readAloudSpeed, volume = readAloudVolume, canContinue = ::allowed,
            textComplete = textComplete)
    }

    /** More sentences of the reply being read, as it is written. */
    fun appendToReading(more: List<String>) {
        val texts = readingTexts ?: return
        if (more.isEmpty() || readingTextComplete) return
        texts.addAll(more)
        val reading = watchReading
        if (reading != null) { if (reading.waitingForText) { reading.waitingForText = false; reading.play() } }
        else macVoice?.append(more)
    }

    /** The reply being read is complete: the reading ends after its last sentence. */
    fun sealReading() {
        if (readingTexts == null || readingTextComplete) return
        readingTextComplete = true
        val reading = watchReading
        if (reading != null) { if (reading.waitingForText) { reading.waitingForText = false; reading.play() } }
        else macVoice?.seal()
    }

    private fun readOnWatch(texts: List<String>, from: Int, token: Long, done: () -> Unit, failed: (interrupted: Boolean) -> Unit,
        progress: (ReadAloudProgress) -> Unit, allowed: () -> Boolean) {
        val reading = WatchReading(texts, from)
        watchReading = reading
        fun playNext() {
            if (token != replyGeneration || watchReading !== reading) return
            if (!allowed()) { watchReading = null; failed(true); return }
            if (reading.index >= texts.size) {
                // A reply still being written: wait for its next sentence (or its end) instead of finishing.
                if (!readingTextComplete) { reading.waitingForText = true; return }
                watchReading = null; done(); return
            }
            progress(ReadAloudProgress(reading.index, 0L, waiting = false, paused = reading.paused, durationsMs = emptyList(), watchVoice = true))
            if (reading.paused) return
            speakSystem(texts[reading.index], done = { reading.index++; playNext() }, failed = { watchReading = null; failed(!allowed()) })
        }
        reading.play = ::playNext
        playNext()
    }

    /** Continues the current reading at the start of sentence [index]. */
    fun seekReading(index: Int) {
        val reading = watchReading
        if (reading == null) { macVoice?.seek(index); return }
        if (index !in reading.texts.indices) return
        reading.index = index
        reading.paused = false
        reading.play()
    }

    /** The Mac voice holds its place exactly; the Watch voice starts its sentence again on resume. */
    fun pauseReading() {
        val reading = watchReading
        if (reading == null) { macVoice?.pause(); return }
        reading.paused = true
        stopPlayback()
        reading.play()
    }

    fun resumeReading() {
        val reading = watchReading
        if (reading == null) { macVoice?.resume(); return }
        reading.paused = false
        reading.play()
    }

    /** Plays an instant bundled Paradee voice sample at the chosen volume level. */
    fun speakReadAloudSample(
        volume: Float = readAloudVolume,
        resId: Int = io.github.sirbughunter.agenticwear.R.raw.read_aloud_sample,
        done: () -> Unit = {},
        failed: () -> Unit = {},
        speed: Float = 1f,
    ) {
        stop()
        setReadAloudSpeed(speed)
        setReadAloudVolume(volume)
        val engine = macVoice ?: MacReadAloudSpeaker(applicationContext, streamVolume = streamVolume).also { macVoice = it }
        engine.speakSample(resId, done, { failed() }, speed = readAloudSpeed, volume = readAloudVolume)
    }

    /** Stops speech without calling back. */
    fun stop() {
        replyGeneration++
        watchReading = null
        readingTexts = null
        readingTextComplete = true
        stopPlayback()
    }

    private fun stopPlayback() {
        macVoice?.stop()
        streamVolume.restore()
        queued = null
        currentUtterance = null
        playback.stop()
        clearCallbacks()
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        macVoice?.shutdown(); macVoice = null
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
        initializationFailed = true
    }
}
