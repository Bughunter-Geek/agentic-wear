package io.github.sirbughunter.agenticwear.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Streaming pitch-preserving time-stretcher for 24 kHz mono PCM16 speech using WSOLA
 * (20 ms Hann grains, 10 ms hop, ±5 ms waveform-similarity search).
 * Speed changes apply immediately per chunk without re-fetching audio or resetting AudioTrack.
 */
internal class ReadAloudTimeStretcher(sampleRate: Int = 24000) {
    internal data class StretchedChunk(
        val bytes: ByteArray,
        val length: Int,
        val srcStartFrame: Long,
        val srcEndFrame: Long,
    )

    private val grain = (sampleRate / 50).coerceAtLeast(32) and 1.inv()
    private val hop = grain / 2
    private val tolerance = sampleRate / 200
    private val window = FloatArray(grain) { (0.5 - 0.5 * cos(2.0 * PI * it / grain)).toFloat() }

    private var inBuf = ShortArray(4096)
    private var inSize = 0
    private var inCursor = 0.0
    private var prevNatural = ShortArray(hop)
    private var overlap = FloatArray(hop)
    private var hasPrevious = false

    private var outScratch = ByteArray(16384)
    private var totalFedFrames = 0L
    private var reportedSrcFrames = 0L
    private var absCursor = 0.0

    fun process(pcm: ByteArray, offset: Int, length: Int, speed: Float): StretchedChunk {
        require(offset >= 0 && length >= 0 && offset + length <= pcm.size) { "Invalid PCM slice" }
        val newSamples = length / 2
        if (newSamples > 0) {
            ensureInputCapacity(inSize + newSamples)
            var src = offset
            for (i in 0 until newSamples) {
                inBuf[inSize + i] = ((pcm[src + 1].toInt() shl 8) or (pcm[src].toInt() and 0xff)).toShort()
                src += 2
            }
            inSize += newSamples
            totalFedFrames += newSamples
        }

        val safeSpeed = if (speed.isFinite()) speed.coerceIn(0.5f, 3.0f) else 1.0f
        val startSrc = reportedSrcFrames
        var outBytes = 0

        while (inCursor.roundToInt() + tolerance + grain <= inSize) {
            val ideal = inCursor.roundToInt()
            val chosen = if (!hasPrevious || abs(safeSpeed - 1.0f) < 0.01f) {
                ideal.coerceIn(0, inSize - grain)
            } else {
                bestMatch(ideal, minDelta = maxOf(-tolerance, -ideal), maxDelta = minOf(tolerance, inSize - grain - ideal))
            }
            outBytes = ensureOutputCapacity(outBytes + hop * 2)
            emitHop(chosen, outBytes)
            outBytes += hop * 2
            val step = hop.toDouble() * safeSpeed.toDouble()
            inCursor += step
            absCursor += step
        }

        val keepFrom = (inCursor.roundToInt() - tolerance).coerceAtLeast(0)
        if (keepFrom >= 2048 && keepFrom <= inSize) {
            val remain = inSize - keepFrom
            inBuf.copyInto(inBuf, destinationOffset = 0, startIndex = keepFrom, endIndex = inSize)
            inSize = remain
            inCursor -= keepFrom
        }

        val endSrc = absCursor.roundToLong().coerceIn(startSrc, totalFedFrames)
        reportedSrcFrames = endSrc
        return StretchedChunk(outScratch, outBytes, startSrc, endSrc)
    }

    fun flush(speed: Float): StretchedChunk {
        val safeSpeed = if (speed.isFinite()) speed.coerceIn(0.5f, 3.0f) else 1.0f
        val startSrc = reportedSrcFrames
        var outBytes = 0

        while (inCursor.roundToInt() < inSize) {
            val ideal = inCursor.roundToInt()
            val chosen = if (!hasPrevious || abs(safeSpeed - 1.0f) < 0.01f) {
                ideal.coerceIn(0, maxOf(0, inSize - 1))
            } else {
                bestMatchTail(ideal)
            }
            outBytes = ensureOutputCapacity(outBytes + hop * 2)
            emitHop(chosen, outBytes)
            outBytes += hop * 2
            val step = hop.toDouble() * safeSpeed.toDouble()
            inCursor += step
            absCursor += step
        }

        if (hasPrevious) {
            outBytes = ensureOutputCapacity(outBytes + hop * 2)
            for (i in 0 until hop) {
                val sample = overlap[i].roundToInt().coerceIn(-32767, 32767)
                outScratch[outBytes + 2 * i] = (sample and 0xff).toByte()
                outScratch[outBytes + 2 * i + 1] = ((sample shr 8) and 0xff).toByte()
            }
            outBytes += hop * 2
        }

        inSize = 0
        inCursor = 0.0
        overlap.fill(0f)
        hasPrevious = false
        val endSrc = totalFedFrames.coerceAtLeast(startSrc)
        reportedSrcFrames = endSrc
        return StretchedChunk(outScratch, outBytes, startSrc, endSrc)
    }

    private fun bestMatch(ideal: Int, minDelta: Int, maxDelta: Int): Int {
        var chosen = ideal.coerceIn(0, inSize - grain)
        var best = Double.NEGATIVE_INFINITY
        var delta = minDelta
        while (delta <= maxDelta) {
            val candidate = ideal + delta
            var score = 0.0
            var i = 0
            while (i < hop) {
                score += prevNatural[i].toDouble() * inBuf[candidate + i].toDouble()
                i += 4
            }
            if (score > best) {
                best = score
                chosen = candidate
            }
            delta += 2
        }
        return chosen
    }

    private fun bestMatchTail(ideal: Int): Int {
        val minD = maxOf(-tolerance, -ideal)
        val maxD = minOf(tolerance, inSize - 1 - ideal)
        if (minD > maxD) return ideal.coerceIn(0, maxOf(0, inSize - 1))
        var chosen = ideal.coerceIn(0, inSize - 1)
        var best = Double.NEGATIVE_INFINITY
        var delta = minD
        while (delta <= maxD) {
            val candidate = ideal + delta
            var score = 0.0
            var i = 0
            while (i < hop) {
                val s = if (candidate + i < inSize) inBuf[candidate + i].toDouble() else 0.0
                score += prevNatural[i].toDouble() * s
                i += 4
            }
            if (score > best) {
                best = score
                chosen = candidate
            }
            delta += 2
        }
        return chosen
    }

    private fun emitHop(chosen: Int, outOffset: Int) {
        for (i in 0 until hop) {
            val idx = chosen + i
            val s = if (idx in 0 until inSize) inBuf[idx].toFloat() else 0f
            val mixed = (overlap[i] + s * window[i]).roundToInt().coerceIn(-32767, 32767)
            outScratch[outOffset + 2 * i] = (mixed and 0xff).toByte()
            outScratch[outOffset + 2 * i + 1] = ((mixed shr 8) and 0xff).toByte()
        }
        for (i in 0 until hop) {
            val idx = chosen + hop + i
            val raw = if (idx in 0 until inSize) inBuf[idx] else 0
            prevNatural[i] = raw
            overlap[i] = raw.toFloat() * window[hop + i]
        }
        hasPrevious = true
    }

    private fun ensureInputCapacity(needed: Int) {
        if (needed <= inBuf.size) return
        inBuf = inBuf.copyOf(maxOf(needed, inBuf.size * 2))
    }

    private fun ensureOutputCapacity(needed: Int): Int {
        if (needed > outScratch.size) {
            outScratch = outScratch.copyOf(maxOf(needed, outScratch.size * 2))
        }
        return needed - hop * 2
    }
}

/** Maps played output frames of an AudioTrack back to (sentenceIndex, positionMsInSentence) across live speed changes. */
internal class ReadAloudFrameMap(private val sampleRate: Int = 24000) {
    private data class SentenceMark(val sentence: Int, val globalSrcFrame: Long)
    private data class StretchStep(val outStart: Long, val outEnd: Long, val srcStart: Long, val srcEnd: Long)

    private val lock = Any()
    private val marks = ArrayList<SentenceMark>(8)
    private val steps = ArrayList<StretchStep>(64)

    fun markSentenceStart(sentence: Int, globalSrcFrame: Long) = synchronized(lock) {
        if (marks.lastOrNull()?.sentence != sentence) {
            marks += SentenceMark(sentence, globalSrcFrame)
        }
    }

    fun recordStep(outStart: Long, outEnd: Long, srcStart: Long, srcEnd: Long) = synchronized(lock) {
        if (outEnd > outStart) {
            steps += StretchStep(outStart, outEnd, srcStart, srcEnd)
        }
    }

    fun positionAt(outHead: Long, fallbackSentence: Int): Pair<Int, Long> = synchronized(lock) {
        if (marks.isEmpty()) return fallbackSentence to 0L
        val globalSrc = when {
            steps.isEmpty() -> 0L
            outHead <= steps.first().outStart -> steps.first().srcStart
            outHead >= steps.last().outEnd -> steps.last().srcEnd
            else -> {
                var lo = 0
                var hi = steps.lastIndex
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (outHead >= steps[mid].outEnd) lo = mid + 1 else hi = mid
                }
                val s = steps[lo]
                val spanOut = (s.outEnd - s.outStart).coerceAtLeast(1L)
                val frac = ((outHead - s.outStart).toDouble() / spanOut).coerceIn(0.0, 1.0)
                s.srcStart + ((s.srcEnd - s.srcStart) * frac).roundToLong()
            }
        }
        val active = marks.lastOrNull { it.globalSrcFrame <= globalSrc } ?: marks.first()
        val posMs = ((globalSrc - active.globalSrcFrame).coerceAtLeast(0L) * 1000L) / sampleRate
        active.sentence to posMs
    }
}
