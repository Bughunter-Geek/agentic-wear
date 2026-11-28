package io.github.sirbughunter.agenticwear.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class LiveLevelSamplingGate {
    private val visibleSurfaces = LinkedHashSet<String>()
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    @Synchronized
    fun setVisible(surfaceId: String, visible: Boolean) {
        val changed = if (visible) visibleSurfaces.add(surfaceId) else visibleSurfaces.remove(surfaceId)
        if (changed) _active.value = visibleSurfaces.isNotEmpty()
    }

    @Synchronized
    fun clear() {
        if (visibleSurfaces.isEmpty()) return
        visibleSurfaces.clear()
        _active.value = false
    }
}

@Composable
internal fun ObserveLiveLevelSurface(surfaceId: String, needed: Boolean = true) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val active = needed && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    DisposableEffect(surfaceId, active) {
        LiveVoiceService.setLevelSurfaceVisible(surfaceId, active)
        onDispose {
            LiveVoiceService.setLevelSurfaceVisible(surfaceId, false)
        }
    }
}
