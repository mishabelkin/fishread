package org.read.mobile

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

// A broken line-break join leaves "pre- trained" (hyphen + space mid-word).
// Intact hyphenated vocabulary ("pre-trained", "multi-agent") is normal prose
// and must not be penalized — it routed ML papers to worse extractions.
private val PDF_SELECTION_SUSPICIOUS_FRAGMENT_REGEX =
    Regex("""\b[a-z]{2,}-\s+[a-z]{3,}\b""")
private val WEB_REACTION_LABEL_REGEX =
    Regex("""^(?:like|comment|reply|restack|repost|share|save)(?:\s*\(\d+\)|\s+\d+)?$""")
private val WEB_REACTION_COUNT_REGEX =
    Regex("""^\d+\s+(?:like|likes|comment|comments|reply|replies|restack|restacks|repost|reposts)\b""")
private val WEB_SHORT_READ_TIME_REGEX =
    Regex("""^(?:\d+\s*)?(?:min read|minute read|read time)$""")
private val WEB_ECONOMIST_TERMINAL_BOX_REGEX =
    Regex("""[\u25A0\u25AA\u25AC\u25AE\u25FC\u25FE\u2588]""")
private val PDF_SELECTION_ARXIV_HEADER_REGEX =
    Regex(
        """arxiv:\d{4}\.\d{4,5}(?:v\d+)?\s+\[[^\]]+\]\s+\d{1,2}\s+[a-z]{3}\s+\d{4}""",
        RegexOption.IGNORE_CASE
    )

internal fun isLikelyArticleContentContainer(element: Element): Boolean {
    val tagName = element.tagName().lowercase(Locale.US)
    if (tagName == "article" || tagName == "main") {
        return true
    }

    if (element.selectFirst("article, main") != null) {
        return true
    }

    val classId = buildString {
        append(element.className())
        append(' ')
        append(element.id())
    }.lowercase(Locale.US)
    val paragraphCount = element.select("p").size
    val headingCount = element.select("h1, h2, h3, h4").size
    val textLength = normalizeWebBlockTextForHeuristics(element.text()).length
    val linkTextLength = normalizeWebBlockTextForHeuristics(element.select("a").text()).length
    val linkDensity = if (textLength == 0) 0.0 else linkTextLength.toDouble() / textLength.toDouble()
    val hasArticleMarker = listOf(
        "article",
        "content",
        "post",
        "story",
        "entry",
        "markdown",
        "body"
    ).any { classId.contains(it) }

    return paragraphCount >= 5 &&
        textLength >= 1000 &&
        linkDensity < 0.35 &&
        (headingCount >= 1 || hasArticleMarker)
}

private val WEB_SLUG_ID_CONTENT_TAGS = setOf("p", "li", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6")

// Site generators (Hugo, Jekyll, Ghost, Pandoc, Wikipedia) give headings and
// sections ids that are slugs of their own text: id="social-security",
// id="related-work". Such an id says what the content is about, not that it is
// interface chrome, so it is not used as marker evidence. Single-word ids on
// wrappers ("comments", "discussion") still count.
internal fun webMarkerIdFor(element: Element): String {
    val id = element.id()
    if (id.isBlank()) {
        return ""
    }
    if (element.tagName().lowercase(Locale.US) in WEB_SLUG_ID_CONTENT_TAGS) {
        return ""
    }
    val idWords = normalizeWebMarkerText(id)
    if (idWords.contains(' ')) {
        val headingText = element.selectFirst("h1, h2, h3, h4, h5, h6")?.text().orEmpty()
        if (headingText.isNotBlank() && normalizeWebMarkerText(headingText) == idWords) {
            return ""
        }
    }
    return id
}

internal fun looksLikeNoisyWebContainerForHeuristics(element: Element): Boolean {
    if (isLikelyArticleContentContainer(element)) {
        return false
    }

    val marker = normalizeWebMarkerText(
        element.className(),
        webMarkerIdFor(element),
        element.attr("role"),
        element.attr("aria-label"),
        element.attr("data-testid")
    )

    if (marker.isBlank()) {
        return false
    }

    val noisyPhrases = listOf(
        "nav", "menu", "footer", "header", "sidebar", "share", "social", "cookie",
        "consent", "banner", "promo", "newsletter", "comment", "comments", "discussion",
        "related", "recommended", "breadcrumb", "toolbar", "pagination", "subscribe",
        "subscription", "modal", "popup", "outbrain", "taboola", "rail", "masthead", "safeframe",
        "doubleclick", "googlesyndication", "advert", "advertisement", "ad slot",
        "figcaption", "caption", "photo credit", "image credit", "media credit"
    )

    return noisyPhrases.any { webMarkerContainsPhrase(marker, it) }
}

// Gate for skipping the second extraction engine: a solid primary result has
// real body volume and few broken-join artifacts.
internal fun pdfExtractionLooksSolidForSelection(formatted: FormattedReaderContent): Boolean {
    val contentParagraphs = formatted.contentBlocks.count { it.type == ReaderBlockType.Paragraph }
    val contentChars = formatted.contentBlocks.sumOf { it.text.length }
    val suspiciousFragments = formatted.contentBlocks.sumOf { block ->
        PDF_SELECTION_SUSPICIOUS_FRAGMENT_REGEX.findAll(block.text).count()
    }
    return contentChars >= 1_500 && contentParagraphs >= 5 && suspiciousFragments <= 6
}

internal fun scorePdfExtractionForSelection(formatted: FormattedReaderContent): Int {
    val contentParagraphs = formatted.contentBlocks.count { it.type == ReaderBlockType.Paragraph }
    val headings = formatted.contentBlocks.count { it.type == ReaderBlockType.Heading }
    val contentChars = formatted.contentBlocks.sumOf { it.text.length }
    val footnoteChars = formatted.footnoteBlocks.sumOf { it.text.length }
    val suspiciousFragments = formatted.contentBlocks.sumOf { block ->
        PDF_SELECTION_SUSPICIOUS_FRAGMENT_REGEX.findAll(block.text).count()
    }

    return (contentChars * 4) +
        (contentParagraphs * 150) +
        (headings * 220) +
        scorePdfMetadataQuality(formatted) -
        (footnoteChars / 2) -
        (suspiciousFragments * 180) -
        scorePdfBodyNoise(formatted)
}

private fun scorePdfMetadataQuality(formatted: FormattedReaderContent): Int {
    val metadataTexts = formatted.metadataBlocks
        .map { it.text.replace(Regex("""\s+"""), " ").trim() }
        .filter { it.isNotBlank() }
    if (metadataTexts.isEmpty()) {
        return 0
    }

    val metadataText = metadataTexts.joinToString(" ")
    val metadataLower = metadataText.lowercase(Locale.US)
    var score = minOf(metadataText.length, 1200) / 2

    if (metadataTexts.any(::looksLikePdfSelectionAuthorLine)) {
        score += 520
    }

    if (metadataTexts.any(::looksLikePdfSelectionAffiliationLine)) {
        score += 180
    }

    if (metadataLower.contains("abstract")) {
        score += 420
    }

    return score
}

private fun scorePdfBodyNoise(formatted: FormattedReaderContent): Int {
    return formatted.contentBlocks.sumOf { block ->
        val clean = block.text.replace(Regex("""\s+"""), " ").trim()
        when {
            clean.isBlank() -> 0
            PDF_SELECTION_ARXIV_HEADER_REGEX.containsMatchIn(clean) -> 900
            looksLikePdfSelectionRunningHeader(clean) -> 500
            else -> 0
        }
    }
}

private fun looksLikePdfSelectionRunningHeader(text: String): Boolean {
    val clean = text.trim()
    if (clean.length !in 6..140) {
        return false
    }

    if (clean.endsWith(".") || clean.endsWith("!") || clean.endsWith("?")) {
        return false
    }

    if (looksLikePdfSelectionAuthorLine(clean) || looksLikePdfSelectionAffiliationLine(clean)) {
        return true
    }

    return Regex("""^\d+\s+[A-Z][A-Z\s,&.'-]{8,}$""").matches(clean)
}

private fun looksLikePdfSelectionAffiliationLine(text: String): Boolean {
    val lower = text.lowercase(Locale.US)
    return listOf(
        "university",
        "institute",
        "department",
        "school",
        "college",
        "laboratory",
        "center",
        "centre",
        "google",
        "deepmind",
        "microsoft",
        "openai",
        "hospital"
    ).any(lower::contains)
}

private fun looksLikePdfSelectionAuthorLine(text: String): Boolean {
    val clean = text.replace(Regex("""\s+"""), " ").trim()
    if (clean.length !in 8..140 || clean.contains('@') || clean.any(Char::isDigit)) {
        return false
    }

    val lower = clean.lowercase(Locale.US)
    if (
        listOf(
            "university",
            "institute",
            "department",
            "school",
            "college",
            "center",
            "centre",
            "laboratory",
            "abstract",
            "introduction",
            "keywords",
            "arxiv",
            "doi"
        ).any(lower::contains)
    ) {
        return false
    }

    val segments = clean
        .split(Regex("""\s*,\s*|\s+(?:and|&)\s+""", RegexOption.IGNORE_CASE))
        .map { it.trim() }
        .filter { it.isNotBlank() }

    fun isNameWord(word: String): Boolean {
        val normalized = word.trim(',', ';', ':', '.', '(', ')')
        val letters = normalized.filter(Char::isLetter)
        return letters.length in 2..20 &&
            (
                letters == letters.uppercase(Locale.US) ||
                    (letters.firstOrNull()?.isUpperCase() == true && letters.drop(1).all { it.isLowerCase() })
                )
    }

    if (segments.isEmpty()) {
        return false
    }

    return segments.all { segment ->
        val words = segment.split(Regex("""\s+""")).filter { it.isNotBlank() }
        words.size in 2..4 && words.all(::isNameWord)
    }
}

private val WEB_MARKER_CAMEL_CASE_REGEX = Regex("([a-z])([A-Z])")
private val WEB_MARKER_SEPARATOR_REGEX = Regex("""[^a-z0-9]+""")

private fun normalizeWebMarkerText(vararg parts: String): String {
    return parts
        .asSequence()
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .replace(WEB_MARKER_CAMEL_CASE_REGEX, "$1 $2")
        .lowercase(Locale.US)
        .replace(WEB_MARKER_SEPARATOR_REGEX, " ")
        .trim()
}

private fun webMarkerContainsPhrase(marker: String, phrase: String): Boolean {
    if (marker.isBlank()) {
        return false
    }
    // Callers supply lowercase, space-separated marker constants.
    return marker == phrase ||
        marker.startsWith("$phrase ") ||
        marker.endsWith(" $phrase") ||
        marker.contains(" $phrase ")
}

// Hot path: these run for every block, several times per block, on every article
// open \u2014 keep the patterns precompiled.
private val WEB_WHITESPACE_RUN_REGEX = Regex("\\s+")
private val WEB_SPACE_BEFORE_PUNCTUATION_REGEX = Regex("""\s+([,.;:!?])""")
// Unicode-aware: an ASCII-only class blanked every Cyrillic, Greek or CJK key,
// and blank keys are treated as "nothing here" and dropped.
private val WEB_NON_ALNUM_SPACE_REGEX = Regex("""[^\p{L}\p{N} ]""")

internal fun normalizeWebBlockTextForHeuristics(text: String): String {
    return text
        .replace('\u00A0', ' ')
        .replace('\u00AD', ' ')
        .replace(WEB_WHITESPACE_RUN_REGEX, " ")
        .replace(WEB_SPACE_BEFORE_PUNCTUATION_REGEX, "$1")
        .trim()
}

internal fun resolveRedirectUrlPreservingWwwForHeuristics(
    currentUrl: String,
    redirectLocation: String
): String {
    val currentUri = URI(currentUrl)
    val resolved = currentUri.resolve(redirectLocation)
    val currentHost = currentUri.host?.lowercase(Locale.US).orEmpty()
    val resolvedHost = resolved.host?.lowercase(Locale.US).orEmpty()

    if (
        currentHost.startsWith("www.") &&
        resolvedHost == currentHost.removePrefix("www.")
    ) {
        return URI(
            resolved.scheme ?: currentUri.scheme,
            resolved.userInfo,
            currentUri.host,
            resolved.port,
            resolved.path,
            resolved.query,
            resolved.fragment
        ).toString()
    }

    return resolved.toString()
}

// Keeps the www host where that helps, but never re-requests the URL that just
// redirected: a site canonicalising www -> bare domain on the same path would
// otherwise loop until the redirect limit and fail.
internal fun nextRedirectUrlForHeuristics(currentUrl: String, redirectLocation: String): String {
    val preferred = resolveRedirectUrlPreservingWwwForHeuristics(currentUrl, redirectLocation)
    if (preferred.trimEnd('/') != currentUrl.trimEnd('/')) {
        return preferred
    }
    return URI(currentUrl).resolve(redirectLocation).toString()
}

internal fun retryUrlWithWwwHostForHeuristics(urlString: String): String? {
    val uri = runCatching { URI(urlString) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
    val host = uri.host?.trim().orEmpty()
    if ((scheme != "http" && scheme != "https") || host.isBlank()) {
        return null
    }

    val normalizedHost = host.lowercase(Locale.US)
    if (normalizedHost.startsWith("www.") || normalizedHost.count { it == '.' } != 1) {
        return null
    }

    return URI(
        uri.scheme,
        uri.userInfo,
        "www.$host",
        uri.port,
        uri.path,
        uri.query,
        uri.fragment
    ).toString()
}

internal fun looksLikeUnknownHostFailureForHeuristics(error: Throwable): Boolean {
    generateSequence(error) { it.cause }.forEach { current ->
        if (current is java.net.UnknownHostException) {
            return true
        }

        val message = current.message?.lowercase(Locale.US).orEmpty()
        if (
            message.contains("unable to resolve host") ||
            message.contains("unknown host")
        ) {
            return true
        }
    }

    return false
}

internal fun cleanupExtractedWebBlocksForHeuristics(
    blocks: List<ReaderBlock>,
    titleText: String,
    metadataTexts: List<String> = emptyList(),
    sourceLabel: String? = null
): List<ReaderBlock> {
    return cleanupWebBlocksForHeuristicsShared(
        blocks = blocks,
        titleText = titleText,
        metadataTexts = metadataTexts,
        sourceLabel = sourceLabel,
        asReaderBlock = { it },
        mergeIntoPrevious = { previous, merged, incoming ->
            ReaderBlock(previous.type, merged, resolveReaderLinks(merged, previous.linkEvidence() + incoming.linkEvidence()))
        },
        replacePrevious = { previous, text, incoming -> incoming.withText(previous.type, text) },
        rebuild = { incoming, type, text -> incoming.withText(type, text) }
    )
}

// Single implementation behind both the reader cleanup and the extraction-debug view,
// so heuristic changes cannot drift between the two.
private fun <T> cleanupWebBlocksForHeuristicsShared(
    blocks: List<T>,
    titleText: String,
    metadataTexts: List<String>,
    sourceLabel: String?,
    asReaderBlock: (T) -> ReaderBlock,
    mergeIntoPrevious: (previous: T, mergedText: String, incoming: T) -> T,
    replacePrevious: (previous: T, text: String, incoming: T) -> T,
    rebuild: (incoming: T, type: ReaderBlockType, text: String) -> T
): List<T> {
    if (blocks.isEmpty()) {
        return emptyList()
    }

    val ignoredLeadingSignatures = buildSet {
        normalizeWebDedupeKeyForHeuristics(titleText).takeIf { it.isNotBlank() }?.let(::add)
        metadataTexts
            .map(::normalizeWebDedupeKeyForHeuristics)
            .filter { it.isNotBlank() }
            .forEach(::add)
    }

    val cleaned = mutableListOf<T>()
    // Full-text dedupe keys are cached per kept block: recomputing them for every
    // (kept, incoming) pair made this loop quadratic in regex passes (~1s per
    // 300-block article, ~10s at 1000 blocks in benchmarks).
    val cleanedFullKeys = mutableListOf<String>()
    val cleanedTypes = mutableListOf<ReaderBlockType>()
    val seen = linkedSetOf<String>()
    var startedContent = false
    var stoppedContent = false

    val anchored = trimToCorroboratedHeading(blocks, { asReaderBlock(it).text }) {
        val block = asReaderBlock(it)
        block.type == ReaderBlockType.Heading && titleText.equals(block.text, ignoreCase = true)
    }
    val article = removeArticleWidgets(anchored, { asReaderBlock(it).text }) { block, text ->
        rebuild(block, asReaderBlock(block).type, text)
    }
    val articleBlocks = trimPublicationOpening(article, { asReaderBlock(it).text }) { block, text ->
        rebuild(block, asReaderBlock(block).type, text)
    }
    for ((blockIndex, block) in articleBlocks.withIndex()) {
        if (stoppedContent) {
            break
        }

        val readerBlock = asReaderBlock(block)
        var normalizedText = stripInlineWebBoilerplateFragments(
            normalizeWebBlockTextForHeuristics(readerBlock.text),
            sourceLabel
        )
        val terminalBoxTrim = stripEconomistTerminalBoxAndTail(normalizedText, sourceLabel)
        normalizedText = terminalBoxTrim.text
        if (terminalBoxTrim.foundTerminalBox) {
            stoppedContent = true
        }
        if (normalizedText.isBlank()) {
            continue
        }

        val normalizedType = when (readerBlock.type) {
            ReaderBlockType.Heading -> ReaderBlockType.Heading
            ReaderBlockType.Paragraph -> ReaderBlockType.Paragraph
            else -> ReaderBlockType.Paragraph
        }
        val dedupeKey = normalizeWebDedupeKeyForHeuristics(normalizedText)
        if (dedupeKey.isBlank()) {
            continue
        }

        if (!startedContent && dedupeKey in ignoredLeadingSignatures) {
            continue
        }

        val chromeDecision = classifyArticleChromeBlock(
            text = normalizedText,
            blockType = normalizedType,
            bodyStarted = startedContent,
            source = ArticleChromeSource.DOM,
            sourceLabel = sourceLabel
        )
        when (chromeDecision.type) {
            ArticleChromeDecisionType.STOP_TERMINAL_TAIL -> {
                // Newsletter cards, "Comments" chips, and coverage hubs appear
                // MID-article on WSJ/NYT pages; if prose continues, skip the card
                // instead of truncating the document (same rescue as the capture path).
                if (
                    chromeDecision.reason in ARTICLE_CHROME_RESCUABLE_TERMINAL_REASONS &&
                    hasSubstantialArticleBodyAhead(articleBlocks, blockIndex + 1, asReaderBlock)
                ) {
                    continue
                }
                stoppedContent = true
                continue
            }
            ArticleChromeDecisionType.SKIP_INLINE_CHROME,
            ArticleChromeDecisionType.DROP_UNSAFE_JUNK -> continue
            ArticleChromeDecisionType.KEEP_ARTICLE -> Unit
        }

        if (shouldStopWebFlowForHeuristics(normalizedText, normalizedType)) {
            // Same rescue as classifier terminals: if real prose follows, this
            // was a mid-article marker (or a subhead) — drop it, keep reading.
            if (startedContent && !hasSubstantialArticleBodyAhead(articleBlocks, blockIndex + 1, asReaderBlock)) {
                stoppedContent = true
            }
            continue
        }

        if (looksLikeWebBoilerplateTextForHeuristics(normalizedText, normalizedType)) {
            continue
        }

        val fullCandidateKey = dedupeKey

        val previous = cleaned.lastOrNull()
        val previousReaderBlock = previous?.let(asReaderBlock)
        if (
            previous != null &&
            previousReaderBlock?.type == ReaderBlockType.Paragraph &&
            normalizedType == ReaderBlockType.Paragraph &&
            shouldMergeWebParagraphs(previousReaderBlock.text, normalizedText)
        ) {
            val mergedText = mergeWebParagraphText(previousReaderBlock.text, normalizedText)
            cleaned[cleaned.lastIndex] = mergeIntoPrevious(previous, mergedText, block)
            cleanedFullKeys[cleanedFullKeys.lastIndex] = normalizeWebDedupeKeyForHeuristics(mergedText)
            startedContent = true
            continue
        }

        if (
            previous != null &&
            shouldReplacePreviousDuplicateWebBlock(previousReaderBlock, normalizedText, normalizedType)
        ) {
            cleaned[cleaned.lastIndex] = replacePrevious(previous, normalizedText, block)
            cleanedFullKeys[cleanedFullKeys.lastIndex] = fullCandidateKey
            startedContent = true
            continue
        }

        if (isDuplicateOfKeptWebBlock(cleanedFullKeys, cleanedTypes, fullCandidateKey, normalizedType)) {
            continue
        }

        if (!seen.add(dedupeKey)) {
            continue
        }

        cleaned += rebuild(
            block,
            normalizedType,
            if (normalizedType == ReaderBlockType.Heading) normalizedText.removeSuffix(":") else normalizedText
        )
        cleanedFullKeys += fullCandidateKey
        cleanedTypes += normalizedType
        startedContent = true
    }

    return cleaned
}

private fun isDuplicateOfKeptWebBlock(
    keptKeys: List<String>,
    keptTypes: List<ReaderBlockType>,
    candidateKey: String,
    candidateType: ReaderBlockType
): Boolean {
    if (candidateKey.isBlank()) {
        return true
    }

    for (index in keptKeys.indices) {
        if (keptTypes[index] != candidateType) {
            continue
        }
        val existingKey = keptKeys[index]
        if (existingKey.isBlank()) {
            continue
        }
        if (
            existingKey == candidateKey ||
            (existingKey.contains(candidateKey) && candidateKey.length >= 40) ||
            (candidateKey.contains(existingKey) && existingKey.length >= 40)
        ) {
            return true
        }
    }
    return false
}

private fun stripInlineWebBoilerplateFragments(text: String, sourceLabel: String? = null): String {
    var current = text.trim()
    if (current.isBlank()) {
        return ""
    }

    val publisherPatterns = publisherStripPatternsForSource(sourceLabel)
    current = stripLeadingPublisherLabelFragment(current, publisherPatterns)
    current = stripLeadingCopyrightFooterFragment(current)
    current = stripLeadingPublisherFooterFragment(current, publisherPatterns)
    current = stripTrailingCopyrightFooterFragment(current)
    current = stripTrailingPublisherFooterFragment(current, publisherPatterns)
    current = stripInlineArticleChromeFragments(current, sourceLabel)

    return current.trim()
}

private data class WebTerminalBoxTrim(
    val text: String,
    val foundTerminalBox: Boolean
)

private fun stripEconomistTerminalBoxAndTail(
    text: String,
    sourceLabel: String?
): WebTerminalBoxTrim {
    if (!isEconomistSourceForHeuristics(sourceLabel)) {
        return WebTerminalBoxTrim(text, foundTerminalBox = false)
    }

    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    if (lower in setOf("black rectangle", "black square", "black box")) {
        return WebTerminalBoxTrim("", foundTerminalBox = true)
    }

    val match = WEB_ECONOMIST_TERMINAL_BOX_REGEX.find(normalized)
        ?: return WebTerminalBoxTrim(text, foundTerminalBox = false)
    return WebTerminalBoxTrim(
        text = normalized.substring(0, match.range.first).trim(),
        foundTerminalBox = true
    )
}

private fun isEconomistSourceForHeuristics(sourceLabel: String?): Boolean {
    val normalized = sourceLabel?.lowercase(Locale.US).orEmpty()
    if (normalized.isBlank()) {
        return false
    }
    val host = runCatching { URI(sourceLabel).host?.lowercase(Locale.US).orEmpty() }
        .getOrDefault("")
    return host == "economist.com" ||
        host.endsWith(".economist.com") ||
        host == "theeconomist.com" ||
        host.endsWith(".theeconomist.com") ||
        normalized.contains("economist.com/")
}

private fun removeEconomistTerminalBoxTail(container: Element, sourceLabel: String?) {
    if (!isEconomistSourceForHeuristics(sourceLabel)) {
        return
    }

    val terminalElement = container.getAllElements()
        .drop(1)
        .firstOrNull { element ->
            val ownText = normalizeWebBlockTextForHeuristics(element.ownText())
            stripEconomistTerminalBoxAndTail(ownText, sourceLabel).foundTerminalBox
        } ?: return

    var current: Element? = terminalElement
    while (current != null && current !== container) {
        current.nextElementSiblings().forEach { sibling -> sibling.remove() }
        current = current.parent()
    }

    val terminalTrim = stripEconomistTerminalBoxAndTail(
        normalizeWebBlockTextForHeuristics(terminalElement.ownText()),
        sourceLabel
    )
    if (terminalTrim.text.isBlank()) {
        terminalElement.remove()
    } else {
        terminalElement.text(terminalTrim.text)
    }
}

// Only block-level elements can end an article. An inline link inside a
// sentence ("You can <a>contact us</a> securely") must never truncate it.
private val WEB_FOOTER_TAIL_BLOCK_TAGS = setOf(
    "p", "div", "li", "ul", "ol", "section", "footer", "nav", "aside",
    "h1", "h2", "h3", "h4", "h5", "h6"
)

private val WEB_FOOTER_TAIL_BODY_TAGS = setOf("p", "li", "blockquote", "h1", "h2", "h3", "h4")

private fun removeWebTerminalFooterTail(container: Element) {
    val allElements = container.getAllElements().drop(1)
    val terminalElement = allElements
        .withIndex()
        .firstOrNull { (index, element) ->
            if (element.tagName().lowercase(Locale.US) !in WEB_FOOTER_TAIL_BLOCK_TAGS) {
                return@firstOrNull false
            }
            val text = normalizeWebBlockTextForHeuristics(element.text())
            if (text.isBlank() || !looksLikeWebFooterTailLine(text)) {
                return@firstOrNull false
            }
            if (!hasSubstantialWebBodyBeforeElement(element, container)) {
                return@firstOrNull false
            }
            // A mid-article tip box ("Contact Us") is followed by more prose;
            // only a footer with nothing article-like after it ends the article.
            val following = allElements
                .drop(index + 1)
                .filter { it.tagName().lowercase(Locale.US) in WEB_FOOTER_TAIL_BODY_TAGS }
            !hasSubstantialArticleBodyAhead(following, 0) { candidate ->
                ReaderBlock(ReaderBlockType.Paragraph, candidate.text())
            }
        }?.value ?: return

    var current: Element? = terminalElement
    while (current != null && current !== container) {
        current.nextElementSiblings().forEach { sibling -> sibling.remove() }
        current = current.parent()
    }
    terminalElement.remove()
}

private fun hasSubstantialWebBodyBeforeElement(
    element: Element,
    container: Element
): Boolean {
    var current: Element? = element
    while (current != null && current !== container) {
        if (current.previousElementSiblings().any { sibling ->
                looksLikeWebFooterTrimBodyText(normalizeWebBlockTextForHeuristics(sibling.text()))
            }
        ) {
            return true
        }
        current = current.parent()
    }
    return false
}

private fun looksLikeWebFooterTrimBodyText(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (
        normalized.isBlank() ||
        looksLikeWebSocialOrCommentJunkLine(normalized) ||
        looksLikeWebFooterTailLine(normalized)
    ) {
        return false
    }

    val wordCount = normalized.split(Regex("""\s+""")).count { it.isNotBlank() }
    return normalized.length >= 80 &&
        wordCount >= 12 &&
        normalized.any { it.isLowerCase() } &&
        (normalized.contains('.') || normalized.contains(',') || normalized.contains(';') || normalized.contains(':'))
}

private fun dedupeWebDebugLinks(links: List<WebExtractionDebugLink>): List<WebExtractionDebugLink> {
    return links.distinct()
}

private fun mergeWebDebugLinks(
    first: List<WebExtractionDebugLink>,
    second: List<WebExtractionDebugLink>
): List<WebExtractionDebugLink> = dedupeWebDebugLinks(first + second)

private fun cleanupExtractedWebDebugBlocksForHeuristics(
    blocks: List<WebExtractionDebugBlock>,
    titleText: String,
    metadataTexts: List<String> = emptyList(),
    sourceLabel: String? = null
): List<WebExtractionDebugBlock> {
    return cleanupWebBlocksForHeuristicsShared(
        blocks = blocks,
        titleText = titleText,
        metadataTexts = metadataTexts,
        sourceLabel = sourceLabel,
        asReaderBlock = { it.textOnly() },
        mergeIntoPrevious = { previous, mergedText, incoming ->
            previous.copy(
                text = mergedText,
                links = mergeWebDebugLinks(previous.links, incoming.links)
            )
        },
        replacePrevious = { previous, text, incoming ->
            WebExtractionDebugBlock(
                type = previous.type,
                text = text,
                links = dedupeWebDebugLinks(incoming.links)
            )
        },
        rebuild = { incoming, type, text ->
            WebExtractionDebugBlock(
                type = type,
                text = text,
                links = dedupeWebDebugLinks(incoming.links)
            )
        }
    )
}

private fun sanitizeWebExtractionElement(element: Element): Element {
    val cleaned = element.clone()
    cleaned.getAllElements()
        .drop(1)
        .asReversed()
        .forEach { descendant ->
            if (shouldRemoveInlineWebUiElement(descendant) ||
                (descendant.childrenSize() == 0 && isWindowHint(descendant.ownText()))) {
                descendant.remove()
            }
        }
    cleaned.select("a[href]").forEach { anchor ->
        val nodes = anchor.getAllElements().flatMap { it.textNodes() }
        nodes.forEach { node ->
            val original = node.wholeText
            val clean = withoutWindowHint(original, linkLabel = node === nodes.lastOrNull())
            if (clean != original) node.text(clean)
        }
    }
    return cleaned
}

private fun extractWebDebugLinks(element: Element): List<WebExtractionDebugLink> {
    if (element.selectFirst("a[href]") == null) return emptyList()
    val source = sanitizeWebExtractionElement(element)
    val anchors = source.select("a[href]")
    val plain = source.text()
    var marker = "\uE000"
    while (marker in plain) marker += "\uE000"
    val links = anchors.map { anchor ->
        val label = normalizeWebBlockTextForHeuristics(anchor.text())
        val url = anchor.absUrl("href").ifBlank { anchor.attr("href").trim() }
        anchor.before(org.jsoup.nodes.TextNode(marker))
        anchor.after(org.jsoup.nodes.TextNode(marker))
        WebExtractionDebugLink(label, url)
    }
    // Identify the occurrence even when other anchors or ordinary words have the same label.
    val parts = source.text().split(marker)
    if (parts.size != 2 * links.size + 1) return emptyList()
    val unmarked = parts.joinToString("")
    var cursor = parts[0].length
    return links.mapIndexed { i, link ->
        val segment = parts[2*i+1]
        val left = cursor + segment.takeWhile(Char::isWhitespace).length
        val right = cursor + segment.trimEnd().length
        cursor += segment.length + parts[2*i+2].length
        link.copy(before = unmarked.substring(maxOf(0, left-48), left),
            after = unmarked.substring(right, minOf(unmarked.length, right+48)))
    }.filter { it.label.isNotBlank() && it.href.isNotBlank() }
}

private fun debugBlocksFromReaderBlocks(blocks: List<ReaderBlock>): List<WebExtractionDebugBlock> {
    return blocks.map { block ->
        WebExtractionDebugBlock(block.type, block.text, block.links.map { link ->
            val e = evidenceAt(block.text, link.start, link.end, link.url)
            WebExtractionDebugLink(e.label, e.url, e.before, e.after)
        })
    }
}

private fun shouldRemoveInlineWebUiElement(element: Element): Boolean {
    val tagName = element.tagName().lowercase(Locale.US)
    if (tagName in setOf("script", "style", "noscript", "svg", "path", "use", "form", "input")) {
        return true
    }

    if (tagName == "a") {
        return false
    }
    val marker = normalizeWebMarkerText(
        element.className(),
        element.id(),
        element.attr("aria-label"),
        element.attr("data-testid")
    )
    val hasNoisyMarker = marker.isNotBlank() && WEB_INLINE_UI_MARKER_PHRASES.any { phrase ->
        webMarkerContainsPhrase(marker, phrase)
    }

    // Labels such as "like", "comment", and "save" are ordinary words when
    // linked or emphasized inside prose. Only a marked widget wrapper or an
    // actual control supplies evidence for deleting an inline descendant.
    if (tagName in WEB_INLINE_TEXT_TAGS && !hasNoisyMarker) {
        return false
    }

    val fullText = normalizeWebBlockTextForHeuristics(element.text())
    val ownText = normalizeWebBlockTextForHeuristics(element.ownText().ifBlank { fullText })

    val utilityLike = ownText.isNotBlank() && (
        classifyArticleChromeBlock(
            text = ownText,
            blockType = ReaderBlockType.Paragraph,
            bodyStarted = false,
            source = ArticleChromeSource.DOM
        ).shouldSkip ||
            looksLikeSocialShareLine(ownText) ||
            looksLikeWebSocialOrCommentJunkLine(ownText) ||
            looksLikeSubstackProfileOrRecommendationChrome(ownText) ||
            looksLikeSiteInfoLine(ownText) ||
            looksLikeAdTechOrPromoLine(ownText, ReaderBlockType.Paragraph) ||
            looksLikeStandaloneMediaCaptionOrCredit(ownText, ReaderBlockType.Paragraph)
        )
    if (utilityLike && ownText.length <= 260) {
        return true
    }

    if (hasNoisyMarker) {
        if (fullText.isBlank() || !looksLikeArticleParagraphRemainder(fullText) || ownText.length <= 120) {
            return true
        }
    }

    return tagName == "button" && (fullText.isBlank() || ownText.length <= 160 || utilityLike)
}

private val SUBSTACK_SKIPPED_TAGS = setOf(
    "script", "style", "noscript", "nav", "aside", "footer", "form",
    "figure", "figcaption", "iframe", "svg", "button", "input"
)

private val SUBSTACK_CONTENT_TAGS = setOf(
    "p", "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li"
)

private val WEB_INLINE_TEXT_TAGS = setOf(
    "span", "em", "strong", "b", "i", "u", "s", "del", "ins", "small", "mark",
    "code", "abbr", "cite", "q", "sub", "sup", "time"
)

private val WEB_INLINE_UI_MARKER_PHRASES = listOf(
    "share", "social", "comment", "comments", "discussion", "reply", "footer", "site info",
    "site information", "newsletter", "subscribe", "breadcrumb", "safeframe",
    "advertisement", "advert", "sponsored", "promo"
)

private data class PublisherStripPatterns(
    val leadingLabel: Regex,
    val leadingFooter: Regex,
    val trailingFooter: Regex
)

private fun buildPublisherStripPatterns(markers: List<String>): PublisherStripPatterns {
    val alternation = markers.joinToString("|") { Regex.escape(it) }
    return PublisherStripPatterns(
        leadingLabel = Regex("""^(?:$alternation)\b[\s:,\-–—]+""", RegexOption.IGNORE_CASE),
        leadingFooter = Regex(
            """^(?:\s*[a-f0-9]{24,}\s+)?(?:$alternation)\b[\s:,-]*""",
            RegexOption.IGNORE_CASE
        ),
        trailingFooter = Regex(
            """(?:\s+|[—\-:]\s*)(?:[a-f0-9]{24,}\s+)?(?:$alternation)\s*$""",
            RegexOption.IGNORE_CASE
        )
    )
}

// Publisher-name splice removal is gated to the publisher's own domain. On any other
// source, "Bloomberg reported…" is a sentence subject and a heading ending in a
// publisher name is a headline — both must survive.
private val PUBLISHER_STRIP_PATTERNS_BY_DOMAIN: List<Pair<String, PublisherStripPatterns>> = run {
    val wsj = buildPublisherStripPatterns(
        listOf("the wall street journal", "dow jones & company, inc.", "dow jones")
    )
    listOf(
        "wsj.com" to wsj,
        "dowjones.com" to wsj,
        "nytimes.com" to buildPublisherStripPatterns(listOf("the new york times", "new york times")),
        "washingtonpost.com" to buildPublisherStripPatterns(listOf("the washington post", "washington post")),
        "bloomberg.com" to buildPublisherStripPatterns(listOf("bloomberg")),
        "apnews.com" to buildPublisherStripPatterns(listOf("the associated press", "associated press"))
    )
}

private fun publisherStripPatternsForSource(sourceLabel: String?): PublisherStripPatterns? {
    val lower = sourceLabel?.lowercase(Locale.US) ?: return null
    return PUBLISHER_STRIP_PATTERNS_BY_DOMAIN.firstOrNull { (domain, _) -> lower.contains(domain) }?.second
}

private fun stripLeadingPublisherLabelFragment(text: String, patterns: PublisherStripPatterns?): String {
    val publisherPrefix = patterns?.leadingLabel ?: return text
    val match = publisherPrefix.find(text) ?: return text
    val remainder = text.substring(match.range.last + 1).trim()
    return if (looksLikeArticleOrTitleRemainder(remainder)) remainder else text
}

private fun stripLeadingCopyrightFooterFragment(text: String): String {
    val lower = text.lowercase(Locale.US)
    val hasCopyrightMarker = lower.startsWith("copyright") || text.startsWith('©')
    val hasRightsMarker = lower.contains("all rights reserved")
    if (!hasCopyrightMarker || !hasRightsMarker) {
        return text
    }

    val publisherMatches = listOf(
        "the wall street journal",
        "dow jones & company, inc.",
        "dow jones",
        "new york times",
        "washington post",
        "bloomberg",
        "associated press"
    )
        .mapNotNull { marker ->
            lower.indexOf(marker).takeIf { it >= 0 }?.let { marker to it }
        }
        .sortedBy { it.second }

    val stripEndExclusive = when {
        publisherMatches.isNotEmpty() -> {
            val (publisher, index) = publisherMatches.last()
            index + publisher.length
        }

        else -> ALL_RIGHTS_RESERVED_REGEX
            .find(text)
            ?.range
            ?.last
            ?.plus(1)
            ?: return text
    }

    val remainder = text.substring(stripEndExclusive)
        .replaceFirst(LEADING_FOOTER_NOISE_REGEX, "")
        .trim()
    return if (looksLikeArticleParagraphRemainder(remainder)) remainder else text
}

private val ALL_RIGHTS_RESERVED_REGEX = Regex("""all rights reserved\.?""", RegexOption.IGNORE_CASE)
private val LEADING_FOOTER_NOISE_REGEX = Regex("""^(?:\s+|\s*[a-f0-9]{24,}\s*)+""", RegexOption.IGNORE_CASE)
private val TRAILING_COPYRIGHT_FOOTER_REGEX = Regex(
    """(?:\s+|[—\-:]\s*)(?:the wall street journal\s+)?copyright(?:\s+|[©©])?.*?(?:all rights reserved\.?)(?:\s+[a-f0-9]{24,})?(?:\s+the wall street journal)?\s*$""",
    RegexOption.IGNORE_CASE
)

private fun looksLikeArticleParagraphRemainder(text: String): Boolean {
    if (text.length < 40) {
        return false
    }

    val wordCount = text.split(WEB_WHITESPACE_RUN_REGEX).count { it.isNotBlank() }
    if (wordCount < 8) {
        return false
    }

    return text.any { it.isLowerCase() } && (
        text.contains('.') || text.contains(',') || text.contains(';') || text.contains(':')
        )
}

// Ungated variant: the licensing-hash prefix (e.g. "87990cbe… The Wall Street Journal")
// is footer debris on any site, and prose can never start with a 24-char hex hash.
private val LEADING_HASHED_PUBLISHER_FOOTER_REGEX = Regex(
    """^\s*[a-f0-9]{24,}\s+(?:the wall street journal|dow jones(?:\s*&\s*company,\s*inc\.)?|the new york times|new york times|the washington post|washington post|bloomberg|the associated press|associated press)\b[\s:,-]*""",
    RegexOption.IGNORE_CASE
)

private fun stripLeadingPublisherFooterFragment(text: String, patterns: PublisherStripPatterns?): String {
    val publisherPrefix = patterns?.leadingFooter ?: LEADING_HASHED_PUBLISHER_FOOTER_REGEX
    val match = publisherPrefix.find(text) ?: return text
    val remainder = text.substring(match.range.last + 1).trim()
    return if (looksLikeArticleOrTitleRemainder(remainder)) remainder else text
}

private fun stripTrailingCopyrightFooterFragment(text: String): String {
    val match = TRAILING_COPYRIGHT_FOOTER_REGEX.find(text) ?: return text
    val remainder = text.substring(0, match.range.first).trim()
    return if (looksLikeArticleOrTitleRemainder(remainder)) remainder else text
}

private fun stripTrailingPublisherFooterFragment(text: String, patterns: PublisherStripPatterns?): String {
    val footerRegex = patterns?.trailingFooter ?: return text
    val match = footerRegex.find(text) ?: return text
    val remainder = text.substring(0, match.range.first).trim()
    return if (looksLikeArticleOrTitleRemainder(remainder)) remainder else text
}

private fun looksLikeArticleOrTitleRemainder(text: String): Boolean {
    if (looksLikeArticleParagraphRemainder(text)) {
        return true
    }

    if (text.length !in 12..220) {
        return false
    }

    val tokens = text.split(WEB_WHITESPACE_RUN_REGEX).filter { it.isNotBlank() }
    if (tokens.size !in 2..24) {
        return false
    }

    return tokens.any { token -> token.any { it.isLowerCase() } }
}

private fun normalizeWebDedupeKeyForHeuristics(text: String): String {
    return normalizeWebBlockTextForHeuristics(text)
        .lowercase(Locale.US)
        .replace(WEB_NON_ALNUM_SPACE_REGEX, "")
        .replace(WEB_WHITESPACE_RUN_REGEX, " ")
        .trim()
}

private fun looksLikeWebBoilerplateTextForHeuristics(
    text: String,
    blockType: ReaderBlockType
): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    val wordCount = normalized.split(' ').count { it.isNotBlank() }
    val shortText = normalized.length <= 180

    if (
        classifyArticleChromeBlock(
            text = normalized,
            blockType = blockType,
            bodyStarted = false,
            source = ArticleChromeSource.DOM
        ).type != ArticleChromeDecisionType.KEEP_ARTICLE
    ) {
        return true
    }

    if (looksLikeWebSocialOrCommentJunkLine(normalized)) {
        return true
    }

    if (looksLikeSubstackProfileOrRecommendationChrome(normalized)) {
        return true
    }

    if (looksLikeStandaloneMediaCaptionOrCredit(normalized, blockType)) {
        return true
    }

    val endsLikeSentence = normalized.endsWith(".") || normalized.endsWith("!") ||
        normalized.endsWith("?") || normalized.endsWith("”") || normalized.endsWith("\"")

    // Labels that are chrome only when they are (nearly) the entire block.
    val standaloneLabels = listOf(
        "subscribe",
        "sign up",
        "newsletter",
        "advertisement",
        "comments",
        "discussion",
        "read more",
        "more from",
        "related articles",
        "related reading",
        "recommended reading",
        "about the author",
        "about the authors",
        "author bio",
        "more to explore",
        "follow us"
    )
    if (standaloneLabels.any { label -> lower == label || lower == "$label:" || lower == "$label..." }) {
        return true
    }

    // Action phrases that do not begin prose; matched on a word boundary.
    val hardPrefixes = listOf(
        "share article",
        "share on",
        "share via",
        "copy link",
        "cookie policy",
        "all rights reserved",
        "follow on",
        "leave a comment",
        "site index",
        "site information"
    )
    if (hardPrefixes.any { prefix ->
        lower == prefix || lower.startsWith("$prefix ") || lower.startsWith("$prefix:")
    }
    ) {
        return true
    }

    // Short blocks without sentence punctuation that open with a chrome label
    // ("Subscribe now", "Read more »"). The guards keep prose such as
    // "Read more than one study before deciding." intact.
    if (!endsLikeSentence && normalized.length <= 80) {
        val shortChromeStarts = listOf(
            "subscribe",
            "sign up",
            "newsletter",
            "advertisement",
            "comments",
            "discussion",
            "read more",
            "more from",
            "related articles",
            "related reading",
            "recommended reading",
            "about the author",
            "more to explore"
        )
        if (shortChromeStarts.any { prefix ->
            lower.startsWith("$prefix ") || lower.startsWith("$prefix:") || lower.startsWith("$prefix»")
        }
        ) {
            return true
        }
    }

    if (blockType == ReaderBlockType.Heading && shortText) {
        // Navigational heading starts ("More From The Verge", "Read More From This Series").
        val navigationHeadingStarts = listOf(
            "related articles",
            "read more",
            "recommended reading",
            "more from",
            "about the author"
        )
        if (
            navigationHeadingStarts.any { lower == it || lower.startsWith("$it ") || lower.startsWith("$it:") }
        ) {
            return true
        }
        // Section labels only when they are the whole heading: a heading that merely
        // mentions "comments" or "newsletter" is article content.
        val sectionLabelHeadings = listOf("comments", "discussion", "newsletter", "subscribe")
        if (sectionLabelHeadings.any { lower == it || lower == "$it:" }) {
            return true
        }
    }

    if (wordCount <= 6 && shortText) {
        // Multi-word UI phrases may trail extra words ("Show more replies").
        val uiPhraseStarts = listOf(
            "open in app",
            "view all",
            "show more",
            "continue reading",
            "back to top",
            "next article",
            "previous article",
            "site index",
            "site information"
        )
        if (uiPhraseStarts.any { lower == it || lower.startsWith("$it ") }) {
            return true
        }
        // Single-word labels and platform names must be the entire block —
        // prefix matching here would drop "Xbox sales fell" or "Facebook executives testified".
        val uiExactLabels = listOf(
            "comments",
            "share",
            "print",
            "email",
            "facebook",
            "twitter",
            "x",
            "linkedin",
            "reddit"
        )
        if (lower in uiExactLabels) {
            return true
        }
    }

    if (looksLikeSocialShareLine(normalized)) {
        return true
    }

    if (looksLikeAdTechOrPromoLine(normalized, blockType)) {
        return true
    }

    if (looksLikeCopyrightFooterLine(normalized)) {
        return true
    }

    if (looksLikePublisherFooterLine(normalized)) {
        return true
    }

    if (looksLikeSiteInfoLine(normalized)) {
        return true
    }

    if (looksLikeIndexOrNavLine(normalized)) {
        return true
    }

    if (looksLikeStandaloneMediaCredit(normalized, blockType)) {
        return true
    }

    if (looksLikeStandaloneAcknowledgement(normalized, blockType)) {
        return true
    }

    return false
}

private fun shouldStopWebFlowForHeuristics(
    text: String,
    blockType: ReaderBlockType
): Boolean {
    val lower = normalizeWebBlockTextForHeuristics(text).lowercase(Locale.US)

    if (looksLikeTerminalWebTailMarker(text, blockType)) {
        return true
    }

    // Acknowledgement credits ("Produced by …") are skipped as single blocks by
    // looksLikeWebBoilerplateTextForHeuristics; NYT interactives place them
    // mid-article, so treating them as terminal discarded the rest of the piece.
    if (blockType != ReaderBlockType.Heading) {
        return false
    }

    // Navigational headings stop extraction when they begin with the marker;
    // a heading that merely mentions one ("Why Comments Sections Die") is content.
    val navigationStopStarts = listOf(
        "related articles",
        "related reading",
        "recommended reading",
        "read more",
        "more from",
        "about the author",
        "about the authors",
        "latest posts",
        "latest news",
        "site index",
        "site information",
        "about this site"
    )
    if (navigationStopStarts.any { lower == it || lower.startsWith("$it ") || lower.startsWith("$it:") }) {
        return true
    }

    val sectionLabelStops = listOf("comments", "discussion", "newsletter", "subscribe")
    return sectionLabelStops.any { lower == it || lower == "$it:" }
}

private fun shouldMergeWebParagraphs(first: String, second: String): Boolean {
    val left = normalizeWebBlockTextForHeuristics(first)
    val right = normalizeWebBlockTextForHeuristics(second)
    if (left.isBlank() || right.isBlank()) {
        return false
    }

    if (left.length > 420 || right.length > 420) {
        return false
    }

    val leftEndsSentence = left.endsWith(".") || left.endsWith("!") || left.endsWith("?")
    if (leftEndsSentence) {
        return false
    }

    val rightStartsContinuation = right.firstOrNull()?.let { it.isLowerCase() || it.isDigit() || it == '"' || it == '\'' || it == '(' } == true
    return rightStartsContinuation
}

private fun mergeWebParagraphText(first: String, second: String): String {
    val left = normalizeWebBlockTextForHeuristics(first)
    val right = normalizeWebBlockTextForHeuristics(second)
    return when {
        left.endsWith("-") -> left.dropLast(1) + right
        else -> "$left $right"
    }.replace(Regex("""\s+"""), " ").trim()
}

private fun shouldReplacePreviousDuplicateWebBlock(
    previous: ReaderBlock?,
    candidateText: String,
    candidateType: ReaderBlockType
): Boolean {
    if (previous == null || previous.type != candidateType) {
        return false
    }

    val previousKey = normalizeWebDedupeKeyForHeuristics(previous.text)
    val candidateKey = normalizeWebDedupeKeyForHeuristics(candidateText)
    if (previousKey.isBlank() || candidateKey.isBlank()) {
        return false
    }

    return candidateKey.length > previousKey.length &&
        candidateKey.contains(previousKey) &&
        previousKey.length >= 40
}

private val WEB_MEDIA_CREDIT_MARKER_REGEX =
    Regex("""\b(?:getty images|ap photo|associated press photo|bloomberg via getty|photo courtesy)\b""")

private fun looksLikeStandaloneMediaCredit(
    text: String,
    blockType: ReaderBlockType
): Boolean = looksLikeStandaloneMediaCaptionOrCredit(text, blockType)

private fun looksLikeStandaloneMediaCaptionOrCredit(
    text: String,
    blockType: ReaderBlockType
): Boolean {
    if (blockType != ReaderBlockType.Paragraph) {
        return false
    }

    val normalized = stripEmbeddedPhotoCaption(normalizeWebBlockTextForHeuristics(text))
    val lower = normalized.lowercase(Locale.US)
    val shortEnough = normalized.length <= 260
    if (!shortEnough) {
        return false
    }

    // Bare nouns only count when they ARE the block; as prefixes they begin real
    // sentences ("Credit rating agencies warned…", "Image recognition systems…").
    val exactCreditLabels = setOf("photo", "image", "credit", "credits", "video", "photograph")
    if (lower in exactCreditLabels || exactCreditLabels.any { lower == "$it:" }) {
        return true
    }

    val creditPrefixes = listOf(
        "photograph by",
        "photo by",
        "photo illustration by",
        "image credit",
        "photo credit",
        "illustration by",
        "video by",
        "source:"
    )

    if (creditPrefixes.any { prefix ->
        lower == prefix || lower.startsWith("$prefix ") || lower.startsWith("$prefix:")
    }) {
        return true
    }

    val explicitCaptionPrefixes = listOf(
        "caption:",
        "image:",
        "credit:",
        "credits:",
        "source:"
    )
    if (explicitCaptionPrefixes.any { lower.startsWith(it) }) {
        return true
    }

    // Word-bounded, and never on a full sentence: "Tourists snap photos…" and
    // "Getty Images reported record revenue." are prose. A credit line is a
    // label ("Jane Doe/Getty Images", "AP Photo/John Smith").
    if (!endsLikeWebSentence(normalized) && WEB_MEDIA_CREDIT_MARKER_REGEX.containsMatchIn(lower)) {
        return true
    }

    // Start-anchored: "The exhibit, courtesy of the Met, runs…" is prose.
    if (lower.startsWith("courtesy of ") || lower.startsWith("image via ")) {
        return true
    }

    return lower.contains(" photo credit ") ||
        lower.contains(" image credit ") ||
        lower.endsWith(" / getty images") ||
        lower.endsWith(" - getty images")
}

private fun looksLikeStandaloneAcknowledgement(
    text: String,
    blockType: ReaderBlockType
): Boolean {
    if (blockType != ReaderBlockType.Paragraph && blockType != ReaderBlockType.Heading) {
        return false
    }

    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    val wordCount = normalized.split(' ').count { it.isNotBlank() }
    if (normalized.length > 220 || wordCount > 28) {
        return false
    }

    val acknowledgementPrefixes = listOf(
        "reporting was contributed by",
        "reporting contributed by",
        "additional reporting by",
        "contributed by",
        "compiled by",
        "produced by",
        "edited by",
        "fact-checked by",
        "research by",
        "photographs by",
        "photos by",
        "graphics by",
        "video by"
    )

    val matchedPrefix = acknowledgementPrefixes.firstOrNull { prefix ->
        lower == prefix || lower.startsWith("$prefix ")
    } ?: return false

    // Credit lines list names ("Edited by Mary Editor and Sam Lee"); prose continues
    // in lowercase ("Edited by a team of Pulitzer winners, the book became…").
    val tailTokens = normalized
        .drop(matchedPrefix.length)
        .trim()
        .trimEnd('.')
        .split(' ')
        .filter { it.isNotBlank() }
    if (tailTokens.isEmpty()) {
        return true
    }
    val nameLikeTokens = tailTokens.count { token ->
        token.first().isUpperCase() ||
            token.lowercase(Locale.US) in setOf("and", "for", "from", "of", "in", "the", "with")
    }
    return nameLikeTokens * 4 >= tailTokens.size * 3
}

private fun looksLikeSocialShareLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    if (normalized.length > 220) {
        return false
    }

    if (
        lower.startsWith("share on ") ||
        lower.startsWith("share via ") ||
        lower.startsWith("follow on ")
    ) {
        return true
    }

    // Share rows are label runs: no sentence punctuation, and share/platform words
    // make up at least half the tokens. "Please share your thoughts and email me."
    // and a dek like "Meta brings Threads to Facebook and Instagram" both survive.
    val endsLikeSentence = normalized.endsWith(".") || normalized.endsWith("!") ||
        normalized.endsWith("?") || normalized.endsWith("”") || normalized.endsWith("\"")
    if (endsLikeSentence) {
        return false
    }

    val tokens = lower
        .split(Regex("""\s+"""))
        .map { it.trim(',', '.', ':', ';', '!', '?', '(', ')', '[', ']') }
        .filter { it.isNotBlank() }
    if (tokens.isEmpty() || tokens.size > 12) {
        return false
    }

    val shareTokens = setOf(
        "facebook", "twitter", "x", "linkedin", "reddit", "whatsapp", "telegram",
        "email", "print", "share", "copy", "link"
    )
    val matchedTokens = tokens.count { it in shareTokens }
    return matchedTokens >= 2 && matchedTokens * 2 >= tokens.size
}

private fun looksLikeWebSocialOrCommentJunkLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank() || normalized.length > 220) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    val exactLabels = setOf(
        "comments", "comment", "replies", "reply", "restacks", "restack", "reposts", "repost",
        "likes", "like", "share", "save", "select discussion type", "open in app",
        "read in app", "open in the app", "jot something down", "discussion about this post"
    )
    if (lower in exactLabels || isPublicationActionLabel(lower)) {
        return true
    }

    val prefixLabels = listOf(
        "view comments",
        "view comment",
        "comment by ",
        "reply by ",
        "post preview for ",
        "start your substack",
        "read distraction-free on",
        "listen to this post",
        "listen in the app",
        "read in the app",
        "share article",
        "copy link",
        "leave a comment",
        "add a comment",
        "show more replies",
        "see all comments",
        "join the discussion",
        "start the conversation"
    )
    if (prefixLabels.any { lower.startsWith(it) }) {
        return true
    }

    if (lower.startsWith("view ") && lower.contains(" profile")) {
        return true
    }

    if (WEB_REACTION_LABEL_REGEX.matches(lower)) {
        return true
    }

    if (WEB_REACTION_COUNT_REGEX.containsMatchIn(lower)) {
        return true
    }

    return WEB_SHORT_READ_TIME_REGEX.matches(lower)
}

private fun looksLikeTerminalWebTailMarker(
    text: String,
    blockType: ReaderBlockType
): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank() || normalized.length > 220) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    if (looksLikeWebFooterTailLine(normalized)) {
        return true
    }

    val terminalPrefixes = listOf(
        "discussion about this post",
        "comment by ",
        "reply by ",
        "join the discussion",
        "start the conversation"
    )
    if (terminalPrefixes.any { lower == it.trim() || lower.startsWith(it) }) {
        return true
    }

    if (lower == "comments" || lower == "discussion") {
        return true
    }

    if (blockType != ReaderBlockType.Heading) {
        return false
    }

    val terminalHeadings = listOf(
        "related articles",
        "related reading",
        "recommended reading",
        "read more",
        "more from",
        "about the author",
        "about the authors",
        "latest posts",
        "latest news"
    )
    return terminalHeadings.any { marker ->
        lower == marker || lower.startsWith("$marker ") || lower.startsWith("$marker:")
    }
}

private fun looksLikeWebFooterTailLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank() || normalized.length > 260) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    // "subscriptions" is exact-only: "Subscriptions to streaming services fell…" is prose.
    if (lower == "subscriptions") {
        return true
    }
    // Footer menus are label runs. A sentence that merely mentions "contact us"
    // or "privacy policy and terms of service" is prose.
    if (normalized.length > 40 && endsLikeWebSentence(normalized)) {
        return false
    }
    val footerPrefixes = listOf(
        "contact us",
        "site map",
        "site index",
        "site information",
        "skip advertisement"
    )
    if (footerPrefixes.any { lower == it || lower.startsWith(it) }) {
        return true
    }

    val footerTokens = listOf(
        "contact us",
        "site map",
        "subscriptions",
        "skip advertisement",
        "privacy policy",
        "terms of service"
    )
    return footerTokens.count { lower.contains(it) } >= 2
}

private fun looksLikeAdTechOrPromoLine(
    text: String,
    blockType: ReaderBlockType
): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    if (normalized.length > 180) {
        return false
    }

    val exactMarkers = listOf(
        "safeframe container",
        "advertisement",
        "sponsored",
        "promoted content",
        "ad choices"
    )
    if (exactMarkers.any { lower == it }) {
        return true
    }

    val adTechTokens = listOf(
        "safeframe",
        "doubleclick",
        "googlesyndication",
        "ad choices",
        "advertisement",
        "sponsored"
    )
    val tokenMatches = adTechTokens.count { token -> lower.contains(token) }
    if (tokenMatches == 0) {
        return false
    }

    return normalized.split(' ').count { it.isNotBlank() } <= 8 ||
        (blockType == ReaderBlockType.Heading && normalized.length <= 80)
}

private fun looksLikeSiteInfoLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    if (normalized.length > 260) {
        return false
    }

    val siteInfoTokens = listOf(
        "privacy policy",
        "terms of service",
        "terms of use",
        "contact us",
        "about us",
        "advertise",
        "accessibility",
        "newsletters",
        "help center",
        "customer service",
        "site information",
        "site index",
        "all rights reserved"
    )

    if (lower.startsWith("site information") || lower.startsWith("site index")) {
        return true
    }
    // Site-info rows are label runs; a sentence naming two of these is prose.
    if (normalized.length > 40 && endsLikeWebSentence(normalized)) {
        return false
    }

    val tokenMatches = siteInfoTokens.count { token ->
        lower == token || lower.contains(token)
    }

    return tokenMatches >= 2
}

private fun looksLikeCopyrightFooterLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    if (normalized.length > 360) {
        return false
    }

    val hasCopyrightMarker = lower.contains("copyright") || normalized.contains('©')
    val hasRightsMarker = lower.contains("all rights reserved")
    val hasPublisherMarker = listOf(
        "wall street journal",
        "dow jones",
        "associated press",
        "new york times",
        "washington post",
        "bloomberg"
    ).any { lower.contains(it) }
    val hasTrackingHash = Regex("""\b[a-f0-9]{24,}\b""").containsMatchIn(lower)

    // "©" is a footer glyph; the word "copyright" plus a publisher name is
    // prose ("The New York Times sued OpenAI… alleging copyright infringement.").
    val hasCopyrightSymbol = normalized.contains('©')
    return (hasCopyrightMarker && hasRightsMarker) ||
        (hasCopyrightSymbol && hasPublisherMarker && !(normalized.length > 80 && endsLikeWebSentence(normalized))) ||
        (hasRightsMarker && (hasPublisherMarker || hasTrackingHash))
}

private fun looksLikePublisherFooterLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    val lower = normalized.lowercase(Locale.US)
    if (normalized.length > 220) {
        return false
    }

    val hasPublisherMarker = listOf(
        "the wall street journal",
        "dow jones & company, inc.",
        "dow jones",
        "new york times",
        "washington post",
        "bloomberg",
        "associated press"
    ).any { lower.contains(it) }
    if (!hasPublisherMarker) {
        return false
    }

    val hasTrackingHash = Regex("""\b[a-f0-9]{24,}\b""").containsMatchIn(lower)
    val tokenCount = normalized.split(Regex("""\s+""")).count { it.isNotBlank() }
    val hasSentencePunctuation = normalized.contains('.') || normalized.contains('!') || normalized.contains('?')
    return hasTrackingHash || (tokenCount <= 10 && !hasSentencePunctuation)
}

private fun looksLikeIndexOrNavLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.length > 220) {
        return false
    }

    val separators = listOf(" | ", " · ", " • ", " / ")
    val parts = separators.firstNotNullOfOrNull { separator ->
        normalized.split(separator).takeIf { it.size >= 3 }
    } ?: return false

    val shortParts = parts.count { part ->
        val trimmed = part.trim()
        trimmed.isNotBlank() && trimmed.length <= 22 && trimmed.split(' ').count { it.isNotBlank() } <= 3
    }

    return shortParts >= 3
}

internal fun looksLikeBrowserChallengeHtmlForHeuristics(html: String): Boolean {
    if (html.isBlank()) {
        return false
    }

    val normalized = html.lowercase(Locale.US)
    return listOf(
        "<title>checking your browser",
        "javascript required",
        "__challenge",
        "i am human",
        "confirm you are human",
        "we need to check you're not a robot",
        "x-hashcash-solution",
        "please enable js and disable any ad blocker",
        "captcha-delivery.com",
        "geo.captcha-delivery.com"
    ).any { normalized.contains(it) }
}

internal class RemoteBrowserChallengeException(
    urlString: String
) : IllegalStateException(
    "This site returned an anti-bot browser challenge. The desktop verifier cannot solve it through Robolectric WebView. " +
        "Use Capture current page into verifier, paste raw HTML, or load saved HTML instead. URL: $urlString"
)

private data class PdfInput(
    val title: String,
    val sourceLabel: String,
    val bytes: ByteArray
)

internal data class WebExtractionDebugCandidateSummary(
    val label: String,
    val score: Double,
    val paragraphCount: Int,
    val headingCount: Int,
    val textLength: Int,
    val linkDensity: Double
)

internal data class WebExtractionDebugLink(
    val label: String,
    val href: String,
    val before: String = "",
    val after: String = ""
)

internal data class WebExtractionDebugBlock(
    val type: ReaderBlockType,
    val text: String,
    val links: List<WebExtractionDebugLink> = emptyList()
) {
    fun textOnly() = ReaderBlock(type, text)
    fun toReaderBlock(): ReaderBlock = ReaderBlock(type, text, resolveReaderLinks(text, links.map {
        LinkEvidence(it.label, it.href, it.before, it.after)
    }))
}

internal data class WebExtractionDebugStrategy(
    val name: String,
    val score: Double,
    val blockCount: Int,
    val totalChars: Int,
    val blocks: List<WebExtractionDebugBlock>
)

internal data class WebExtractionDebugReport(
    val title: String,
    val metadataBlocks: List<ReaderBlock>,
    val candidateSummaries: List<WebExtractionDebugCandidateSummary>,
    val strategies: List<WebExtractionDebugStrategy>,
    val chosenStrategy: String,
    val sentenceFallbackUsed: Boolean,
    val rawBlocks: List<WebExtractionDebugBlock>,
    val finalBlocks: List<ReaderBlock>
)

internal data class PdfExtractionDebugCandidate(
    val engine: PdfTextEngine,
    val score: Int,
    val pageCount: Int,
    val displayTitle: String,
    val metadataBlocks: List<ReaderBlock>,
    val footnoteBlocks: List<ReaderBlock>,
    val contentBlocks: List<ReaderBlock>
)

internal data class PdfExtractionDebugReport(
    val selectedEngine: PdfTextEngine,
    val selectedScore: Int,
    val document: ReaderDocument,
    val candidates: List<PdfExtractionDebugCandidate>
)

internal sealed interface ReaderExtractionDebugArtifact {
    val sourceLabel: String

    data class Web(
        override val sourceLabel: String,
        val html: String,
        val report: WebExtractionDebugReport
    ) : ReaderExtractionDebugArtifact

    data class Pdf(
        override val sourceLabel: String,
        val report: PdfExtractionDebugReport
    ) : ReaderExtractionDebugArtifact
}

private sealed class RemoteDocument {
    data class Pdf(
        val title: String,
        val bytes: ByteArray,
        val resolvedUrl: String
    ) : RemoteDocument()

    data class WebPage(
        val title: String,
        val html: String,
        val resolvedUrl: String
    ) : RemoteDocument()
}

class ReaderDocumentLoader(
    private val context: Context
) {
    private val muPdfPdfExtractor by lazy { MuPdfPdfExtractor() }
    private val pdfBoxPdfExtractor by lazy { PdfBoxPdfExtractor() }

    companion object {
        private const val MAX_PDF_BYTES = 32 * 1024 * 1024
        private const val NETWORK_TIMEOUT_MS = 30_000

        // Secondary attempts get tighter budgets: by the time the Jsoup retry or the
        // WebView fallback runs, the primary fetch has already burned its timeout,
        // and an unsolved bot challenge should fail in seconds, not half a minute.
        private const val RETRY_HTML_FETCH_TIMEOUT_MS = 12_000
        private const val WEBVIEW_FETCH_TIMEOUT_MS = 20_000L
        private const val WEBVIEW_CHALLENGE_POLL_DELAY_MS = 2_500L
        private const val MAX_WEBVIEW_CHALLENGE_POLLS = 3
        private const val MAX_HTTP_REDIRECTS = 6
        private const val HTML_ACCEPT_HEADER =
            "text/html,application/xhtml+xml,application/xml;q=0.9,application/pdf;q=0.8,*/*;q=0.7"
        private const val ACCEPT_LANGUAGE_HEADER = "en-US,en;q=0.9"
        private const val DESKTOP_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private const val BROWSER_REFERRER = "https://www.google.com/"
        private val SUSPICIOUS_PDF_FRAGMENT_REGEX =
            Regex("""\b(?:con|de|inter|multi|non|pre|pro|re|sub|super|ti)-[a-z]{4,}\b""")
        private val HTTP_REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }

    fun loadFromUrl(urlString: String): ReaderDocument {
        requireSupportedRemoteUrl(urlString)
        return when (val remoteDocument = downloadRemoteDocumentWithFallback(urlString)) {
            is RemoteDocument.Pdf -> extractPdfReaderDocument(
                bytes = remoteDocument.bytes,
                title = remoteDocument.title,
                sourceLabel = remoteDocument.resolvedUrl
            )
            is RemoteDocument.WebPage -> extractWebReaderDocument(
                title = remoteDocument.title,
                sourceLabel = remoteDocument.resolvedUrl,
                html = remoteDocument.html
            )
        }
    }

    fun loadFromUri(contentResolver: ContentResolver, uri: Uri): ReaderDocument {
        val selected = readPdfFromUri(contentResolver, uri)
        return extractPdfReaderDocument(
            bytes = selected.bytes,
            title = selected.title,
            sourceLabel = selected.sourceLabel
        )
    }

    fun loadFromPlainText(
        text: String,
        title: String? = null,
        sourceLabel: String? = null,
        links: List<ReaderLink> = emptyList()
    ): ReaderDocument {
        val parsed = parseCapturedTextReaderContent(
            rawText = text,
            providedTitle = title,
            fallbackTitle = context.getString(R.string.captured_text_title)
        )
        val resolvedSourceLabel = sourceLabel
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: ReaderAccessibilityIntents.createCapturedTextSourceLabel(parsed.title)

        return ReaderDocument(
            title = parsed.title,
            sourceLabel = resolvedSourceLabel,
            kind = DocumentKind.WEB,
            pageCount = 1,
            paragraphCount = parsed.blocks.count { it.type == ReaderBlockType.Paragraph },
            headingCount = parsed.blocks.count { it.type == ReaderBlockType.Heading },
            metadataBlocks = parsed.metadataBlocks,
            footnoteBlocks = emptyList(),
            blocks = capturedBlocksWithLinks(text, parsed.blocks, links)
        )
    }

    internal fun loadFromHtml(
        html: String,
        sourceLabel: String,
        title: String? = null
    ): ReaderDocument {
        val fallbackTitle = title?.takeIf { it.isNotBlank() } ?: resolveTitle(null, sourceLabel)
        return buildWebExtractionDebugReport(
            html = html,
            sourceLabel = sourceLabel,
            title = fallbackTitle
        ).toReaderDocument(sourceLabel)
    }

    internal fun buildWebExtractionDebugReport(
        html: String,
        sourceLabel: String,
        title: String? = null
    ): WebExtractionDebugReport {
        val fallbackTitle = title?.takeIf { it.isNotBlank() } ?: resolveTitle(null, sourceLabel)
        return analyzeWebExtraction(
            title = fallbackTitle,
            sourceLabel = sourceLabel,
            html = html
        )
    }

    internal fun buildPdfExtractionDebugReport(
        bytes: ByteArray,
        title: String,
        sourceLabel: String
    ): PdfExtractionDebugReport {
        val evaluations = buildPdfExtractionEvaluations(bytes, title)
        val selected = evaluations
            .maxWithOrNull(
                compareBy<PdfExtractionEvaluation> { it.score }
                    .thenByDescending { it.candidate.engine == PdfTextEngine.MuPdf }
            )
            ?: error(context.getString(R.string.error_open_selected_pdf))

        val document = selected.toReaderDocument(sourceLabel)
        return PdfExtractionDebugReport(
            selectedEngine = selected.candidate.engine,
            selectedScore = selected.score,
            document = document,
            candidates = evaluations.map { evaluation ->
                PdfExtractionDebugCandidate(
                    engine = evaluation.candidate.engine,
                    score = evaluation.score,
                    pageCount = evaluation.candidate.pageCount,
                    displayTitle = evaluation.formatted.displayTitle,
                    metadataBlocks = evaluation.formatted.metadataBlocks,
                    footnoteBlocks = evaluation.formatted.footnoteBlocks,
                    contentBlocks = evaluation.formatted.contentBlocks
                )
            }
        )
    }

    internal fun buildRemoteExtractionDebugArtifact(urlString: String): ReaderExtractionDebugArtifact {
        requireSupportedRemoteUrl(urlString)
        return when (val remoteDocument = downloadRemoteDocumentWithFallback(urlString)) {
            is RemoteDocument.Pdf -> ReaderExtractionDebugArtifact.Pdf(
                sourceLabel = remoteDocument.resolvedUrl,
                report = buildPdfExtractionDebugReport(
                    bytes = remoteDocument.bytes,
                    title = remoteDocument.title,
                    sourceLabel = remoteDocument.resolvedUrl
                )
            )

            is RemoteDocument.WebPage -> ReaderExtractionDebugArtifact.Web(
                sourceLabel = remoteDocument.resolvedUrl,
                html = remoteDocument.html,
                report = buildWebExtractionDebugReport(
                    html = remoteDocument.html,
                    sourceLabel = remoteDocument.resolvedUrl,
                    title = remoteDocument.title
                )
            )
        }
    }

    private fun readPdfFromUri(contentResolver: ContentResolver, uri: Uri): PdfInput {
        var displayName: String? = null
        var declaredSize: Long? = null
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) {
                    displayName = cursor.getString(nameIndex)
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    declaredSize = cursor.getLong(sizeIndex)
                }
            }
        }

        if ((declaredSize ?: 0L) > MAX_PDF_BYTES.toLong()) {
            error(pdfTooLargeMessage())
        }

        val bytes = contentResolver.openInputStream(uri)?.use { input ->
            readBytesWithLimit(input, MAX_PDF_BYTES)
        } ?: error(context.getString(R.string.error_open_selected_pdf))

        val title = displayName ?: context.getString(R.string.local_pdf_title)

        return PdfInput(
            title = title,
            sourceLabel = uri.toString(),
            bytes = bytes
        )
    }

    private fun downloadRemoteDocumentWithFallback(urlString: String): RemoteDocument {
        // Most sites linked as http:// serve https; try that first and only
        // fall back to the plain-http address when the secure one fails.
        val secureUrl = urlString
            .takeIf { it.startsWith("http://", ignoreCase = true) }
            ?.let { "https://" + it.substring("http://".length) }
        if (secureUrl != null) {
            runCatching { downloadRemoteDocumentWithWwwRetry(secureUrl) }
                .onSuccess { return it }
        }
        return downloadRemoteDocumentWithWwwRetry(urlString)
    }

    private fun downloadRemoteDocumentWithWwwRetry(urlString: String): RemoteDocument {
        return runCatching { downloadRemoteDocument(urlString) }
            .recoverCatching { error ->
                val retryUrl = retryUrlWithWwwHostForHeuristics(urlString)
                    ?.takeIf { looksLikeUnknownHostFailureForHeuristics(error) }
                    ?: throw error
                downloadRemoteDocument(retryUrl)
            }
            .getOrThrow()
    }

    private fun downloadRemoteDocument(urlString: String): RemoteDocument {
        val prefersPdf = urlString.lowercase(Locale.US).endsWith(".pdf")
        var currentUrl = urlString
        repeat(MAX_HTTP_REDIRECTS + 1) { redirectCount ->
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", DESKTOP_BROWSER_USER_AGENT)
                setRequestProperty("Accept", HTML_ACCEPT_HEADER)
                setRequestProperty("Accept-Language", ACCEPT_LANGUAGE_HEADER)
                setRequestProperty("Referer", BROWSER_REFERRER)
                setRequestProperty("Upgrade-Insecure-Requests", "1")
            }

            try {
                connection.connect()
                val responseCode = connection.responseCode
                if (responseCode in HTTP_REDIRECT_STATUS_CODES) {
                    val location = connection.getHeaderField("Location")
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: error(context.getString(R.string.error_download_status, responseCode))
                    if (redirectCount >= MAX_HTTP_REDIRECTS) {
                        error(context.getString(R.string.error_unable_to_open_url))
                    }
                    currentUrl = nextRedirectUrlForHeuristics(currentUrl, location)
                    return@repeat
                }

                if (responseCode !in 200..299) {
                    if (!prefersPdf) {
                        val errorHtml = readHttpResponseText(connection.errorStream)
                        if (looksLikeBrowserChallengeHtml(errorHtml.orEmpty())) {
                            return handleBrowserChallengeResponse(currentUrl)
                        }
                    }
                    if (!prefersPdf && shouldRetryHtmlFetch(responseCode)) {
                        return downloadHtmlDocumentWithJsoup(currentUrl)
                    }
                    error(context.getString(R.string.error_download_status, responseCode))
                }

                val contentType = connection.contentType ?: ""
                val resolvedTitle = resolveTitle(connection.getHeaderField("Content-Disposition"), currentUrl)
                val isPdf = contentType.contains("pdf", ignoreCase = true) || prefersPdf
                if (isPdf) {
                    if (connection.contentLengthLong > MAX_PDF_BYTES.toLong()) {
                        error(pdfTooLargeMessage())
                    }
                    val bytes = BufferedInputStream(connection.inputStream).use { input ->
                        readBytesWithLimit(input, MAX_PDF_BYTES)
                    }
                    return RemoteDocument.Pdf(
                        title = resolvedTitle,
                        bytes = bytes,
                        resolvedUrl = currentUrl
                    )
                }

                val html = readHttpResponseBodyText(connection.inputStream)
                if (html.isBlank()) {
                    error(context.getString(R.string.error_unable_to_open_url))
                }
                if (looksLikeBrowserChallengeHtml(html)) {
                    return handleBrowserChallengeResponse(currentUrl)
                }
                return RemoteDocument.WebPage(
                    title = resolvedTitle,
                    html = html,
                    resolvedUrl = currentUrl
                )
            } finally {
                connection.disconnect()
            }
        }
        error(context.getString(R.string.error_unable_to_open_url))
    }

    private fun downloadHtmlDocumentWithJsoup(urlString: String): RemoteDocument.WebPage {
        return runCatching {
            val document = Jsoup.connect(urlString)
                .userAgent(DESKTOP_BROWSER_USER_AGENT)
                .referrer(BROWSER_REFERRER)
                .header("Accept", HTML_ACCEPT_HEADER)
                .header("Accept-Language", ACCEPT_LANGUAGE_HEADER)
                .header("Upgrade-Insecure-Requests", "1")
                .followRedirects(true)
                .timeout(RETRY_HTML_FETCH_TIMEOUT_MS)
                .maxBodySize(0)
                .get()

            val resolvedTitle = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[name=twitter:title]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: document.title().takeIf { it.isNotBlank() }
                ?: resolveTitle(null, urlString)
            val html = document.outerHtml()
            if (looksLikeBrowserChallengeHtml(html)) {
                return handleBrowserChallengeResponse(urlString)
            }

            RemoteDocument.WebPage(
                title = resolvedTitle,
                html = html,
                resolvedUrl = document.location().takeIf { it.isNotBlank() } ?: urlString
            )
        }.getOrElse {
            downloadHtmlDocumentWithWebView(urlString)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun downloadHtmlDocumentWithWebView(urlString: String): RemoteDocument.WebPage {
        val latch = CountDownLatch(1)
        val htmlRef = AtomicReference<String?>()
        val errorRef = AtomicReference<Throwable?>()
        val finalUrlRef = AtomicReference<String?>()
        val webViewRef = AtomicReference<WebView?>()

        Handler(Looper.getMainLooper()).post {
            val webView = WebView(context)
            webViewRef.set(webView)
            CookieManager.getInstance().setAcceptCookie(true)
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.settings.loadsImagesAutomatically = false
            webView.settings.blockNetworkImage = true
            webView.settings.userAgentString = DESKTOP_BROWSER_USER_AGENT

            fun finishWithHtml(encodedHtml: String?) {
                if (latch.count == 0L) {
                    return
                }
                val decodedHtml = decodeJavascriptValue(encodedHtml)
                if (decodedHtml.isNullOrBlank()) {
                    errorRef.compareAndSet(null, IOException(context.getString(R.string.error_unable_to_open_url)))
                } else {
                    htmlRef.compareAndSet(null, decodedHtml)
                }
                latch.countDown()
                // getAndSet keeps destroy exactly-once against the waiting
                // thread's timeout/interrupt cleanup.
                webViewRef.getAndSet(null)?.destroy()
            }

            fun finishWithError(error: Throwable) {
                if (latch.count == 0L) {
                    return
                }
                errorRef.compareAndSet(null, error)
                latch.countDown()
                webViewRef.getAndSet(null)?.destroy()
            }

            webView.webViewClient = object : WebViewClient() {
                private var resolved = false
                private var htmlCaptureInFlight = false
                private var pendingMainFrameHttpStatus: Int? = null
                private var challengePolls = 0

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    // The waiting thread nulls the ref when it times out or is
                    // interrupted; a late finish (or delayed challenge re-poll)
                    // must not touch the destroyed WebView.
                    if (webViewRef.get() == null) {
                        return
                    }
                    finalUrlRef.set(url)
                    if (resolved || htmlCaptureInFlight) {
                        return
                    }
                    htmlCaptureInFlight = true
                    view.evaluateJavascript(
                        "(function(){ return document.documentElement.outerHTML; })();"
                    ) { htmlValue ->
                        htmlCaptureInFlight = false
                        val decodedHtml = decodeJavascriptValue(htmlValue)
                        if (decodedHtml.isNullOrBlank()) {
                            pendingMainFrameHttpStatus?.let { statusCode ->
                                if (!resolved) {
                                    resolved = true
                                    finishWithError(
                                        IOException(
                                            context.getString(R.string.error_download_status, statusCode)
                                        )
                                    )
                                }
                                return@evaluateJavascript
                            }
                        }
                        if (!resolved && looksLikeBrowserChallengeHtml(decodedHtml.orEmpty())) {
                            // Poll a few times so auto-solving challenges can finish,
                            // then fail fast instead of pinning the load at the full
                            // latch timeout.
                            if (challengePolls >= MAX_WEBVIEW_CHALLENGE_POLLS) {
                                resolved = true
                                finishWithError(
                                    IOException(context.getString(R.string.error_unable_to_open_url))
                                )
                                return@evaluateJavascript
                            }
                            challengePolls++
                            view.postDelayed(
                                { onPageFinished(view, url) },
                                WEBVIEW_CHALLENGE_POLL_DELAY_MS
                            )
                            return@evaluateJavascript
                        }
                        resolved = true
                        finishWithHtml(htmlValue)
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request.isForMainFrame && errorResponse.statusCode >= 400 && !resolved) {
                        pendingMainFrameHttpStatus = errorResponse.statusCode
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    super.onReceivedError(view, request, error)
                    if (request.isForMainFrame && !resolved) {
                        resolved = true
                        finishWithError(IOException(error.description?.toString().orEmpty()))
                    }
                }
            }

            webView.loadUrl(
                urlString,
                mapOf(
                    "Accept-Language" to ACCEPT_LANGUAGE_HEADER,
                    "Referer" to BROWSER_REFERRER
                )
            )
        }

        val completedInTime = try {
            latch.await(WEBVIEW_FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            // The caller's overall open budget interrupts this thread; release
            // the WebView instead of leaving it loading in the background.
            Handler(Looper.getMainLooper()).post {
                webViewRef.getAndSet(null)?.destroy()
            }
            throw IOException(context.getString(R.string.error_remote_open_timed_out), interrupted)
        }
        if (!completedInTime) {
            Handler(Looper.getMainLooper()).post {
                webViewRef.getAndSet(null)?.destroy()
            }
            error(context.getString(R.string.error_unable_to_open_url))
        }

        errorRef.get()?.let { throw it }
        val html = htmlRef.get()?.takeIf { it.isNotBlank() }
            ?: error(context.getString(R.string.error_unable_to_open_url))

        val parsed = Jsoup.parse(html, urlString)
        val resolvedTitle = parsed.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: parsed.selectFirst("meta[name=twitter:title]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: parsed.title().takeIf { it.isNotBlank() }
            ?: resolveTitle(null, urlString)

        return RemoteDocument.WebPage(
            title = resolvedTitle,
            html = html,
            resolvedUrl = finalUrlRef.get()?.takeIf { it.isNotBlank() } ?: urlString
        )
    }

    private fun resolveTitle(contentDispositionHeader: String?, urlString: String): String {
        val fromHeader = contentDispositionHeader
            ?.substringAfter("filename=", "")
            ?.trim('"', '\'')
            ?.takeIf { it.isNotBlank() }

        if (fromHeader != null) {
            return fromHeader
        }

        val segment = URL(urlString).path.substringAfterLast('/').ifBlank {
            context.getString(R.string.remote_pdf_title)
        }
        return URLDecoder.decode(segment, StandardCharsets.UTF_8.name())
    }

    private fun shouldRetryHtmlFetch(responseCode: Int): Boolean {
        return responseCode in listOf(401, 403, 406, 429)
    }

    private fun handleBrowserChallengeResponse(urlString: String): RemoteDocument.WebPage {
        if (isRobolectricRuntime()) {
            throw RemoteBrowserChallengeException(urlString)
        }
        return downloadHtmlDocumentWithWebView(urlString)
    }

    private fun isRobolectricRuntime(): Boolean {
        val fingerprint = Build.FINGERPRINT.orEmpty().lowercase(Locale.US)
        val model = Build.MODEL.orEmpty().lowercase(Locale.US)
        return fingerprint.contains("robolectric") || model.contains("robolectric")
    }

    // Best-effort read used for challenge sniffing on error streams: null on
    // any failure is fine there.
    private fun readHttpResponseText(stream: java.io.InputStream?): String? {
        return runCatching {
            stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
        }.getOrNull()
    }

    // Body read for the real page: a mid-stream failure must surface as an
    // error so the caller's retry/fallback ladder runs — swallowing it would
    // silently turn a flaky connection into an empty "document".
    private fun readHttpResponseBodyText(stream: java.io.InputStream): String {
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun decodeJavascriptValue(value: String?): String? {
        if (value == null || value == "null") {
            return null
        }

        return runCatching {
            JSONObject("""{"value":$value}""").getString("value")
        }.getOrNull()
    }

    private fun extractPdfReaderDocument(
        bytes: ByteArray,
        title: String,
        sourceLabel: String
    ): ReaderDocument {
        val selected = buildPdfExtractionEvaluations(bytes, title)
            .maxWithOrNull(
                compareBy<PdfExtractionEvaluation> { it.score }
                    .thenByDescending { it.candidate.engine == PdfTextEngine.MuPdf }
            )
            ?: error(context.getString(R.string.error_open_selected_pdf))

        // A scanned/image-only PDF extracts to nothing; a silent empty document
        // with a success message left users staring at a blank reader.
        val extractedChars = selected.formatted.contentBlocks.sumOf { it.text.length }
        if (extractedChars < 40) {
            error(context.getString(R.string.error_pdf_no_text))
        }

        return selected.toReaderDocument(sourceLabel)
    }

    private data class PdfExtractionEvaluation(
        val candidate: PdfExtractionCandidate,
        val formatted: FormattedReaderContent,
        val score: Int
    )

    private fun buildPdfExtractionEvaluations(bytes: ByteArray, title: String): List<PdfExtractionEvaluation> {
        fun evaluate(candidate: PdfExtractionCandidate): PdfExtractionEvaluation {
            val formatted = org.read.mobile.formatReaderContent(candidate.pageTexts, title)
            return PdfExtractionEvaluation(
                candidate = candidate,
                formatted = formatted,
                score = scorePdfExtractionForSelection(formatted)
            )
        }

        val evaluations = mutableListOf<PdfExtractionEvaluation>()
        runCatching { muPdfPdfExtractor.extract(bytes) }.getOrNull()?.let { evaluations += evaluate(it) }

        // Running the second engine end-to-end doubled every PDF open (minute-scale
        // on books); it is only worth the cost when the primary result looks bad.
        val primaryLooksSolid = evaluations.firstOrNull()
            ?.let { pdfExtractionLooksSolidForSelection(it.formatted) } == true
        if (!primaryLooksSolid) {
            runCatching { pdfBoxPdfExtractor.extract(bytes) }.getOrNull()?.let { evaluations += evaluate(it) }
        }

        return evaluations
    }

    private fun extractWebReaderDocument(
        title: String,
        sourceLabel: String,
        html: String
    ): ReaderDocument {
        return analyzeWebExtraction(title, sourceLabel, html).toReaderDocument(sourceLabel)
    }

    private fun analyzeWebExtraction(
        title: String,
        sourceLabel: String,
        html: String
    ): WebExtractionDebugReport {
        val parsed = Jsoup.parse(html, sourceLabel)
        removeAuthorProfileCards(parsed)
        removeMarkedArticleWidgets(parsed)

        val socialTitle = parsed.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: parsed.selectFirst("meta[name=twitter:title]")?.attr("content")?.takeIf { it.isNotBlank() }
        val headings = parsed.select("article h1, main h1").filter { heading ->
            heading.text().isNotBlank() && heading.parents().none { it.tagName() in setOf("aside", "nav", "footer") }
        }
        val titleHint = socialTitle ?: parsed.title()
        val headline = headings.firstOrNull {
            val text = it.text()
            titleHint.equals(text, true) || titleHasPublisherSuffix(titleHint, text)
        } ?: headings.singleOrNull()?.takeIf { socialTitle == null || it.closest("article") != null }
        val titleText = headline?.text() ?: socialTitle ?: parsed.title().ifBlank { title }
        // Keep the article header's headline and dek when removing site-wide headers.
        headline?.parents()?.firstOrNull { it.tagName() == "header" }?.unwrap()

        val metadataBlocks = extractWebMetadataBlocks(parsed, titleText, headline?.closest("article") ?: parsed)

        val metadataTexts = metadataBlocks.map { it.text }
        val candidateSummaries = mutableListOf<WebExtractionDebugCandidateSummary>()
        val strategies = mutableListOf<WebExtractionDebugStrategy>()

        fun addStrategy(name: String, blocks: List<WebExtractionDebugBlock>) {
            if (blocks.isEmpty()) {
                return
            }
            strategies += WebExtractionDebugStrategy(
                name = name,
                score = scoreWebBlockSet(blocks.map(WebExtractionDebugBlock::textOnly)),
                blockCount = blocks.size,
                totalChars = blocks.sumOf { it.text.length },
                blocks = blocks
            )
        }

        extractSubstackDebugBlocks(parsed, html).takeIf(::isUsableSubstackBlockSet)?.let { substackBlocks ->
            val cleanedSubstackBlocks = cleanupExtractedWebDebugBlocksForHeuristics(
                blocks = substackBlocks,
                titleText = titleText,
                metadataTexts = metadataTexts,
                sourceLabel = sourceLabel
            )
            addStrategy("substack", substackBlocks)
            return WebExtractionDebugReport(
                title = titleText,
                metadataBlocks = metadataBlocks,
                candidateSummaries = emptyList(),
                strategies = strategies.toList(),
                chosenStrategy = "substack",
                sentenceFallbackUsed = false,
                rawBlocks = substackBlocks,
                finalBlocks = cleanedSubstackBlocks.map(WebExtractionDebugBlock::toReaderBlock)
            )
        }

        val cleanedParsed = parsed.clone()
        removeEconomistTerminalBoxTail(cleanedParsed, sourceLabel)
        cleanedParsed.select(
            """
            script, style, nav, footer, header, form, noscript, aside, iframe, svg, canvas,
            button, input, select, textarea, dialog, figcaption, [aria-hidden=true], .sr-only, .visually-hidden,
            #discussion, .post-footer, .single-post-section, .footer-wrap, [data-testid*=comments],
            [data-testid*=caption], [aria-label*=caption], [class*=caption], [class*=photo-credit],
            [class*=image-credit], [role=navigation], [role=complementary]
            """.trimIndent().replace("\n", " ")
        ).filterNot { it.tagName() == "a" && !it.attr("aria-hidden").equals("true", ignoreCase = true) }
            .forEach { it.remove() }
        cleanedParsed.select("*").toList().forEach { element ->
            if (isStructuralWebCleanupElement(element) && looksLikeNoisyWebContainer(element)) {
                element.remove()
            }
        }

        val candidateContainers = selectCandidateWebContentContainers(cleanedParsed)
        val cleanedContainerCandidates = candidateContainers.mapIndexed { index, container ->
                candidateSummaries += summarizeWebContentContainerForDebug(container)
            val cleanedBlocks = cleanupExtractedWebDebugBlocksForHeuristics(
                blocks = extractWebDebugBlocksFromContainer(cleanWebContentContainer(container, sourceLabel)),
                titleText = titleText,
                metadataTexts = metadataTexts,
                sourceLabel = sourceLabel
            )
            addStrategy("candidate_${index + 1}_${describeWebElementForDebug(container)}", cleanedBlocks)
            cleanedBlocks
        }
        val fallbackCandidates = buildList<Pair<String, List<WebExtractionDebugBlock>>> {
            cleanedContainerCandidates
                .filter { it.isNotEmpty() }
                .forEachIndexed { index, blocks ->
                    add("candidate_${index + 1}" to blocks)
                }
            cleanupExtractedWebDebugBlocksForHeuristics(
                blocks = extractTitleAnchoredWebDebugBlocks(cleanedParsed, titleText, sourceLabel),
                titleText = titleText,
                metadataTexts = metadataTexts,
                sourceLabel = sourceLabel
            ).takeIf { isStrongWebFallback(it.map(WebExtractionDebugBlock::textOnly)) }?.let {
                addStrategy("title_anchored", it)
                add("title_anchored" to it)
            }
            cleanupExtractedWebDebugBlocksForHeuristics(
                blocks = extractJsonLdArticleDebugBlocks(parsed),
                titleText = titleText,
                metadataTexts = metadataTexts,
                sourceLabel = sourceLabel
            ).takeIf { isStrongWebFallback(it.map(WebExtractionDebugBlock::textOnly)) }?.let {
                addStrategy("json_ld", it)
                add("json_ld" to it)
            }
            cleanupExtractedWebDebugBlocksForHeuristics(
                blocks = extractEmbeddedWebBodyDebugBlocks(html, sourceLabel),
                titleText = titleText,
                metadataTexts = metadataTexts,
                sourceLabel = sourceLabel
            ).takeIf { isStrongWebFallback(it.map(WebExtractionDebugBlock::textOnly)) }?.let {
                addStrategy("embedded_body", it)
                add("embedded_body" to it)
            }
        }

        val bestFallbackCandidate = fallbackCandidates
            .maxByOrNull { scoreWebBlockSet(it.second.map(WebExtractionDebugBlock::textOnly)) }
        var chosenStrategy = bestFallbackCandidate?.first
            ?: if (cleanedContainerCandidates.firstOrNull()?.isNotEmpty() == true) "candidate_1" else "empty"
        var resolvedBlocks = bestFallbackCandidate?.second?.toMutableList()
            ?: cleanedContainerCandidates.firstOrNull()?.toMutableList()
            ?: mutableListOf()

        val fallbackSource = candidateContainers.firstOrNull()?.let { cleanWebContentContainer(it, sourceLabel) }
            ?: cleanedParsed.body()?.let { cleanWebContentContainer(it, sourceLabel) }

        var sentenceFallbackUsed = false
        if (
            fallbackSource != null &&
            shouldUseSentenceFallbackForWebExtraction(
                blocks = resolvedBlocks.map(WebExtractionDebugBlock::textOnly),
                fallbackSourceText = fallbackSource.text()
            )
        ) {
            sentenceFallbackUsed = true
            resolvedBlocks = debugBlocksFromReaderBlocks(
                buildSentenceFallbackWebBlocks(
                    source = fallbackSource,
                    titleText = titleText,
                    metadataTexts = metadataTexts,
                    sourceLabel = sourceLabel
                )
            ).toMutableList()
            chosenStrategy = "sentence_fallback"
            addStrategy("sentence_fallback", resolvedBlocks)
        }

        // Every path that produces resolvedBlocks (container candidates, the three
        // fallback strategies, and the sentence fallback) already ran the cleanup
        // pass on its output, so re-cleaning here only burned another full pass.
        val finalBlocks = resolvedBlocks.map(WebExtractionDebugBlock::toReaderBlock)

        return WebExtractionDebugReport(
            title = titleText,
            metadataBlocks = metadataBlocks,
            candidateSummaries = candidateSummaries
                .sortedByDescending { it.score },
            strategies = strategies
                .sortedByDescending { it.score },
            chosenStrategy = chosenStrategy,
            sentenceFallbackUsed = sentenceFallbackUsed,
            rawBlocks = resolvedBlocks,
            finalBlocks = finalBlocks
        )
    }

    private fun WebExtractionDebugReport.toReaderDocument(sourceLabel: String): ReaderDocument {
        return ReaderDocument(
            title = title,
            sourceLabel = sourceLabel,
            kind = DocumentKind.WEB,
            pageCount = 1,
            paragraphCount = finalBlocks.count { it.type == ReaderBlockType.Paragraph },
            headingCount = finalBlocks.count { it.type == ReaderBlockType.Heading },
            metadataBlocks = metadataBlocks,
            footnoteBlocks = emptyList(),
            blocks = finalBlocks
        )
    }

    private fun PdfExtractionEvaluation.toReaderDocument(sourceLabel: String): ReaderDocument {
        return ReaderDocument(
            title = formatted.displayTitle,
            sourceLabel = sourceLabel,
            kind = DocumentKind.PDF,
            pageCount = candidate.pageCount,
            paragraphCount = formatted.contentBlocks.count { it.type == ReaderBlockType.Paragraph },
            headingCount = formatted.contentBlocks.count { it.type == ReaderBlockType.Heading },
            metadataBlocks = formatted.metadataBlocks,
            footnoteBlocks = formatted.footnoteBlocks,
            blocks = formatted.contentBlocks
        )
    }

    private fun summarizeWebContentContainerForDebug(container: Element): WebExtractionDebugCandidateSummary {
        val extractedBlocks = extractWebBlocksFromContainer(cleanWebContentContainer(container))
        val textLength = normalizeWebBlockText(container.text()).length
        val linkTextLength = normalizeWebBlockText(container.select("a").text()).length
        return WebExtractionDebugCandidateSummary(
            label = describeWebElementForDebug(container),
            score = scoreWebContentContainer(container),
            paragraphCount = extractedBlocks.count { it.type == ReaderBlockType.Paragraph },
            headingCount = extractedBlocks.count { it.type == ReaderBlockType.Heading },
            textLength = textLength,
            linkDensity = if (textLength <= 0) 0.0 else linkTextLength.toDouble() / textLength.toDouble()
        )
    }

    private fun describeWebElementForDebug(element: Element): String {
        val idPart = element.id()
            .trim()
            .takeIf { it.isNotBlank() }
            ?.let { "#$it" }
            .orEmpty()
        val classPart = element.classNames()
            .take(3)
            .joinToString(separator = "") { ".${it.trim()}" }
        return "${element.tagName().lowercase(Locale.US)}$idPart$classPart"
            .takeIf { it.isNotBlank() }
            ?: element.tagName().lowercase(Locale.US)
    }

    private fun extractSubstackBlocks(
        parsed: org.jsoup.nodes.Document,
        html: String
    ): List<ReaderBlock> {
        return extractSubstackDebugBlocks(parsed, html).map { it.toReaderBlock() }
    }

    private fun extractSubstackDebugBlocks(
        parsed: org.jsoup.nodes.Document,
        html: String
    ): List<WebExtractionDebugBlock> {
        val substackContainers = parsed.select(listOf(
            ".available-content .body.markup",
            ".available-content .markup",
            "[data-testid*=post-content] .body.markup",
            "[data-testid*=post-content] .markup",
            "[data-testid*=post-content]",
            ".post-content .body.markup",
            ".post-content .markup",
            ".post-content",
            "article .body.markup",
            "article .markup",
            ".body.markup"
        ).joinToString(", ")).toSet()

        val domBlocks = substackContainers
            // The outer candidate includes its nested markup containers. Walk
            // that subtree once instead of extracting the same article again.
            .filter { container -> container.parents().none { it in substackContainers } }
            .map(::extractSubstackDomDebugBlocks)
            .filter { it.isNotEmpty() }
            .maxByOrNull { scoreWebBlockSet(it.map(WebExtractionDebugBlock::textOnly)) }
            .orEmpty()

        if (isUsableSubstackBlockSet(domBlocks)) {
            return domBlocks
        }

        val embeddedBlocks = extractEmbeddedWebBodyDebugBlocks(html, parsed.baseUri())
        if (isUsableSubstackBlockSet(embeddedBlocks)) {
            return embeddedBlocks
        }

        return listOf(domBlocks, embeddedBlocks)
            .filter { it.isNotEmpty() }
            .maxByOrNull { scoreWebBlockSet(it.map(WebExtractionDebugBlock::textOnly)) }
            .orEmpty()
    }

    private fun isUsableSubstackBlockSet(blocks: List<WebExtractionDebugBlock>): Boolean {
        if (blocks.isEmpty()) {
            return false
        }

        val paragraphCount = blocks.count { it.type == ReaderBlockType.Paragraph }
        val totalChars = blocks.sumOf { it.text.length }
        val paragraphChars = blocks
            .asSequence()
            .filter { it.type == ReaderBlockType.Paragraph }
            .sumOf { it.text.length }

        return when {
            paragraphCount >= 3 && paragraphChars >= 240 -> true
            paragraphCount >= 2 && paragraphChars >= 120 -> true
            paragraphCount >= 1 && paragraphChars >= 80 -> true
            totalChars >= 160 -> true
            else -> false
        }
    }

    private fun extractSubstackDomBlocks(container: Element): List<ReaderBlock> {
        return extractSubstackDomDebugBlocks(container).map { it.toReaderBlock() }
    }

    private fun extractSubstackDomDebugBlocks(container: Element): List<WebExtractionDebugBlock> {
        val blocks = mutableListOf<WebExtractionDebugBlock>()
        val seen = linkedSetOf<String>()

        fun appendBlock(element: Element) {
            val tagName = element.tagName().lowercase(Locale.US)
            val text = normalizeWebElementText(element)
            if (!isUsableWebBlockText(text, tagName, element)) {
                return
            }

            val dedupeKey = normalizeHistoryToken(text)
            if (dedupeKey.isBlank() || !seen.add(dedupeKey)) {
                return
            }

            val blockType = if (tagName.startsWith("h")) ReaderBlockType.Heading else ReaderBlockType.Paragraph
            val normalizedText = if (blockType == ReaderBlockType.Heading) text.removeSuffix(":") else text
            blocks += WebExtractionDebugBlock(
                type = blockType,
                text = normalizedText,
                links = extractWebDebugLinks(element)
            )
        }

        fun appendChildren(parent: Element) {
            parent.children().forEach { child ->
                val childTag = child.tagName().lowercase(Locale.US)
                if (childTag in SUBSTACK_SKIPPED_TAGS) {
                    return@forEach
                }
                // Marker classes/ids are only evidence on wrappers. On a paragraph
                // or heading they are usually anchors or slugs of its own text
                // (Substack headings carry class="header-anchor-post").
                if (childTag !in SUBSTACK_CONTENT_TAGS && looksLikeNoisyWebContainer(child)) {
                    return@forEach
                }
                when (childTag) {
                    "p", "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6" -> appendBlock(child)
                    "ul", "ol" -> child.children()
                        .filter { it.tagName().equals("li", ignoreCase = true) }
                        .forEach(::appendBlock)
                    "div" -> {
                        if (isParagraphLikeWebDiv(child)) {
                            appendBlock(child)
                        } else {
                            appendChildren(child)
                        }
                    }
                    else -> appendChildren(child)
                }
            }
        }

        appendChildren(container)
        return if (blocks.isNotEmpty()) blocks else extractWebDebugBlocksFromContainer(container)
    }

    private fun extractWebBlocksFromContainer(container: Element): MutableList<ReaderBlock> {
        return extractWebDebugBlocksFromContainer(container)
            .mapTo(mutableListOf()) { it.toReaderBlock() }
    }

    private fun extractWebDebugBlocksFromContainer(container: Element): MutableList<WebExtractionDebugBlock> {
        val blocks = mutableListOf<WebExtractionDebugBlock>()
        val seen = linkedSetOf<String>()
        val candidateElements = selectWebContentElements(container)
        candidateElements.forEach { element ->
            if (element.parents().any { it !== container && looksLikeNoisyWebContainer(it) }) {
                return@forEach
            }

            val tagName = element.tagName().lowercase(Locale.US)
            val text = normalizeWebElementText(element)
            if (!isUsableWebBlockText(text, tagName, element)) {
                return@forEach
            }

            val dedupeKey = normalizeHistoryToken(text)
            if (dedupeKey.isBlank() || !seen.add(dedupeKey)) {
                return@forEach
            }

            val blockType = if (tagName.startsWith("h")) ReaderBlockType.Heading else ReaderBlockType.Paragraph
            val normalizedText = if (blockType == ReaderBlockType.Heading) {
                text.removeSuffix(":")
            } else {
                text
            }
            blocks += WebExtractionDebugBlock(
                type = blockType,
                text = normalizedText,
                links = extractWebDebugLinks(element)
            )
        }
        return blocks
    }

    private fun extractEmbeddedWebBodyDebugBlocks(html: String, baseUrl: String): List<WebExtractionDebugBlock> {
        val bodyHtml = decodeEmbeddedBodyHtml(html) ?: return emptyList()
        val parsedBody = Jsoup.parseBodyFragment(bodyHtml, baseUrl)
        val container = parsedBody.selectFirst("body") ?: return emptyList()
        val directBlocks = extractSubstackDomDebugBlocks(container)
        if (directBlocks.isNotEmpty()) {
            return directBlocks
        }

        val containerBlocks = extractWebDebugBlocksFromContainer(container)
        if (containerBlocks.isNotEmpty()) {
            return containerBlocks
        }

        val structuredBody = normalizeStructuredArticleBody(
            bodyHtml
                .replace(Regex("""(?i)</p>\s*<p[^>]*>"""), "\n\n")
                .replace(Regex("""(?i)</div>\s*<div[^>]*>"""), "\n\n")
                .replace(Regex("""(?i)<br\s*/?>"""), "\n")
                .replace(Regex("""<[^>]+>"""), " ")
        )
        return debugBlocksFromReaderBlocks(splitStructuredArticleBody(structuredBody))
    }

    private fun extractJsonLdArticleBlocks(parsed: org.jsoup.nodes.Document): List<ReaderBlock> {
        val articleBodies = mutableListOf<String>()
        parsed.select("script[type=application/ld+json]").forEach { script ->
            val raw = script.data().ifBlank { script.html() }.trim()
            if (raw.isBlank()) {
                return@forEach
            }

            runCatching {
                when {
                    raw.startsWith("[") -> collectArticleBodiesFromJson(JSONArray(raw), articleBodies)
                    raw.startsWith("{") -> collectArticleBodiesFromJson(JSONObject(raw), articleBodies)
                }
            }
        }

        val articleBody = articleBodies
            .map(::normalizeStructuredArticleBody)
            .filter { it.length >= 500 }
            .maxByOrNull { it.length }
            ?: return emptyList()

        return splitStructuredArticleBody(articleBody)
    }

    private fun extractJsonLdArticleDebugBlocks(parsed: org.jsoup.nodes.Document): List<WebExtractionDebugBlock> {
        return debugBlocksFromReaderBlocks(extractJsonLdArticleBlocks(parsed))
    }

    private fun collectArticleBodiesFromJson(value: Any?, articleBodies: MutableList<String>) {
        when (value) {
            is JSONObject -> {
                value.optString("articleBody")
                    .takeIf { it.isNotBlank() }
                    ?.let(articleBodies::add)

                value.keys().forEach { key ->
                    collectArticleBodiesFromJson(value.opt(key), articleBodies)
                }
            }

            is JSONArray -> {
                for (index in 0 until value.length()) {
                    collectArticleBodiesFromJson(value.opt(index), articleBodies)
                }
            }
        }
    }

    private fun normalizeStructuredArticleBody(text: String): String {
        return text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("""[ \t]+\n"""), "\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun splitStructuredArticleBody(articleBody: String): List<ReaderBlock> {
        return articleBody
            .split(Regex("""\n\s*\n+"""))
            .map { paragraph ->
                normalizeWebBlockText(paragraph.replace('\n', ' '))
            }
            .filter { paragraph ->
                isUsableWebBlockText(paragraph, "p") || looksLikeStructuredHeading(paragraph)
            }
            .map { paragraph ->
                if (looksLikeStructuredHeading(paragraph)) {
                    ReaderBlock(ReaderBlockType.Heading, paragraph.removeSuffix(":"))
                } else {
                    ReaderBlock(ReaderBlockType.Paragraph, paragraph)
                }
            }
    }

    private fun looksLikeStructuredHeading(text: String): Boolean {
        val wordCount = text.split(' ').count { it.isNotBlank() }
        if (wordCount !in 1..12 || text.length !in 4..110) {
            return false
        }

        if (text.endsWith(".") || text.endsWith("?") || text.endsWith("!")) {
            return false
        }

        val lowercase = text.lowercase(Locale.US)
        return text.any { it.isUpperCase() } && !lowercase.startsWith("http")
    }

    private fun extractTitleAnchoredWebBlocks(
        parsed: org.jsoup.nodes.Document,
        titleText: String,
        sourceLabel: String
    ): List<ReaderBlock> {
        return extractTitleAnchoredWebDebugBlocks(parsed, titleText, sourceLabel).map { it.toReaderBlock() }
    }

    private fun extractTitleAnchoredWebDebugBlocks(
        parsed: org.jsoup.nodes.Document,
        titleText: String,
        sourceLabel: String
    ): List<WebExtractionDebugBlock> {
        val body = parsed.body() ?: return emptyList()
        val normalizedTitle = normalizeHistoryToken(titleText)
        if (normalizedTitle.isBlank()) {
            return emptyList()
        }

        val host = runCatching { Uri.parse(sourceLabel).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        val blocks = mutableListOf<WebExtractionDebugBlock>()
        val seen = linkedSetOf<String>()
        var started = false

        selectWebContentElements(body).forEach { element ->
            val tagName = element.tagName().lowercase(Locale.US)
            val text = normalizeWebElementText(element)
            if (text.isBlank()) {
                return@forEach
            }

            val normalizedText = normalizeHistoryToken(text)
            if (!started) {
                val isTitleMatch = tagName.startsWith("h") && (
                    normalizedText == normalizedTitle ||
                        normalizedText.contains(normalizedTitle) ||
                        normalizedTitle.contains(normalizedText)
                    )
                if (!isTitleMatch) {
                    return@forEach
                }

                started = true
            }

            if (shouldStopTitleAnchoredFlow(text, tagName, host)) {
                return@forEach
            }

            if (!isUsableWebBlockText(text, tagName) && !tagName.startsWith("h")) {
                return@forEach
            }

            val dedupeKey = normalizeHistoryToken(text)
            if (dedupeKey.isBlank() || !seen.add(dedupeKey)) {
                return@forEach
            }

            val blockType = if (tagName.startsWith("h")) ReaderBlockType.Heading else ReaderBlockType.Paragraph
            blocks += WebExtractionDebugBlock(
                type = blockType,
                text = if (blockType == ReaderBlockType.Heading) text.removeSuffix(":") else text,
                links = extractWebDebugLinks(element)
            )
        }

        return blocks
    }

    private fun shouldStopTitleAnchoredFlow(
        text: String,
        tagName: String,
        host: String
    ): Boolean {
        val normalized = normalizeWebBlockText(text).lowercase(Locale.US)
        if (normalized.isBlank()) {
            return false
        }

        val genericStopMarkers = listOf(
            "related reading",
            "related articles",
            "recommended reading",
            "read more",
            "more from",
            "share article",
            "email alerts",
            "stay up-to-date",
            "subscribe",
            "sign up",
            "about the author",
            "about the authors",
            "author bio",
            "contact us"
        )
        if (isPublicationActionLabel(normalized) || genericStopMarkers.any { normalized.startsWith(it) }) {
            return true
        }

        if (host.contains("siam.org")) {
            val siamStopMarkers = listOf(
                "publish with siam",
                "join siam",
                "siam news blog",
                "latest news",
                "featured articles"
            )
            if (siamStopMarkers.any { normalized.startsWith(it) || normalized == it }) {
                return true
            }
        }

        return tagName.startsWith("h") && normalized.length < 80 && genericStopMarkers.any { normalized.contains(it) }
    }

    private fun isStrongWebFallback(blocks: List<ReaderBlock>): Boolean {
        return blocks.count { it.type == ReaderBlockType.Paragraph } >= 3 &&
            blocks.sumOf { it.text.length } >= 500
    }

    private fun scoreWebBlockSet(blocks: List<ReaderBlock>): Double {
        if (blocks.isEmpty()) {
            return Double.NEGATIVE_INFINITY
        }

        val paragraphs = blocks.filter { it.type == ReaderBlockType.Paragraph }
        val headings = blocks.filter { it.type == ReaderBlockType.Heading }
        val paragraphChars = paragraphs.sumOf { it.text.length }
        val shortParagraphCount = paragraphs.count { it.text.length < 80 }
        val veryShortBlockCount = blocks.count { it.text.length < 24 }
        val boilerplateCount = blocks.count { looksLikeWebBoilerplateTextForHeuristics(it.text, it.type) }
        val headingHeavyTailCount = headings.count { heading ->
            val lower = heading.text.lowercase(Locale.US)
            listOf("related", "more from", "subscribe", "newsletter", "comments").any { lower.contains(it) }
        }

        return paragraphChars.toDouble() +
            paragraphs.size * 180.0 +
            headings.size * 24.0 -
            shortParagraphCount * 120.0 -
            veryShortBlockCount * 220.0 -
            boilerplateCount * 320.0 -
            headingHeavyTailCount * 260.0 -
            maxOf(0, headings.size - paragraphs.size) * 45.0
    }

    private fun selectCandidateWebContentContainers(parsed: org.jsoup.nodes.Document): List<Element> {
        val body = parsed.body() ?: return listOf(parsed)
        // element.text() walks the entire subtree; on a large news page the old
        // filter/dedupe/score/lineage steps each re-walked it. Compute once.
        val normalizedTextByElement = java.util.IdentityHashMap<Element, String>()
        fun normalizedTextOf(element: Element): String {
            return normalizedTextByElement.getOrPut(element) {
                normalizeWebBlockText(element.text())
            }
        }

        val scoredCandidates = buildList {
            add(body)
            addAll(parsed.select("article, main, section, div"))
        }
            .filter { element ->
                normalizedTextOf(element).length >= 250 && !looksLikeNoisyWebContainer(element)
            }
            .distinctBy { element ->
                val normalizedText = normalizeWebDedupeKeyForHeuristics(normalizedTextOf(element).take(400))
                buildString {
                    append(element.tagName())
                    append('|')
                    append(element.id())
                    append('|')
                    append(element.className())
                    append('|')
                    append(normalizedText)
                }
            }
            .sortedByDescending { element ->
                scoreWebContentContainer(element, normalizedTextOf(element))
            }

        val selected = mutableListOf<Element>()
        for (candidate in scoredCandidates) {
            if (selected.size >= 4) {
                break
            }
            val candidateTextLength = normalizedTextOf(candidate).length
            val duplicatesExisting = selected.any { existing ->
                val existingTextLength = normalizedTextOf(existing).length
                val sameLineage = candidate.parents().contains(existing) || existing.parents().contains(candidate)
                sameLineage && minOf(candidateTextLength, existingTextLength) >= (maxOf(candidateTextLength, existingTextLength) * 0.8)
            }
            if (!duplicatesExisting) {
                selected += candidate
            }
        }

        return selected.ifEmpty { listOf(selectBestWebContentContainer(parsed)) }
    }

    private fun decodeEmbeddedBodyHtml(html: String): String? {
        val encodedCandidates = buildList {
            addAll(
                extractJsonStringFieldValues(html, "\"body_html\"")
            )
            addAll(
                Regex("""\\\"body_html\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\"])*)\\\"""")
                    .findAll(html)
                    .map { it.groupValues[1] }
            )
        }

        return encodedCandidates
            .mapNotNull { encoded ->
                runCatching {
                    JSONObject("""{"body":"$encoded"}""").getString("body")
                }.getOrNull()
            }
            .filter { it.isNotBlank() }
            .maxByOrNull { it.length }
    }

    private fun extractJsonStringFieldValues(source: String, fieldToken: String): List<String> {
        val matches = mutableListOf<String>()
        var searchIndex = 0
        while (true) {
            val fieldIndex = source.indexOf(fieldToken, startIndex = searchIndex)
            if (fieldIndex < 0) {
                break
            }

            var cursor = fieldIndex + fieldToken.length
            while (cursor < source.length && source[cursor].isWhitespace()) {
                cursor++
            }
            if (cursor >= source.length || source[cursor] != ':') {
                searchIndex = fieldIndex + fieldToken.length
                continue
            }

            cursor++
            while (cursor < source.length && source[cursor].isWhitespace()) {
                cursor++
            }
            if (cursor >= source.length || source[cursor] != '"') {
                searchIndex = fieldIndex + fieldToken.length
                continue
            }

            cursor++
            val valueStart = cursor
            var escaping = false
            while (cursor < source.length) {
                val current = source[cursor]
                if (escaping) {
                    escaping = false
                } else if (current == '\\') {
                    escaping = true
                } else if (current == '"') {
                    matches += source.substring(valueStart, cursor)
                    cursor++
                    break
                }
                cursor++
            }
            searchIndex = cursor.coerceAtLeast(fieldIndex + fieldToken.length)
        }
        return matches
    }

    private fun selectWebContentElements(container: Element): List<Element> {
        val selected = linkedSetOf<Element>()
        container.select("h1, h2, h3, h4, p, li, blockquote, pre, div").forEach { element ->
            val tagName = element.tagName().lowercase(Locale.US)
            val parentTag = element.parent()?.tagName()?.lowercase(Locale.US)
            val keep = when (tagName) {
                "li" -> true
                "blockquote" -> true
                "pre" -> true
                "div" -> isParagraphLikeWebDiv(element)
                else -> parentTag !in setOf("blockquote", "li")
            }
            if (keep) {
                selected += element
            }
        }
        return selected.toList()
    }

    private fun isParagraphLikeWebDiv(element: Element): Boolean {
        if (looksLikeWebUiElementMarker(element) || looksLikeNoisyWebContainer(element)) {
            return false
        }

        val blockedDescendantTags = setOf(
            "article", "main", "section", "nav", "aside", "ul", "ol", "p", "blockquote",
            "pre", "table", "figure", "figcaption", "footer", "header"
        )
        if (element.getAllElements().drop(1).any { descendant ->
                descendant.tagName().lowercase(Locale.US) in blockedDescendantTags
            }
        ) {
            return false
        }

        if (element.children().count { child ->
                child.tagName().equals("div", ignoreCase = true) &&
                    normalizeWebBlockText(child.text()).length >= 40
            } >= 1
        ) {
            return false
        }

        val sanitizedElement = sanitizeWebExtractionElement(element)
        val text = normalizeWebBlockText(sanitizedElement.text())
        if (
            classifyArticleChromeBlock(
                text = text,
                blockType = ReaderBlockType.Paragraph,
                bodyStarted = false,
                source = ArticleChromeSource.DOM
            ).shouldSkip ||
            looksLikeWebSocialOrCommentJunkLine(text) ||
            looksLikeSubstackProfileOrRecommendationChrome(text) ||
            looksLikeStandaloneMediaCaptionOrCredit(text, ReaderBlockType.Paragraph)
        ) {
            return false
        }

        val wordCount = text.split(Regex("""\s+""")).count { it.isNotBlank() }
        if (text.length < 45 || wordCount < 8) {
            return false
        }

        val linkTextLength = normalizeWebBlockText(sanitizedElement.select("a").text()).length
        val linkDensity = if (text.isBlank()) 1.0 else linkTextLength.toDouble() / text.length.toDouble()
        if (linkDensity > 0.72 && !looksLikeLinkedArticleProse(text)) {
            return false
        }

        return text.any { it.isLowerCase() } &&
            (text.contains('.') || text.contains('!') || text.contains('?') || text.contains(','))
    }

    private fun selectBestWebContentContainer(parsed: org.jsoup.nodes.Document): Element {
        val body = parsed.body() ?: return parsed
        parsed.selectFirst("article")
            ?.takeIf {
                it.select("p").size >= 3 &&
                    normalizeWebBlockText(it.text()).length >= 500
            }
            ?.let { return it }
        val candidates = buildList {
            add(body)
            addAll(parsed.select("article, main, section, div"))
        }

        return candidates
            .filter { it.text().isNotBlank() }
            .maxByOrNull(::scoreWebContentContainer)
            ?: body
    }

    private fun cleanWebContentContainer(
        container: Element,
        sourceLabel: String? = null
    ): Element {
        val cleaned = container.clone()
        removeEconomistTerminalBoxTail(cleaned, sourceLabel)
        removeWebTerminalFooterTail(cleaned)
        cleaned.select(
            """
            .related, .recommended, .newsletter, .signup, .subscribe, .comments, .comment,
            .social, .share, .advertisement, .ad, .promo, .cookie, .breadcrumb, .sidebar,
            .post-footer, .single-post-section, .footer-wrap, #discussion, figcaption,
            [role=complementary], [role=navigation],
            [data-testid*=share], [data-testid*=sidebar], [data-testid*=newsletter], [data-testid*=comments],
            [data-testid*=caption], [aria-label*=caption], [class*=caption], [class*=photo-credit],
            [class*=image-credit]
            """.trimIndent().replace("\n", " ")
        ).filterNot { it.tagName() == "a" }
            .forEach { it.remove() }
        cleaned.select("*").forEach { element ->
            if (!isStructuralWebCleanupElement(element)) {
                return@forEach
            }
            // Skip subtrees whose ancestor was already removed: sanitizing a clone
            // of a detached element is pure wasted traversal.
            if (element !== cleaned && element.root() !== cleaned) {
                return@forEach
            }
            val sanitizedElement = sanitizeWebExtractionElement(element)
            val sanitizedText = sanitizedElement.text()
            val textLength = normalizeWebBlockText(sanitizedText).length
            val linkTextLength = normalizeWebBlockText(sanitizedElement.select("a").text()).length
            val linkDensity = if (textLength == 0) 0.0 else linkTextLength.toDouble() / textLength.toDouble()
            if (
                element !== cleaned &&
                (
                    textLength == 0 ||
                        looksLikeNoisyWebContainer(element) ||
                        (
                            linkDensity > 0.72 &&
                                textLength < 700 &&
                                !looksLikeLinkedArticleProse(sanitizedText)
                            )
                    )
            ) {
                element.remove()
            }
        }
        return cleaned
    }

    private fun looksLikeLinkedArticleProse(text: String): Boolean {
        val normalized = normalizeWebBlockText(text)
        if (!looksLikeArticleParagraphRemainder(normalized)) {
            return false
        }

        return !looksLikeWebSocialOrCommentJunkLine(normalized) &&
            classifyArticleChromeBlock(
                text = normalized,
                blockType = ReaderBlockType.Paragraph,
                bodyStarted = false,
                source = ArticleChromeSource.DOM
            ).shouldKeep &&
            !looksLikeStandaloneMediaCaptionOrCredit(normalized, ReaderBlockType.Paragraph) &&
            !looksLikeSiteInfoLine(normalized) &&
            !looksLikeIndexOrNavLine(normalized)
    }

    private fun isStructuralWebCleanupElement(element: Element): Boolean {
        val tagName = element.tagName().lowercase(Locale.US)
        return tagName in setOf(
            "article", "main", "section", "div", "aside", "nav", "ul", "ol", "figure",
            "header", "footer"
        )
    }

    private fun scoreWebContentContainer(element: Element, cachedNormalizedText: String? = null): Double {
        val tagName = element.tagName().lowercase(Locale.US)
        val classId = buildString {
            append(element.className())
            append(' ')
            append(element.id())
        }.lowercase(Locale.US)

        val paragraphCount = element.select("p").size
        val headingCount = element.select("h1, h2, h3, h4").size
        val listCount = element.select("li").size
        val textLength = (cachedNormalizedText ?: normalizeWebBlockText(element.text())).length
        val linkTextLength = normalizeWebBlockText(element.select("a").text()).length
        val linkDensity = if (textLength == 0) 1.0 else linkTextLength.toDouble() / textLength.toDouble()

        var score = paragraphCount * 14.0
        score += headingCount * 8.0
        score += minOf(listCount, 12) * 2.0
        score += minOf(textLength, 12000) / 18.0

        if (tagName == "article") score += 90.0
        if (tagName == "main") score += 75.0
        if ("article" in classId || "content" in classId || "post" in classId || "story" in classId) {
            score += 40.0
        }
        if ("body" in classId || "entry" in classId || "markdown" in classId) {
            score += 24.0
        }

        if (linkDensity > 0.55) score -= 90.0
        else if (linkDensity > 0.35) score -= 35.0

        if (looksLikeNoisyWebContainer(element)) {
            score -= 220.0
        }

        return score
    }

    private fun extractWebMetadataBlocks(
        parsed: org.jsoup.nodes.Document,
        titleText: String,
        article: Element
    ): List<ReaderBlock> {
        val metadata = linkedSetOf<String>()
        val wsj = isWsjSourceLabel(parsed.location())

        parsed.selectFirst("meta[name=author]")?.attr("content")
            ?.let(::normalizeWebBlockText)
            ?.takeIf { isUsableWebMetadataText(it, titleText) }
            ?.let { metadata += context.getString(R.string.by_prefix, it) }

        parsed.selectFirst("meta[property=article:published_time], meta[name=article:published_time]")
            ?.attr("content")
            ?.substringBefore('T')
            ?.let(::normalizeWebBlockText)
            ?.takeIf { it.isNotBlank() }
            ?.let { metadata += context.getString(R.string.published_prefix, it) }

        parsed.selectFirst("meta[name=description], meta[property=og:description], meta[name=twitter:description]")
            ?.attr("content")
            ?.let(::normalizeWebBlockText)
            ?.takeIf { it.length in 40..220 && !it.equals(titleText, ignoreCase = true) }
            ?.let { metadata += it }

        article.select(
            """
            [rel=author], a[rel=author], [itemprop=author], [itemprop=datePublished], time,
            [class*=byline], [class*=author], [class*=dek], [class*=standfirst], [class*=subtitle],
            [data-testid*=byline], [data-testid*=author], [data-testid*=subtitle]
            """.trimIndent().replace("\n", " ")
        ).forEach { element ->
            val text = normalizeWebBlockText(element.text())
            if (stripAuthorProfileLabel(text, wsj) == text && isUsableWebMetadataText(text, titleText)) {
                metadata += text
            }
        }

        return metadata
            .take(5)
            .map { ReaderBlock(ReaderBlockType.Metadata, it) }
    }

    private fun looksLikeNoisyWebContainer(element: Element): Boolean {
        return looksLikeNoisyWebContainerForHeuristics(element)
    }

    private fun looksLikeBrowserChallengeHtml(html: String): Boolean {
        return looksLikeBrowserChallengeHtmlForHeuristics(html)
    }

    private fun normalizeWebBlockText(text: String): String {
        return normalizeWebBlockTextForHeuristics(text)
    }

    private fun normalizeWebElementText(element: Element): String {
        val source = sanitizeWebExtractionElement(element)
        val normalized = when (source.tagName().lowercase(Locale.US)) {
            "blockquote" -> {
                source.select("p")
                    .map { paragraph -> normalizeWebBlockText(paragraph.text()) }
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
                    .ifBlank { normalizeWebBlockText(source.text()) }
            }

            "pre" -> {
                source.textNodes()
                    .joinToString("\n") { it.text() }
                    .ifBlank { source.wholeText() }
                    .let(::normalizeWebBlockText)
            }

            else -> normalizeWebBlockText(source.text())
        }
        return normalized
    }

    private fun isUsableWebMetadataText(text: String, titleText: String): Boolean {
        if (text.isBlank() || text.equals(titleText, ignoreCase = true)) {
            return false
        }

        if (text.length < 3 || text.length > 220) {
            return false
        }

        val lower = text.lowercase(Locale.US)
        if (
            lower.startsWith("share") ||
            lower.startsWith("subscribe") ||
            lower.startsWith("read more") ||
            lower.startsWith("advertisement")
        ) {
            return false
        }

        return true
    }

    private fun isUsableWebBlockText(text: String, tagName: String, element: Element? = null): Boolean {
        if (text.isBlank()) {
            return false
        }
        // Retain this short marker until its matching disclosure can be seen.
        if (isSummaryWidgetLabel(text)) return true

        val normalizedTag = tagName.lowercase(Locale.US)
        if (element != null && looksLikeWebUiElementMarker(element)) {
            return false
        }
        val wordCount = text.split(' ').count { it.isNotBlank() }
        if (normalizedTag.startsWith("h")) {
            return wordCount in 1..18 && text.length in 2..140
        }

        // Short sentences ("He was wrong.", "“Why?”") are prose; the length floor
        // only applies to unpunctuated label-like text. Junk that does end in
        // punctuation is still handled by the chrome classifier later.
        val singleWordSentence = wordCount == 1 && isSingleWordArticleSentence(text)
        if (text.length < 45 && wordCount < 8 && !singleWordSentence && !(wordCount >= 2 && endsLikeWebSentence(text)) &&
            !isLinkedEditorialFragment(element, text)) {
            return false
        }

        // Longform paragraphs (New Yorker/Atlantic) routinely exceed 1200 chars;
        // dropping them punched silent holes in articles. Junk blobs that long are
        // handled by the chrome classification below, not by a length cap.
        val maxTextLength = when (normalizedTag) {
            "blockquote" -> Int.MAX_VALUE
            else -> 6000
        }
        if (text.length > maxTextLength) {
            return false
        }

        if (!singleWordSentence && text.count { it.isLetterOrDigit() }.toDouble() / text.length.toDouble() < 0.55) {
            return false
        }

        if (
            classifyArticleChromeBlock(
                text = text,
                blockType = ReaderBlockType.Paragraph,
                bodyStarted = false,
                source = ArticleChromeSource.DOM
            ).shouldSkip ||
            looksLikeWebSocialOrCommentJunkLine(text) ||
            looksLikeStandaloneMediaCaptionOrCredit(text, ReaderBlockType.Paragraph)
        ) {
            return false
        }

        return true
    }

    // A short source line introducing a quote is not a navigation label.
    // Bypass only the length floor, not the widget / caption / footer checks.
    private fun isLinkedEditorialFragment(element: Element?, text: String): Boolean {
        if (element == null || element.tagName() !in setOf("p", "li", "blockquote")) return false
        val label = element.selectFirst("a[href]")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (!text.contains(label)) return false
        return text.endsWith(':') || element.closest("blockquote") != null ||
            element.nextElementSibling()?.tagName() == "blockquote"
    }

    private fun shouldUseSentenceFallbackForWebExtraction(
        blocks: List<ReaderBlock>,
        fallbackSourceText: String
    ): Boolean {
        val normalizedSourceText = normalizeWebBlockText(fallbackSourceText)
        if (normalizedSourceText.isBlank()) {
            return blocks.isEmpty()
        }

        if (blocks.isEmpty()) {
            return true
        }

        if (normalizedSourceText.length < 700) {
            return false
        }

        val extractedParagraphCount = blocks.count { it.type == ReaderBlockType.Paragraph }
        val extractedChars = blocks.sumOf { it.text.length }
        val extractionRatio = extractedChars.toDouble() / normalizedSourceText.length.toDouble()

        return extractedParagraphCount < 3 || extractionRatio < 0.45
    }

    private fun buildSentenceFallbackWebBlocks(
        source: Element,
        titleText: String,
        metadataTexts: List<String>,
        sourceLabel: String?
    ): List<ReaderBlock> {
        val clean = sanitizeWebExtractionElement(source)
        val prose = normalizeWebBlockText(clean.text())
        val evidence = extractWebDebugLinks(clean).map { LinkEvidence(it.label, it.href, it.before, it.after) }
        val fallbackParagraphs = prose
            .split(Regex("(?<=[.!?])\\s+"))
            .map(::normalizeWebBlockText)
            .filter { isUsableWebBlockText(it, "p") }
            .take(200)
            .map { ReaderBlock(ReaderBlockType.Paragraph, it) }

        return cleanupExtractedWebBlocksForHeuristics(
            blocks = capturedBlocksWithLinks(prose, fallbackParagraphs, resolveReaderLinks(prose, evidence)),
            titleText = titleText,
            metadataTexts = metadataTexts,
            sourceLabel = sourceLabel
        )
    }

    private fun looksLikeWebUiElementMarker(element: Element): Boolean {
        val marker = normalizeWebMarkerText(
            element.className(),
            webMarkerIdFor(element),
            element.attr("role"),
            element.attr("aria-label"),
            element.attr("data-testid")
        )

        if (marker.isBlank()) {
            return false
        }

        val phrases = listOf(
            "share", "social", "comment", "comments", "discussion", "reply", "footer", "site index",
            "site info", "site information", "navigation", "nav", "toolbar", "menu", "actions",
            "button", "cta", "related", "recommended", "newsletter", "subscribe", "signin",
            "sign in", "signup", "sign up", "breadcrumb", "safeframe", "ad slot", "advert",
            "advertisement", "sponsored", "figcaption", "caption", "photo credit", "image credit",
            "media credit"
        )

        return phrases.any { phrase -> webMarkerContainsPhrase(marker, phrase) }
    }

    private fun normalizeHistoryToken(text: String): String {
        return text
            .lowercase(Locale.US)
            .replace(Regex("""\s+"""), " ")
            .replace(WEB_NON_ALNUM_SPACE_REGEX, "")
            .trim()
    }

    private fun readBytesWithLimit(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val output = ByteArrayOutputStream(minOf(maxBytes, DEFAULT_BUFFER_SIZE * 4))
        var totalRead = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) {
                break
            }
            totalRead += read
            if (totalRead > maxBytes.toLong()) {
                error(pdfTooLargeMessage())
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun pdfTooLargeMessage(): String {
        return context.getString(
            R.string.error_pdf_too_large,
            android.text.format.Formatter.formatFileSize(context, MAX_PDF_BYTES.toLong())
        )
    }

    private fun requireSupportedRemoteUrl(urlString: String) {
        val scheme = runCatching { Uri.parse(urlString).scheme?.lowercase(Locale.US) }.getOrNull()
        if (scheme != "http" && scheme != "https") {
            error(context.getString(R.string.error_only_http_https_urls))
        }
    }
}

internal data class CapturedTextReaderContent(
    val title: String,
    val metadataBlocks: List<ReaderBlock>,
    val blocks: List<ReaderBlock>
)

internal fun parseCapturedTextReaderContent(
    rawText: String,
    providedTitle: String?,
    fallbackTitle: String
): CapturedTextReaderContent {
    val paragraphs = splitCapturedTextIntoParagraphs(rawText).filterNot(::isEmbedCopyNotice)
    val explicitTitle = providedTitle
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf { it.isNotBlank() }

    val contentParagraphs = paragraphs.toMutableList()
    val title = when {
        explicitTitle != null -> {
            if (
                contentParagraphs.firstOrNull()?.let(::normalizeCapturedTextToken) ==
                normalizeCapturedTextToken(explicitTitle)
            ) {
                contentParagraphs.removeAt(0)
            }
            explicitTitle
        }

        contentParagraphs.firstOrNull()?.let(::looksLikeCapturedTextTitle) == true -> {
            contentParagraphs.removeAt(0)
        }

        else -> fallbackTitle
    }

    val metadataBlocks = mutableListOf<ReaderBlock>()
    while (contentParagraphs.isNotEmpty() && metadataBlocks.size < 3) {
        val candidate = contentParagraphs.first()
        if (!looksLikeCapturedTextMetadata(candidate)) {
            break
        }
        metadataBlocks += ReaderBlock(ReaderBlockType.Metadata, candidate)
        contentParagraphs.removeAt(0)
    }

    val blocks = contentParagraphs
        .filter { it.isNotBlank() }
        .map { paragraph ->
            if (looksLikeCapturedTextHeading(paragraph)) {
                ReaderBlock(ReaderBlockType.Heading, paragraph.removeSuffix(":"))
            } else {
                ReaderBlock(ReaderBlockType.Paragraph, paragraph)
            }
        }

    return CapturedTextReaderContent(
        title = title,
        metadataBlocks = metadataBlocks,
        blocks = if (blocks.isNotEmpty() || paragraphs.isEmpty()) {
            blocks
        } else {
            listOf(
                ReaderBlock(
                    ReaderBlockType.Paragraph,
                    paragraphs.joinToString("\n\n")
                )
            )
        }
    )
}

internal fun splitCapturedTextIntoParagraphs(rawText: String): List<String> {
    val normalized = rawText
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace('\u00A0', ' ')
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()

    if (normalized.isBlank()) {
        return emptyList()
    }

    return normalized
        .split(Regex("""\n\s*\n+"""))
        .mapNotNull { chunk ->
            joinCapturedTextLines(
                chunk.lines().map { it.trim() }.filter { it.isNotBlank() }
            ).takeIf { it.isNotBlank() }
        }
}

private fun joinCapturedTextLines(lines: List<String>): String {
    if (lines.isEmpty()) {
        return ""
    }

    val builder = StringBuilder(lines.first())
    for (index in 1 until lines.size) {
        val nextLine = lines[index]
        val current = builder.toString()
        when {
            current.endsWith("-") && nextLine.firstOrNull()?.isLowerCase() == true -> {
                builder.deleteCharAt(builder.lastIndex)
                builder.append(nextLine)
            }

            current.endsWith("/") || current.endsWith("—") || current.endsWith("–") -> {
                builder.append(nextLine)
            }

            else -> {
                builder.append(' ')
                builder.append(nextLine)
            }
        }
    }

    return builder.toString()
        .replace(Regex("\\s+"), " ")
        .replace(Regex("""\s+([,.;:!?])"""), "$1")
        .trim()
}

private fun looksLikeCapturedTextTitle(text: String): Boolean {
    val normalized = text.trim()
    if (normalized.length !in 4..140) {
        return false
    }

    val wordCount = normalized.split(Regex("\\s+")).count()
    if (wordCount !in 1..18) {
        return false
    }

    if (normalized.endsWith(".") || normalized.endsWith("?") || normalized.endsWith("!")) {
        return false
    }

    return normalized.any { it.isUpperCase() }
}

private val CAPTURED_LAB_WORD = Regex("""\blabs?\b""")

private fun looksLikeCapturedTextMetadata(text: String): Boolean {
    val normalized = text.trim()
    if (normalized.length !in 3..220) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    if (lower.startsWith("abstract") || lower.startsWith("introduction")) {
        return false
    }

    val metadataMarkers = listOf(
        "@", "university", "department", "institute", "college", "laboratory",
        "school", "correspondence", "affiliation", "author", "authors", "by "
    )

    if (metadataMarkers.any { lower.contains(it) } || CAPTURED_LAB_WORD.containsMatchIn(lower)) {
        return true
    }

    return isDelimitedAuthorByline(normalized)
}

private fun looksLikeCapturedTextHeading(text: String): Boolean {
    val normalized = text.trim()
    if (normalized.length !in 3..110) {
        return false
    }

    val wordCount = normalized.split(Regex("\\s+")).count()
    if (wordCount !in 1..14) {
        return false
    }

    if (normalized.endsWith(".") || normalized.endsWith("?") || normalized.endsWith("!")) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
        return false
    }

    return normalized.any { it.isUpperCase() || it.isDigit() }
}

private fun normalizeCapturedTextToken(text: String): String {
    return text
        .lowercase(Locale.US)
        .replace(Regex("""\s+"""), " ")
        .replace(WEB_NON_ALNUM_SPACE_REGEX, "")
        .trim()
}
