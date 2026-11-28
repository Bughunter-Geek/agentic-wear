package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import io.github.sirbughunter.agenticwear.voice.ReadAloudScript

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
