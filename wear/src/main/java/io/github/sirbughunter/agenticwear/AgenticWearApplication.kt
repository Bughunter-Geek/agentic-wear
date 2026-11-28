package io.github.sirbughunter.agenticwear

import android.app.Application
import io.github.sirbughunter.agenticwear.data.WatchDeliveryMetrics
import io.github.sirbughunter.agenticwear.data.FirebaseProvider
import io.github.sirbughunter.agenticwear.notification.AgentNotifier
import io.github.sirbughunter.agenticwear.notification.InboxSyncWorker
import io.github.sirbughunter.agenticwear.voice.VoiceSessionService

class AgenticWearApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        WatchDeliveryMetrics.scheduleIfEnabled(this)
        io.github.sirbughunter.agenticwear.ui.AwTheme.load(io.github.sirbughunter.agenticwear.data.AppPreferences(this))
        // Recorder cache files belong to this process. A new process has no live recording from its predecessor.
        cacheDir.listFiles()?.filter { it.isFile && isAbandonedMedia(it.name) }?.forEach { it.delete() }
        AgentNotifier.createChannels(this)
        val currentPair = runCatching { io.github.sirbughunter.agenticwear.data.SecurePairingStore(this).read() }.getOrNull()
        AgentNotifier.cancelStale(this, currentPair?.binding)
        VoiceSessionService.createNotificationChannel(this)
        if (FirebaseProvider.initialize(this)) {
            InboxSyncWorker.enqueueRegistrationRefresh(this)
        }
    }
}

private const val MEDIA_UUID = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
private val abandonedMedia = Regex("(?:agentic-wear-$MEDIA_UUID[.]aac|aw-cap-$MEDIA_UUID[.](?:png|jpg)|aw-clip-$MEDIA_UUID[.]mp4)")

internal fun isAbandonedMedia(name: String): Boolean = abandonedMedia.matches(name)
