package io.github.sirbughunter.agenticwear.ui

/**
 * Turns whose reading was swiped away: nothing more of them is read automatically. The next turn reads as usual, and
 * starting a reading by hand lifts it.
 */
internal class ReadAloudSilence {
    private val turns = HashSet<Pair<String, String>>()
    fun silence(threadId: String, turnIds: Collection<String>) {
        turnIds.filter { it.isNotBlank() }.forEach { turns += threadId to it }
    }
    fun allows(threadId: String, turnId: String): Boolean = (threadId to turnId) !in turns
    fun lift(threadId: String, turnId: String) { turns -= threadId to turnId }
}
