package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatRole

/** Native async questions also carry a plain-text title/options fallback for clients without cards. */
internal fun questionMessageBody(message: ChatMessage): String {
    if (!message.showsPendingQuestion || message.role != ChatRole.ASSISTANT || message.questions.size != 1) return message.text
    val question = message.questions.single()
    val fallback = (listOf(question.title) + question.options.map { "- $it" }).joinToString("\n")
    fun normalized(value: String) = value.trim().replace(Regex("\\s+"), " ")
    val body = normalized(message.text)
    if (body == normalized(fallback) || body == normalized(question.title)) return ""
    // Only remove a complete metadata-backed block; quoted code and other prose stay intact.
    val text = message.text.replace("\r\n", "\n").trim()
    if (!text.contains("```") && !text.contains("~~~")) {
        if (text.endsWith("\n\n$fallback")) return text.removeSuffix("\n\n$fallback").trimEnd()
        if (text.startsWith("$fallback\n\n")) return text.removePrefix("$fallback\n\n").trimStart()
    }
    return message.text
}
