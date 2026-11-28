package io.github.sirbughunter.agenticwear.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.lazy.LazyLayoutScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The explicit latest arrow owns one scroll mutation. Nearby content uses the normal eased glide.
 * For distant content, fade the moving viewport out before positioning just above the end.
 * This keeps the existing edge fade and shutter blur while avoiding layout of intervening rows.
 */
internal val AwJumpDepartEase = CubicBezierEasing(0.45f, 0f, 0.85f, 0.45f)

@OptIn(ExperimentalFoundationApi::class)
internal class LatestChatJump {
    var opacity by mutableFloatStateOf(1f)
        private set
    var running by mutableStateOf(false)
        private set

    suspend fun scrollToBottom(list: LazyListState, animated: Boolean) {
        val end = list.layoutInfo.totalItemsCount - 1
        if (end < 0 || !list.canScrollForward) return
        running = true
        try {
            if (!animated) {
                list.scrollToItem(end)
                return
            }
            list.scroll {
                val viewport = (list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset)
                    .coerceAtLeast(1).toFloat()
                val scope = LazyLayoutScrollScope(list, this)
                if (glide(list, viewport, canSkip = true)) {
                    departWithBlur(viewport, direction = 1f)
                    val latest = list.layoutInfo.totalItemsCount - 1
                    if (latest >= 0) scope.snapToItem(latest, -(viewport * 1.25f).roundToInt())
                    glide(list, viewport, canSkip = false)
                }
                // Account for padding and any final subpixel remainder, even if a row arrived during the glide.
                val latest = list.layoutInfo.totalItemsCount - 1
                if (list.canScrollForward && latest >= 0) scope.snapToItem(latest, 0)
            }
        } finally {
            opacity = 1f
            running = false
        }
    }

    suspend fun scrollToRow(list: LazyListState, row: Int, animated: Boolean) {
        val count = list.layoutInfo.totalItemsCount
        if (row !in 0 until count) return
        if (list.layoutInfo.visibleItemsInfo.any { it.index == row }) return
        running = true
        try {
            if (!animated) {
                list.scrollToItem(row)
                return
            }
            list.scroll {
                val viewport = (list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset)
                    .coerceAtLeast(1).toFloat()
                val scope = LazyLayoutScrollScope(list, this)
                if (glideToRow(list, row, viewport, canSkip = true)) {
                    val first = list.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: 0
                    val direction = if (row < first) -1f else 1f
                    departWithBlur(viewport, direction)
                    if (direction > 0f) {
                        scope.snapToItem(row, -(viewport * 0.85f).roundToInt())
                    } else {
                        scope.snapToItem(row, 0)
                    }
                    settleAfterRowSnap(list, viewport, direction)
                }
                if (list.layoutInfo.visibleItemsInfo.none { it.index == row }) {
                    scope.snapToItem(row, 0)
                }
            }
        } finally {
            opacity = 1f
            running = false
        }
    }

    private suspend fun ScrollScope.departWithBlur(viewport: Float, direction: Float) {
        var traveled = 0f
        val lead = viewport * 0.42f
        animate(0f, 1f, animationSpec = tween(115, easing = LinearEasing)) { progress, _ ->
            opacity = (1f - progress * progress).coerceIn(0f, 1f)
            val next = lead * AwJumpDepartEase.transform(progress)
            scrollBy((next - traveled).coerceAtMost(viewport * 0.30f) * direction)
            traveled = next
        }
    }

    /** Returns true when the measurement warrants skipping to the final viewport. */
    private suspend fun ScrollScope.glide(list: LazyListState, viewport: Float, canSkip: Boolean): Boolean {
        val startDistance = list.distanceToChatEnd() ?: return canSkip
        if (canSkip && startDistance.isFar(viewport)) return true
        val reveal = opacity < 1f
        val durationMs = if (reveal) {
            260f
        } else {
            (340f + 140f * ln(1f + startDistance.pixels / viewport)).coerceAtMost(820f)
        }
        val begin = withFrameNanos { it }
        var left = 1f
        while (list.canScrollForward) {
            val now = withFrameNanos { it }
            val elapsed = (now - begin) / 1_000_000f
            if (reveal) opacity = AwEase.transform((elapsed / 180f).coerceIn(0f, 1f))
            val distance = list.distanceToChatEnd() ?: return canSkip
            if (canSkip && distance.isFar(viewport)) return true
            if (distance.pixels < 0.5f && distance.hiddenRows == 0) break
            val progress = (elapsed / durationMs).coerceIn(0f, 1f)
            val nextLeft = 1f - AwEase.transform(progress)
            val share = if (left > 0f) 1f - nextLeft / left else 1f
            // A missed frame or an unexpectedly tall row must not trigger a large synchronous layout.
            val maxStep = maxOf(viewport * 0.30f, distance.laidOutRoom)
            val step = (distance.pixels * share).coerceAtMost(maxStep)
            left = nextLeft
            if (step >= 0.5f && scrollBy(step) == 0f) break
            if (elapsed >= durationMs + 180f) break
        }
        if (reveal && opacity < 1f) animate(opacity, 1f, animationSpec = tween(100, easing = AwEase)) { value, _ ->
            opacity = value
        }
        return false
    }

    /** Returns true when the target row warrants skipping via motion blur. */
    private suspend fun ScrollScope.glideToRow(
        list: LazyListState,
        row: Int,
        viewport: Float,
        canSkip: Boolean,
    ): Boolean {
        val startDistance = list.distanceToRow(row) ?: return canSkip
        if (startDistance.hiddenRows == 0 && startDistance.pixels < 0.5f) return false
        if (canSkip && startDistance.isFar(viewport)) return true
        val direction = if ((list.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: 0) > row) -1f else 1f
        val durationMs = (320f + 140f * ln(1f + startDistance.pixels / viewport)).coerceAtMost(820f)
        val begin = withFrameNanos { it }
        var left = 1f
        while (list.layoutInfo.visibleItemsInfo.none { it.index == row }) {
            if (direction > 0f && !list.canScrollForward) break
            if (direction < 0f && !list.canScrollBackward) break
            val now = withFrameNanos { it }
            val elapsed = (now - begin) / 1_000_000f
            val distance = list.distanceToRow(row) ?: return canSkip
            if (canSkip && distance.isFar(viewport)) return true
            if (distance.pixels < 0.5f && distance.hiddenRows == 0) break
            val progress = (elapsed / durationMs).coerceIn(0f, 1f)
            val nextLeft = 1f - AwEase.transform(progress)
            val share = if (left > 0f) 1f - nextLeft / left else 1f
            val maxStep = maxOf(viewport * 0.30f, distance.laidOutRoom)
            val step = (distance.pixels * share).coerceAtMost(maxStep)
            left = nextLeft
            if (step >= 0.5f && scrollBy(step * direction) == 0f) break
            if (elapsed >= durationMs + 180f) break
        }
        return false
    }

    private suspend fun ScrollScope.settleAfterRowSnap(list: LazyListState, viewport: Float, direction: Float) {
        val canMove = if (direction > 0f) list.canScrollForward else list.canScrollBackward
        val travel = if (canMove) viewport * if (direction > 0f) 0.25f else 0.22f else 0f
        if (travel >= 1f) {
            var traveled = 0f
            animate(0f, 1f, animationSpec = tween(260, easing = LinearEasing)) { progress, _ ->
                opacity = AwEase.transform((progress * 260f / 180f).coerceIn(0f, 1f))
                val next = travel * AwEase.transform(progress)
                val delta = (next - traveled).coerceAtMost(viewport * 0.30f)
                traveled = next
                if (delta >= 0.5f) scrollBy(delta * direction)
            }
        }
        if (opacity < 1f) {
            animate(opacity, 1f, animationSpec = tween(140, easing = AwEase)) { value, _ ->
                opacity = value
            }
        }
    }
}

internal data class ChatEndDistance(val pixels: Float, val hiddenRows: Int, val laidOutRoom: Float) {
    fun isFar(viewport: Float): Boolean = hiddenRows > 6 ||
        (hiddenRows > 2 && pixels - laidOutRoom > 4f * viewport)
}

internal fun chatEndDistance(
    totalItemsCount: Int,
    lastVisibleIndex: Int,
    lastVisibleOffset: Int,
    lastVisibleSize: Int,
    viewportEndOffset: Int,
    afterContentPadding: Int,
    visiblePositiveSizesSum: Float,
    visiblePositiveCount: Int,
    hasTrailingAnchor: Boolean = true,
): ChatEndDistance {
    val trailingAnchorCount = if (hasTrailingAnchor && totalItemsCount > 1 && lastVisibleIndex < totalItemsCount - 1) 1 else 0
    val effectiveLastIndex = totalItemsCount - 1 - trailingAnchorCount
    val hiddenRows = (effectiveLastIndex - lastVisibleIndex).coerceAtLeast(0)
    val measuredEnd = lastVisibleOffset + lastVisibleSize - (viewportEndOffset - afterContentPadding)
    val average = if (hiddenRows > 0 && visiblePositiveCount > 0) visiblePositiveSizesSum / visiblePositiveCount else 0f
    val pixels = (measuredEnd + hiddenRows * average).coerceAtLeast(if (hiddenRows > 0) 1f else 0f)
    return ChatEndDistance(pixels, hiddenRows, measuredEnd.coerceAtLeast(0).toFloat())
}

private fun LazyListState.distanceToChatEnd(): ChatEndDistance? {
    val info = layoutInfo
    val visible = info.visibleItemsInfo
    val last = visible.lastOrNull() ?: return null
    val nonZero = visible.filter { it.size > 0 }
    val sizesSum = nonZero.sumOf { it.size + info.mainAxisItemSpacing }.toFloat()
    return chatEndDistance(
        totalItemsCount = info.totalItemsCount,
        lastVisibleIndex = last.index,
        lastVisibleOffset = last.offset,
        lastVisibleSize = last.size,
        viewportEndOffset = info.viewportEndOffset,
        afterContentPadding = info.afterContentPadding,
        visiblePositiveSizesSum = sizesSum,
        visiblePositiveCount = nonZero.size,
        hasTrailingAnchor = true,
    )
}

private fun LazyListState.distanceToRow(row: Int): ChatEndDistance? {
    val info = layoutInfo
    val visible = info.visibleItemsInfo
    val first = visible.firstOrNull() ?: return null
    val last = visible.lastOrNull() ?: return null
    if (row in first.index..last.index) return ChatEndDistance(0f, 0, 0f)
    val nonZero = visible.filter { it.size > 0 }
    val average = if (nonZero.isNotEmpty()) {
        nonZero.sumOf { it.size + info.mainAxisItemSpacing }.toFloat() / nonZero.size
    } else {
        0f
    }
    return if (row < first.index) {
        val hiddenRows = first.index - row
        val room = (info.viewportStartOffset - first.offset).coerceAtLeast(0).toFloat()
        ChatEndDistance((room + hiddenRows * average).coerceAtLeast(1f), hiddenRows, room)
    } else {
        val hiddenRows = row - last.index
        val viewportEnd = info.viewportEndOffset - info.afterContentPadding
        val room = (last.offset + last.size - viewportEnd).coerceAtLeast(0).toFloat()
        ChatEndDistance((room + hiddenRows * average).coerceAtLeast(1f), hiddenRows, room)
    }
}
