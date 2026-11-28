package io.github.sirbughunter.agenticwear.ui

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private class EncodedSample(val data: ByteArray, val ptsUs: Long, val flags: Int)

/** Mono AAC-LC at 48 kbit/s: clear speech for about 360 KB in a one-minute clip. */
private fun encodeClipAac(pcm: ShortArray, rate: Int): Pair<MediaFormat, List<EncodedSample>> {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    val samples = ArrayList<EncodedSample>()
    var outputFormat: MediaFormat? = null
    try {
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val info = MediaCodec.BufferInfo()
        val startedAt = SystemClock.elapsedRealtime()
        var read = 0
        var inputDone = false
        while (true) {
            check(SystemClock.elapsedRealtime() - startedAt < 8_000L) { "Clip sound encoding stalled" }
            if (!inputDone) {
                val index = encoder.dequeueInputBuffer(10_000L)
                if (index >= 0) {
                    val buffer = checkNotNull(encoder.getInputBuffer(index))
                    buffer.clear()
                    val count = minOf(pcm.size - read, buffer.remaining() / 2)
                    val ptsUs = read * 1_000_000L / rate
                    if (count <= 0) {
                        encoder.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, read, count)
                        encoder.queueInputBuffer(index, 0, count * 2, ptsUs, 0)
                        read += count
                    }
                }
            }
            val index = encoder.dequeueOutputBuffer(info, 10_000L)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = encoder.outputFormat
            } else if (index >= 0) {
                val buffer = encoder.getOutputBuffer(index)
                if (buffer != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(bytes)
                    samples += EncodedSample(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
                }
                encoder.releaseOutputBuffer(index, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
    } finally {
        runCatching { encoder.stop() }
        runCatching { encoder.release() }
    }
    return checkNotNull(outputFormat) { "Clip sound encoder gave no format" } to samples
}

/** Specify how long the last picture should be displayed in an MP4 track. */
internal fun finishClipVideoTrack(muxer: MediaMuxer, track: Int, endUs: Long) {
    val end = MediaCodec.BufferInfo().apply { set(0, 0, endUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
    muxer.writeSampleData(track, ByteBuffer.allocate(0), end)
}

/** Writes [output]: the video track of [video] with [pcm] as its sound track, interleaved by time. */
internal fun muxClipWithSound(video: File, pcm: ShortArray, rate: Int, output: File) {
    val (audioFormat, audio) = encodeClipAac(pcm, rate)
    val extractor = MediaExtractor()
    var muxer: MediaMuxer? = null
    try {
        extractor.setDataSource(video.absolutePath)
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        extractor.selectTrack(track)
        val videoFormat = extractor.getTrackFormat(track)
        val mx = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = mx
        val videoTrack = mx.addTrack(videoFormat)
        val audioTrack = mx.addTrack(audioFormat)
        mx.start()
        val capacity = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val buffer = ByteBuffer.allocate(maxOf(capacity, 512 * 1024))
        val info = MediaCodec.BufferInfo()
        var next = 0
        fun writeAudioUntil(ptsUs: Long) {
            while (next < audio.size && audio[next].ptsUs <= ptsUs) {
                val sample = audio[next++]
                info.set(0, sample.data.size, sample.ptsUs, sample.flags)
                mx.writeSampleData(audioTrack, ByteBuffer.wrap(sample.data), info)
            }
        }
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val ptsUs = extractor.sampleTime
            writeAudioUntil(ptsUs)
            val keyFrame = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
            info.set(0, size, ptsUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            mx.writeSampleData(videoTrack, buffer, info)
            extractor.advance()
        }
        if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
            finishClipVideoTrack(mx, videoTrack, videoFormat.getLong(MediaFormat.KEY_DURATION))
        }
        writeAudioUntil(Long.MAX_VALUE)
        mx.stop()
    } finally {
        runCatching { muxer?.release() }
        runCatching { extractor.release() }
    }
}
