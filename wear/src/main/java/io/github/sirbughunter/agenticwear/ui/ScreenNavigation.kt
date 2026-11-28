package io.github.sirbughunter.agenticwear.ui

/** Each animated destination keeps its own history, including while it exits. */
internal data class ScreenNavigation(
    val path: List<WearScreen>,
    val backwards: Boolean = false,
    val fromSwipe: Boolean = false,
) {
    val screen: WearScreen get() = path.last()
    val parent: WearScreen get() = path.getOrNull(path.lastIndex - 1) ?: WearScreen.HOME

    /**
     * [composerDone]: the draft was sent or dropped, so composer screens (transcript, reply choice) leave the
     * history and Back from the chat never reopens an empty composer. An unsent draft keeps its place.
     */
    fun moveTo(target: WearScreen, swiped: Boolean = false, composerDone: Boolean = false): ScreenNavigation {
        if (target == screen) return this
        val history = if (composerDone && target !in COMPOSERS) path.filterNot { it in COMPOSERS }.ifEmpty { listOf(WearScreen.HOME) } else path
        val existing = history.indexOf(target)
        val root = target == WearScreen.HOME || target == WearScreen.PAIR
        return ScreenNavigation(
            path = when {
                root -> listOf(target)
                existing >= 0 -> history.take(existing + 1)
                else -> history + target
            },
            backwards = existing >= 0 || root,
            fromSwipe = swiped,
        )
    }
}

private val COMPOSERS = setOf(WearScreen.TRANSCRIPT, WearScreen.REPLY)
