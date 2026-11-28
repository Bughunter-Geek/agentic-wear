package io.github.sirbughunter.agenticwear.model

import java.net.URLDecoder

/**
 * T3 stores a message that quotes a reply as a Markdown link, `[Assistant quote](t3-citation://v1/...?text=...&comment=...)`.
 * The quoted words and the author's own comment live in that link, so showing the text as-is hides what was said.
 */
sealed interface UserMessagePart {
    data class Text(val text: String) : UserMessagePart
    /**
     * [quote] is the quoted excerpt; [before] the words just ahead of it, for context; [comment] what the author said
     * about it; [messageId] the quoted message's own T3 id, from the link.
     */
    data class Quote(val quote: String, val before: String, val comment: String, val messageId: String = "") : UserMessagePart
}

private val CITATION = Regex("""\[[^\]\n]{0,80}]\((t3-citation://v1/[^)\s]+)\)""")

private fun queryOf(url: String): Map<String, String> = url.substringAfter('?', "").split('&').mapNotNull { pair ->
    val key = pair.substringBefore('=', "").takeIf(String::isNotEmpty) ?: return@mapNotNull null
    key to runCatching { URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
}.toMap()

/** Splits a user message into plain text and quotes, in order; a message without quotes is one text part. */
fun userMessageParts(text: String): List<UserMessagePart> {
    val parts = mutableListOf<UserMessagePart>()
    var last = 0
    for (match in CITATION.findAll(text)) {
        val query = queryOf(match.groupValues[1])
        val quote = query["text"]?.trim().orEmpty()
        if (quote.isEmpty()) continue
        text.substring(last, match.range.first).takeIf { it.isNotBlank() }?.let { parts += UserMessagePart.Text(it.trim()) }
        val messageId = match.groupValues[1].substringBefore('?').removePrefix("t3-citation://v1/").split('/').getOrNull(2)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }.orEmpty()
        parts += UserMessagePart.Quote(quote, query["prefix"].orEmpty(), query["comment"]?.trim().orEmpty(), messageId)
        last = match.range.last + 1
    }
    if (parts.isEmpty()) return listOf(UserMessagePart.Text(text))
    text.substring(last).takeIf { it.isNotBlank() }?.let { parts += UserMessagePart.Text(it.trim()) }
    return parts
}

/** The Watch's id for a T3 message: the bridge keeps safe ids and replaces others with a short SHA-256 (`safeT3ItemId`). */
fun t3ItemIdOf(raw: String): String {
    if (Regex("^[A-Za-z0-9_.:-]{1,128}$").matches(raw)) return raw
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    return "t3:" + digest.joinToString("") { "%02x".format(it.toInt() and 255) }.take(32)
}

/** Where the quoted words sit in a reply's displayed text; spacing may differ (line breaks, double spaces). */
fun quoteRangeIn(text: String, quote: String): IntRange? {
    val words = quote.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (words.isEmpty()) return null
    return Regex(words.joinToString("\\s+") { Regex.escape(it) }).find(text)?.range
}

/** What a screen reader says for the message, and what a one-line preview shows. */
fun userMessageSpokenText(text: String): String = userMessageParts(text).joinToString(" ") { part ->
    when (part) {
        is UserMessagePart.Text -> part.text
        is UserMessagePart.Quote -> listOf("Quoting: ${part.quote}", part.comment).filter(String::isNotBlank).joinToString(". ")
    }
}
