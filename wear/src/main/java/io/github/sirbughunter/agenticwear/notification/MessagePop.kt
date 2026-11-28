package io.github.sirbughunter.agenticwear.notification

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import io.github.sirbughunter.agenticwear.R
import io.github.sirbughunter.agenticwear.ui.WatchAppAudio
import io.github.sirbughunter.agenticwear.model.AlertKind

internal const val POP_DEBOUNCE_MILLIS = 300L

/** In-app media feedback: ringer mode is ignored; while the app is open on screen, sounds play through Do Not Disturb. */
internal fun shouldPlayPop(enabled: Boolean, interruptionFilter: Int, appInForeground: Boolean = false): Boolean =
    enabled &&
        (appInForeground ||
            interruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL ||
            interruptionFilter == NotificationManager.INTERRUPTION_FILTER_UNKNOWN)

internal fun popDebounced(nowMillis: Long, lastPlayMillis: Long?): Boolean =
    lastPlayMillis != null && nowMillis - lastPlayMillis in 0 until POP_DEBOUNCE_MILLIS

enum class AppSound { POP, ERROR, SEND }

/**
 * Playback level per clip (the clips themselves stay as chosen by ear). Measured loudness of the sounding part:
 * arrival -9.7 dBFS, send -17.6, error -15.1. These bring all three to about -20 dBFS, the error a little
 * louder because its low pitch sounds quieter on the Watch speaker.
 */
internal fun appSoundVolume(sound: AppSound): Float = when (sound) {
    AppSound.POP -> 0.27f     // -11.3 dB
    AppSound.SEND -> 0.76f    // -2.4 dB
    AppSound.ERROR -> 0.64f   // -3.9 dB
}

/** Foreground presentation of an alert: errors get the error sound instead of the pop. */
internal fun alertSound(presentation: AlertPresentation, kind: AlertKind): AppSound? = when (presentation) {
    AlertPresentation.POP, AlertPresentation.NOTIFY_AND_POP -> if (kind == AlertKind.ERROR) AppSound.ERROR else AppSound.POP
    else -> null
}

/** True the first time [key] is seen; remembers the most recent [max] keys. */
internal fun firstErrorSighting(seen: MutableList<String>, key: String, max: Int = 20): Boolean {
    if (key.isBlank() || key in seen) return false
    seen.add(key)
    while (seen.size > max) seen.removeAt(0)
    return true
}

internal object MessagePop {
    private var pool: SoundPool? = null
    private val soundIds = HashMap<AppSound, Int>()
    private val loaded = HashSet<Int>()
    private val queued = HashSet<Int>()
    private val volumes = HashMap<Int, Float>()
    private var lastPlayMillis: Long? = null
    private var lastPlaySound: AppSound? = null
    private val seenErrors = ArrayList<String>()
    private val lastArrival = HashMap<String, Long>()

    /** The arrival sound for a finished reply in [threadId], once per reply across the chat and alert paths. */
    @Synchronized
    fun playArrival(context: Context, enabled: Boolean, threadId: String) {
        val now = SystemClock.elapsedRealtime()
        if (arrivalAlreadyAnnounced(now, lastArrival[threadId])) return
        if (lastArrival.size >= 32) lastArrival.clear()
        lastArrival[threadId] = now
        play(context, enabled, AppSound.POP)
    }

    /** The first key identifies the error (event/request id); the rest are only registered so other paths don't repeat it. */
    @Synchronized
    fun playErrorOnce(context: Context, enabled: Boolean, key: String, vararg alsoSeen: String) {
        val fresh = firstErrorSighting(seenErrors, key)
        alsoSeen.forEach { firstErrorSighting(seenErrors, it) }
        if (fresh) play(context, enabled, AppSound.ERROR)
    }

    @Synchronized
    fun play(context: Context, enabled: Boolean, sound: AppSound = AppSound.POP) {
        try {
            val app = context.applicationContext
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val filter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
            if (!shouldPlayPop(enabled, filter, AppForeground.isForeground)) return
            val now = SystemClock.elapsedRealtime()
            if (sound == lastPlaySound && popDebounced(now, lastPlayMillis)) return
            lastPlayMillis = now
            lastPlaySound = sound
            val sp = pool ?: SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .build()
                .also { created ->
                    pool = created
                    created.setOnLoadCompleteListener { p, id, status ->
                        synchronized(this) {
                            if (status == 0) {
                                loaded.add(id)
                                if (queued.remove(id)) runCatching { val v = volumes[id] ?: 1f; p.play(id, v, v, 1, 0, 1f) }
                            }
                        }
                    }
                    soundIds[AppSound.POP] = created.load(app, R.raw.message_pop, 1)
                    soundIds[AppSound.ERROR] = created.load(app, R.raw.message_error, 1)
                    soundIds[AppSound.SEND] = created.load(app, R.raw.message_send, 1)
                }
            val id = soundIds[sound] ?: return
            val volume = appSoundVolume(sound)
            volumes[id] = volume
            val raw = when (sound) {
                AppSound.POP -> R.raw.message_pop
                AppSound.ERROR -> R.raw.message_error
                AppSound.SEND -> R.raw.message_send
            }
            WatchAppAudio.oneShot(volume) { WatchAppAudio.rawSound(app, raw) }
            if (id in loaded) sp.play(id, volume, volume, 1, 0, 1f) else queued.add(id)
        } catch (_: Throwable) {
        }
    }
}
