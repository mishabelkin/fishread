package org.read.mobile

import android.text.Spanned
import android.text.style.URLSpan
import org.json.JSONArray
import java.net.URI

/** Half-open UTF-16 offsets into the containing block, never into the spoken string. */
data class ReaderLink(val start: Int, val end: Int, val url: String)

internal fun safeReaderUrl(url: String): Boolean = url.length in 1..8192 && runCatching {
    val uri = URI(url)
    (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null
}.getOrDefault(false)

private val postSectionPath = Regex("""/i/\d+/[^/]+/?""")

internal fun isPostSectionUrl(url: String, source: String): Boolean {
    if (!safeReaderUrl(url)) return false
    val article = runCatching { URI(source) }.getOrNull() ?: return false
    val target = URI(url)
    if (!target.host.equals(article.host, ignoreCase = true)) return false
    return (target.path == article.path && !target.fragment.isNullOrBlank()) ||
        (article.path.orEmpty().startsWith("/p/") && postSectionPath.matches(target.path.orEmpty()))
}

// A publication can use a redirect URL rather than #fragment for each section.
// Only intercept a verified contents entry with one unambiguous heading.
internal fun ReaderDocument.sectionTargetAt(index: Int, offset: Int): Int? {
    val block = displayBlocks.getOrNull(index) ?: return null
    val link = block.links.firstOrNull { offset >= it.start && offset < it.end } ?: return null
    if (!isPostSectionUrl(link.url, sourceLabel)) return null
    val contents = displayBlocks.subList(0, index).lastOrNull { it.type == ReaderBlockType.Heading } ?: return null
    if (!contents.isContentsHeading()) return null
    val label = block.text.substring(link.start, link.end).trim().removeSuffix(".")
    return sections.singleOrNull { section ->
        section.blockIndex > index && section.title.removeSuffix(".").equals(label, true)
    }?.blockIndex
}

private val hint = """opens?\s+(?:in\s+)?(?:(?:a|an)\s+)?new\s+(?:window|tab)"""
private val hintOnly = Regex("""(?i)^\s*[\[(]?\s*$hint\s*[)\]]?[.!]?\s*$""")
private val parenthesizedHint = Regex("""(?i)\s*(?:\(\s*$hint\s*\)|\[\s*$hint\s*\])""")
private val trailingLinkHint = Regex("""(?i)(?:\s*[,|]\s*|\s+)$hint[.!]?\s*$""")

internal fun isWindowHint(text: String) = text.contains("open", ignoreCase = true) && hintOnly.matches(text)

internal fun withoutWindowHint(text: String, linkLabel: Boolean = false): String {
    if (!text.contains("open", ignoreCase = true)) return text
    if (hintOnly.matches(text)) return ""
    val cleaned = parenthesizedHint.replace(text, "")
    return if (linkLabel) trailingLinkHint.replace(cleaned, "") else cleaned
}

internal data class LinkEvidence(val label: String, val url: String, val before: String = "", val after: String = "")

internal fun ReaderBlock.linkEvidence() = links.map { evidenceAt(text, it.start, it.end, it.url) }

internal fun ReaderBlock.withText(newType: ReaderBlockType, newText: String): ReaderBlock =
    if (text == newText) copy(type = newType)
    else copy(type = newType, text = newText, links = resolveReaderLinks(newText, linkEvidence()))

internal fun evidenceAt(text: String, start: Int, end: Int, url: String) = LinkEvidence(
    text.substring(start, end), url, text.substring(maxOf(0, start - 48), start),
    text.substring(end, minOf(text.length, end + 48))
)

internal fun spannedLinkEvidence(text: CharSequence?): List<LinkEvidence> {
    if (text !is Spanned) return emptyList()
    val plain = text.toString()
    return text.getSpans(0, text.length, URLSpan::class.java).mapNotNull { span ->
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (start !in 0 until end || end > plain.length || !safeReaderUrl(span.url.orEmpty())) null
        else evidenceAt(plain, start, end, span.url).let { it.copy(label = withoutWindowHint(it.label, true).trim()) }
    }
}

/** Match against the final cleaned text. Never turn an ambiguous repeated phrase into a link. */
internal fun resolveReaderLinks(text: String, evidence: Collection<LinkEvidence>): List<ReaderLink> {
    if (evidence.isEmpty() || text.isEmpty()) return emptyList()
    val matches = mutableSetOf<ReaderLink>()
    for (item in evidence) {
        if (item.label.isBlank() || !safeReaderUrl(item.url)) continue
        val contextual = item.before.any(Char::isLetterOrDigit) || item.after.any(Char::isLetterOrDigit)
        var start = text.indexOf(item.label)
        var best = -1
        var bestStart = -1
        while (start >= 0) {
            val end = start + item.label.length
            // Avoid matching a short label inside a different word.
            val insideWord = start > 0 && item.label.first().isLetterOrDigit() && text[start - 1].isLetterOrDigit() ||
                end < text.length && item.label.last().isLetterOrDigit() && text[end].isLetterOrDigit()
            if (!insideWord || item.before.isNotEmpty() && text.regionMatches(start - item.before.length, item.before, 0, item.before.length) ||
                item.after.isNotEmpty() && text.startsWith(item.after, end)) {
                var left = 0
                while (left < minOf(item.before.length, start) && item.before[item.before.lastIndex - left] == text[start - 1 - left]) left++
                var right = 0
                while (right < minOf(item.after.length, text.length - end) && item.after[right] == text[end + right]) right++
                val score = left + right
                // A unique surviving label may be unrelated to a removed link.
                // Bare accessibility labels have no context to check.
                val corroborated = !contextual ||
                    (start - left until start).any { text[it].isLetterOrDigit() } ||
                    (end until end + right).any { text[it].isLetterOrDigit() }
                if (corroborated && score >= best) {
                    bestStart = if (score == best) -1 else start
                    best = score
                }
            }
            start = text.indexOf(item.label, start + 1)
        }
        if (bestStart >= 0) matches += ReaderLink(bestStart, bestStart + item.label.length, item.url)
    }
    val sorted = matches.sortedWith(compareBy(ReaderLink::start, ReaderLink::end))
    var priorEnd = 0
    return sorted.filterIndexed { i, link ->
        val overlaps = link.start < priorEnd || (i < sorted.lastIndex && sorted[i + 1].start < link.end)
        priorEnd = maxOf(priorEnd, link.end)
        !overlaps
    }
}

internal fun readerLinksJson(links: List<ReaderLink>, budget: Int = Int.MAX_VALUE): JSONArray {
    val result = JSONArray()
    var remaining = budget
    for (link in links) {
        val row = JSONArray().put(link.start).put(link.end).put(link.url)
        remaining -= row.toString().length + 1
        if (remaining < 0) break
        result.put(row)
    }
    return result
}

internal fun readLinksJson(array: JSONArray?, text: String): List<ReaderLink> = buildList {
    var lastEnd = 0
    for (i in 0 until (array?.length() ?: 0)) {
        val row = array?.optJSONArray(i) ?: continue
        val start = row.optInt(0, -1)
        val end = row.optInt(1, -1)
        val url = row.optString(2)
        if (start >= lastEnd && start in text.indices && end > start && end <= text.length && safeReaderUrl(url)) {
            add(ReaderLink(start, end, url))
            lastEnd = end
        }
    }
}

/** Paragraph splitting may fold whitespace, but the remaining characters must still agree in order. */
internal fun capturedBlocksWithLinks(raw: String, blocks: List<ReaderBlock>, links: List<ReaderLink>): List<ReaderBlock> {
    if (links.isEmpty()) return blocks
    val rawOffsets = raw.indices.filterNot { raw[it].isWhitespace() }
    val compact = raw.filterNot(Char::isWhitespace)
    var cursor = 0
    return blocks.map { block ->
        val offsets = block.text.indices.filterNot { block.text[it].isWhitespace() }
        val start = compact.indexOf(block.text.filterNot(Char::isWhitespace), cursor)
        if (start < 0 || offsets.isEmpty()) return@map block
        cursor = start + offsets.size
        val first = rawOffsets[start]
        val last = rawOffsets[cursor - 1]
        block.copy(links = links.mapNotNull { link ->
            if (link.start !in first..last || link.end - 1 !in first..last) return@mapNotNull null
            val a = rawOffsets.binarySearch(link.start)
            val b = rawOffsets.binarySearch(link.end - 1)
            if (a < 0 || b < a) null else ReaderLink(offsets[a - start], offsets[b - start] + 1, link.url)
        })
    }
}
