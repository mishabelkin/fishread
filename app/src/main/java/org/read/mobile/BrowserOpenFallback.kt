package org.read.mobile

import java.net.URI

// A browser can expose thousands of characters of a newsletter while omitting
// most blockquotes and the rest of a long post. Size cannot certify completeness.
internal fun isSubstackPostUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    val host = uri.host?.lowercase() ?: return false
    if (!uri.path.orEmpty().startsWith("/p/")) return false
    if (host == "substack.com" || host.endsWith(".substack.com")) return true
    // Substack email links on custom publication domains carry both IDs.
    val keys = uri.rawQuery?.split('&')?.map { it.substringBefore('=') } ?: return false
    return "publication_id" in keys && "post_id" in keys
}

data class BrowserOpenFallbackCapture(
    val text: String,
    val title: String?,
    val sourceLabel: String,
    val links: List<ReaderLink> = emptyList()
)

private const val BROWSER_OPEN_FALLBACK_MIN_CHARS = 80
private const val BROWSER_OPEN_SUBSTANTIVE_PARAGRAPH_CHARS = 180
private const val BROWSER_OPEN_SUBSTANTIVE_PARAGRAPH_CHARS_WITH_HEADING = 120
private const val BROWSER_OPEN_CAPTURE_SCORE_MARGIN = 160

private data class BrowserOpenFallbackQuality(
    val paragraphCount: Int,
    val paragraphChars: Int,
    val headingCount: Int,
    val metadataCount: Int,
    val totalChars: Int
) {
    val isSubstantive: Boolean
        get() = paragraphChars >= BROWSER_OPEN_SUBSTANTIVE_PARAGRAPH_CHARS ||
            paragraphCount >= 2 ||
            (
                paragraphCount >= 1 &&
                    headingCount >= 1 &&
                    paragraphChars >= BROWSER_OPEN_SUBSTANTIVE_PARAGRAPH_CHARS_WITH_HEADING
                )

    val score: Int
        get() = paragraphChars +
            (paragraphCount * 140) +
            (headingCount * 30) -
            (metadataCount * 20) +
            minOf(totalChars, 220)
}

internal fun normalizeBrowserOpenFallbackCapture(
    text: String?,
    title: String?,
    sourceLabel: String?,
    url: String,
    links: List<ReaderLink> = emptyList()
): BrowserOpenFallbackCapture? {
    val normalizedText = text
        ?.replace("\r\n", "\n")
        ?.replace('\r', '\n')
        ?.trim()
        .orEmpty()
        .takeIf { it.length >= BROWSER_OPEN_FALLBACK_MIN_CHARS }
        ?: return null

    return BrowserOpenFallbackCapture(
        text = normalizedText,
        links = if (text == normalizedText) links else emptyList(),
        title = title
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotBlank() },
        sourceLabel = sourceLabel
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: url
    )
}

internal fun choosePreferredBrowserOpenFallbackCapture(
    visibleCapture: BrowserOpenFallbackCapture?,
    sessionCapture: BrowserOpenFallbackCapture?
): BrowserOpenFallbackCapture? {
    if (visibleCapture == null) {
        return sessionCapture?.takeIf(::isSubstantiveBrowserOpenFallbackCapture)
    }
    if (sessionCapture == null) {
        return visibleCapture.takeIf(::isSubstantiveBrowserOpenFallbackCapture)
    }

    val visibleQuality = scoreBrowserOpenFallbackCapture(visibleCapture)
    val sessionQuality = scoreBrowserOpenFallbackCapture(sessionCapture)
    if (!visibleQuality.isSubstantive && !sessionQuality.isSubstantive) {
        return null
    }

    return when {
        sessionQuality.isSubstantive && !visibleQuality.isSubstantive -> sessionCapture
        visibleQuality.isSubstantive && !sessionQuality.isSubstantive -> visibleCapture
        sessionQuality.score > visibleQuality.score + BROWSER_OPEN_CAPTURE_SCORE_MARGIN -> sessionCapture
        visibleQuality.score > sessionQuality.score + BROWSER_OPEN_CAPTURE_SCORE_MARGIN -> visibleCapture
        sessionQuality.paragraphChars > visibleQuality.paragraphChars + 120 &&
            sessionQuality.paragraphCount >= visibleQuality.paragraphCount -> sessionCapture
        else -> visibleCapture
    }
}

internal fun isSubstantiveBrowserOpenFallbackCapture(
    capture: BrowserOpenFallbackCapture
): Boolean {
    return scoreBrowserOpenFallbackCapture(capture).isSubstantive
}

// Overall wall-clock budget for a remote open. The per-stage network timeouts do
// not bound the total (HttpURLConnection's timeout is per-read, so a server that
// drips bytes can stall the chain indefinitely); the budget converts any stall
// into the normal failure ladder. When a full-article-sized browser capture is
// already in hand, waiting longer only delays a good open.
private const val REMOTE_OPEN_BUDGET_MS = 45_000L
private const val REMOTE_OPEN_BUDGET_WITH_RICH_FALLBACK_MS = 18_000L
private const val RICH_FALLBACK_CAPTURE_MIN_CHARS = 6_000

internal fun remoteOpenBudgetMillisForHeuristics(
    fallbackCapture: BrowserOpenFallbackCapture?
): Long {
    val fallback = fallbackCapture ?: return REMOTE_OPEN_BUDGET_MS
    val richFallback = fallback.text.length >= RICH_FALLBACK_CAPTURE_MIN_CHARS &&
        isSubstantiveBrowserOpenFallbackCapture(fallback)
    return if (richFallback) {
        REMOTE_OPEN_BUDGET_WITH_RICH_FALLBACK_MS
    } else {
        REMOTE_OPEN_BUDGET_MS
    }
}

// A cached WEB document this small is almost certainly a truncated first-screen
// capture (title + credit + dek + lede), not a real article. Callers re-extract
// when they can and use it only as an offline last resort.
private const val TRUNCATED_WEB_DOCUMENT_MAX_PARAGRAPHS = 4
private const val TRUNCATED_WEB_DOCUMENT_MAX_CHARS = 2_000

internal fun isLikelyTruncatedWebDocument(document: ReaderDocument): Boolean {
    if (document.kind != DocumentKind.WEB) {
        return false
    }
    val bodyBlocks = document.displayBlocks.filter {
        it.type == ReaderBlockType.Paragraph || it.type == ReaderBlockType.Heading
    }
    val paragraphCount = bodyBlocks.count { it.type == ReaderBlockType.Paragraph }
    val contentLength = bodyBlocks.sumOf { it.text.length }
    return paragraphCount <= TRUNCATED_WEB_DOCUMENT_MAX_PARAGRAPHS &&
        contentLength <= TRUNCATED_WEB_DOCUMENT_MAX_CHARS
}

// Login/paywall interstitials extract into a handful of interface sentences.
// Only consulted for small documents, so contains-matching cannot reach prose.
private val PAYWALL_INTERSTITIAL_MARKERS = listOf(
    "enjoy unlimited access",
    "to leave without signing in",
    "subscribe to continue reading",
    "you have reached your limit",
    "you've reached your limit",
    "log in to continue",
    "sign in to continue",
    "create your free account",
    "already a subscriber",
    "subscribe for full access"
)

internal fun looksLikePaywallInterstitialWebDocument(document: ReaderDocument): Boolean {
    if (document.kind != DocumentKind.WEB) {
        return false
    }
    val bodyBlocks = document.displayBlocks.filter {
        it.type == ReaderBlockType.Paragraph || it.type == ReaderBlockType.Heading
    }
    if (bodyBlocks.size > 8 || bodyBlocks.sumOf { it.text.length } > 3_000) {
        return false
    }
    return bodyBlocks.any { block ->
        val lower = block.text.lowercase()
        PAYWALL_INTERSTITIAL_MARKERS.any { marker -> lower.contains(marker) }
    }
}

internal fun shouldPreferBrowserFallbackDocument(
    remoteDocument: ReaderDocument,
    fallbackCapture: BrowserOpenFallbackCapture?
): Boolean {
    val fallback = fallbackCapture ?: return false
    if (!isSubstantiveBrowserOpenFallbackCapture(fallback)) {
        return false
    }
    if (remoteDocument.kind != DocumentKind.WEB) {
        return false
    }

    val contentLength = remoteDocument.displayBlocks
        .filter { it.type == ReaderBlockType.Paragraph || it.type == ReaderBlockType.Heading }
        .sumOf { it.text.length }

    // A subscriber's rendered copy can be longer than a public preview even
    // when the preview itself is too long to trigger the ordinary stub checks.
    if (isSubstackPostUrl(fallback.sourceLabel) &&
        fallback.text.length > contentLength * 1.5 && fallback.text.length > contentLength + 500) return true

    // The remote fetch loses to the rendered-page capture when it produced a
    // first-screen-sized stub or a login/paywall interstitial (NYT serves
    // "Enjoy unlimited access to all of The Times." to anonymous fetches).
    val weakRemoteDocument = isLikelyTruncatedWebDocument(remoteDocument) ||
        looksLikePaywallInterstitialWebDocument(remoteDocument)

    return weakRemoteDocument && fallback.text.length > contentLength + 40
}

private fun scoreBrowserOpenFallbackCapture(
    capture: BrowserOpenFallbackCapture
): BrowserOpenFallbackQuality {
    val parsed = parseCapturedTextReaderContent(
        rawText = capture.text,
        providedTitle = capture.title,
        fallbackTitle = capture.title ?: "Captured text"
    )
    val paragraphBlocks = parsed.blocks.filter { it.type == ReaderBlockType.Paragraph }
    return BrowserOpenFallbackQuality(
        paragraphCount = paragraphBlocks.size,
        paragraphChars = paragraphBlocks.sumOf { it.text.length },
        headingCount = parsed.blocks.count { it.type == ReaderBlockType.Heading },
        metadataCount = parsed.metadataBlocks.size,
        totalChars = capture.text.length
    )
}
