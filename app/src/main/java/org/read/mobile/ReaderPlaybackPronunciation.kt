package org.read.mobile

internal enum class SpeechPronunciationHintKind {
    SubstituteText,
    SpellOut
}

internal data class SpeechPronunciationHint(
    val start: Int,
    val end: Int,
    val spokenText: String,
    val kind: SpeechPronunciationHintKind
)

internal data class SpeechOffsetMapping(
    val spokenStart: Int,
    val spokenEnd: Int,
    val originalStart: Int,
    val originalEnd: Int,
    val replaced: Boolean
)

internal data class SpeechPlaybackPlan(
    val spokenText: String,
    val mappings: List<SpeechOffsetMapping>
) {
    fun mapSpokenOffsetToOriginal(offset: Int, preferEnd: Boolean = false): Int {
        if (mappings.isEmpty()) {
            return offset.coerceAtLeast(0)
        }

        val clampedOffset = offset.coerceAtLeast(0)
        val mapping = mappings.firstOrNull { clampedOffset in it.spokenStart..it.spokenEnd }
            ?: mappings.last()

        if (!mapping.replaced) {
            val delta = (clampedOffset - mapping.spokenStart).coerceAtLeast(0)
            return (mapping.originalStart + delta).coerceIn(mapping.originalStart, mapping.originalEnd)
        }

        val originalLength = (mapping.originalEnd - mapping.originalStart).coerceAtLeast(1)
        val spokenLength = (mapping.spokenEnd - mapping.spokenStart).coerceAtLeast(1)
        val relative = (clampedOffset - mapping.spokenStart).toFloat() / spokenLength.toFloat()
        val projected = if (preferEnd) {
            mapping.originalStart + kotlin.math.ceil(relative * originalLength.toDouble()).toInt()
        } else {
            mapping.originalStart + kotlin.math.floor(relative * originalLength.toDouble()).toInt()
        }
        return projected.coerceIn(mapping.originalStart, mapping.originalEnd)
    }
}

private val SPEECH_GAP = Regex(" {2,}")

internal fun pronunciationHintsForPlayback(text: String): List<SpeechPronunciationHint> {
    if (text.isBlank()) {
        return emptyList()
    }

    // The user's own fixes take priority over the built-in rules.
    val hints = UserPronunciationRules.hints(text).toMutableList()

    fun overlaps(start: Int, end: Int): Boolean =
        hints.any { start < it.end && end > it.start }

    // Address masks use source-width gaps. Collapse them only in the spoken
    // string so range callbacks after an address map back to the printed word.
    if ("  " in text) {
        SPEECH_GAP.findAll(text).forEach { gap ->
            val start = gap.range.first
            val end = gap.range.last + 1
            val space = if (end < text.length && text[end] in ".,;:!?") "" else " "
            if (!overlaps(start, end)) hints += SpeechPronunciationHint(
                start, end, space, SpeechPronunciationHintKind.SubstituteText)
        }
    }

    forEachAbbreviation(text) { match, rule ->
        val start = match.range.first
        val end = match.range.last + 1
        if (!overlaps(start, end)) {
            val suffix = when {
                rule.canEndSentence && endsSentence(text, end) -> "."
                text.getOrNull(end)?.isDigit() == true -> " "
                else -> ""
            }
            hints += SpeechPronunciationHint(start, end, rule.spokenText + suffix, SpeechPronunciationHintKind.SubstituteText)
        }
    }

    personalNames(text).forEach { name ->
        val initials = name.groups[2]!!
        INITIAL.findAll(initials.value).forEach { initial ->
            val start = initials.range.first + initial.range.first
            if (!overlaps(start, start + 2)) hints += SpeechPronunciationHint(start, start + 2,
                if (initial.value.first() == 'v') "versus" else LETTER_NAMES[initial.value.first() - 'A'],
                SpeechPronunciationHintKind.SubstituteText)
        }
    }

    DottedInitialisms.inProse.findAll(text).forEach { match ->
        val start = match.range.first
        val end = match.range.last + 1
        if (overlaps(start, end)) {
            return@forEach
        }

        val suffix = if (match.value.endsWith('.') && endsSentence(text, end)) "." else ""
        hints += SpeechPronunciationHint(start, end,
            spelledInitials(match.value) + suffix,
            SpeechPronunciationHintKind.SpellOut)
    }

    return hints.sortedBy { it.start }
}

internal fun buildSpeechPlaybackPlan(segmentText: String, startOffset: Int = 0): SpeechPlaybackPlan {
    val start = startOffset.coerceIn(0, segmentText.length)
    val text = segmentText.substring(start)
    val allHints = pronunciationHintsForPlayback(segmentText)
    val hints = if (start == 0) allHints else allHints.mapNotNull { hint ->
        if (hint.end <= start) return@mapNotNull null
        // On a mid-initialism resume, replay one token rather than send ".i."
        // to the voice. Range callbacks still refer to the unplayed source suffix.
        if (hint.start < start && !DottedInitialisms.isToken(segmentText.substring(hint.start, hint.end))) {
            return@mapNotNull null
        }
        hint.copy(start = maxOf(0, hint.start - start), end = hint.end - start)
    }
    if (hints.isEmpty()) {
        return SpeechPlaybackPlan(
            spokenText = text,
            mappings = listOf(
                SpeechOffsetMapping(
                    spokenStart = 0,
                    spokenEnd = text.length,
                    originalStart = 0,
                    originalEnd = text.length,
                    replaced = false
                )
            )
        )
    }

    val builder = StringBuilder()
    val mappings = mutableListOf<SpeechOffsetMapping>()
    var originalIndex = 0

    fun appendPlain(until: Int) {
        if (until <= originalIndex) {
            return
        }
        val slice = text.substring(originalIndex, until)
        val spokenStart = builder.length
        builder.append(slice)
        mappings += SpeechOffsetMapping(
            spokenStart = spokenStart,
            spokenEnd = builder.length,
            originalStart = originalIndex,
            originalEnd = until,
            replaced = false
        )
        originalIndex = until
    }

    hints.forEach { hint ->
        appendPlain(hint.start)
        val spokenStart = builder.length
        builder.append(hint.spokenText)
        mappings += SpeechOffsetMapping(
            spokenStart = spokenStart,
            spokenEnd = builder.length,
            originalStart = hint.start,
            originalEnd = hint.end,
            replaced = true
        )
        originalIndex = hint.end
    }

    appendPlain(text.length)

    return SpeechPlaybackPlan(
        spokenText = builder.toString(),
        mappings = mappings
    )
}

// This is a same-length copy used only for finding utterance boundaries. Never
// pass the masked string to the engine or use it as displayed text.
internal fun speechBoundaryMask(text: String): String {
    val mask = text.toCharArray()
    fun protect(start: Int, end: Int) = mask.fill('\u2024', start, end)
    forEachAbbreviation(text) { match, rule ->
        val end = match.range.last + 1
        protect(match.range.first, if (rule.canEndSentence && endsSentence(text, end)) end - 1 else end)
    }
    fun protectFinalDot(match: MatchResult) {
        val last = match.range.last
        protect(match.range.first, if (text[last] == '.' && endsSentence(text, last + 1)) last else last + 1)
    }
    DottedInitialisms.inProse.findAll(text).forEach(::protectFinalDot)
    BOUNDARY_ONLY.findAll(text).forEach(::protectFinalDot)
    personalNames(text).forEach { protect(it.range.first, it.range.last + 1) }
    UserPronunciationRules.hints(text).forEach { hint ->
        // Preserve terminal punctuation on a rule but never split inside it.
        val last = hint.end - 1
        protect(hint.start, if (text[last] in ".!?" && endsSentence(text, hint.end)) last else hint.end)
    }
    return mask.concatToString()
}

private val SENTENCE_START = Regex("""(?:The|A|An|I|We|He|She|It|They|This|That|These|Those|There|Then|Next|But|However|Another)\b""")
private val CLOSERS = "\"'\u201d\u2019)]"
internal fun endsSentence(text: String, end: Int): Boolean {
    var next = end
    while (next < text.length && text[next] in CLOSERS) next++
    if (next == text.length || text[next] == '\n') return true
    if (!text[next].isWhitespace()) return false
    while (next < text.length && text[next].isWhitespace()) next++
    return next == text.length || SENTENCE_START.matchesAt(text, next)
}

private val BOUNDARY_ONLY = Regex("""(?i)(?<![\p{L}\d])(?:st|sr|jr)\.(?![\p{L}\d])""")

private const val NAME_SPACE = """[\p{Zs}\t]+"""
private val PERSONAL_NAME = Regex(
    """(?<![\p{L}\d])(\p{Lu}[\p{L}'\u2019-]*\p{Ll})$NAME_SPACE((?:[A-Zv]\.$NAME_SPACE)+)(\p{Lu}[\p{L}'\u2019-]*\p{Ll})\b"""
)
private val NUMBER_LABELS = setOf("chapter", "volume", "part", "section", "appendix", "act", "book", "type", "level", "class", "grade", "war", "plan")
private val REGNAL_TITLE = Regex("""(?i)\b(?:king|queen|pope|emperor)\s+$""")
private fun personalNames(text: String) = PERSONAL_NAME.findAll(text).filter { match ->
    match.groupValues[1].lowercase() !in NUMBER_LABELS &&
        !SENTENCE_START.matches(match.groupValues[3]) &&
        !REGNAL_TITLE.containsMatchIn(text.substring((match.range.first - 12).coerceAtLeast(0), match.range.first))
}

private val INITIAL = Regex("""[A-Zv]\.""")
private val LETTER_NAMES = "ay bee cee dee ee eff gee aitch eye jay kay el em en oh pee cue ar ess tee you vee double-you ex why zee".split(" ")

internal fun spelledInitials(token: String): String =
    DottedInitialisms.letters(token).map { LETTER_NAMES[it.uppercaseChar() - 'A'] }.joinToString(" ")

internal fun pronunciationEditorDefault(word: String): String {
    if (!DottedInitialisms.isToken(word)) return word
    return buildSpeechPlaybackPlan(word).spokenText.removeSuffix(".")
}

private data class Abbreviation(val spokenText: String, val canEndSentence: Boolean,
                                val beforeNumber: Boolean, val beforeName: Boolean)

private val abbreviations: Map<String, Abbreviation> = buildMap {
    fun group(vararg entries: Pair<String, String>, canEndSentence: Boolean = false,
              beforeNumber: Boolean = false, beforeName: Boolean = false) {
        for ((token, spoken) in entries) put(token, Abbreviation(spoken, canEndSentence, beforeNumber, beforeName))
    }
    group("mr" to "Mister", "mrs" to "Misses", "ms" to "Miss", "dr" to "Doctor")
    group("prof" to "Professor",
        "sen" to "Senator", "rep" to "Representative", "gov" to "Governor", "lt" to "Lieutenant",
        "sgt" to "Sergeant", "capt" to "Captain", "gen" to "General", "col" to "Colonel", "rev" to "Reverend",
        beforeName = true)
    group("vs" to "versus", "approx" to "approximately", "cf" to "compare", "e.g" to "for example", "i.e" to "that is")
    group("et al" to "and colleagues", "a.m" to "A M", "p.m" to "P M", "etc" to "et cetera", "ph.d" to "P H D",
        "m.d" to "M D", "u.s" to "United States", "u.s.a" to "United States", "u.k" to "United Kingdom",
        "e.u" to "European Union", "u.n" to "United Nations", canEndSentence = true)
    group("no" to "number", "vol" to "volume", "fig" to "Figure", "figs" to "Figures", "eq" to "equation",
        "eqs" to "equations", "ref" to "reference", "refs" to "references", "pp" to "pages",
        "jan" to "January", "feb" to "February", "mar" to "March", "apr" to "April", "jun" to "June",
        "jul" to "July", "aug" to "August", "sep" to "September", "sept" to "September", "oct" to "October",
        "nov" to "November", "dec" to "December", beforeNumber = true)
}

private val abbreviationTokens = abbreviations.keys.sortedByDescending { it.length }.joinToString("|") { key ->
    key.split('.').joinToString("""\.${DottedInitialisms.GAP}""") { Regex.escape(it) }
}
private val abbreviationPattern = Regex("""(?i)(?<![\p{L}\d._@/])($abbreviationTokens)\.(?!\p{L})""")
private inline fun forEachAbbreviation(text: String, visit: (MatchResult, Abbreviation) -> Unit) {
    if ('.' !in text) return
    for (match in abbreviationPattern.findAll(text)) {
        val end = match.range.last + 1
        val key = match.groupValues[1].filterNot { it.isWhitespace() && '.' in match.groupValues[1] }.lowercase()
        val rule = abbreviations[key] ?: continue
        if (rule.beforeNumber || rule.beforeName) {
            var next = end
            while (next < text.length && text[next].isWhitespace()) next++
            if (rule.beforeNumber && text.getOrNull(next)?.isDigit() != true) continue
            if (rule.beforeName && (text.getOrNull(next)?.isUpperCase() != true || endsSentence(text, end))) continue
        } else if (text.getOrNull(end)?.isDigit() == true) continue
        visit(match, rule)
    }
}
