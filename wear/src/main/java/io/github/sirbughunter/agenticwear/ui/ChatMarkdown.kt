package io.github.sirbughunter.agenticwear.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Text

@Composable
internal fun MarkdownMessageText(
    markdown: String,
    color: Color,
    accent: Color,
    codeBackground: Color,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 12.sp,
    lineHeight: TextUnit = 16.sp,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val rendered = rememberChatMarkdown(markdown, color, accent, codeBackground, fontSize)
    Text(
        text = rendered,
        modifier = modifier,
        color = color,
        fontSize = fontSize,
        lineHeight = lineHeight,
        maxLines = maxLines,
        overflow = overflow,
    )
}

internal fun markdownToAnnotatedString(
    markdown: String,
    color: Color = Color.White,
    accent: Color = Color.Cyan,
    codeBackground: Color = Color.DarkGray,
    fontSize: TextUnit = 12.sp,
): AnnotatedString = buildAnnotatedString {
    val lines = markdown
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .trim('\n')
        .lines()
    var inCodeFence = false
    val lastContentLine = lines.indexOfLast { !it.trimStart().startsWith("```") }
    lines.forEachIndexed { index, rawLine ->
        val line = rawLine.trimEnd()
        if (line.trimStart().startsWith("```")) {
            inCodeFence = !inCodeFence
            return@forEachIndexed
        }
        val paragraphStart = length
        val listMarker = if (inCodeFence) null else when {
            UNORDERED_LIST.matches(line) -> "• "
            ORDERED_LIST.matches(line) -> "${ORDERED_LIST.matchEntire(line)!!.groupValues[1]}. "
            else -> null
        }
        when {
            inCodeFence -> withStyle(
                SpanStyle(
                    color = color,
                    background = codeBackground,
                    fontFamily = FontFamily.Monospace,
                    fontSize = (fontSize.value - 1f).coerceAtLeast(8f).sp,
                ),
            ) {
                append(if (line.isEmpty()) " " else line)
            }.also { addStringAnnotation(READ_ALOUD_CODE, "", paragraphStart, length) }
            HEADING.matches(line) -> {
                val match = HEADING.matchEntire(line)!!
                val level = match.groupValues[1].length
                val headingSize = (fontSize.value + when (level) {
                    1 -> 4f
                    2 -> 3f
                    3 -> 2f
                    else -> 1f
                }).sp
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = headingSize)) {
                    appendInlineMarkdown(match.groupValues[2], color, accent, codeBackground, fontSize)
                }
            }
            UNORDERED_LIST.matches(line) -> {
                val content = UNORDERED_LIST.matchEntire(line)!!.groupValues[1]
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append("• ") }
                appendInlineMarkdown(content, color, accent, codeBackground, fontSize)
            }
            ORDERED_LIST.matches(line) -> {
                val match = ORDERED_LIST.matchEntire(line)!!
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) {
                    append("${match.groupValues[1]}. ")
                }
                appendInlineMarkdown(match.groupValues[2], color, accent, codeBackground, fontSize)
            }
            BLOCK_QUOTE.matches(line) -> {
                val content = BLOCK_QUOTE.matchEntire(line)!!.groupValues[1]
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append("│ ") }
                withStyle(SpanStyle(color = color.copy(alpha = 0.88f), fontStyle = FontStyle.Italic)) {
                    appendInlineMarkdown(content, color, accent, codeBackground, fontSize)
                }
            }
            HORIZONTAL_RULE.matches(line) -> Unit
            else -> appendInlineMarkdown(line, color, accent, codeBackground, fontSize)
        }
        if (index < lastContentLine) append('\n')
        if (listMarker != null && length > paragraphStart) {
            val spaces = line.takeWhile { it.isWhitespace() }.sumOf { if (it == '\t') 4 else 1 }
            val inset = (0.5f + (spaces / 2).coerceAtMost(4)) * fontSize.value
            val markerWidth = maxOf(1.25f, listMarker.length * 0.65f) * fontSize.value
            addStyle(ParagraphStyle(textIndent = TextIndent(inset.sp, (inset + markerWidth).sp)), paragraphStart, length)
        }
    }
}

private fun AnnotatedString.Builder.appendInlineMarkdown(
    source: String,
    color: Color,
    accent: Color,
    codeBackground: Color,
    fontSize: TextUnit,
) {
    var index = 0
    while (index < source.length) {
        val match = INLINE_TOKEN.find(source, index)
        if (match == null) {
            append(source.substring(index))
            return
        }
        if (match.range.first > index) append(source.substring(index, match.range.first))
        val token = match.value
        when {
            token.startsWith("\\") -> append(token.drop(1))
            token.startsWith("![") -> {
                val label = match.groups[1]?.value.orEmpty().ifBlank { "Image" }
                withStyle(SpanStyle(color = color.copy(alpha = 0.8f), fontStyle = FontStyle.Italic)) {
                    append(decodeMarkdownEntities(label))
                }
            }
            token.startsWith("[") -> withStyle(
                SpanStyle(color = accent, textDecoration = TextDecoration.Underline),
            ) {
                append(decodeMarkdownEntities(match.groups[2]?.value.orEmpty()))
            }
            token.startsWith("**") || token.startsWith("__") -> withStyle(
                SpanStyle(fontWeight = FontWeight.Bold),
            ) {
                appendInlineMarkdown(token.substring(2, token.length - 2), color, accent, codeBackground, fontSize)
            }
            token.startsWith("~~") -> withStyle(
                SpanStyle(textDecoration = TextDecoration.LineThrough),
            ) {
                appendInlineMarkdown(token.substring(2, token.length - 2), color, accent, codeBackground, fontSize)
            }
            token.startsWith("`") -> withStyle(
                SpanStyle(
                    color = accent,
                    background = codeBackground,
                    fontFamily = FontFamily.Monospace,
                    fontSize = (fontSize.value - 1f).coerceAtLeast(8f).sp,
                ),
            ) {
                append(token.substring(1, token.length - 1))
            }
            token.startsWith("*") || token.startsWith("_") -> withStyle(
                SpanStyle(fontStyle = FontStyle.Italic),
            ) {
                appendInlineMarkdown(token.substring(1, token.length - 1), color, accent, codeBackground, fontSize)
            }
            token.startsWith("&") -> append(decodeMarkdownEntities(token))
            else -> append(token)
        }
        index = match.range.last + 1
    }
}

/** Marks fenced code lines, which read-aloud names instead of spelling out. */
internal const val READ_ALOUD_CODE = "read-aloud-code"
internal val HEADING = Regex("^\\s*(#{1,6})\\s+(.+)$")
internal val UNORDERED_LIST = Regex("^\\s*[-+*]\\s+(.+)$")
internal val ORDERED_LIST = Regex("^\\s*(\\d+)[.)]\\s+(.+)$")
internal val BLOCK_QUOTE = Regex("^\\s*>\\s?(.*)$")
internal val HORIZONTAL_RULE = Regex("^\\s*(?:-{3,}|_{3,}|\\*{3,})\\s*$")
// Decode only after tokenization: encoded Markdown punctuation remains ordinary
// text, and inline/fenced code plus escaped ampersands retain their exact source.
private const val ENTITY_PATTERN = "&(?:#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|lt|gt|quot|apos|nbsp);"
private val MARKDOWN_ENTITY = Regex(ENTITY_PATTERN)
private fun decodeMarkdownEntities(text: String): String = MARKDOWN_ENTITY.replace(text) { match ->
    val entity = match.value.substring(1, match.value.length - 1)
    when (entity) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        "nbsp" -> "\u00a0"
        else -> {
            val hex = entity.startsWith("#x", ignoreCase = true)
            val point = entity.drop(if (hex) 2 else 1).toIntOrNull(if (hex) 16 else 10)
            if (point == null || point == 0 || point in 0xD800..0xDFFF || !Character.isValidCodePoint(point)) "\uFFFD"
            else String(Character.toChars(point))
        }
    }
}

private val INLINE_TOKEN = Regex(
    """\\.|!\[([^]]*)]\([^)]*\)|\[([^]]+)]\([^)]*\)|\*\*.+?\*\*|__.+?__|~~.+?~~|`[^`]+`|\*[^*\n]+\*|_[^_\n]+_""" + "|$ENTITY_PATTERN",
)
