package org.read.mobile

// Prices may be separate accessibility nodes, or the entire ribbon and the
// headline may be one node. Match across boundaries but return original blocks.
private const val INDEX = """(?i:DJIA|Dow(?: Jones)?(?: Industrial Average)?|S&P\s*500|Nasdaq(?: Composite| 100)?|Russell 2000|U\.?S\.? 10 Yr|Nikkei(?: 225)?|Asia Dow|Hang Seng|Shanghai Composite|BSE Sensex|Kospi|FTSE(?: 100)?|DAX|Stoxx 600|VIX|Crude Oil|Brent|Gold|Bitcoin)(?: (?i:futures))?"""
private const val MARKET = """$INDEX|[A-Z]{1,5}"""
private const val NUMBER = """\d[\d,]*(?:\.\d+)?"""
private const val MOVE = """(?:[+\-\u2212\u25b2\u25bc]\s*$NUMBER%?|$NUMBER%)"""
private const val OPENING_BLOCK_LIMIT = 48
private const val OPENING_CHAR_LIMIT = 4096
private val publisherSeparators = listOf(" - ", " | ", " \u2013 ", " \u2014 ")
private val quoteStart = Regex("""^(?:$MARKET)(?=[\s,]|$)""")
private val quote = Regex("""(?:$MARKET)\s+(?:[$]?$NUMBER\s+)?$MOVE(?=$|[\s|\u2022])""")
// Chrome sometimes announces only the *names* of preceding instruments, then
// "U.S. 10 Yr, 27/32, 4.863% rising". A complete tuple distinguishes it from prose.
private const val NAMED_INDEX = """(?:[A-Z][\p{L}\d&.-]*[ \t]+){1,5}Index(?: Spot)?"""
private val spokenQuote = Regex("""(?:$INDEX\s+){0,10}(?:$MARKET|$NAMED_INDEX)\s*,\s*[$]?[+\-\u2212]?\d+(?:,\d{3})*(?:[./]\d+)?\s*,\s*[+\-\u2212]?\d+(?:\.\d+)?%\s+(?i:rising|falling|unchanged)(?=$|[\s|\u2022])""")
private fun quoteAt(text: CharSequence, pos: Int) = spokenQuote.matchAt(text, pos) ?: quote.matchAt(text, pos)
private val lastPrice = Regex("""(?:$MARKET)\s+[$]?$NUMBER""")
private val instrumentName = Regex(INDEX)
private val section = """(?:World|U\.S\.|Business|Politics|Economy|Markets|Finance|Opinion|Technology|Tech|Science|Health|Sports|Lifestyle|Arts|Culture|Real Estate|Personal Finance)"""
private val sectionMenu = Regex("""$section(?:[\s|\u2022]+$section){2,}""", RegexOption.IGNORE_CASE)
private val sectionLabel = Regex(section, RegexOption.IGNORE_CASE)
private val headerControl = Regex("""(?:skip to (?:main content|content|site index)|market data(?: center)?|market snapshot)""", RegexOption.IGNORE_CASE)

private fun isOpeningMenu(text: String) = headerControl.matches(text) || sectionMenu.matches(text)
private fun isQuoteSeparator(ch: Char) = ch.isWhitespace() || ch == '|' || ch == '\u2022'

internal fun titleHasPublisherSuffix(title: String, headline: String): Boolean =
    headline.isNotBlank() && title.startsWith(headline, ignoreCase = true) &&
        publisherSeparators.any { title.startsWith(it, headline.length) }

internal data class ReaderOpening(val headline: String?, val firstBodyIndex: Int)

private val headlineWhitespace = Regex("""[\s\p{Z}]+""")
private fun headlineKey(text: String) = text.trim().replace(headlineWhitespace, " ").lowercase()
    .replace('\u2019', '\'').replace('\u2018', '\'').replace('\u201c', '"').replace('\u201d', '"')

internal fun resolveReaderOpening(title: String, blocks: List<ReaderBlock>, kind: DocumentKind, source: String): ReaderOpening {
    fun usable(text: String) = text.isNotBlank() && !text.equals("Captured text", true) && !looksLikeUrlTitle(text)
    val web = kind == DocumentKind.WEB
    val slug = if (web) storySlug(source) else null
    val confirmed = headlineIndexAfterTopicRail(blocks, slug) { it.text }?.takeIf {
        blocks[it].type == ReaderBlockType.Heading || blocks[it].type == ReaderBlockType.Paragraph
    }
    var headline = confirmed?.let { blocks[it].text.trim() } ?: title.trim().takeIf(::usable)
        ?.takeUnless { web && (isMarketQuoteRibbon(it) || isOpeningMenu(it)) }
    var key = headline?.let(::headlineKey)
    val masthead = key?.let { tab -> publisherSeparators.firstNotNullOfOrNull { sep ->
        tab.substringAfterLast(sep, "").takeIf { it.isNotBlank() }
    } }
    var firstBody = 0
    // Only commit the prefix when we actually find the headline. A short
    // opener, epigraph or later section heading is not a reason to cut prose.
    for (i in (confirmed ?: 0) until minOf(16, blocks.size)) {
        val block = blocks[i]
        val text = block.text.trim()
        if (text.length > OPENING_CHAR_LIMIT) break
        val candidate = headlineKey(text)
        val readable = block.type == ReaderBlockType.Heading || block.type == ReaderBlockType.Paragraph
        val known = key
        val shorterHeadline = web && known != null && titleHasPublisherSuffix(known, candidate) &&
            (block.type == ReaderBlockType.Heading || matchesStorySlug(text, slug))
        if (readable && (candidate == known || shorterHeadline)) {
            if (shorterHeadline) {
                headline = text
                key = candidate
            }
            firstBody = i + 1
            continue
        }
        if (!web) break
        if (text.isBlank() || candidate == masthead || block.type == ReaderBlockType.Metadata || isMarketQuoteRibbon(text) ||
            isOpeningMenu(text) || sectionLabel.matches(text) ||
            classifyArticleChromeBlock(text, block.type, sourceLabel = source).shouldSkip) continue
        if (known == null && readable && usable(text) && (matchesStorySlug(text, slug) ||
            (block.type == ReaderBlockType.Heading && !('|' in text && linkRail.matches(text))))) {
            headline = text
            key = candidate
            firstBody = i + 1
            continue
        }
        if (!linkRail.matches(text) || (firstBody != 0 && '|' !in text)) break
    }
    return ReaderOpening(headline, firstBody)
}

internal fun trimToRepeatedPublicationHeadline(blocks: List<String>): List<String> {
    val tabTitle = blocks.firstOrNull()?.trim() ?: return blocks
    if (publisherSeparators.none { it in tabTitle }) return blocks
    return trimToCorroboratedHeading(blocks, { it }) { titleHasPublisherSuffix(tabTitle, it.trim()) }
}

private val slugSeparator = Regex("""[^\p{L}\p{N}]+""")
private val trailingStoryId = Regex("""-[0-9a-f]{8,}$""")
private val linkRail = Regex("""(?:[\p{Lu}\d][\p{L}\d'-]*|\|)(?: (?:[\p{Lu}\d][\p{L}\d'-]*|\||of|the|and|to|in)){5,}""")

private val trailingMenuAction = Regex("""\b(?:newsletter\s+sign[ -]?up|sign[ -]?up|sign in|log in|subscribe)$""", RegexOption.IGNORE_CASE)
private val adjacentLabels = Regex("""(?:\b\p{Lu}[\p{L}\p{N}'-]*\s+){4}\p{Lu}[\p{L}\p{N}'-]*\b""")

private fun isOpeningTopicRail(text: String): Boolean {
    if (text.length !in 2..512) return false
    if (linkRail.matches(text)) return true
    // A flattened menu can mix a lowercase tagline with a run of link labels.
    // Neither a signup mention nor capitalization alone makes prose disposable.
    val action = trailingMenuAction.find(text) ?: return false
    return text.none { it in ".!?;" } && adjacentLabels.containsMatchIn(text.subSequence(0, action.range.first))
}

private fun storySlug(url: String): String? = runCatching { java.net.URI(url).path }.getOrNull()
    ?.trimEnd('/')?.substringAfterLast('/')?.lowercase()?.replace(trailingStoryId, "")
    ?.takeIf { it.isNotEmpty() }

private fun matchesStorySlug(text: String, slug: String?): Boolean =
    slug != null && slugSeparator.replace(text.lowercase(), "-").trim('-') == slug

private inline fun <T> headlineIndexAfterTopicRail(blocks: List<T>, slug: String?, textOf: (T) -> String): Int? {
    if (slug == null || blocks.size < 2) return null
    for (i in 0 until minOf(6, blocks.size)) {
        val text = textOf(blocks[i]).trim()
        if (i > 0 && text.length <= 512 && matchesStorySlug(text, slug)) return i
        if (!isOpeningTopicRail(text) && !(text.length <= 512 && (isOpeningMenu(text) || isMarketQuoteRibbon(text)))) break
    }
    return null
}

internal fun trimTopicRailBeforeUrlHeadline(blocks: List<String>, url: String?): List<String> {
    val index = headlineIndexAfterTopicRail(blocks, url?.let(::storySlug)) { it } ?: return blocks
    return blocks.subList(index, blocks.size)
}

// Some browsers expose only the instrument labels, not the figures. Use an
// actual heading as the boundary, and never cross an earlier prose paragraph.
internal fun <T> trimToCorroboratedHeading(
    blocks: List<T>, textOf: (T) -> String, isHeading: (T) -> Boolean
): List<T> {
    var evidence = 0
    var consecutiveSections = 0
    for (i in 0 until minOf(OPENING_BLOCK_LIMIT, blocks.size)) {
        val block = blocks[i]
        val text = textOf(block).trim()
        if (sectionLabel.matches(text) && !isHeading(block)) {
            if (++consecutiveSections == 3) evidence += 2
            continue
        }
        consecutiveSections = 0
        if (isHeading(block) && !instrumentName.matches(text) && !isOpeningMenu(text)) {
            return if (evidence >= 2) blocks.subList(i, blocks.size) else blocks
        }
        when {
            isOpeningMenu(text) || isMarketQuoteRibbon(text) -> evidence += 2
            instrumentName.matches(text) -> evidence++
            text.length > 120 || endsLikeWebSentence(text) -> return blocks
        }
    }
    return blocks
}

internal fun isMarketQuoteRibbon(text: String): Boolean {
    var pos = 0
    while (pos < text.length) {
        val row = quoteAt(text, pos) ?: return pos > 0 && lastPrice.matches(text.substring(pos))
        pos = row.range.last + 1
        while (pos < text.length && isQuoteSeparator(text[pos])) pos++
    }
    return pos > 0
}

internal fun <T> trimPublicationOpening(
    blocks: List<T>,
    textOf: (T) -> String,
    withText: (T, String) -> T
): List<T> {
    val first = blocks.firstOrNull()?.let(textOf)?.trimStart() ?: return blocks
    if (!quoteStart.containsMatchIn(first) && !isOpeningMenu(first) && spokenQuote.matchAt(first, 0) == null) return blocks

    val prefix = StringBuilder()
    val starts = mutableListOf<Int>()
    for (i in 0 until minOf(OPENING_BLOCK_LIMIT, blocks.size)) {
        if (prefix.length >= OPENING_CHAR_LIMIT - 1) break
        if (i > 0) prefix.append('\n')
        starts += prefix.length
        val text = textOf(blocks[i])
        prefix.append(text, 0, minOf(text.length, OPENING_CHAR_LIMIT - prefix.length))
    }
    var pos = 0
    var rows = 0
    while (pos < prefix.length) {
        if (isQuoteSeparator(prefix[pos])) { pos++; continue }
        val row = quoteAt(prefix, pos)
        if (row != null) {
            rows++
            pos = row.range.last + 1
            continue
        }
        val end = prefix.indexOf("\n", pos).let { if (it < 0) prefix.length else it }
        if (!isOpeningMenu(prefix.substring(pos, end).trimEnd())) break
        pos = end
    }
    if (pos == 0) return blocks
    val index = starts.indexOfLast { it <= pos }
    val text = textOf(blocks[index])
    val offset = pos - starts[index]
    if (offset == 0) return blocks.subList(index, blocks.size)
    if (offset == text.length) return blocks.subList(index + 1, blocks.size)
    // Never shorten a block at the scan limit, or treat a price in a headline
    // ("Gold +3% Is the Forecast") as a ribbon without corroborating quotes.
    if (pos == prefix.length || rows < 2 || text[offset].isLowerCase()) return blocks.subList(index, blocks.size)
    return listOf(withText(blocks[index], text.substring(offset))) + blocks.subList(index + 1, blocks.size)
}
