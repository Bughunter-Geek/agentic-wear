package io.github.sirbughunter.agenticwear.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Reading intent changes on input, before any scroll animation or new content layout. */
internal class ChatScrollIntent {
    var followLatest by mutableStateOf(true)
        private set
    private var userScrolling = false
    /** Counts the reader's own scroll input, so an automatic correction can tell it has been taken over. */
    var inputs = 0
        private set
    private var towardsLatest = false

    fun userInput(delta: Float) {
        if (delta == 0f || !delta.isFinite()) return
        inputs++
        followLatest = false
        userScrolling = true
        towardsLatest = delta > 0f
    }

    fun settled(atLatest: Boolean) {
        if (userScrolling) followLatest = towardsLatest && atLatest
        userScrolling = false
    }

    fun jumpToLatest() {
        userScrolling = false
        followLatest = true
    }
}
