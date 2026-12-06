package io.github.evative7.parley.asr

/** Joins independently recognized speech chunks without fusing Latin words or spacing CJK text. */
internal fun joinSpeechParts(parts: Iterable<String>): String = parts.fold("") { text, part ->
    appendSpeechPart(text, part)
}.trim()

internal fun appendSpeechPart(text: String, part: String): String {
    val next = part.trim()
    if (text.isBlank()) return next
    if (next.isEmpty()) return text
    val needsSpace = !text.last().isCjk() && !next.first().isCjk() && !text.last().isWhitespace()
    return text + if (needsSpace) " $next" else next
}

private fun Char.isCjk(): Boolean = code in 0x3400..0x9fff ||
    code in 0x3040..0x30ff || code in 0xac00..0xd7af
