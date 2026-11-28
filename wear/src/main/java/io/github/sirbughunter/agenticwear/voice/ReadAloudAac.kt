package io.github.sirbughunter.agenticwear.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock

/** Trims encoder priming delay and trailing padding in one pre-sized buffer without intermediate copies. */
internal class PcmTrimWriter(private val skipBytes: Int, private val expectedBytes: Int) {
    private val output = ByteArray(expectedBytes)
    private var skipped = 0
    private var written = 0
    private var totalBytes = 0L

    fun write(source: ByteArray, offset: Int, length: Int) {
        require(length >= 0 && offset >= 0 && offset + length <= source.size)
        totalBytes += length
        require(totalBytes <= expectedBytes.toLong() + 16384L) { "AAC output exceeds expected PCM size" }
        if (length == 0) return
        var src = offset
        var remaining = length
        if (skipped < skipBytes) {
            val drop = minOf(remaining, skipBytes - skipped)
            skipped += drop
            src += drop
            remaining -= drop
        }
        if (remaining > 0 && written < expectedBytes) {
            val take = minOf(remaining, expectedBytes - written)
            source.copyInto(output, written, src, src + take)
            written += take
        }
    }

    fun finish(paddingBytes: Int): ByteArray {
        require(totalBytes == expectedBytes.toLong() + skipBytes + paddingBytes) { "AAC frame count differs from declared PCM" }
        require(written == expectedBytes) { "AAC output missing PCM samples" }
        return output
    }
}

/** Decode one independent bounded transport packet; sentence offsets remain in original PCM bytes. */
internal fun decodeReadAloudAac(encoded: ByteArray, expectedBytes: Int): ByteArray {
    require(encoded.isNotEmpty() && encoded.size <= 192000)
    require(expectedBytes in 2..READ_ALOUD_PACKET_PCM_BYTES && expectedBytes % 2 == 0)
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(object : MediaDataSource() {
            override fun getSize(): Long = encoded.size.toLong()
            override fun close() {}
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position < 0 || position >= encoded.size) return -1
                val count = minOf(size, encoded.size - position.toInt())
                encoded.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                return count
            }
        })
        require(extractor.trackCount == 1)
        val format = extractor.getTrackFormat(0)
        require(format.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm")
        require(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 24000 && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
        val delay = if (format.containsKey(MediaFormat.KEY_ENCODER_DELAY)) format.getInteger(MediaFormat.KEY_ENCODER_DELAY) else 0
        val padding = if (format.containsKey(MediaFormat.KEY_ENCODER_PADDING)) format.getInteger(MediaFormat.KEY_ENCODER_PADDING) else 0
        require(delay in 0..4096 && padding in 0..4096)
        // Own the trim explicitly: never let decoder-specific trimming apply it a second time.
        format.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
        format.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        extractor.selectTrack(0)
        val decoder = MediaCodec.createDecoderByType("audio/mp4a-latm").also { codec = it }
        decoder.configure(format, null, null, 0)
        decoder.start()
        val writer = PcmTrimWriter(delay * 2, expectedBytes)
        var copyScratch = ByteArray(4096)
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + 5000
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            check(SystemClock.elapsedRealtime() < deadline) { "AAC decode timed out" }
            var progressed = false
            while (!inputDone) {
                val input = decoder.dequeueInputBuffer(0L)
                if (input < 0) break
                progressed = true
                val buffer = checkNotNull(decoder.getInputBuffer(input))
                val n = extractor.readSampleData(buffer, 0)
                if (n < 0) {
                    decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    decoder.queueInputBuffer(input, 0, n, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            while (!outputDone) {
                val output = decoder.dequeueOutputBuffer(info, if (progressed) 0L else 2_000L)
                if (output == MediaCodec.INFO_TRY_AGAIN_LATER) break
                progressed = true
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val decoded = decoder.outputFormat
                    require(decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 24000 && decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
                    require(!decoded.containsKey(MediaFormat.KEY_PCM_ENCODING) || decoded.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                } else if (output >= 0) {
                    try {
                        require(info.size >= 0)
                        if (info.size > 0) {
                            val buffer = checkNotNull(decoder.getOutputBuffer(output))
                            if (info.size > copyScratch.size) copyScratch = ByteArray(info.size)
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            buffer.get(copyScratch, 0, info.size)
                            writer.write(copyScratch, 0, info.size)
                        }
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { decoder.releaseOutputBuffer(output, false) }
                }
            }
        }
        return writer.finish(padding * 2)
    } finally {
        codec?.let { runCatching { it.stop() }; it.release() }
        extractor.release()
    }
}
