package io.github.sirbughunter.agenticwear.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume
import io.github.sirbughunter.agenticwear.voice.MediaVolumeLevel

@Composable
internal fun rememberReadAloudMediaLevel(controller: ReadAloudStreamVolume?): MutableState<MediaVolumeLevel?> {
    val level = remember(controller) { mutableStateOf(controller?.mediaLevel()) }
    val resolver = LocalContext.current.contentResolver
    DisposableEffect(resolver, controller) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { level.value = controller?.mediaLevel() }
        }
        if (controller != null) resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        onDispose { if (controller != null) resolver.unregisterContentObserver(observer) }
    }
    return level
}

@Composable
internal fun ReadAloudMediaVolumeRow(canLower: Boolean, canRaise: Boolean, onStep: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        MediaStepButton(false, canLower, onStep)
        MediaStepButton(true, canRaise, onStep)
    }
}

@Composable
private fun MediaStepButton(raise: Boolean, enabled: Boolean, onStep: (Int) -> Unit) {
    val step by rememberUpdatedState(onStep)
    val direction = if (raise) 1 else -1
    Box(Modifier.size(44.dp).clip(CircleShape)
        .clickable(enabled = enabled, role = Role.Button, onClick = { step(direction) })
        // clickable supplies keyboard and accessibility activation. The inner touch
        // recognizer ends the repeat on the same event that releases or cancels the press.
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown().consume()
                val endedBeforeHold = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    waitForUpOrCancellation()?.let { up ->
                        up.consume()
                        step(direction)
                    }
                    true
                }
                if (endedBeforeHold == true) return@awaitEachGesture
                var repeats = 0
                while (true) {
                    val points = when (repeats) {
                        in 0..3 -> 1
                        in 4..9 -> 2
                        in 10..19 -> 5
                        else -> 10
                    }
                    step(direction * points)
                    val ended = withTimeoutOrNull(100L) {
                        waitForUpOrCancellation()?.consume()
                        true
                    }
                    if (ended == true) break
                    repeats++
                }
            }
        }
        .semantics { contentDescription = if (raise) "Increase media volume" else "Decrease media volume" },
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(30.dp).background(Aw.SurfaceRaised, CircleShape), contentAlignment = Alignment.Center) {
            Text(if (raise) "+" else "−", color = Aw.Text.copy(alpha = if (enabled) 1f else 0.38f), fontSize = 18.sp)
        }
    }
}
