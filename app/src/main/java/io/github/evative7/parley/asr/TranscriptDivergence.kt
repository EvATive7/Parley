package io.github.evative7.parley.asr

import java.text.Normalizer
import java.util.Locale

/**
 * Cheap conservative gate for speculative ASR correction.
 *
 * Formatting-only differences are equal. Every remaining word, number, code or polarity difference is
 * substantive; only sentence-edge conversational particles may be ignored.
 */
object TranscriptDivergence {
    private val edgeParticles = listOf("啊", "呀", "哦", "喔", "哈", "嘛", "啦")
    private val whitespace = Regex("\\s+")
    private val spaceAfterCjk = Regex("(?<=[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]) ")
    private val spaceBeforeCjk = Regex(" (?=[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af])")

    fun equivalent(first: String, second: String): Boolean = normalize(first) == normalize(second)

    fun isSubstantive(first: String, second: String): Boolean {
        val left = normalize(first)
        val right = normalize(second)
        if (left == right) return false
        return stripEdgeParticles(left) != stripEdgeParticles(right)
    }

    internal fun normalize(text: String): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val withoutPunctuation = buildString(folded.length) {
            for (character in folded) {
                if (!character.isPunctuation()) append(character)
            }
        }
        val collapsed = withoutPunctuation.trim().replace(whitespace, " ")
        return collapsed
            .replace(spaceAfterCjk, "")
            .replace(spaceBeforeCjk, "")
    }

    private fun stripEdgeParticles(value: String): String {
        var result = value
        var changed: Boolean
        do {
            changed = false
            for (particle in edgeParticles) {
                if (result.startsWith(particle)) {
                    result = result.removePrefix(particle)
                    changed = true
                }
                if (result.endsWith(particle)) {
                    result = result.removeSuffix(particle)
                    changed = true
                }
            }
        } while (changed && result.isNotEmpty())
        return result
    }

    private fun Char.isPunctuation(): Boolean = when (Character.getType(this)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt() -> true
        else -> false
    }
}
