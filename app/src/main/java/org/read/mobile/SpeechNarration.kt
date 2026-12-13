package org.read.mobile

import java.net.URI

// Keep block and character coordinates in the original document throughout.
// Contents entries need evidence: the next paragraph can be the start of the
// introduction, even when the publisher didn't mark it with a heading.
// Do not lowercase the heading first: "Civil" and "Mix" are words, not section numbers.
private val numberedHeading = Regex("""^(?:\d+(?:\.\d+)*[.)]?|[IVXLCDM]+[.)]?|[ivxlcdm]+[.)])\s+""")
private val printedContentsEntry = Regex(""".+\s*(?:\.{2,}|\u2026+)\s*\d+\s*$""")
private val referenceHeadings = setOf(
    "references", "reference list", "bibliography", "works cited", "citations",
    "references and notes", "notes and references", "literature cited", "footnotes", "endnotes"
)

private fun String.sectionKey() = trim().trimEnd('.', ':').replace(numberedHeading, "").lowercase()

internal fun skippedSpeechBlocks(blocks: List<ReaderBlock>): BooleanArray {
    val skip = BooleanArray(blocks.size)
    val destinations by lazy {
        buildMap {
            blocks.forEachIndexed { index, block ->
                if (block.type == ReaderBlockType.Heading) put(block.text.sectionKey(), index)
            }
        }
    }
    var inReferences = false
    var inContents = false
    blocks.forEachIndexed { index, block ->
        if (block.type == ReaderBlockType.Heading) {
            inReferences = !block.isQuote && block.text.sectionKey() in referenceHeadings
            inContents = !block.isQuote && block.isContentsHeading()
            skip[index] = inReferences || inContents
        } else if (inReferences) {
            skip[index] = true
        } else if (inContents && block.type == ReaderBlockType.Paragraph && block.text.isNotBlank()) {
            val label = block.text.trim()
            val isEntry = !block.isQuote && label.length <= 180 &&
                ((destinations[label.sectionKey()] ?: -1) > index || printedContentsEntry.matches(label))
            skip[index] = isEntry
            if (!isEntry) inContents = false
        }
    }
    return skip
}

// Only explicit addresses, not domain names in prose or the labels of HTML links.
// Blank them before chunking so even an address longer than one utterance cannot
// leak a suffix into speech. Leave sentence punctuation and source offsets intact.
private val webAddress = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"\u201c\u201d]+""")
private val addressLeadIn = Regex("""(?i)\b(?:visit|see|at|on|from|to|via|or|and)\s+$""")

internal fun maskSpokenAddresses(text: String): String {
    if (!text.contains("://") && !text.contains("www.", ignoreCase = true)) return text
    val masked = text.toCharArray()
    webAddress.findAll(text).forEach { address ->
        var start = address.range.first
        var end = address.range.last + 1
        while (end > start && text[end - 1] in ".,;:!?)]}'") end--
        val left = text.getOrNull(start - 1)
        val right = text.getOrNull(end)
        val wrapped = left == '(' && right == ')' || left == '[' && right == ']' || left == '<' && right == '>'
        if (wrapped) {
            start--
            end++
        }
        masked.fill(' ', start, end)
        // "Visit ... for details" needs an object. Keep just the hostname,
        // never credentials, tracking parameters, or the path.
        if (!wrapped && addressLeadIn.containsMatchIn(text.substring(maxOf(0, start - 24), start))) {
            val value = text.substring(start, end)
            val url = if (value.startsWith("www.", ignoreCase = true)) "https://$value" else value
            val host = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.") ?: return@forEach
            val name = if (DottedInitialisms.isToken(host)) host.replace(".", " dot ") else host
            if (name.length <= end - start) name.toCharArray(masked, start)
        }
    }
    return masked.concatToString()
}

// Only switch pitch for complete quoted sentences or chunks within a longer
// quotation. Quoted terms in an ordinary sentence should not change its voice.
private val directSpeech = Regex("""\u201c[^\u201d]+\u201d|"[^"]+"|\u00ab[^\u00bb]+\u00bb""")
internal fun quotedPassages(text: String): List<IntRange> =
    directSpeech.findAll(text).map { it.range }.toList()

internal fun SpeechSegment.narrationPitch(enabled: Boolean): Float =
    if (enabled && isQuote) 0.98f else 1f
