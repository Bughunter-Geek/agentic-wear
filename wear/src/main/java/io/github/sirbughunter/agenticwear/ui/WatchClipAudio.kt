package io.github.sirbughunter.agenticwear.ui

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Sample rate of the sound track in Watch screen recordings: mono 16-bit, the read-aloud rate. */
internal const val CLIP_AUDIO_RATE = 24_000

/** Below this peak (about -60 dBFS) a clip counts as silent and gets no sound track. */
private const val CLIP_AUDIO_SILENT_PEAK = 33

/** Unplayed read-aloud audio a player can hold (its buffer is two seconds), kept so a recording that starts mid-reading has it. */
private const val PLAYHEAD_PREROLL_SECONDS = 4

/** Upper bound for one player's audio held during a recording: The full clip at double speed, with margin. */
private const val PLAYHEAD_CAPTURE_SECONDS = (WATCH_CAPTURE_MAX_DURATION_MS / 1000).toInt() * 2 + 10

/** Mono 16-bit samples and their rate from a PCM WAV file; stereo is averaged. Null for any other format. */
internal fun parseWavPcm16(bytes: ByteArray): Pair<ShortArray, Int>? {
    if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var pos = 12
    var channels = 0
    var rate = 0
    var bits = 0
    var format = 0
    while (pos + 8 <= bytes.size) {
        val id = String(bytes, pos, 4, Charsets.US_ASCII)
        val size = buf.getInt(pos + 4)
        val body = pos + 8
        if (size < 0 || body + size > bytes.size) return null
        if (id == "fmt " && size >= 16) {
            format = buf.getShort(body).toInt() and 0xffff
            channels = buf.getShort(body + 2).toInt() and 0xffff
            rate = buf.getInt(body + 4)
            bits = buf.getShort(body + 14).toInt() and 0xffff
        } else if (id == "data") {
            if (format != 1 || bits != 16 || channels !in 1..2 || rate <= 0) return null
            val frames = size / (2 * channels)
            val out = ShortArray(frames)
            for (i in 0 until frames) {
                val at = body + i * 2 * channels
                out[i] = if (channels == 1) buf.getShort(at) else ((buf.getShort(at) + buf.getShort(at + 2)) / 2).toShort()
            }
            return out to rate
        }
        pos = body + size + (size and 1)
    }
    return null
}

/** Linear-interpolation resampling of a whole sound; a two-tap average first when it more than halves the rate. */
internal fun resampleLinear(input: ShortArray, inRate: Int, outRate: Int): ShortArray {
    if (input.isEmpty() || inRate <= 0 || outRate <= 0) return ShortArray(0)
    if (inRate == outRate) return input.copyOf()
    val resampler = StreamResampler(inRate, outRate)
    return resampler.push(input, input.size)
}

/** Resamples a stream that arrives in chunks without clicks at the chunk edges. */
internal class StreamResampler(private val inRate: Int, private val outRate: Int) {
    private val step = inRate.toDouble() / outRate
    private val smooth = inRate >= outRate * 3 / 2
    private var previous = 0
    private var last = 0f
    private var started = false
    private var position = 0.0

    fun push(input: ShortArray, count: Int): ShortArray {
        if (count <= 0) return ShortArray(0)
        if (inRate == outRate) return input.copyOf(count)
        // ext[0] is the last sample of the previous chunk, so interpolation runs across the edge.
        val ext = FloatArray(count + 1)
        for (i in 0 until count) {
            val raw = input[i].toInt()
            ext[i + 1] = if (smooth) (raw + previous) / 2f else raw.toFloat()
            previous = raw
        }
        if (!started) {
            started = true
            last = ext[1]
        }
        ext[0] = last
        val out = ShortArray(((count - position) / step).toInt() + 2)
        var n = 0
        while (position < count && n < out.size) {
            val i = floor(position).toInt()
            val f = (position - i).toFloat()
            out[n++] = (ext[i] * (1f - f) + ext[i + 1] * f).roundToInt().coerceIn(-32768, 32767).toShort()
            position += step
        }
        position -= count
        last = ext[count]
        return if (n == out.size) out else out.copyOf(n)
    }
}

/** Mono 16-bit samples from interleaved little-endian PCM bytes, averaging channels. */
internal fun downmixPcm16(data: ByteArray, size: Int, channels: Int): ShortArray {
    val ch = channels.coerceAtLeast(1)
    val frames = size / (2 * ch)
    val out = ShortArray(frames)
    for (i in 0 until frames) {
        var sum = 0
        for (c in 0 until ch) {
            val at = (i * ch + c) * 2
            sum += ((data[at].toInt() and 0xff) or (data[at + 1].toInt() shl 8)).toShort().toInt()
        }
        out[i] = (sum / ch).toShort()
    }
    return out
}

/** A stretch of a player's frames [fromFrame, toFrame) that played without a stop, starting at [startNanos], at [speed]. */
internal data class PlayRun(val startNanos: Long, val fromFrame: Long, val toFrame: Long, val speed: Float)

/**
 * Turns polled playhead positions into the runs that actually played. A poll whose playhead did not move ends a run
 * (pause, underrun or the end), and a speed change starts a new one. Each run is anchored on a poll inside it, so a
 * reading that resumed between two polls lands where it played, not where the earlier poll was taken.
 */
internal fun playheadRuns(nanos: LongArray, heads: LongArray, speeds: FloatArray, count: Int, rate: Int): List<PlayRun> {
    val runs = ArrayList<PlayRun>()
    var j = 0
    while (j < count - 1) {
        if (heads[j + 1] <= heads[j]) { j++; continue }
        var k = j + 1
        while (k < count - 1 && heads[k + 1] > heads[k] && speeds[k + 1] == speeds[j + 1]) k++
        val speed = speeds[k].takeIf { it.isFinite() && it > 0f } ?: 1f
        val anchor = if (k - j >= 2) j + 1 else k
        val lead = ((heads[anchor] - heads[j]) * 1_000_000_000.0 / (rate * speed)).roundToLong()
        runs += PlayRun(nanos[anchor] - lead, heads[j], heads[k], speed)
        j = k
    }
    return runs
}

/**
 * Plays [source] at [speed] without changing its pitch, as the read-aloud player does: waveform-similarity
 * overlap-add with 20 ms Hann grains. Each grain is taken near its ideal place where it best continues the
 * previous one, which keeps voiced speech free of the warble of plain overlap-add.
 */
internal fun stretchSpeech(source: ShortArray, speed: Float, rate: Int = CLIP_AUDIO_RATE): ShortArray {
    if (source.isEmpty()) return ShortArray(0)
    if (!speed.isFinite() || abs(speed - 1f) < 0.01f) return source.copyOf()
    val grain = (rate / 50).coerceAtLeast(32) and 1.inv()
    val hop = grain / 2
    val tolerance = rate / 200
    val outLength = (source.size / speed).roundToInt().coerceAtLeast(1)
    val window = FloatArray(grain) { (0.5 - 0.5 * cos(2.0 * PI * it / grain)).toFloat() }
    val mix = FloatArray(outLength + grain)
    fun at(i: Int): Float = if (i in source.indices) source[i].toFloat() else 0f
    var previous = 0
    var k = 0
    while (k * hop < outLength) {
        val ideal = (k * hop * speed).roundToInt()
        var chosen = ideal
        if (k > 0) {
            val natural = previous + hop
            var best = Double.NEGATIVE_INFINITY
            var delta = -tolerance
            while (delta <= tolerance) {
                val candidate = ideal + delta
                var score = 0.0
                var i = 0
                while (i < hop) {
                    score += at(natural + i) * at(candidate + i)
                    i += 4
                }
                if (score > best) { best = score; chosen = candidate }
                delta += 2
            }
        }
        val outAt = k * hop
        for (i in 0 until grain) mix[outAt + i] += at(chosen + i) * window[i]
        previous = chosen
        k++
    }
    return ShortArray(outLength) { mix[it].roundToInt().coerceIn(-32768, 32767).toShort() }
}

/** Sound the app is about to play, so a recording can mix it; [samples] is read only when a recording needs it. */
internal class LoopSound(val samples: () -> ShortArray?, val gain: Float, val startNanos: Long) {
    var endNanos = Long.MAX_VALUE
}

/** A player's frames as written, with its playhead polled during a recording. */
internal class PlayheadStream(val rate: Int, @Volatile var speed: Float, val head: () -> Long) {
    private var frames = ShortArray(rate)
    private var first = 0
    var base = 0L
    var size = 0
    var closed = false
    var lastHead = 0L
    var pollCount = 0
    var pollNanos = LongArray(64)
    var pollHeads = LongArray(64)
    var pollSpeeds = FloatArray(64)

    /** Appends written frames, keeping at most [keepSeconds] of them (and always the whole new chunk). */
    fun append(pcm: ByteArray, offset: Int, length: Int, keepSeconds: Int) {
        val count = length / 2
        if (count <= 0) return
        val drop = (size + count - keepSeconds * rate).coerceIn(0, size)
        first = (first + drop) % frames.size
        size -= drop
        base += drop
        if (size + count > frames.size) {
            frames = copyFrames(maxOf(size + count, frames.size * 2))
            first = 0
        }
        var dest = (first + size) % frames.size
        for (i in 0 until count) {
            val at = offset + i * 2
            frames[dest++] = ((pcm[at].toInt() and 0xff) or (pcm[at + 1].toInt() shl 8)).toShort()
            if (dest == frames.size) dest = 0
        }
        size += count
    }

    fun copyFrames(): ShortArray = copyFrames(size)

    private fun copyFrames(capacity: Int): ShortArray {
        val result = ShortArray(capacity)
        val leading = minOf(size, frames.size - first)
        frames.copyInto(result, 0, first, first + leading)
        frames.copyInto(result, leading, 0, size - leading)
        return result
    }

    fun poll(nowNanos: Long) {
        if (closed) return
        val position = runCatching(head).getOrNull() ?: return
        // A playhead never moves back or past what was written; anything else is a player being torn down.
        if (position < lastHead || position > base + size + rate) return
        lastHead = position
        if (pollCount == pollNanos.size) {
            pollNanos = pollNanos.copyOf(pollCount * 2)
            pollHeads = pollHeads.copyOf(pollCount * 2)
            pollSpeeds = pollSpeeds.copyOf(pollCount * 2)
        }
        pollNanos[pollCount] = nowNanos
        pollHeads[pollCount] = position
        pollSpeeds[pollCount] = speed
        pollCount++
    }

    fun resetPolls() { pollCount = 0 }
}

/** One recording's sound: a timeline that the app's sounds are mixed into while they play. */
internal class ClipAudioCapture internal constructor(val startNanos: Long, private val maxSamples: Int) {
    private var timeline: ShortArray? = null
    internal val streams = ArrayList<PlayheadStream>()
    internal val loops = ArrayList<LoopSound>()
    private var liveResampler: StreamResampler? = null
    private var liveRate = 0
    private var liveCursor = Long.MIN_VALUE

    fun index(nanos: Long): Long = ((nanos - startNanos).toDouble() * CLIP_AUDIO_RATE / 1_000_000_000.0).roundToLong()

    fun mix(at: Long, samples: ShortArray, gain: Float = 1f, from: Int = 0, count: Int = samples.size - from) {
        if (count <= 0 || gain <= 0f) return
        val line = timeline ?: ShortArray(maxSamples).also { timeline = it }
        val first = maxOf(0L, -at).coerceAtMost(count.toLong()).toInt()
        val last = minOf(count.toLong(), line.size - at).toInt()
        for (i in first until last) {
            val target = (at + i).toInt()
            line[target] = (line[target] + samples[from + i] * gain).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Live-call playback arrives in real time; chunks continue one another unless the stream paused or drifted. */
    fun mixLive(data: ByteArray, rate: Int, channels: Int, nowNanos: Long) {
        if (rate <= 0) return
        if (liveRate != rate || liveResampler == null) {
            liveResampler = StreamResampler(rate, CLIP_AUDIO_RATE)
            liveRate = rate
            liveCursor = Long.MIN_VALUE
        }
        val mono = downmixPcm16(data, data.size, channels)
        val samples = checkNotNull(liveResampler).push(mono, mono.size)
        if (samples.isEmpty()) return
        val expected = index(nowNanos) - samples.size
        if (liveCursor == Long.MIN_VALUE || abs(liveCursor - expected) > CLIP_AUDIO_RATE / 12) liveCursor = expected
        mix(liveCursor, samples)
        liveCursor += samples.size
    }

    internal fun result(fromNanos: Long, durationUs: Long): ShortArray? {
        val line = timeline ?: return null
        val from = index(fromNanos).coerceIn(0L, line.size.toLong()).toInt()
        val length = (durationUs * CLIP_AUDIO_RATE / 1_000_000L).coerceIn(0L, (line.size - from).toLong()).toInt()
        if (length <= 0) return null
        var peak = 0
        for (i in from until from + length) peak = maxOf(peak, abs(line[i].toInt()))
        return if (peak < CLIP_AUDIO_SILENT_PEAK) null else line.copyOfRange(from, from + length)
    }
}

/**
 * The sounds the Watch app plays (read-aloud, live calls, message sounds and the calling tone), offered to a screen
 * recording while one runs. Outside a recording every entry point returns at once, except that a read-aloud player
 * keeps its last few seconds so a recording started mid-reading still has the audio it already queued.
 */
internal object WatchAppAudio {
    private val lock = Any()
    @Volatile private var active: ClipAudioCapture? = null
    private val playheads = HashMap<Any, PlayheadStream>()
    private val loops = HashMap<Any, LoopSound>()
    private val sounds = HashMap<Int, ShortArray?>()

    fun beginCapture(nowNanos: Long = System.nanoTime(), maxDurationMs: Long = WATCH_CAPTURE_MAX_DURATION_MS): ClipAudioCapture = synchronized(lock) {
        val capture = ClipAudioCapture(nowNanos, ((maxDurationMs + 3_000L) * CLIP_AUDIO_RATE / 1000L).toInt())
        playheads.values.forEach { it.resetPolls(); it.poll(nowNanos); capture.streams += it }
        loops.values.forEach { capture.loops += it }
        active = capture
        capture
    }

    fun cancelCapture(capture: ClipAudioCapture) {
        synchronized(lock) {
            if (active === capture) active = null
        }
    }

    /**
     * Ends [capture] and returns its sound from [videoStartNanos] for [durationUs], or null when nothing audible
     * played. Rendering runs after the lock is released, so a live call's audio thread is never held up.
     */
    fun finishCapture(capture: ClipAudioCapture, nowNanos: Long, videoStartNanos: Long, durationUs: Long): ShortArray? {
        class Snapshot(val rate: Int, val base: Long, val frames: ShortArray, val runs: List<PlayRun>)
        val snapshots = ArrayList<Snapshot>()
        val loopSnapshots = ArrayList<LoopSound>()
        synchronized(lock) {
            if (active === capture) active = null
            for (stream in capture.streams) {
                stream.poll(nowNanos)
                val runs = playheadRuns(stream.pollNanos, stream.pollHeads, stream.pollSpeeds, stream.pollCount, stream.rate)
                if (runs.isNotEmpty()) snapshots += Snapshot(stream.rate, stream.base, stream.copyFrames(), runs)
                stream.resetPolls()
            }
            loopSnapshots += capture.loops
        }
        for (shot in snapshots) {
            for (run in shot.runs) {
                val from = maxOf(run.fromFrame, shot.base)
                val to = minOf(run.toFrame, shot.base + shot.frames.size)
                if (to <= from) continue
                var piece = shot.frames.copyOfRange((from - shot.base).toInt(), (to - shot.base).toInt())
                if (shot.rate != CLIP_AUDIO_RATE) piece = resampleLinear(piece, shot.rate, CLIP_AUDIO_RATE)
                piece = stretchSpeech(piece, run.speed)
                val skippedNanos = ((from - run.fromFrame) * 1_000_000_000.0 / (shot.rate * run.speed)).roundToLong()
                capture.mix(capture.index(run.startNanos + skippedNanos), piece)
            }
        }
        for (loop in loopSnapshots) {
            val start = maxOf(loop.startNanos, capture.startNanos)
            val end = minOf(loop.endNanos, nowNanos)
            if (end <= start) continue
            val samples = loop.samples()?.takeIf { it.isNotEmpty() } ?: continue
            val loopAt = capture.index(loop.startNanos)
            val first = capture.index(start)
            val count = (capture.index(end) - first).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val piece = ShortArray(count) { samples[Math.floorMod(first + it - loopAt, samples.size.toLong()).toInt()] }
            capture.mix(first, piece, loop.gain)
        }
        return capture.result(videoStartNanos, durationUs)
    }

    /** A player that plays [rate] Hz mono 16-bit audio at [speed]; [head] reads its playhead in frames. */
    fun openPlayhead(key: Any, rate: Int, speed: Float, head: () -> Long, nowNanos: Long = System.nanoTime()) {
        synchronized(lock) {
            val stream = PlayheadStream(rate, speed, head)
            playheads.put(key, stream)?.closed = true
            active?.let { capture ->
                stream.poll(nowNanos)
                capture.streams += stream
            }
        }
    }

    fun playheadWritten(key: Any, pcm: ByteArray, offset: Int = 0, length: Int = pcm.size) {
        synchronized(lock) {
            val stream = playheads[key] ?: return
            stream.append(pcm, offset, length, if (active != null) PLAYHEAD_CAPTURE_SECONDS else PLAYHEAD_PREROLL_SECONDS)
        }
    }

    fun playheadSpeed(key: Any, speed: Float) { synchronized(lock) { playheads[key]?.speed = speed } }

    /** Call before the player is paused for good, flushed or released, so its last position is still readable. */
    fun closePlayhead(key: Any, nowNanos: Long = System.nanoTime()) {
        synchronized(lock) {
            val stream = playheads.remove(key) ?: return
            if (active != null) stream.poll(nowNanos)
            stream.closed = true
        }
    }

    /** The recorder calls this a few times a second while it records. */
    fun pollPlayheads(nowNanos: Long = System.nanoTime()) {
        if (active == null) return
        synchronized(lock) { if (active != null) playheads.values.forEach { it.poll(nowNanos) } }
    }

    /** Live-call audio as the call library hands it to the speaker, before the app's playback boost. */
    fun livePlayback(data: ByteArray, rate: Int, channels: Int, nowNanos: Long = System.nanoTime()) {
        if (active == null) return
        synchronized(lock) { active?.mixLive(data, rate, channels, nowNanos) }
    }

    /** A short sound that starts now. */
    fun oneShot(gain: Float, nowNanos: Long = System.nanoTime(), samples: () -> ShortArray?) {
        if (active == null) return
        val sound = samples() ?: return
        synchronized(lock) { active?.let { it.mix(it.index(nowNanos), sound, gain) } }
    }

    /** A sound that repeats from now until [loopStop]; it is tracked outside recordings too, since one can start mid-loop. */
    fun loopStart(key: Any, gain: Float, nowNanos: Long = System.nanoTime(), samples: () -> ShortArray?) {
        synchronized(lock) {
            val loop = LoopSound(samples, gain, nowNanos)
            loops.put(key, loop)?.endNanos = nowNanos
            active?.loops?.add(loop)
        }
    }

    fun loopStop(key: Any, nowNanos: Long = System.nanoTime()) {
        synchronized(lock) {
            loops.remove(key)?.endNanos = nowNanos
        }
    }

    /** A bundled WAV sound at the clip rate, decoded once. */
    fun rawSound(context: Context, resId: Int): ShortArray? = synchronized(lock) {
        if (resId in sounds) return sounds[resId]
        val decoded = runCatching {
            context.resources.openRawResource(resId).use { it.readBytes() }
        }.getOrNull()?.let(::parseWavPcm16)?.let { (samples, rate) -> resampleLinear(samples, rate, CLIP_AUDIO_RATE) }
        sounds[resId] = decoded
        decoded
    }
}
