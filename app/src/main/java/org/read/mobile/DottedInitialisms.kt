package org.read.mobile

// Horizontal gaps are common in PDF and browser captures. Don't join across
// paragraphs, consume the "I" in "Plan A. I agree", or match inside a URL.
internal object DottedInitialisms {
    const val GAP = """[\p{Zs}\t]*+"""
    private const val LEFT = """(?<![\p{L}\p{N}_.@/])"""
    private const val RIGHT = """(?![\p{L}\p{N}_/@]|\.[\p{L}\p{N}_])"""
    private const val PRINTED = """(?:[A-Za-z]\.$GAP){1,11}[A-Za-z]\."""
    private const val COMPACT = """(?:[A-Za-z]\.){1,11}[A-Za-z]"""
    private val token = Regex("""(?:$PRINTED|$COMPACT)""")
    val inProse = Regex("""$LEFT(?:$PRINTED|$COMPACT|AI)$RIGHT""")

    fun isToken(word: String): Boolean = word == "AI" || ('.' in word && token.matches(word))
    fun letters(word: String) = word.filter(Char::isLetter)
    fun isAi(word: String) = isToken(word) && letters(word).equals("AI", ignoreCase = true)

    // A single rule should cover the printed and compact spellings. The plain
    // alias is uppercase only: a lowercase dotted rule must not match "ai".
    fun rulePattern(word: String): String {
        val initials = letters(word)
        val spaced = initials.toList().joinToString("""\.$GAP""") + """\."""
        val compact = initials.toList().joinToString("""\.""")
        val plain = if (isAi(word)) "|(?-i:AI)" else ""
        return """$LEFT(?:$spaced|$compact$plain)$RIGHT"""
    }
}
