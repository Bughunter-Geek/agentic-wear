package io.github.sirbughunter.agenticwear.ui

/** Limit full automatic SessionSync requests while visible inbox polling continues independently. */
internal class SessionRefreshCadence {
    private var lastStartedAtMillis: Long? = null

    @Synchronized fun tryBegin(nowMillis: Long, explicit: Boolean): Boolean {
        val previous = lastStartedAtMillis
        if (!explicit && previous != null && nowMillis >= previous && nowMillis - previous < 60_000L) return false
        lastStartedAtMillis = nowMillis
        return true
    }
}

/** All Chats has its own sessionsRefreshError; saved operation errors stay with their original screen. */
internal fun errorForSessionList(screen: WearScreen, savedError: String?): String? =
    if (screen == WearScreen.SESSIONS || screen == WearScreen.ACTIVITY) null else savedError

/** A user tap can replace a quiet sync; another background trigger cannot. */
internal fun canBeginSessionRefresh(active: Boolean, explicit: Boolean, activeExplicit: Boolean): Boolean =
    !active || explicit && !activeExplicit

/** Only an initial unknown inventory needs an automatic spinner, even if zero chats exist. */
internal fun showSessionRefreshIndicator(explicit: Boolean, sessionsUpdatedAtMillis: Long): Boolean =
    explicit || sessionsUpdatedAtMillis <= 0L
