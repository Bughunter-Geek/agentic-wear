package io.github.sirbughunter.agenticwear.voice

/** Internal transport/TTS bound, not a navigation unit or a limit on reply length. */
internal const val READ_ALOUD_TEXT_CHARS = 480

/** Lazy slices of already formatted speech. No suffix copies, truncation or surrogate splitting. */
internal fun readAloudTextChunks(text: String): Sequence<String> = sequence {
    var start = 0
    while (start < text.length) {
        var end = start + minOf(READ_ALOUD_TEXT_CHARS, text.length - start)
        if (end < text.length) {
            var boundary = end
            while (boundary > start && text[boundary - 1] != ' ') boundary--
            if (boundary > start && text.substring(start, boundary).isNotBlank()) end = boundary
            else if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        }
        yield(text.substring(start, end))
        start = end
    }
}
