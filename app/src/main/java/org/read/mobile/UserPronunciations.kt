package org.read.mobile

import org.json.JSONArray
import org.json.JSONObject

data class PronunciationRule(
    val word: String,
    val spokenAs: String
)

// User-defined "say X as Y" rules, applied to every sentence before it is
// spoken. Held in memory so speech planning does not touch storage; the
// settings repository keeps it in sync with what is saved.
internal object UserPronunciationRules {
    private class CompiledRule(val regex: Regex, val spokenAs: String)

    @Volatile
    private var compiled: List<CompiledRule> = emptyList()

    private var configured = emptyList<PronunciationRule>()
    @Volatile var revision = 0L
        private set

    @Synchronized fun set(rules: List<PronunciationRule>) {
        if (rules == configured) return
        compiled = rules
            .filter { it.word.isNotBlank() && it.spokenAs.isNotBlank() }
            // Longer words first, so "GPT-4o" wins over "GPT".
            .sortedByDescending { it.word.length }
            .map { rule -> CompiledRule(pronunciationRuleRegex(rule.word), rule.spokenAs.trim()) }
        configured = rules.toList()
        revision++
    }

    fun hints(text: String): List<SpeechPronunciationHint> {
        val rules = compiled
        if (rules.isEmpty() || text.isBlank()) {
            return emptyList()
        }
        val hints = mutableListOf<SpeechPronunciationHint>()
        rules.forEach { rule ->
            rule.regex.findAll(text).forEach { match ->
                val start = match.range.first
                val end = match.range.last + 1
                if (hints.none { start < it.end && end > it.start }) {
                    hints += SpeechPronunciationHint(
                        start = start,
                        end = end,
                        spokenText = if (match.value.endsWith('.') && DottedInitialisms.isToken(match.value) &&
                            endsSentence(text, end) && rule.spokenAs.last() !in ".!?\u2026") {
                            rule.spokenAs + "."
                        } else rule.spokenAs,
                        kind = SpeechPronunciationHintKind.SubstituteText
                    )
                }
            }
        }
        return hints
    }
}

// Whole-word match. A rule written in lower case matches any capitalisation
// ("kubernetes" also fixes "Kubernetes"); a rule with capitals matches exactly,
// so a fix for "US" never changes the word "us".
private val PHRASE_SPACE = Regex("""[\s\p{Zs}]+""")

internal fun pronunciationRuleRegex(word: String): Regex {
    val trimmed = word.trim()
    val literal = trimmed.split(PHRASE_SPACE).joinToString(PHRASE_SPACE.pattern) { Regex.escape(it) }
    val pattern = if (DottedInitialisms.isToken(trimmed)) DottedInitialisms.rulePattern(trimmed)
        else """(?<![\p{L}\p{N}])$literal(?![\p{L}\p{N}])"""
    return if (trimmed.any { it.isUpperCase() }) {
        Regex(pattern)
    } else {
        Regex(pattern, RegexOption.IGNORE_CASE)
    }
}

internal fun pronunciationRulesToJson(rules: List<PronunciationRule>): String {
    val array = JSONArray()
    rules.forEach { rule ->
        array.put(JSONObject().put("word", rule.word).put("spokenAs", rule.spokenAs))
    }
    return array.toString()
}

internal fun pronunciationRulesFromJson(raw: String?): List<PronunciationRule> {
    if (raw.isNullOrBlank()) {
        return emptyList()
    }
    return runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val word = item.optString("word").trim()
            val spokenAs = item.optString("spokenAs").trim()
            PronunciationRule(word, spokenAs).takeIf { word.isNotBlank() && spokenAs.isNotBlank() }
        }
    }.getOrDefault(emptyList())
}
