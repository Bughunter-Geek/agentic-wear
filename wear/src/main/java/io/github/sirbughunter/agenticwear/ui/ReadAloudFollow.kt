package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.TextLayoutResult
import io.github.sirbughunter.agenticwear.voice.ReadAloudSentence
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** Geometry belongs to the chat list, not a nested text's full-viewport bring-into-view policy. */
internal class ReadAloudFollow {
    private val layouts = mutableStateMapOf<String, TextLayoutResult>()
    private val coordinates = mutableStateMapOf<String, LayoutCoordinates>()
    var viewport by mutableStateOf<LayoutCoordinates?>(null)
    fun layout(id: String, result: TextLayoutResult) { layouts[id] = result }
    fun coordinates(id: String, value: LayoutCoordinates) { coordinates[id] = value }
    fun forget(id: String) { layouts.remove(id); coordinates.remove(id) }

    private fun target(id: String, sentence: ReadAloudSentence, topInset: Float, bottomInset: Float): Pair<Rect, Rect>? =
        target(id, sentence.start, sentence.end, topInset, bottomInset)

    private fun target(id: String, rangeStart: Int, rangeEnd: Int, topInset: Float, bottomInset: Float): Pair<Rect, Rect>? {
        val sentence = object { val start = rangeStart; val end = rangeEnd }
        val list = viewport?.takeIf { it.isAttached } ?: return null
        val text = coordinates[id]?.takeIf { it.isAttached } ?: return null
        val layout = layouts[id] ?: return null
        if (sentence.start !in layout.layoutInput.text.indices || sentence.end <= sentence.start) return null
        val listTop = list.positionInRoot().y
        val top = listTop + topInset
        val bottom = (listTop + list.size.height - bottomInset).coerceAtLeast(top + 1f)
        val textTop = text.positionInRoot().y
        val firstLine = layout.getLineForOffset(sentence.start)
        val lastLine = layout.getLineForOffset((sentence.end - 1).coerceAtMost(layout.layoutInput.text.lastIndex))
        val first = textTop + layout.getLineTop(firstLine)
        var last = textTop + layout.getLineBottom(lastLine)
        // A sentence taller than the unobscured area cannot all fit: keep its opening line readable.
        if (last - first > bottom - top) last = textTop + layout.getLineBottom(firstLine)
        return Rect(0f, first, 1f, last) to Rect(0f, top, 1f, bottom)
    }

    /** Whether the spoken sentence is outside the unobscured chat; null while its text has no layout. */
    fun isHidden(id: String, sentence: ReadAloudSentence, topInset: Float, bottomInset: Float): Boolean? {
        val (line, safe) = target(id, sentence, topInset, bottomInset) ?: return null
        return readingLineHidden(line.top, line.bottom, safe.top, safe.bottom)
    }

    var flash by mutableStateOf<QuoteFlash?>(null)
    fun layoutText(id: String): String? = layouts[id]?.layoutInput?.text?.text

    /** Brings characters [start, end) of a reply to the middle of the visible chat. */
    suspend fun centre(list: LazyListState, id: String, start: Int, end: Int, topInset: Float, bottomInset: Float, animate: Boolean) {
        val (line, safe) = target(id, start, end, topInset, bottomInset) ?: return
        val desiredTop = safe.top + ((safe.height - line.height) / 2f).coerceAtLeast(0f)
        val distance = line.top - desiredTop
        if (kotlin.math.abs(distance) < 1f) return
        if (animate) list.animateScrollBy(distance, tween(420, easing = AwEase)) else list.scrollBy(distance)
    }

    suspend fun focus(list: LazyListState, id: String, row: Int, sentence: ReadAloudSentence,
        topInset: Float, bottomInset: Float, animate: Boolean) {
        // Allow an in-flight finger/crown gesture to finish; do not compete for its mutation lock.
        snapshotFlow { list.isScrollInProgress }.first { !it }
        if (list.layoutInfo.visibleItemsInfo.none { it.index == row }) {
            if (animate) list.animateScrollToItem(row) else list.scrollToItem(row)
        }
        // Offscreen lazy rows need a layout before their text coordinates exist.
        snapshotFlow { target(id, sentence, topInset, bottomInset) }.filterNotNull().first()
        // The chat first makes room for the chip, so "the end" means resting above it.
        kotlinx.coroutines.withTimeoutOrNull(600) {
            snapshotFlow { list.layoutInfo.afterContentPadding }.first { it >= bottomInset - 1f }
        }
        withFrameNanos { }
        // One focus operation per sentence/start/seek/dismiss. Never chase manual scrolling afterwards.
        val (line, safe) = target(id, sentence, topInset, bottomInset) ?: return
        val info = list.layoutInfo
        val toEnd = info.visibleItemsInfo.lastOrNull()?.takeIf { it.index == info.totalItemsCount - 1 }
            ?.let { it.offset + it.size - (info.viewportEndOffset - bottomInset) }
        val distance = readingScrollDistance(line.top, line.bottom, safe.top, safe.bottom, toEnd)
        if (kotlin.math.abs(distance) < 1f) return
        if (animate) list.animateScrollBy(distance, tween(350, easing = FastOutSlowInEasing))
        else list.scrollBy(distance)
    }
}

/**
 * How far to scroll for the spoken line: to the chat's end, resting above the chip, whenever the line stays clear
 * there; otherwise to the middle of the clear area.
 */
internal fun readingScrollDistance(top: Float, bottom: Float, safeTop: Float, safeBottom: Float, toEnd: Float?): Float =
    if (toEnd != null && top - toEnd >= safeTop && bottom - toEnd <= safeBottom) toEnd
    else top - (safeTop + (((safeBottom - safeTop) - (bottom - top)) / 2f).coerceAtLeast(0f))

internal fun readingLineHidden(top: Float, bottom: Float, safeTop: Float, safeBottom: Float, slack: Float = 4f): Boolean =
    top < safeTop - slack || bottom > safeBottom + slack

/** Quoted words in a reply, flashed once after a tap on their quote. */
internal data class QuoteFlash(val id: String, val start: Int, val end: Int, val serial: Long)

/**
 * Glides a long way through the chat without the jump of `animateScrollToItem`, which snaps near a far row first.
 * The distance is estimated from the rows on screen and travelled in one eased motion; a second, shorter glide
 * corrects a rough estimate.
 */
internal suspend fun LazyListState.glideToRow(row: Int, animate: Boolean) {
    if (!animate) { scrollToItem(row); return }
    repeat(3) { pass ->
        val visible = layoutInfo.visibleItemsInfo
        if (visible.isEmpty() || visible.any { it.index == row }) return
        val average = visible.sumOf { it.size }.toFloat() / visible.size
        val anchor = if (row < visible.first().index) visible.first() else visible.last()
        val distance = anchor.offset + (row - anchor.index) * average
        val ms = (320 + kotlin.math.abs(distance) / 5f).toInt().coerceIn(if (pass == 0) 420 else 260, 900)
        animateScrollBy(distance, tween(ms, easing = AwEase))
    }
    if (layoutInfo.visibleItemsInfo.none { it.index == row }) scrollToItem(row)
}

internal suspend fun ReadAloudFollow.glideToQuote(list: LazyListState, id: String, row: Int, quote: String,
    topInset: Float, bottomInset: Float, animate: Boolean, jump: LatestChatJump? = null): Boolean {
    snapshotFlow { list.isScrollInProgress }.first { !it }
    if (list.layoutInfo.visibleItemsInfo.none { it.index == row }) {
        if (jump != null) jump.scrollToRow(list, row, animate) else list.glideToRow(row, animate)
    }
    val range = kotlinx.coroutines.withTimeoutOrNull(1_500) {
        snapshotFlow { layoutText(id) }.filterNotNull().first().let { text ->
            io.github.sirbughunter.agenticwear.model.quoteRangeIn(text, quote) ?: (0 until text.length)
        }
    } ?: return false
    if (range.isEmpty()) return false
    withFrameNanos { }
    centre(list, id, range.first, range.last + 1, topInset, bottomInset, animate)
    flash = QuoteFlash(id, range.first, range.last + 1, System.nanoTime())
    return true
}

internal val LocalReadAloudFollow = staticCompositionLocalOf<ReadAloudFollow?> { null }
