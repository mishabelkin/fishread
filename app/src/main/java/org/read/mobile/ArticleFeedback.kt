package org.read.mobile

enum class JunkReason { Navigation, Advertisement, Caption, Other }

internal fun ReaderDocument.canReportBlock(index: Int): Boolean =
    index >= opening.firstBodyIndex && displayBlocks.getOrNull(index)?.text?.isNotBlank() == true &&
        bodyBlocks.withIndex().any { (relative, block) ->
            relative + opening.firstBodyIndex != index &&
                block.type == ReaderBlockType.Paragraph && block.text.isNotBlank()
        }

// Keep the original blocks, links and indices. An empty metadata slot is not
// rendered, read aloud or sent to the summarizer.
internal fun ReaderDocument.withReports(reports: Map<Int, JunkReason>): ReaderDocument {
    if (reports == junkReports) return this
    val updated = copy(junkReports = reports, summary = null)
    return if (reports.isEmpty() || updated.bodyBlocks.any {
        it.type == ReaderBlockType.Paragraph && it.text.isNotBlank()
    }) updated else copy(junkReports = emptyMap())
}

internal fun ReaderDocument.restoreReportsFrom(previous: ReaderDocument): ReaderDocument {
    if (previous.junkReports.isEmpty() || previous.sourceLabel != sourceLabel) return this
    val before = previous.unfilteredBlocks
    val after = unfilteredBlocks
    if (before.size == after.size && before.indices.all { before[it].sameContent(after[it]) }) {
        return withReports(previous.junkReports)
    }
    // A refresh can shift every index. Never guess which of multiple copies
    // was reported, or hide similar text in a different article.
    val retained = buildMap {
        for ((index, reason) in previous.junkReports) {
            val original = before.getOrNull(index) ?: continue
            if (before.count { it.sameContent(original) } != 1) continue
            val match = after.indexOfFirst { it.sameContent(original) }
            if (match >= opening.firstBodyIndex && match == after.indexOfLast { it.sameContent(original) }) {
                put(match, reason)
            }
        }
    }
    return withReports(retained)
}

private fun ReaderBlock.sameContent(other: ReaderBlock) = type == other.type && text == other.text

internal enum class ExtractionWarning { LimitedAccess, Incomplete, Repeated, PageControls }

private val whitespace = Regex("\\s+")
private val danglingEnding = Regex("""(?:[,;:]|\b(?:the|a|an|to|of|and|or|for|with|from|which|that))$""", RegexOption.IGNORE_CASE)

internal fun extractionWarnings(document: ReaderDocument): Set<ExtractionWarning> {
    if (document.kind != DocumentKind.WEB) return emptySet()
    val body = document.bodyBlocks
    val end = body.lastOrNull { it.type == ReaderBlockType.Paragraph && it.text.isNotBlank() }?.text?.trimEnd()
    val warnings = linkedSetOf<ExtractionWarning>()
    if (looksLikePaywallInterstitialWebDocument(document)) {
        warnings += ExtractionWarning.LimitedAccess
    } else if (end == null || danglingEnding.containsMatchIn(end) ||
        (end.length >= 60 && isLikelyTruncatedWebDocument(document) &&
            !endsLikeWebSentence(end) && end.last().isLetterOrDigit())) {
        warnings += ExtractionWarning.Incomplete
    }

    val seen = hashSetOf<String>()
    var controls = 0
    for (block in body) {
        val text = block.text.trim()
        if (text.isEmpty()) continue
        if (block.type == ReaderBlockType.Paragraph && text.length >= 120 &&
            !seen.add(text.replace(whitespace, " ").lowercase())) {
            warnings += ExtractionWarning.Repeated
        }
        if (controls < 2 && text.length <= 400 && !classifyArticleChromeBlock(
                text, block.type, bodyStarted = true, sourceLabel = document.sourceLabel
            ).shouldKeep) {
            controls++
        }
    }
    if (controls >= 2) warnings += ExtractionWarning.PageControls
    return warnings
}
