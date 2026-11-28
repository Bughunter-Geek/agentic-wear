package io.github.sirbughunter.agenticwear.voice

import io.github.sirbughunter.agenticwear.ui.WatchAppAudio
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.sirbughunter.agenticwear.BuildConfig
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

internal enum class MacReadAloudFailure { UNAVAILABLE, INTERRUPTED, PARTIAL, INVALID }

/**
 * Read-aloud loudness. Paradee speech sits around -24 dBFS RMS, so it gets a fixed makeup gain of 2.4x the user's
 * volume (0.5..2.0), as before. A look-ahead peak limiter then turns down only the brief peaks that would pass
 * -1 dBFS, smoothly and before they arrive; everything below that passes unchanged. (The earlier per-sample tanh bent
 * every loud sample, which flattened the voice and added distortion, most at Loud and Max.)
 * One limiter belongs to one player, so its state runs on across packets; it delays the audio by 2 ms.
 */
internal class ReadAloudLimiter(sampleRate: Int = 24000) {
    private val lookahead = sampleRate / 500
    private val delay = DoubleArray(lookahead)
    private var index = 0
    private var envelope = 0.0
    private var hold = 0
    private var gain = 1.0
    private val release = kotlin.math.exp(-1.0 / (sampleRate * 0.08))
    // Reaches the needed reduction (to within 1 %) before a peak leaves the look-ahead window.
    private val attack = 1.0 - kotlin.math.exp(-5.0 / lookahead)

    @Synchronized
    fun process(pcm: ByteArray, offset: Int, length: Int, out: ByteArray, volume: Float): Int {
        require(offset >= 0 && length >= 0 && offset + length <= pcm.size) { "Invalid PCM slice" }
        require(length <= out.size) { "Output scratch buffer too small" }
        val makeup = 2.4 * (if (volume.isFinite()) volume.coerceIn(0.5f, 2f) else 1f)
        var src = offset
        var dst = 0
        val end = offset + length
        while (src + 1 < end) {
            val input = ((pcm[src + 1].toInt() shl 8) or (pcm[src].toInt() and 0xff)).toShort() / 32768.0 * makeup
            val level = kotlin.math.abs(input)
            when {
                level >= envelope -> { envelope = level; hold = lookahead }
                hold > 0 -> hold--
                else -> envelope = maxOf(level, envelope * release)
            }
            val target = if (envelope > READ_ALOUD_CEILING) READ_ALOUD_CEILING / envelope else 1.0
            gain = if (target < gain) gain + (target - gain) * attack else target
            val delayed = delay[index]
            delay[index] = input
            index = (index + 1) % lookahead
            val sample = kotlin.math.round(delayed * gain * 32767.0).toInt().coerceIn(-32767, 32767)
            out[dst] = (sample and 0xff).toByte()
            out[dst + 1] = ((sample shr 8) and 0xff).toByte()
            src += 2
            dst += 2
        }
        return dst
    }

    @Synchronized
    fun process(pcm: ByteArray, volume: Float): ByteArray {
        val out = ByteArray(pcm.size)
        process(pcm, 0, pcm.size, out, volume)
        return out
    }
}

/**
 * Sends [pcm] to a player in slices. Each slice goes through [process] exactly once and is then written until the player
 * has taken all of it: a full or paused player takes part of a slice or nothing, and the limiter keeps state, so
 * processing the same samples again (as Watch 279–285 did on every retry) repeats and mangles the audio.
 */
internal suspend fun writeProcessedPcm(pcm: ByteArray, sliceBytes: Int = 8192, process: (ByteArray) -> ByteArray,
    write: (ByteArray, Int, Int) -> Int, idle: suspend () -> Unit, written: suspend (Int) -> Unit) {
    var offset = 0
    while (offset < pcm.size) {
        currentCoroutineContext().ensureActive()
        val end = minOf(pcm.size, offset + sliceBytes)
        val slice = process(pcm.copyOfRange(offset, end))
        offset = end
        var sent = 0
        while (sent < slice.size) {
            currentCoroutineContext().ensureActive()
            val n = write(slice, sent, slice.size - sent)
            check(n >= 0)
            if (n == 0) idle() else { sent += n; written(n) }
        }
    }
}

/** Zero-copy variant of [writeProcessedPcm] that limits directly into [scratch] across slices. */
internal suspend fun writeProcessedPcmSlices(pcm: ByteArray, scratch: ByteArray, process: (ByteArray, Int, Int, ByteArray) -> Int,
    write: (ByteArray, Int, Int) -> Int, idle: suspend () -> Unit, written: suspend (Int) -> Unit) {
    val sliceBytes = (scratch.size and 1.inv()).coerceAtLeast(2)
    var offset = 0
    while (offset < pcm.size) {
        currentCoroutineContext().ensureActive()
        val length = minOf(sliceBytes, pcm.size - offset)
        val outLength = process(pcm, offset, length, scratch)
        offset += length
        var sent = 0
        while (sent < outLength) {
            currentCoroutineContext().ensureActive()
            val n = write(scratch, sent, outLength - sent)
            check(n >= 0)
            if (n == 0) idle() else { sent += n; written(n) }
        }
    }
}

/** -1 dBFS: the loudest the limiter lets read-aloud speech get. */
internal const val READ_ALOUD_CEILING = 0.891
private const val READ_ALOUD_TRACK_BUFFER_BYTES = 12000
private const val READ_ALOUD_SCRATCH_BYTES = 4096

/** Give the in-flight fetch a head start equal to the playable audio we are short of. */
internal fun readAloudPrefetchGraceMs(
    pcmBytes: Long,
    speed: Float,
    packetMs: Long,
    moreAudio: Boolean,
    opening: Boolean,
    pushAhead: Boolean = false,
    nextChunkBuffered: Boolean = false,
): Long {
    if (!moreAudio) return 0L
    if (opening && nextChunkBuffered && pcmBytes >= 48_000L) return 0L
    // 24 kHz mono PCM16 consumes 48 bytes/ms at 1×. Allow one recent round trip plus a small margin.
    val playableMs = (pcmBytes / (48.0 * speed)).toLong()
    // The small first packet can arrive quickly even when its larger continuation is slow.
    val minimumMs = when {
        !opening -> 2_000L
        pushAhead -> 1_500L
        else -> 3_250L
    }
    val maxPacketTarget = if (opening && pushAhead) 2_000L else 3_750L
    val maxGrace = if (opening && pushAhead) 750L else 1_500L
    val targetMs = (packetMs.coerceIn(0L, maxPacketTarget) + 250L).coerceAtLeast(minimumMs)
    return (targetMs - playableMs).coerceIn(0L, maxGrace)
}

/** Plays Mac speech sentence by sentence and keeps what has arrived; the Mac owns synthesis. */
internal class MacReadAloudSpeaker(
    context: Context,
    private val transport: MacSpeechSource = ReadAloudTransport(context),
    private val streamVolume: ReadAloudStreamVolume = ReadAloudStreamVolume(context),
) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var playback: AtomicReference<AudioTrack?>? = null
    /** Each player's limiter, so a new player (a seek, a new reading or a sample) starts with a fresh one. */
    private val limiters = java.util.Collections.synchronizedMap(java.util.WeakHashMap<AudioTrack, ReadAloudLimiter>())
    private val stretchers = java.util.Collections.synchronizedMap(java.util.WeakHashMap<AudioTrack, ReadAloudTimeStretcher>())
    @Volatile private var speed = 1f
    fun setSpeed(value: Float) {
        speed = io.github.sirbughunter.agenticwear.ui.normalizeReadAloudSpeed(value)
        session?.speedChanged()
    }
    @Volatile private var volume = 1f
    private fun applyTrackVolume(player: AudioTrack?, value: Float = volume) {
        player?.let { runCatching { it.setVolume(streamVolume.playbackGain(value, it.routedDevice)) } }
    }

    fun setVolume(value: Float) {
        val safe = if (value.isFinite()) value.coerceIn(0f, 2f) else 1f
        volume = safe
        streamVolume.updateIfActive(safe)
        applyTrackVolume(playback?.get(), safe)
    }
    private var generation = 0L
    private var job: Job? = null
    private var focus: AudioFocusRequest? = null
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private var session: Session? = null

    fun speak(text: String, done: () -> Unit, failed: (MacReadAloudFailure) -> Unit, status: (String) -> Unit, speed: Float = 1f, volume: Float = this.volume) =
        read(readAloudTextChunks(text).toList(), 0, done, { reason, _ -> failed(reason) }, status, speed = speed, volume = volume)

    /**
     * Reads [texts] from [from] to the end under one focus lease. Each text is one bounded Mac
     * synthesis; audio that has arrived is kept, so [seek] into it is immediate.
     */
    fun read(texts: List<String>, from: Int, done: () -> Unit, failed: (MacReadAloudFailure, Int) -> Unit,
        status: (String) -> Unit, progress: (ReadAloudProgress) -> Unit = {}, speed: Float = 1f, volume: Float = this.volume,
        canContinue: () -> Boolean = { true },
        /** False for a reply that is still being written: [append] adds its sentences and [seal] says it is complete. */
        textComplete: Boolean = true,
    ) {
        stop()
        if (from !in texts.indices) { failed(MacReadAloudFailure.INVALID, from); return }
        setSpeed(speed)
        setVolume(volume)
        streamVolume.begin(this.volume)
        val id = generation
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                if (change < 0 && generation == id) { stop(); failed(MacReadAloudFailure.INTERRUPTED, from) }
            }, main).build()
        focus = request
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { stop(); failed(MacReadAloudFailure.INTERRUPTED, from); return }
        status("Preparing voice on Mac…")
        session = Session(id, texts, done, failed, status, progress, canContinue, textComplete).also { it.play(from) }
    }

    /** Adds sentences to a reading that is still growing; the playhead reaches them without a new request. */
    fun append(more: List<String>) { session?.append(more) }

    /** The growing reading is complete: it ends after its last sentence. */
    fun seal() { session?.seal() }

    /** Continues the current reading at the start of sentence [index]. */
    fun seek(index: Int) { session?.takeIf { index in it.texts.indices }?.play(index) }
    fun pause() { session?.setPaused(true) }
    fun resume() { session?.setPaused(false) }

    private class ReadAloudInterrupted : Exception()
    private class ReadFailed(val reason: MacReadAloudFailure) : Exception()
    private class Track {
        @Volatile var player: AudioTrack? = null
        @Volatile var written = 0L
        @Volatile var srcFed = 0L
        @Volatile var ending = false
        val frameMap = ReadAloudFrameMap()
    }

    /** One reading: a fetcher that runs ahead of the playhead and a player that can be moved. */
    private inner class Session(
        val id: Long, initial: List<String>, val done: () -> Unit, val failed: (MacReadAloudFailure, Int) -> Unit,
        val status: (String) -> Unit, val progress: (ReadAloudProgress) -> Unit, val canContinue: () -> Boolean,
        textCompleteAtStart: Boolean,
    ) {
        private val lock = Any()
        /** Grows while a reply is written; the per-sentence buffers below always grow first, under [lock]. */
        val texts = java.util.concurrent.CopyOnWriteArrayList(initial)
        private var chunks = Array(initial.size) { ArrayList<ByteArray>(2) }
        private var complete = BooleanArray(initial.size)
        private var bytes = LongArray(initial.size)
        @Volatile private var textComplete = textCompleteAtStart
        private val signal = kotlinx.coroutines.flow.MutableStateFlow(0L)
        private var fetchJob: Job? = null
        private var fetchRun = 0
        private var fetching = -1
        private var failures = 0
        private var playJob: Job? = null
        @Volatile private var playRun = 0L
        @Volatile private var everPcm = false
        @Volatile private var playIndex = 0
        @Volatile private var paused = false
        @Volatile private var pausedAt = 0L
        @Volatile private var startupMs: Long? = null
        @Volatile private var openStream: String? = null
        @Volatile private var activeStream: RecoveringMacSpeechBatch? = null
        @Volatile private var closed = false
        @Volatile private var packetMs = 0L
        private var timing: LongArray? = null   // connected, first reply, bridge processing (-1 unknown)
        private var timingStream: String? = null
        private var timed = false
        private var last: ReadAloudProgress? = null
        private var cachedDurations: List<Long?> = List(initial.size) { null }
        private var durationsDirty = false
        private val requestedAt = SystemClock.elapsedRealtime()
        private val diagnosticId = if (BuildConfig.PRIVATE_UPDATES_ONLY) UUID.randomUUID().toString() else ""
        // Reserve room for real stalls even when a healthy reading has several slow packets.
        private val slowFetchDiagnosticCount = AtomicInteger(0)
        private val underrunDiagnosticCount = AtomicInteger(0)
        private val failureDiagnosticCount = AtomicInteger(0)

        private fun diagnostic(stage: String, reason: String, durationMs: Long, sentence: Int) {
            if (!BuildConfig.PRIVATE_UPDATES_ONLY) return
            val withinBudget = when (reason) {
                "slow" -> slowFetchDiagnosticCount.getAndIncrement() < 3
                "underrun" -> underrunDiagnosticCount.getAndIncrement() < 3
                else -> failureDiagnosticCount.getAndIncrement() < 2
            }
            if (!withinBudget) return
            val duration = durationMs.coerceIn(0L, 120_000L)
            val index = sentence.coerceIn(-1, 10_000)
            val packet = packetMs.coerceIn(0L, 120_000L)
            val activeFetch = synchronized(lock) { fetching >= 0 }
            val completeText = textComplete
            val sourceStream = if (stage == "fetch" && reason == "remote") openStream else null
            Log.i("AgenticWearReadAloud", "trace=${diagnosticId.take(8)} stage=$stage reason=$reason durationMs=$duration sentence=$index packetMs=$packet fetching=$activeFetch textComplete=$completeText")
            scope.launch {
                try { transport.diagnostic(diagnosticId, stage, reason, duration, index, packet, activeFetch, completeText, sourceStream) }
                catch (_: Exception) { /* Local log remains available if the relay is unavailable. */ }
            }
        }

        private fun bump() { signal.update { it + 1 } }

        fun speedChanged() = bump()

        private suspend fun waitWhilePaused(): Boolean {
            if (!paused) return false
            signal.first { !paused }
            return true
        }

        /** Main thread. Moves the playhead; audio already held plays at once. */
        fun play(index: Int) {
            val run = ++playRun
            playJob?.cancel()
            playback?.get()?.let { WatchAppAudio.closePlayhead(it); runCatching { it.pause(); it.flush() } }
            val slot = AtomicReference<AudioTrack?>()
            playback = slot
            playIndex = index
            synchronized(lock) { failures = 0 }
            paused = false
            bump()
            ensureFetch(index)
            report(index, 0L, waiting = true)
            playJob = scope.launch { runPlay(index, slot, run) }
        }

        /** Main thread. New sentences of a reply still being written. */
        fun append(more: List<String>) {
            if (more.isEmpty() || textComplete || closed) return
            synchronized(lock) {
                val size = texts.size + more.size
                val grown = Array(size) { index -> if (index < chunks.size) chunks[index] else ArrayList<ByteArray>(2) }
                chunks = grown
                complete = complete.copyOf(size)
                bytes = bytes.copyOf(size)
                texts.addAll(more)
                durationsDirty = true
            }
            bump()
            // A running fetch picks the new sentences up itself; an idle one tops up as usual.
            if (fetchJob?.isActive != true) ensureFetch(playIndex)
        }

        fun seal() {
            textComplete = true
            bump()
        }

        fun setPaused(value: Boolean) {
            if (paused == value) return
            pausedAt = SystemClock.elapsedRealtime()
            paused = value
            playback?.get()?.let { runCatching { if (value) it.pause() else it.play() } }
            last?.let { report(it.sentence, it.positionMs, it.waiting) }
            bump()
        }

        fun close() {
            closed = true
            synchronized(lock) { fetchRun++ }
            fetchJob?.cancel(); playJob?.cancel()
            openStream?.let { old -> scope.launch { try { transport.stop(old) } catch (_: Exception) { /* Mac idle expiry also releases it. */ } } }
            openStream = null
        }

        /** Under [lock]. Audio held without a gap from the playhead on. */
        private fun aheadBytes(): Long {
            var held = 0L
            var i = playIndex
            while (i < texts.size && complete[i]) held += bytes[i++]
            return held
        }
        private fun aheadFull(): Boolean = aheadBytes() >= AHEAD_BYTES

        private fun nextMissing(from: Int): Int = (from until texts.size).firstOrNull { !complete[it] } ?: -1

        /** Starts fetching at the first missing sentence from [from] unless the running fetch is already there. */
        private fun ensureFetch(from: Int) { synchronized(lock) {
            if (closed || failures > 0) return
            val first = nextMissing(from)
            if (first < 0 || (fetchJob?.isActive == true && fetching == first)) return
            // Enough is held ahead; topping up waits until half of it has been played.
            if (first != from && aheadBytes() >= AHEAD_BYTES / 2) return
            fetchJob?.cancel()
            if (fetching >= 0 && !complete[fetching]) { chunks[fetching].clear(); bytes[fetching] = 0 }
            openStream?.let { old -> scope.launch { try { transport.stop(old) } catch (_: Exception) { /* Replaced. */ } } }
            openStream = null
            val run = ++fetchRun
            fetching = first
            fetchJob = scope.launch { runFetch(first, run) }
        } }

        private suspend fun runFetch(first: Int, run: Int) {
            val startedAt = SystemClock.elapsedRealtime()
            var current = -1
            var received = false
            var packetStartedAt = startedAt
            try {
                transport.connected {
                    val connectedMs = SystemClock.elapsedRealtime() - startedAt
                    var cursor = first
                    while (true) {
                        val indices = synchronized(lock) {
                            if (fetchRun != run || closed || aheadFull()) emptyList() else
                                buildList {
                                    var planned = aheadBytes()
                                    for (index in cursor until texts.size) {
                                        if (complete[index]) continue
                                        val estimate = estimatedSpeechMs(texts[index]) * 48L
                                        if (isNotEmpty() && (size >= (if (transport.supportsBatches) 8 else 1) || planned + estimate > AHEAD_BYTES)) break
                                        add(index); planned += estimate
                                    }
                                }.also { if (it.isNotEmpty()) fetching = it.first() }
                        }
                        if (indices.isEmpty()) break
                        val stream = RecoveringMacSpeechBatch(indices.map { texts[it] }, transport, opening = { nextId ->
                            withContext(Dispatchers.Main.immediate) {
                                ensureActive()
                                if (generation != id || closed) throw CancellationException("Reading replaced")
                                if (!canContinue()) throw ReadAloudInterrupted()
                                openStream = nextId
                            }
                        }, waiting = {
                            main.post { if (generation == id && !everPcm) status("Waiting for Mac audio…") }
                        })
                        activeStream = stream
                        while (true) {
                            packetStartedAt = SystemClock.elapsedRealtime()
                            val packet = stream.next() ?: break
                            packetMs = (SystemClock.elapsedRealtime() - packetStartedAt).coerceAtLeast(1L)
                            if (packetMs >= 2_000L) diagnostic("fetch", "slow", packetMs, indices.first())
                            var hasPcm = false
                            synchronized(lock) {
                                if (fetchRun != run) throw CancellationException("Fetch replaced")
                                for (piece in packet.pieces) {
                                    current = indices[piece.sentence]
                                    if (piece.pcm.isNotEmpty()) {
                                        chunks[current].add(piece.pcm)
                                        bytes[current] += piece.pcm.size.toLong()
                                        hasPcm = true
                                    }
                                    if (piece.complete && !complete[current]) { complete[current] = true; durationsDirty = true }
                                }
                                // The fetch owner tracks the earliest unfinished sentence in its batch.
                                fetching = indices.firstOrNull { !complete[it] } ?: nextMissing(indices.last() + 1)
                                trim()
                                failures = 0
                                if (hasPcm && timing == null) {
                                    timing = longArrayOf(connectedMs, SystemClock.elapsedRealtime() - requestedAt, packet.processingMs ?: -1L)
                                    timingStream = stream.streamId
                                }
                            }
                            if (hasPcm && !received) { received = true; startupMs = SystemClock.elapsedRealtime() - startedAt }
                            if (hasPcm && !everPcm) { everPcm = true; VoiceLatency.duration("read_aloud_first_pcm_received", requestedAt) }
                            bump()
                        }
                        if (activeStream === stream) activeStream = null
                        openStream = null
                        cursor = indices[stream.consumedTexts - 1] + 1
                    }
                }
            } catch (_: ReadAloudInterrupted) {
                main.post { if (generation == id) { stop(); failed(MacReadAloudFailure.INTERRUPTED, playIndex) } }
            } catch (_: TimeoutCancellationException) {
                diagnostic("fetch", "timeout", SystemClock.elapsedRealtime() - packetStartedAt, current)
                fetchFailed(run, current)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val reason = when (error) {
                    is ReadAloudRemoteFailure -> "remote"
                    is ReadAloudNoReply -> "no_reply"
                    is IOException -> "network"
                    is IllegalArgumentException, is org.json.JSONException -> "invalid"
                    else -> "unexpected"
                }
                diagnostic("fetch", reason, SystemClock.elapsedRealtime() - packetStartedAt, current)
                fetchFailed(run, current)
            }
            finally { activeStream = null; synchronized(lock) { if (fetchRun == run) fetching = -1 } }
        }

        private fun fetchFailed(run: Int, current: Int) {
            synchronized(lock) {
                if (fetchRun != run) return
                failures++
                if (current >= 0 && !complete[current]) { chunks[current].clear(); bytes[current] = 0 }
            }
            bump()
        }

        /** Under [lock]. Audio well behind the playhead is dropped first; it is fetched again if needed. */
        private fun trim() {
            var total = bytes.sum()
            var i = 0
            while (total > CACHE_BYTES && i < playIndex - 1) {
                if (complete[i]) { total -= bytes[i]; chunks[i].clear(); bytes[i] = 0; complete[i] = false; durationsDirty = true }
                i++
            }
        }

        /** The next audio of sentence [i], or null once that sentence has been played to its end. */
        private suspend fun awaitChunk(i: Int, c: Int): ByteArray? {
            while (true) {
                val seen = signal.value
                synchronized(lock) {
                    if (c < chunks[i].size) return chunks[i][c]
                    if (complete[i]) return null
                    if (failures > 0) throw ReadFailed(MacReadAloudFailure.UNAVAILABLE)
                }
                ensureFetch(i)
                withTimeoutOrNull(1000) { signal.first { it != seen } }
            }
        }

        /** The next fetch runs while this small lead builds. New audio, a speed change, or the
         * end of the known text can shorten the wait. The deadline stays anchored to the same start.
         */
        private suspend fun awaitReadAhead(sentence: Int, chunk: Int, opening: Boolean) {
            val startedAt = SystemClock.elapsedRealtime()
            while (true) {
                currentCoroutineContext().ensureActive()
                val seen = signal.value
                val grace = synchronized(lock) {
                    var held = 0L
                    var index = sentence
                    while (index < texts.size) {
                        for (part in (if (index == sentence) chunk else 0) until chunks[index].size)
                            held += chunks[index][part].size
                        if (!complete[index]) break
                        index++
                    }
                    readAloudPrefetchGraceMs(
                        held, speed, packetMs,
                        moreAudio = index < texts.size && failures == 0,
                        opening = opening,
                        pushAhead = transport.supportsPushAhead,
                        nextChunkBuffered = activeStream?.hasNextDownloaded == true,
                    )
                }
                val remaining = grace - (SystemClock.elapsedRealtime() - startedAt)
                if (remaining <= 0L) return
                ensureFetch(sentence)
                withTimeoutOrNull(remaining) { signal.first { it != seen } } ?: return
            }
        }

        private suspend fun runPlay(start: Int, slot: AtomicReference<AudioTrack?>, run: Long) {
            val track = Track()
            var nextSentence = start
            var success = false
            var failure: MacReadAloudFailure? = null
            val prewarmCancelled = AtomicBoolean(false)
            val prewarmed = AtomicReference<AudioTrack?>()
            var prewarmJob: Deferred<AudioTrack?>? = null
            try {
                coroutineScope {
                    prewarmJob = if (run == 1L) async {
                        runCatching {
                            val built = buildStreamPlayer()
                            if (prewarmCancelled.get() || !prewarmed.compareAndSet(null, built)) {
                                runCatching { built.release() }
                                null
                            } else built
                        }.getOrNull()
                    } else null
                    track.frameMap.markSentenceStart(start, 0L)
                    val ticker = launch {
                        var underrunAt: Long? = null
                        var underrunSentence = start
                        fun reportUnderrun() {
                            val since = underrunAt ?: return
                            underrunAt = null
                            diagnostic("buffer", "underrun", SystemClock.elapsedRealtime() - since, underrunSentence)
                        }
                        try {
                            while (true) {
                                val seen = signal.value
                                val player = track.player
                                val head = if (player != null) player.playbackHeadPosition.toLong() and 0xffffffffL else 0L
                                val (sentenceIdx, sourcePosMs) = track.frameMap.positionAt(head, start)
                                if (BuildConfig.PRIVATE_UPDATES_ONLY) {
                                    val underrun = !paused && !track.ending && player != null && track.written > 0 && head >= track.written
                                    if (underrun) {
                                        if (underrunAt == null) {
                                            underrunAt = SystemClock.elapsedRealtime()
                                            underrunSentence = sentenceIdx
                                        }
                                    } else {
                                        reportUnderrun()
                                    }
                                }
                                playIndex = sentenceIdx
                                report(sentenceIdx, sourcePosMs,
                                    waiting = !track.ending && (player == null || head >= track.written))
                                if (paused) {
                                    val since = pausedAt
                                    val remaining = since + PAUSE_LIMIT_MS - SystemClock.elapsedRealtime()
                                    if (remaining > 0L) {
                                        // Downloads can still change sentence durations while playback is paused.
                                        withTimeoutOrNull(remaining) { signal.first { it != seen } }
                                    } else {
                                        main.post { if (generation == id && playRun == run && paused && pausedAt == since) { stop(); done() } }
                                        signal.first { !paused || pausedAt != since }
                                    }
                                } else delay(100)
                            }
                        } finally {
                            if (BuildConfig.PRIVATE_UPDATES_ONLY) reportUnderrun()
                        }
                    }
                    val scratch = ByteArray(READ_ALOUD_SCRATCH_BYTES)
                    var i = start
                    var c = 0
                    while (true) {
                        val pcm = try {
                            awaitChunk(i, c)
                        } catch (unavailable: ReadFailed) {
                            // Only complete sentences were queued. Drain them before handing off the
                            // first missing sentence; speed changes can leave audio in the stretcher.
                            nextSentence = i
                            track.player?.let { player ->
                                flushStretchedPcm(player, ::waitWhilePaused, track.frameMap, { track.written }) { frames -> track.written += frames }
                                track.ending = true
                                awaitAudioDrain(player, track.written, ::waitWhilePaused)
                            }
                            waitWhilePaused()
                            throw unavailable
                        }
                        if (pcm == null) {
                            if (++i >= texts.size) {
                                // A reply still being written: wait at the end of its known text for more, or its end.
                                val waitingSince = SystemClock.elapsedRealtime()
                                while (i >= texts.size && !textComplete && !closed &&
                                    SystemClock.elapsedRealtime() - waitingSince < STREAM_WAIT_LIMIT_MS) {
                                    val seen = signal.value
                                    withTimeoutOrNull(1000) { signal.first { it != seen } }
                                }
                                if (i >= texts.size) break
                            }
                            c = 0
                            track.frameMap.markSentenceStart(i, track.srcFed)
                            continue
                        }
                        val existing = track.player
                        // An explicit seek still plays cached audio immediately.
                        val opening = existing == null && run == 1L
                        val ranDry = existing != null && (existing.playbackHeadPosition.toLong() and 0xffffffffL) >= track.written
                        if (opening || ranDry) awaitReadAhead(i, c, opening)
                        val player = existing ?: run {
                            val warm = prewarmJob?.await()?.takeIf { prewarmed.compareAndSet(it, null) }
                                ?: buildStreamPlayer()
                            try {
                                startStreamPlayer(warm, slot, startPaused = paused)
                            } catch (t: Throwable) {
                                runCatching { warm.release() }
                                throw t
                            }
                        }.also {
                            track.player = it
                            main.post { if (generation == id) status("Reading aloud · Paradee on Mac") }
                        }
                        writeScaledPcm(player, pcm, scratch, ::waitWhilePaused, track.frameMap, { track.written },
                            onWritten = { frames -> track.written += frames }) { writtenAt -> reportTiming(player, writtenAt) }
                        track.srcFed += pcm.size / 2L
                        c++
                        ensureFetch(i)
                    }
                    track.player?.let { player ->
                        flushStretchedPcm(player, ::waitWhilePaused, track.frameMap, { track.written }) { frames -> track.written += frames }
                    }
                    track.ending = true
                    awaitAudioDrain(checkNotNull(track.player), track.written, ::waitWhilePaused)
                    ticker.cancel()
                    success = true
                }
            } catch (stopped: ReadFailed) { failure = stopped.reason }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = if (everPcm) MacReadAloudFailure.PARTIAL else MacReadAloudFailure.UNAVAILABLE }
            finally {
                prewarmCancelled.set(true)
                prewarmJob?.cancel()
                prewarmed.getAndSet(null)?.let { spare ->
                    if (spare !== track.player) runCatching { spare.release() }
                }
                failure?.let { diagnostic("playback", it.name.lowercase(), SystemClock.elapsedRealtime() - requestedAt, playIndex) }
                track.player?.let { WatchAppAudio.closePlayhead(it); slot.compareAndSet(it, null); runCatching { it.pause(); it.flush(); it.release() } }
                val reason = failure
                if (success || reason != null) main.post { if (generation == id && playRun == run) { stop(); if (reason == null) done() else failed(reason, nextSentence) } }
            }
        }

        /** One best-effort encrypted report per reading; it must never delay or fail playback. */
        private suspend fun reportTiming(player: AudioTrack, writtenAt: Long) {
            val (measured, stream) = synchronized(lock) {
                val values = timing
                val name = timingStream
                if (timed || paused || values == null || name == null) null else { timed = true; values to name }
            } ?: return
            val firstWriteMs = writtenAt - requestedAt
            awaitPlaybackStart(player, writtenAt, ::waitWhilePaused)
            val playbackMs = SystemClock.elapsedRealtime() - requestedAt
            VoiceLatency.duration("read_aloud_playback_head_started", requestedAt)
            scope.launch {
                try { transport.timing(stream, measured[0], measured[1], firstWriteMs, playbackMs, measured[2].takeIf { it >= 0 }) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Diagnostics are optional. */ }
            }
        }

        private fun report(sentence: Int, positionMs: Long, waiting: Boolean) {
            val durations = synchronized(lock) {
                if (durationsDirty) {
                    cachedDurations = List(texts.size) { if (complete[it]) bytes[it] * 1000L / 48000L else null }
                    durationsDirty = false
                }
                cachedDurations
            }
            // Position is rounded to a fifth of a second so an idle screen is not redrawn for nothing.
            val now = ReadAloudProgress(sentence, positionMs / 200L * 200L, waiting && !paused, paused, durations, startupMs)
            if (now == last) return
            last = now
            main.post { if (generation == id) progress(now) }
        }
    }

    /** Plays a bundled 24 kHz 16-bit mono Paradee sample immediately with live volume scaling. */
    fun speakSample(resId: Int, done: () -> Unit, failed: (MacReadAloudFailure) -> Unit, speed: Float = 1f, volume: Float = this.volume) {
        stop()
        setSpeed(speed)
        setVolume(volume)
        streamVolume.begin(this.volume)
        val playerSlot = AtomicReference<AudioTrack?>()
        playback = playerSlot
        val id = generation
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                if (change < 0 && generation == id) { stop(); failed(MacReadAloudFailure.INTERRUPTED) }
            }, main).build()
        focus = request
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { stop(); failed(MacReadAloudFailure.INTERRUPTED); return }
        job = scope.launch {
            var player: AudioTrack? = null
            var success = false
            try {
                val pcm = app.resources.openRawResource(resId).use { it.readBytes() }
                ensureActive()
                check(pcm.isNotEmpty() && pcm.size % 2 == 0)
                player = createStreamPlayer(playerSlot)
                var sampleFrames = 0L
                writeScaledPcm(player, pcm, ByteArray(READ_ALOUD_SCRATCH_BYTES),
                    currentOutFrames = { sampleFrames }, onWritten = { sampleFrames += it })
                flushStretchedPcm(player, currentOutFrames = { sampleFrames }, onWritten = { sampleFrames += it })
                awaitAudioDrain(player, sampleFrames)
                success = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Sample playback failure is handled by callback. */ }
            finally {
                player?.let { WatchAppAudio.closePlayhead(it); playerSlot.compareAndSet(it, null); runCatching { it.pause(); it.flush(); it.release() } }
                main.post { if (generation == id) { stop(); if (success) done() else failed(MacReadAloudFailure.UNAVAILABLE) } }
            }
        }
    }

    private suspend fun buildStreamPlayer(): AudioTrack {
        val format = AudioFormat.Builder().setSampleRate(24000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minBytes = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(READ_ALOUD_SCRATCH_BYTES)
        val bufferBytes = maxOf(READ_ALOUD_TRACK_BUFFER_BYTES, minBytes * 2)
        fun buildTrack(lowLatency: Boolean): AudioTrack {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (lowLatency) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            return builder.build()
        }
        val player = runCatching { buildTrack(lowLatency = true) }.getOrNull()?.takeIf { candidate ->
            candidate.state == AudioTrack.STATE_INITIALIZED || run {
                runCatching { candidate.release() }
                false
            }
        } ?: buildTrack(lowLatency = false)
        check(player.state == AudioTrack.STATE_INITIALIZED)
        player.setStartThresholdInFrames(1)
        applyTrackVolume(player)
        currentCoroutineContext().ensureActive()
        return player
    }

    private suspend fun startStreamPlayer(
        player: AudioTrack,
        playerSlot: AtomicReference<AudioTrack?>,
        startPaused: Boolean = false,
    ): AudioTrack {
        playerSlot.set(player)
        player.addOnRoutingChangedListener(android.media.AudioRouting.OnRoutingChangedListener {
            if (playerSlot.get() === player) applyTrackVolume(player)
        }, main)
        applyTrackVolume(player)
        currentCoroutineContext().ensureActive()
        if (startPaused) runCatching { player.pause() } else player.play()
        WatchAppAudio.openPlayhead(player, 24000, 1f, { player.playbackHeadPosition.toLong() and 0xffffffffL })
        return player
    }

    private suspend fun createStreamPlayer(playerSlot: AtomicReference<AudioTrack?>): AudioTrack =
        startStreamPlayer(buildStreamPlayer(), playerSlot)

    private suspend fun writeTrackBytes(
        player: AudioTrack,
        bytes: ByteArray,
        length: Int,
        waitWhilePaused: suspend () -> Boolean,
        onWritten: (Long) -> Unit,
        onFirstWrite: suspend () -> Unit = {},
    ) {
        if (length <= 0) return
        WatchAppAudio.playheadWritten(player, bytes, 0, length)
        var writtenAt = SystemClock.elapsedRealtime()
        var sent = 0
        var first = true
        while (sent < length) {
            currentCoroutineContext().ensureActive()
            val n = player.write(bytes, sent, length - sent, AudioTrack.WRITE_NON_BLOCKING)
            check(n >= 0)
            if (n == 0) {
                // A paused player accepts nothing; that is not a stall.
                if (waitWhilePaused()) writtenAt = SystemClock.elapsedRealtime()
                else {
                    check(SystemClock.elapsedRealtime() - writtenAt < 5000) { "Audio playback stalled" }
                    delay(20)
                }
            } else {
                sent += n
                writtenAt = SystemClock.elapsedRealtime()
                onWritten(n / 2L)
                if (first) {
                    first = false
                    onFirstWrite()
                }
            }
        }
    }

    private suspend fun writeScaledPcm(
        player: AudioTrack,
        pcm: ByteArray,
        scratch: ByteArray = ByteArray(READ_ALOUD_SCRATCH_BYTES),
        waitWhilePaused: suspend () -> Boolean = { false },
        frameMap: ReadAloudFrameMap? = null,
        currentOutFrames: () -> Long = { 0L },
        onWritten: (Long) -> Unit = {},
        onFirstWrite: suspend (Long) -> Unit = {},
    ) {
        var firstChunk = true
        val limiter = limiters.getOrPut(player) { ReadAloudLimiter() }
        val stretcher = stretchers.getOrPut(player) { ReadAloudTimeStretcher() }
        val sliceBytes = (scratch.size and 1.inv()).coerceAtLeast(2)
        var offset = 0
        while (offset < pcm.size) {
            currentCoroutineContext().ensureActive()
            val length = minOf(sliceBytes, pcm.size - offset)
            val limitedLen = limiter.process(pcm, offset, length, scratch, READ_ALOUD_LIMITER_VOLUME)
            offset += length
            val stretched = stretcher.process(scratch, 0, limitedLen, speed)
            if (stretched.length > 0) {
                val outStart = currentOutFrames()
                val outEnd = outStart + stretched.length / 2L
                frameMap?.recordStep(outStart, outEnd, stretched.srcStartFrame, stretched.srcEndFrame)
                writeTrackBytes(player, stretched.bytes, stretched.length, waitWhilePaused, onWritten) {
                    if (firstChunk) {
                        firstChunk = false
                        onFirstWrite(SystemClock.elapsedRealtime())
                    }
                }
            }
        }
    }

    private suspend fun flushStretchedPcm(
        player: AudioTrack,
        waitWhilePaused: suspend () -> Boolean = { false },
        frameMap: ReadAloudFrameMap? = null,
        currentOutFrames: () -> Long = { 0L },
        onWritten: (Long) -> Unit = {},
    ) {
        val stretcher = stretchers[player] ?: return
        val tail = stretcher.flush(speed)
        if (tail.length > 0) {
            val outStart = currentOutFrames()
            val outEnd = outStart + tail.length / 2L
            frameMap?.recordStep(outStart, outEnd, tail.srcStartFrame, tail.srcEndFrame)
            writeTrackBytes(player, tail.bytes, tail.length, waitWhilePaused, onWritten)
        }
    }

    private suspend fun awaitPlaybackStart(player: AudioTrack, queuedAt: Long, waitWhilePaused: suspend () -> Boolean = { false }) {
        var activeSince = queuedAt
        while (player.playbackHeadPosition == 0) {
            currentCoroutineContext().ensureActive()
            if (waitWhilePaused()) { activeSince = SystemClock.elapsedRealtime(); continue }
            check(SystemClock.elapsedRealtime() - activeSince < 3000) { "Audio did not start" }
            delay(10)
        }
    }

    private suspend fun awaitAudioDrain(player: AudioTrack, frames: Long, waitWhilePaused: suspend () -> Boolean = { false }) {
        var previous = -1L
        var progressAt = SystemClock.elapsedRealtime()
        while (true) {
            currentCoroutineContext().ensureActive()
            val played = player.playbackHeadPosition.toLong() and 0xffffffffL
            if (played >= frames) break
            if (waitWhilePaused()) { progressAt = SystemClock.elapsedRealtime(); continue }
            val now = SystemClock.elapsedRealtime()
            if (played != previous) { previous = played; progressAt = now }
            check(now - progressAt < 5000) { "Audio playback stalled" }
            delay(20)
        }
    }

    fun stop() {
        generation++
        session?.close(); session = null
        job?.cancel(); job = null
        playback?.get()?.let { WatchAppAudio.closePlayhead(it); runCatching { it.pause(); it.flush() } }; playback = null
        focus?.let { audio.abandonAudioFocusRequest(it) }; focus = null
        streamVolume.restore()
    }

    fun shutdown() { stop() /* Allow the bounded stop message to finish. No permanent worker is started. */ }

    private companion object {
        /** Two minutes of audio held ahead of the playhead; fetching resumes as it is played. */
        const val AHEAD_BYTES = 120L * 48000L
        /** About eight minutes in memory; older audio is dropped and fetched again on demand. */
        const val CACHE_BYTES = 24L * 1024L * 1024L
        /** A reading left paused this long ends, releasing audio focus and the media volume. */
        const val PAUSE_LIMIT_MS = 5L * 60_000L
        /** A reply still being written that sends nothing new for this long is treated as finished. */
        const val STREAM_WAIT_LIMIT_MS = 2L * 60_000L
    }
}
