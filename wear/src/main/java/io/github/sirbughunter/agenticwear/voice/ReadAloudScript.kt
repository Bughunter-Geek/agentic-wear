package io.github.sirbughunter.agenticwear.voice

/** One sentence of a reply: [start, end) in the text as it is shown, and the words that are spoken for it. */
internal data class ReadAloudSentence(val start: Int, val end: Int, val spoken: String, val paragraph: Int)

/**
 * A reply as the sentences it is read in. Sentences are where reading can start and where
 * skipping lands; they are never shown as parts.
 */
internal data class ReadAloudScript(val sentences: List<ReadAloudSentence>) {
    val size: Int get() = sentences.size
    val texts: List<String> get() = sentences.map { it.spoken }

    /** The sentence at [offset] of the shown text; between two sentences the later one. */
    fun sentenceAt(offset: Int): Int {
        if (sentences.isEmpty()) return -1
        val index = sentences.indexOfFirst { offset < it.end }
        return if (index < 0) sentences.lastIndex else index
    }
}

/** Where a reading is. [durationsMs] holds the exact length of every sentence whose audio has fully arrived. */
internal data class ReadAloudProgress(
    val sentence: Int,
    val positionMs: Long,
    val waiting: Boolean,
    val paused: Boolean,
    val durationsMs: List<Long?>,
    val startupMs: Long? = null,
    val watchVoice: Boolean = false,
)

/** Each sentence is one bounded Mac synthesis, so it stays under [READ_ALOUD_TEXT_CHARS]. */
internal const val READ_ALOUD_SENTENCE_CHARS = 400

/** Length of a sentence before its audio exists, measured on the Paradee voice at normal speed. */
internal fun estimatedSpeechMs(spoken: String): Long = 800L + 54L * spoken.length

internal fun ReadAloudScript.durationMs(index: Int, progress: ReadAloudProgress?): Long =
    progress?.durationsMs?.getOrNull(index) ?: estimatedSpeechMs(sentences[index].spoken)

internal fun ReadAloudScript.offsetMs(index: Int, progress: ReadAloudProgress?): Long =
    (0 until index.coerceIn(0, size)).sumOf { durationMs(it, progress) }

internal fun ReadAloudScript.totalMs(progress: ReadAloudProgress?): Long = offsetMs(size, progress)

internal fun ReadAloudScript.positionMs(progress: ReadAloudProgress?): Long {
    val index = progress?.sentence?.takeIf { it in sentences.indices } ?: return 0L
    return offsetMs(index, progress) + progress.positionMs.coerceIn(0L, durationMs(index, progress))
}

/** The sentence playing at [ms] on the timeline; skipping always lands on a sentence start. */
internal fun ReadAloudScript.sentenceAtMs(ms: Long, progress: ReadAloudProgress?): Int {
    var end = 0L
    for (index in sentences.indices) {
        end += durationMs(index, progress)
        if (ms < end) return index
    }
    return sentences.lastIndex
}

/** The total is exact only once every sentence has arrived; until then it is shown as an estimate. */
internal fun ReadAloudScript.isExact(progress: ReadAloudProgress?): Boolean =
    progress != null && !progress.watchVoice && sentences.indices.all { progress.durationsMs.getOrNull(it) != null }

internal fun readAloudClock(ms: Long): String {
    val seconds = ((ms.coerceAtLeast(0L) + 500L) / 1000L)
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

/** First sentence index of each paragraph in the script. */
internal fun ReadAloudScript.paragraphStarts(): List<Int> {
    if (sentences.isEmpty()) return emptyList()
    val starts = ArrayList<Int>(4)
    var lastParagraph = Int.MIN_VALUE
    sentences.forEachIndexed { index, sentence ->
        if (sentence.paragraph != lastParagraph) {
            starts += index
            lastParagraph = sentence.paragraph
        }
    }
    return starts
}

/** 1-based paragraph number containing [sentenceIndex]. */
internal fun ReadAloudScript.paragraphNumber(sentenceIndex: Int): Int {
    if (sentences.isEmpty()) return 0
    val safe = sentenceIndex.coerceIn(0, sentences.lastIndex)
    val p = sentences[safe].paragraph
    val starts = paragraphStarts()
    return (starts.indexOfFirst { sentences[it].paragraph == p }.takeIf { it >= 0 } ?: 0) + 1
}

/** First sentence index of the paragraph after [sentenceIndex], or null if already on the last paragraph. */
internal fun ReadAloudScript.nextParagraphSentence(sentenceIndex: Int): Int? {
    if (sentences.isEmpty()) return null
    val safe = sentenceIndex.coerceIn(0, sentences.lastIndex)
    val currentParagraph = sentences[safe].paragraph
    return sentences.indexOfFirst { it.paragraph > currentParagraph }.takeIf { it >= 0 }
}

/**
 * Target sentence for the Previous Paragraph button: restarts the current paragraph if more than ~2 s into it
 * (or on paragraph 1 once past ~1.5 s), else jumps back to the start of the preceding paragraph.
 */
internal fun ReadAloudScript.previousParagraphSentence(
    sentenceIndex: Int,
    positionInSentenceMs: Long,
    progress: ReadAloudProgress?,
): Int? {
    if (sentences.isEmpty()) return null
    val starts = paragraphStarts()
    if (starts.isEmpty()) return null
    val safe = sentenceIndex.coerceIn(0, sentences.lastIndex)
    val paraPos = (paragraphNumber(safe) - 1).coerceIn(0, starts.lastIndex)
    val currentParaStart = starts[paraPos]
    val elapsedInParaMs = (offsetMs(safe, progress) - offsetMs(currentParaStart, progress)) + positionInSentenceMs.coerceAtLeast(0L)
    return when {
        paraPos == 0 -> if (elapsedInParaMs >= 1_500L || safe > 0) 0 else null
        elapsedInParaMs > 2_000L || safe > currentParaStart -> currentParaStart
        else -> starts[paraPos - 1]
    }
}

/** Normalized [0..1] positions on the timeline where each new paragraph (after paragraph 1) begins. */
internal fun ReadAloudScript.paragraphBoundaryFractions(progress: ReadAloudProgress?): List<Float> {
    val starts = paragraphStarts()
    if (starts.size <= 1) return emptyList()
    val total = totalMs(progress).coerceAtLeast(1L)
    return starts.drop(1).map { start -> (offsetMs(start, progress).toFloat() / total).coerceIn(0.02f, 0.98f) }
}

private const val SENTENCE_END = ".!?…"
private const val CLOSERS = "\"')]”’»"
private val ABBREVIATIONS = setOf("mr.", "mrs.", "ms.", "dr.", "st.", "no.", "vs.", "approx.", "inc.", "ltd.", "e.g.", "i.e.", "ca.", "fig.")
private val LIST_MARKER = Regex("^(?:[•│]\\s*)?(?:\\d+[.)])?$")
private val SPACES = Regex("\\s+")
/** A shown line that opens a list point: a bullet or a number, possibly inside a quote. */
private val LIST_ITEM = Regex("^\\s*(?:│\\s*)?(?:•|\\d{1,3}[.)])\\s")

/**
 * Splits [text], exactly as shown on screen, into sentences. Lines starting inside [code]
 * (fenced code) are joined into one unit that is announced, not spelled out.
 */
internal fun readAloudScript(text: String, code: List<IntRange> = emptyList()): ReadAloudScript {
    val out = ArrayList<ReadAloudSentence>()
    var paragraph = 0
    var blank = false
    var codeStart = -1
    var codeEnd = -1
    fun flushCode() {
        if (codeStart >= 0) out += ReadAloudSentence(codeStart, codeEnd, "Code omitted.", paragraph)
        codeStart = -1
    }
    // A blank line starts a new paragraph, and so does each point of a list, so skipping can step through it.
    fun nextParagraph(listItem: Boolean = false) { if ((blank || listItem) && out.isNotEmpty()) paragraph++; blank = false }
    var lineStart = 0
    while (lineStart <= text.length) {
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
        if (lineEnd > lineStart && code.any { lineStart in it }) {
            if (codeStart < 0) { nextParagraph(); codeStart = lineStart }
            codeEnd = lineEnd
        } else {
            flushCode()
            if (text.substring(lineStart, lineEnd).isBlank()) blank = true
            else {
                nextParagraph(LIST_ITEM.containsMatchIn(text.substring(lineStart, lineEnd)))
                splitLine(text, lineStart, lineEnd, paragraph, out)
            }
        }
        lineStart = lineEnd + 1
    }
    flushCode()
    return ReadAloudScript(out)
}

private fun splitLine(text: String, from: Int, to: Int, paragraph: Int, out: MutableList<ReadAloudSentence>) {
    var start = from
    var i = from
    while (i < to) {
        if (text[i] !in SENTENCE_END) { i++; continue }
        var end = i + 1
        while (end < to && text[end] in SENTENCE_END) end++
        while (end < to && text[end] in CLOSERS) end++
        if (end < to && text[end].isWhitespace()) {
            var next = end
            while (next < to && text[next].isWhitespace()) next++
            val soFar = text.substring(start, end).trim()
            // "e.g. this", "Dr. Who" and the "1." of a numbered line do not end a sentence.
            val continues = next < to && (text[next].isLowerCase() ||
                soFar.substringAfterLast(' ').lowercase() in ABBREVIATIONS || LIST_MARKER.matches(soFar))
            if (next < to && !continues) { emit(text, start, end, paragraph, out); start = next }
        }
        i = end
    }
    emit(text, start, to, paragraph, out)
}

private fun emit(text: String, from: Int, to: Int, paragraph: Int, out: MutableList<ReadAloudSentence>) {
    var start = from
    var end = to
    while (start < end && (text[start].isWhitespace() || text[start] == '•' || text[start] == '│')) start++
    while (end > start && text[end - 1].isWhitespace()) end--
    fun add(a: Int, b: Int) {
        var stop = b
        while (stop > a && text[stop - 1].isWhitespace()) stop--
        val raw = text.substring(a, stop)
        if (raw.any { it.isLetterOrDigit() }) out += ReadAloudSentence(a, stop, raw.replace(SPACES, " "), paragraph)
    }
    // A very long sentence is cut at a clause, else at a word, so one synthesis stays bounded.
    while (end - start > READ_ALOUD_SENTENCE_CHARS) {
        val window = text.substring(start, start + READ_ALOUD_SENTENCE_CHARS)
        var cut = maxOf(window.lastIndexOf(", "), window.lastIndexOf("; "), window.lastIndexOf(": ")) + 1
        if (cut < READ_ALOUD_SENTENCE_CHARS / 3) cut = window.lastIndexOf(' ')
        if (cut < 1) cut = if (window.last().isHighSurrogate()) READ_ALOUD_SENTENCE_CHARS - 1 else READ_ALOUD_SENTENCE_CHARS
        add(start, start + cut)
        start += cut
        while (start < end && text[start].isWhitespace()) start++
    }
    add(start, end)
}
