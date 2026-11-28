package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage

/** How long a finger must stay down before a remembered grant is armed. Deliberate, because these outlive the request. */
internal const val HOLD_SESSION_MS = 500L
internal const val HOLD_ALWAYS_MS = 800L

/** One way to answer an allow. [grant] is what the bridge is told; [holdMs] is 0 for a plain tap. */
internal enum class ApprovalChoice(val grant: String?, val holdMs: Long, val label: String, val remembered: String) {
    ONCE(null, 0L, "Allow once", "Allowed"),
    SESSION("session", HOLD_SESSION_MS, "This session", "Allowed for this session"),
    ALWAYS("always", HOLD_ALWAYS_MS, "Always", "Always allowed"),
}

/** The choices to show: allow once, plus only the grants the bridge says T3 offered. Never more than T3 listed. */
internal fun approvalChoices(grants: List<String>): List<ApprovalChoice> =
    ApprovalChoice.entries.filter { it.grant == null || it.grant in grants }

/** A hold arms its choice only once the finger has been down long enough; a tap never does. */
internal fun isHoldArmed(choice: ApprovalChoice, heldMs: Long): Boolean = choice.holdMs > 0L && heldMs >= choice.holdMs

internal fun choiceForGrant(grant: String?): ApprovalChoice = ApprovalChoice.entries.firstOrNull { it.grant == grant } ?: ApprovalChoice.ONCE

/** The question and its optional source line, taken from the bridge's separate fields. */
internal data class ApprovalLayout(val title: String, val source: String?)

/**
 * The bridge sends the card text whole and also in pieces. The pieces are used only when they reproduce the whole text
 * exactly, so what is laid out is always what the bridge says is being approved; anything else is shown as plain text.
 */
internal fun approvalLayout(message: ChatMessage): ApprovalLayout? {
    val title = message.approvalTitle ?: return null
    val source = message.approvalSource
    val whole = if (source == null) title else "$title\n\n$source"
    return if (message.text == whole) ApprovalLayout(title, source) else null
}

/** Spans of the question that sit between double quotes (tool and app names), for emphasis only; no character is dropped. */
internal fun quotedSpans(text: String): List<IntRange> {
    val spans = mutableListOf<IntRange>()
    var open = -1
    text.forEachIndexed { index, char ->
        if (char == '"') if (open < 0) open = index else { spans += open..index; open = -1 }
    }
    return spans
}
