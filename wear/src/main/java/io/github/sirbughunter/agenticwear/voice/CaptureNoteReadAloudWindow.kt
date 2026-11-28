package io.github.sirbughunter.agenticwear.voice

/** Main-thread policy shared by the recording service and chat. UI capture state can clear before the mic stops. */
internal class CaptureNoteReadAloudWindow {
    private var owner: String? = null
    private var silentThrough = Long.MIN_VALUE
    val recording: Boolean get() = owner != null

    fun claim(id: String): Boolean {
        if (owner != null && owner != id) return false
        owner = id
        return true
    }

    fun finish(id: String, elapsedMillis: Long) {
        if (owner != id) return
        silentThrough = elapsedMillis
        owner = null
    }

    // ReplyArrived uses elapsedRealtime too. An arrival can be delivered after the microphone closes.
    fun allowsArrival(arrivedAtMillis: Long): Boolean = !recording && arrivedAtMillis > silentThrough
}
