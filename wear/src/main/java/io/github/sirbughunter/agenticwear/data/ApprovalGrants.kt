package io.github.sirbughunter.agenticwear.data

/**
 * Choices beyond "allow once" that the bridge relays from T3: remember an allow for the rest of the session, or always.
 * Weakest first. The bridge offers only the ones T3 itself listed on that request.
 */
internal val APPROVAL_GRANTS = listOf("session", "always")

/** A grant belongs only to an allow of a T3 card (never a decline, never a "this chat" native-app approval). */
internal fun isValidApprovalGrant(approve: Boolean, approvalScope: String?, grant: String?): Boolean =
    grant == null || (approve && approvalScope == null && grant in APPROVAL_GRANTS)

/** The T3 card a grant may be sent for: a T3 approval token that the bridge offered this exact grant on. */
internal fun isT3ApprovalToken(approvalId: String?): Boolean = approvalId?.startsWith("t3-approval:") == true
