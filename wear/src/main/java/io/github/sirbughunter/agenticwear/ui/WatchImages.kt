package io.github.sirbughunter.agenticwear.ui
import android.animation.ValueAnimator
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import kotlinx.coroutines.launch

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ChatImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.pow

private data class ImagePreview(val bitmap: ImageBitmap? = null, val unavailable: Boolean = false)

internal fun watchImageCacheKey(threadId: String, imageId: String, thumbnail: Boolean): String =
    "$threadId:$imageId:${if (thumbnail) "thumb" else "full"}"

private object WatchImageMemoryCache {
    private const val MAX_BYTES = 6 * 1024 * 1024
    private val bitmaps = object : LruCache<String, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width.toLong() * value.height * 4L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    fun get(key: String): ImageBitmap? = synchronized(this) { bitmaps.get(key) }
    fun put(key: String, bitmap: ImageBitmap) = synchronized(this) { bitmaps.put(key, bitmap) }
}

@Composable
private fun loadWatchImage(
    threadId: String,
    image: ChatImage,
    thumbnail: Boolean,
    attempt: Int,
    loadImage: suspend (String, String, Boolean) -> ByteArray,
): ImagePreview {
    val key = watchImageCacheKey(threadId, image.id, thumbnail)
    val cached = remember(key, attempt) { if (attempt == 0) WatchImageMemoryCache.get(key) else null }
    val preview by produceState(ImagePreview(bitmap = cached), key, attempt) {
        if (cached != null) {
            value = ImagePreview(cached)
            return@produceState
        }
        value = ImagePreview()
        try {
            val bitmap = withContext(Dispatchers.IO) {
                val bytes = loadImage(threadId, image.id, thumbnail)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val maxEdge = if (thumbnail) 240 else 1000
                check(bounds.outWidth in 1..maxEdge && bounds.outHeight in 1..maxEdge)
                checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).asImageBitmap()
            }
            WatchImageMemoryCache.put(key, bitmap)
            value = ImagePreview(bitmap)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            value = ImagePreview(unavailable = true)
        }
    }
    return if (cached != null) ImagePreview(cached) else preview
}

@Composable
internal fun WatchImageThumbnail(
    threadId: String,
    image: ChatImage,
    loadImage: suspend (String, String, Boolean) -> ByteArray,
    open: () -> Unit,
) {
    val preview = loadWatchImage(threadId, image, true, 0, loadImage)
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).pressScale(press, 0.97f, androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
        .clickable(interactionSource = press, indication = null, onClick = open),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().height(88.dp), contentAlignment = Alignment.Center) {
            val bitmap = preview.bitmap
            if (bitmap != null) {
                Image(bitmap, image.label, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            } else {
                Text(if (image.video) "Video" else if (preview.unavailable) "Tap to open image" else "Loading image…", color = Aw.Text)
            }
        }
        Text(if (image.video) "▶  ${image.label}" else if (image.prototype) "Prototype preview" else image.label, color = Aw.Text, maxLines = 1)
    }
}

@Composable
internal fun WatchImageViewer(
    threadId: String,
    image: ChatImage,
    loadImage: suspend (String, String, Boolean) -> ByteArray,
    close: () -> Unit,
) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var attempt by remember { mutableIntStateOf(0) }
        val preview = loadWatchImage(threadId, image, false, attempt, loadImage)
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val bitmap = preview.bitmap
            when {
                bitmap != null -> ZoomableWatchImage(bitmap, image.label, close)
                preview.unavailable -> Text("Image unavailable · Retry", Modifier.clickable { attempt += 1 }, color = Color.White)
                else -> Text("Loading image…", color = Color.White)
            }
            if (bitmap == null) {
                ViewerButton("Close", "Close image", Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), action = close)
            }
        }
    }
}


private const val MaxImageZoom = 4f
private const val ZoomStep = 1.6f
private const val CrownDpPerDoubling = 96f

internal data class WatchImageTransform(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    fun rotateCrown(image: IntSize, viewport: IntSize, deltaDp: Float): WatchImageTransform {
        if (!deltaDp.isFinite() || deltaDp == 0f) return this
        val targetScale = scale * 2f.pow(deltaDp / CrownDpPerDoubling)
        return change(image, viewport, targetScale, Offset(viewport.width / 2f, viewport.height / 2f))
    }

    fun change(image: IntSize, viewport: IntSize, requestedScale: Float, focus: Offset, pan: Offset = Offset.Zero): WatchImageTransform {
        if (viewport.width <= 0 || viewport.height <= 0) return this
        val targetScale = requestedScale.coerceIn(1f, MaxImageZoom)
        if (targetScale == 1f) return WatchImageTransform()
        val fit = minOf(viewport.width.toFloat() / image.width, viewport.height.toFloat() / image.height)
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        val fromCenter = focus - center
        val nextOffset = fromCenter + (offset - fromCenter) * (targetScale / scale) + pan
        val horizontalLimit = ((image.width * fit * targetScale - viewport.width) / 2f).coerceAtLeast(0f)
        val verticalLimit = ((image.height * fit * targetScale - viewport.height) / 2f).coerceAtLeast(0f)
        return WatchImageTransform(targetScale, Offset(
            if (horizontalLimit > 0f) nextOffset.x.coerceIn(-horizontalLimit, horizontalLimit) else 0f,
            if (verticalLimit > 0f) nextOffset.y.coerceIn(-verticalLimit, verticalLimit) else 0f,
        ))
    }
}

@Composable
internal fun ZoomableWatchImage(bitmap: ImageBitmap, label: String, close: () -> Unit) {
    val image = IntSize(bitmap.width, bitmap.height)
    val crownFocus = remember { FocusRequester() }
    val density = LocalDensity.current
    LaunchedEffect(crownFocus) { crownFocus.requestFocus() }
    var viewport by remember(bitmap) { mutableStateOf(IntSize.Zero) }
    var transform by remember(bitmap) { mutableStateOf(WatchImageTransform()) }
    var directGesture by remember(bitmap) { mutableStateOf(false) }
    val displayScale = remember(bitmap) { Animatable(1f) }
    val displayX = remember(bitmap) { Animatable(0f) }
    val displayY = remember(bitmap) { Animatable(0f) }
    val motionPaused = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    LaunchedEffect(transform, directGesture, motionPaused) {
        if (directGesture || motionPaused) {
            directGesture = false
            displayScale.snapTo(transform.scale)
            displayX.snapTo(transform.offset.x)
            displayY.snapTo(transform.offset.y)
        } else {
            val spec = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
            launch { displayScale.animateTo(transform.scale, spec) }
            launch { displayX.animateTo(transform.offset.x, spec) }
            launch { displayY.animateTo(transform.offset.y, spec) }
        }
    }
    fun zoom(scale: Float) {
        directGesture = false
        transform = transform.change(image, viewport, scale, Offset(viewport.width / 2f, viewport.height / 2f))
    }
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged {
        viewport = it
        directGesture = true
        transform = WatchImageTransform()
    }.onPreRotaryScrollEvent { event ->
        directGesture = false
        transform = transform.rotateCrown(image, viewport, event.verticalScrollPixels / density.density)
        true
    }.focusRequester(crownFocus).focusable()) {
        Image(
            bitmap = bitmap,
            contentDescription = label,
            modifier = Modifier.fillMaxSize()
                .pointerInput(bitmap) {
                    detectTransformGestures { focus, pan, factor, _ ->
                        directGesture = true
                        transform = transform.change(image, viewport, transform.scale * factor, focus, pan)
                    }
                }
                .pointerInput(bitmap) {
                    detectTapGestures(onDoubleTap = { focus ->
                        directGesture = false
                        transform = transform.change(image, viewport, if (transform.scale > 1f) 1f else 2f, focus)
                    })
                }
                .graphicsLayer {
                    scaleX = displayScale.value
                    scaleY = displayScale.value
                    translationX = displayX.value
                    translationY = displayY.value
                },
            contentScale = ContentScale.Fit,
        )
        Row(
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ViewerButton("−", "Zoom out", enabled = transform.scale > 1f) { zoom(transform.scale / ZoomStep) }
            ViewerButton("Close", "Close image", action = close)
            ViewerButton("+", "Zoom in", enabled = transform.scale < MaxImageZoom) { zoom(transform.scale * ZoomStep) }
        }
    }
}

@Composable
internal fun ViewerButton(
    text: String,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    Box(
        modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(Color.Black.copy(alpha = 0.8f))
            .semantics { contentDescription = label }
            .clickable(enabled = enabled, role = Role.Button, onClick = action)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White.copy(alpha = if (enabled) 1f else 0.45f), maxLines = 1)
    }
}
