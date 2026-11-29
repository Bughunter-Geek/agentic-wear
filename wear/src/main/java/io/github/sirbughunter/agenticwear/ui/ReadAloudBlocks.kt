package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import io.github.sirbughunter.agenticwear.voice.ReadAloudScript
import io.github.sirbughunter.agenticwear.voice.nextParagraphSentence
import io.github.sirbughunter.agenticwear.voice.paragraphStarts
import io.github.sirbughunter.agenticwear.voice.previousParagraphSentence

/** One block of a reply inside a reading; its sentences start at [first] of the whole reading. */
internal data class ReadAloudBlock(val messageId: String, val script: ReadAloudScript, val first: Int)

/**
 * What one reading covers: the block it starts in, then every later block of the same reply. A reply
 * ends at the next message from the user. A block whose full text has not loaded ends the reading
 * before it, because its sentences would change while they are read.
 */
internal fun readAloudBlocks(
    messages: List<ChatMessage>, messageId: String, script: ReadAloudScript,
    scriptOf: (ChatMessage) -> ReadAloudScript = ::readAloudScriptOf,
): List<ReadAloudBlock> {
    val blocks = arrayListOf(ReadAloudBlock(messageId, script, 0))
    var next = script.size
    val start = messages.indexOfFirst { it.id == messageId }
    if (start >= 0) for (message in messages.subList(start + 1, messages.size)) {
        if (message.role == ChatRole.USER) break
        if (message.kind != ChatMessageKind.MESSAGE) continue
        if (message.truncated) break
        val following = scriptOf(message)
        if (following.size == 0) continue
        blocks += ReadAloudBlock(message.id, following, next)
        next += following.size
    }
    return blocks
}

/** The block that [sentence] of the whole reading belongs to. */
internal fun List<ReadAloudBlock>.blockAt(sentence: Int): ReadAloudBlock = lastOrNull { it.first <= sentence } ?: first()

/** [progress] of the whole reading as the progress of this block alone, which is what its text and controls show. */
internal fun ReadAloudBlock.progressOf(progress: ReadAloudProgress): ReadAloudProgress = progress.copy(
    sentence = progress.sentence - first,
    durationsMs = List(script.size) { progress.durationsMs.getOrNull(first + it) })

/** Where a skip button on the floating chip lands. */
internal data class ReadAloudSkip(val messageId: String, val script: ReadAloudScript, val sentence: Int)

/**
 * Restarts the paragraph being read, or goes to the one before once it has only just begun. From the start of a
 * message it goes to the last paragraph of the message before it in the same reply; at the reply's start it restarts.
 */
internal fun readAloudSkipBack(
    current: ReadAloudPlayback, messages: List<ChatMessage>,
    scriptOf: (ChatMessage) -> ReadAloudScript = ::readAloudScriptOf,
): ReadAloudSkip {
    current.script.previousParagraphSentence(current.progress.sentence, current.progress.positionMs, current.progress)
        ?.let { return ReadAloudSkip(current.messageId, current.script, it) }
    val at = messages.indexOfFirst { it.id == current.messageId }.coerceAtLeast(0)
    val earlier = messages.subList(0, at).asReversed().asSequence()
        .takeWhile { it.role != ChatRole.USER }
        .filter { it.kind == ChatMessageKind.MESSAGE }
        .map { it to scriptOf(it) }
        .firstOrNull { it.second.size > 0 }
        // A message whose full text has not loaded would change while it is read.
        ?.takeUnless { it.first.truncated }
        ?: return ReadAloudSkip(current.messageId, current.script, 0)
    return ReadAloudSkip(earlier.first.id, earlier.second, earlier.second.paragraphStarts().last())
}

/** The next paragraph, else the next message of the same reply; null when nothing further can be read. */
internal fun readAloudSkipForward(
    current: ReadAloudPlayback, messages: List<ChatMessage>,
    scriptOf: (ChatMessage) -> ReadAloudScript = ::readAloudScriptOf,
): ReadAloudSkip? {
    current.script.nextParagraphSentence(current.progress.sentence)?.let { return ReadAloudSkip(current.messageId, current.script, it) }
    val later = readAloudBlocks(messages, current.messageId, current.script, scriptOf).getOrNull(1) ?: return null
    return ReadAloudSkip(later.messageId, later.script, 0)
}

/** All automatic speech paths share these message identities, including blocks queued for the same reading. */
internal class ReadAloudHistory(
    private val scheduled: LinkedHashMap<Pair<String?, String>, Int?> = LinkedHashMap()
) {
    private fun record(thread: String?, id: String, from: Int?) {
        scheduled[thread to id] = from
        if (scheduled.size > 256) scheduled.remove(scheduled.keys.first())
    }
    fun contains(thread: String?, id: String) = (thread to id) in scheduled
    fun resumeAt(thread: String?, id: String) = scheduled[thread to id]
    fun rewritten(thread: String?, id: String, from: Int) = record(thread, id, from)
    fun forget(thread: String?, id: String) { scheduled.remove(thread to id) }

    fun firstUnspoken(thread: String?, id: String, sentenceCount: Int): Int? {
        val start = resumeAt(thread, id) ?: 0
        if (start < sentenceCount) return start
        record(thread, id, null)
        return null
    }

    fun claim(thread: String?, blocks: List<ReadAloudBlock>, manual: Boolean): List<ReadAloudBlock> {
        val first = blocks.first()
        if (!manual && contains(thread, first.messageId) && resumeAt(thread, first.messageId) == null) return emptyList()
        var offset = 0
        return buildList {
            for (block in blocks) {
                if (!manual && block !== first && contains(thread, block.messageId)) continue
                record(thread, block.messageId, null)
                add(block.copy(first = offset))
                offset += block.script.size
            }
        }
    }
}

/** The activity may be recreated while an inbox refresh is still arriving. Claims belong to the pairing. */
internal class PairedReadAloudHistory {
    private var binding: String? = null
    private var history = ReadAloudHistory()

    @Synchronized fun forBinding(current: String?): ReadAloudHistory {
        if (current != binding) {
            binding = current
            history = ReadAloudHistory()
        }
        return history
    }
}

private val pairedSpeech = PairedReadAloudHistory()
internal fun pairedReadAloudHistory(binding: String): ReadAloudHistory = pairedSpeech.forBinding(binding)
