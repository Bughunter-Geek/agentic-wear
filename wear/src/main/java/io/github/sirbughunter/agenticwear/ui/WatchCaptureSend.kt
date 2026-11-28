package io.github.sirbughunter.agenticwear.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One tap on Send. Only the final part can deliver the capture to its destination. */
internal class WatchCaptureSend(val destination: String) {
    // The UI owns the job. Dispatch runs on IO and must agree with the UI about who won.
    private var job: Job? = null
    private var cancelled = false
    private var finalPartStarted = false

    fun start(scope: CoroutineScope, upload: suspend () -> Unit) {
        check(job == null)
        job = scope.launch { upload() }
    }

    @Synchronized
    fun beforeSendPart(isFinal: Boolean) {
        if (cancelled) throw CancellationException("Watch capture cancelled")
        if (isFinal) finalPartStarted = true
    }

    /** Returns true if delivery was already possible when the user cancelled. */
    fun cancel(): Boolean {
        val deliveryPossible = synchronized(this) {
            cancelled = true
            finalPartStarted
        }
        job?.cancel()
        return deliveryPossible
    }
}
