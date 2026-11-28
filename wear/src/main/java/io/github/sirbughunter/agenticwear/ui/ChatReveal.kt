package io.github.sirbughunter.agenticwear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp

/** True while the chat on screen was opened by growing out of a chat-list row. */
internal val LocalChatEntrance = staticCompositionLocalOf { false }

/**
 * A one-time arrival for a chat's rows: after [delayMillis], the rows on screen fade in and settle from [offset],
 * one after another from the top. Rows are ordered by where they sit on screen, so it works at any scroll position.
 * An inactive reveal (reduced motion, or nothing to reveal) leaves every row as it is.
 */
internal class ChatReveal(val active: Boolean, private val delayMillis: Int, private val stepMillis: Int, val offset: Dp) {
    private val progress = Animatable(if (active) 0f else 1f)
    private val totalMillis = delayMillis + stepMillis * MAX_STAGGER + ROW_MILLIS

    /** True until the reveal has finished; rows arriving meanwhile are revealed here instead of fading in on their own. */
    var settling by mutableStateOf(active)
        private set

    suspend fun run() {
        try {
            if (progress.value < 1f) progress.animateTo(1f, tween(totalMillis, easing = LinearEasing))
        } finally {
            settling = false   // An interrupted reveal never leaves a row hidden.
        }
    }

    /** 0 → 1 for the row at [rank] on screen (0 = topmost). Read only while drawing. */
    fun rowProgress(rank: Int): Float {
        if (!active || !settling) return 1f
        val elapsed = progress.value * totalMillis - delayMillis - stepMillis * rank.coerceIn(0, MAX_STAGGER)
        return AwEase.transform((elapsed / ROW_MILLIS).coerceIn(0f, 1f))
    }

    companion object {
        const val ROW_MILLIS = 300
        const val MAX_STAGGER = 5
    }
}

/** Fades and settles the list row keyed [key] with each active reveal, by its place among the rows on screen. */
internal fun Modifier.revealRow(listState: LazyListState, key: Any, vararg reveals: ChatReveal): Modifier {
    // Observing settlement here removes the per-row layer and layout observer after the entrance.
    if (reveals.none { it.settling }) return this
    return graphicsLayer {
        val rank = listState.layoutInfo.visibleItemsInfo.indexOfFirst { it.key == key }
            .let { if (it < 0) ChatReveal.MAX_STAGGER else it }
        var a = 1f
        var dy = 0f
        for (reveal in reveals) {
            if (!reveal.active) continue
            val p = reveal.rowProgress(rank)
            a *= p
            dy += reveal.offset.toPx() * (1f - p)
        }
        alpha = a
        translationY = dy
    }
}
