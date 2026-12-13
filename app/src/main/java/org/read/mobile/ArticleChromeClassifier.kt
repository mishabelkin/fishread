package org.read.mobile

import java.util.Locale

internal enum class ArticleChromeSource {
    DOM,
    ACCESSIBILITY
}

internal enum class ArticleChromeDecisionType {
    KEEP_ARTICLE,
    SKIP_INLINE_CHROME,
    STOP_TERMINAL_TAIL,
    DROP_UNSAFE_JUNK
}

internal data class ArticleChromeDecision(
    val type: ArticleChromeDecisionType,
    val reason: String
) {
    val shouldKeep: Boolean
        get() = type == ArticleChromeDecisionType.KEEP_ARTICLE

    val shouldSkip: Boolean
        get() = type == ArticleChromeDecisionType.SKIP_INLINE_CHROME ||
            type == ArticleChromeDecisionType.DROP_UNSAFE_JUNK

    val shouldStop: Boolean
        get() = type == ArticleChromeDecisionType.STOP_TERMINAL_TAIL
}

private val ARTICLE_CHROME_REACTION_LABEL_REGEX =
    Regex("""^(?:like|comment|reply|restack|repost|share|save)(?:\s*\(\d+\)|\s+\d+)?$""")
private val ARTICLE_CHROME_REACTION_COUNT_REGEX =
    Regex("""^\d+\s+(?:like|likes|comment|comments|reply|replies|restack|restacks|repost|reposts)\b""")
private val ARTICLE_CHROME_SHORT_READ_TIME_REGEX =
    Regex("""^(?:\d+\s*)?(?:min read|minute read|read time)$""")

// Audio-player duration chips like "Listen · 3:12 min" (also mojibake separators).
// Deliberately requires a digit so prose starting with "Listen" is kept.
private val ARTICLE_CHROME_LISTEN_DURATION_REGEX =
    Regex("""^listen[^0-9a-z]*\d[\d:.]*\s*(?:min|mins|minutes|sec|secs|seconds)?[^0-9a-z]*$""")
private val ARTICLE_CHROME_AVATAR_REGEX =
    Regex("""\bavatar\b""", RegexOption.IGNORE_CASE)

// Index names only — never plain city names, which appear constantly in prose.
private val ARTICLE_CHROME_MARKET_TICKER_REGEX =
    Regex("""\b(?:asia dow|nikkei|hang seng|bse sensex|kospi)\b""", RegexOption.IGNORE_CASE)

// News photo captions conventionally end with an all-caps PHOTOGRAPHER/AGENCY credit.
// Matching that structure avoids dropping prose that merely mentions an agency name.
private val ARTICLE_CHROME_CAPTION_CREDIT_REGEX = Regex(
    """[A-Z][A-Z.'’ -]{2,48}/(?:REUTERS|AP|AFP|EPA|GETTY(?: IMAGES)?|BLOOMBERG(?: NEWS)?|ASSOCIATED PRESS|SHUTTERSTOCK|ZUMA PRESS(?: WIRE)?|THE WALL STREET JOURNAL|WSJ)\.?\s*$"""
)

// NYT-style credits are title case ("Doug Mills/The New York Times"). Still
// structural: a slash plus a known agency at the very end, with no closing
// sentence punctuation, so prose mentioning a joint ProPublica/NYT investigation
// (which ends with a period) survives.
private val ARTICLE_CHROME_TITLECASE_CREDIT_REGEX = Regex(
    """[A-Z][\p{L}'’.\- ]{2,60}/(?:The New York Times|The Wall Street Journal|Getty Images|Associated Press|Reuters|Bloomberg(?: News)?|Agence France-Presse|AFP|EPA|Shutterstock)$"""
)

// Freelancer credit form: "Kristian Thacker for The New York Times". Whole-block
// match with 1-4 capitalized name words, so prose like "He spent a decade
// reporting for The New York Times" can never match.
private val ARTICLE_CHROME_FOR_PUBLISHER_CREDIT_REGEX = Regex(
    """(?:[A-Z][\p{L}'’.\-]+ ){1,4}for (?:The New York Times|The Washington Post|The Wall Street Journal|Getty Images|Reuters)"""
)

// Credit-only blocks: 1-4 capitalized name tokens + slash + agency, nothing else.
// A merged caption+credit sentence has lowercase words and cannot match, which is
// what protects the block before it (usually the headline) from caption-dropping.
private val ARTICLE_CHROME_STANDALONE_TITLECASE_CREDIT_REGEX = Regex(
    """(?:[A-Z][\p{L}'’.\-]+ ){0,3}[A-Z][\p{L}'’.\-]+/(?:The New York Times|The Wall Street Journal|Getty Images|Associated Press|Reuters|Bloomberg(?: News)?|Agence France-Presse|AFP|EPA|Shutterstock)"""
)
private val ARTICLE_CHROME_STANDALONE_CAPS_CREDIT_REGEX = Regex(
    """(?:[A-Z][A-Z.'’\-]+ ){0,3}[A-Z][A-Z.'’\-]+/(?:REUTERS|AP|AFP|EPA|GETTY(?: IMAGES)?|BLOOMBERG(?: NEWS)?|ASSOCIATED PRESS|SHUTTERSTOCK|ZUMA PRESS(?: WIRE)?|THE WALL STREET JOURNAL|WSJ)\.?"""
)

private val ARTICLE_CHROME_MAILTO_REGEX =
    Regex("""\bmailto:[^\s]+""", RegexOption.IGNORE_CASE)

// A rendered photo and the next paragraph may share one node. Require both
// a photographer/agency credit at a sentence boundary and a new sentence.
private val embeddedPhotoCredit = Regex(
    """(?:^|(?<=[.!?]))\s*((?:[\p{Lu}][\p{L}'\u2019-]* ){1,3}[\p{Lu}][\p{L}'\u2019-]*)/(?i:REUTERS|AP|AFP|EPA|GETTY(?: IMAGES)?|BLOOMBERG(?: NEWS)?|ASSOCIATED PRESS|SHUTTERSTOCK|THE NEW YORK TIMES|THE WALL STREET JOURNAL|WSJ)\.?\s+(?=[\p{Lu}\d"\u201c\u2018])"""
)
private val nextSentenceBoundary = Regex("""[.!?]\s+(?=\p{Lu})""")
private val visualCaptionStart = Regex(
    """^(?:(?:a|an|the) (?:photo(?:graph)?|image|view|illustration) of\b|(?:photo|image|caption|photograph|illustration):|(?:author )?page for .{1,65}?\bupdated\b)""",
    RegexOption.IGNORE_CASE
)
private val quotedOrAttributed = Regex("""["\u201c\u201d]|\b(?:said|says|reported|according to)\b""", RegexOption.IGNORE_CASE)

internal fun stripEmbeddedPhotoCaption(text: String): String {
    if ('/' !in text) return text
    val credit = embeddedPhotoCredit.find(text) ?: return text
    val before = text.substring(0, credit.range.first).trimEnd()
    val after = text.substring(credit.range.last + 1)
    // Inspect only the immediately preceding sentence, never the whole prefix.
    val start = nextSentenceBoundary.findAll(before.dropLast(1)).lastOrNull()?.range?.last?.plus(1) ?: 0
    val candidate = before.substring(start)
    val glued = before.isNotEmpty() && credit.range.first == credit.groups[1]?.range?.first
    val definiteCaption = candidate.length in 1..200 && !quotedOrAttributed.containsMatchIn(candidate) &&
        (glued || visualCaptionStart.containsMatchIn(candidate))
    val preserved = if (definiteCaption) before.substring(0, start).trimEnd() else before
    return if (preserved.isEmpty()) after else "$preserved $after"
}

private val ARTICLE_CHROME_TOKEN_SPLIT_REGEX = Regex("""\s+""")

// Inline widget fragments that WSJ pages splice into the middle of paragraph text.
// Only applied to WSJ sources; every pattern is interface text, not prose.
private val WSJ_INLINE_FRAGMENT_PATTERNS = listOf(
    Regex("""\bUtility Bar\b"""),
    Regex("""\bMarket Data Powered by Celtra\b""", RegexOption.IGNORE_CASE),
    Regex("""\bPowered by Celtra\b""", RegexOption.IGNORE_CASE),
    Regex("""\bQuick Summary\s+View more\b"""),
    Regex("""\bAdvertisement\s*[-–—]?\s*Scroll to Continue\b""", RegexOption.IGNORE_CASE),
    Regex("""\bThis summary was generated with AI and reviewed by an editor\.?""", RegexOption.IGNORE_CASE),
    Regex("""\babout how we use artificial intelligence in our journalism\.?""", RegexOption.IGNORE_CASE)
)

// Interface text NYT pages splice into or between paragraphs in the rendered
// capture. "SKIP ADVERTISEMENT" is matched case-sensitively — it only appears
// as the all-caps ad control, never as prose.
private val NYT_INLINE_FRAGMENT_PATTERNS = listOf(
    Regex("""\bSKIP ADVERTISEMENT\b"""),
    Regex("""\bShare full article\b"""),
    Regex("""\bYou have a preview view of this article[^.]*\.?""", RegexOption.IGNORE_CASE)
)

// Terminal reasons that WSJ/NYT-style pages also produce MID-article
// (newsletter/series cards, floating "Comments" chips, coverage hubs, stray
// footer menus). Consumers rescue these with a body-ahead lookahead; only a
// genuine article end — nothing but recirculation/footer after — still stops.
// Only phrases that announce a real comment section ("Discussion about this
// post", "Comment by …") and print/copyright footers remain hard stops.
internal val ARTICLE_CHROME_RESCUABLE_TERMINAL_REASONS = setOf(
    "wsj-newsletter-tail",
    "footer-token-cluster",
    "footer-tail",
    "navigation-tail",
    "terminal-heading",
    "comments-label",
    "nyt-coverage-hub-tail",
    "nyt-recirculation-tail"
)

private const val SOCIAL_DESTINATION =
    "(?:facebook|instagram|linkedin|twitter|x|threads|bluesky|mastodon|reddit|whatsapp|telegram|youtube|tiktok|social media|email)"
private val PUBLICATION_ACTION_LABEL = Regex(
    """(?:follow us|share this(?: (?:article|post|story|page|link))?)(?: (?:on|via) $SOCIAL_DESTINATION)?[.!:\u2026]*"""
)

internal fun isPublicationActionLabel(lower: String): Boolean = PUBLICATION_ACTION_LABEL.matches(lower)

private const val SENTENCE_MARKS = ".?!…。！？؟۔।॥"
private val SINGLE_WORD_SENTENCE = Regex("""["'\u2018\u201C„«「『]?\p{L}[\p{L}\p{M}'\u2019-]*[$SENTENCE_MARKS]["'\u2019\u201D“»」』]?""")
internal fun isSingleWordArticleSentence(text: String): Boolean = SINGLE_WORD_SENTENCE.matches(text)

internal fun isActionLabel(text: String, labels: Set<String>): Boolean =
    text in labels || (text.trimEnd('.', '!', '?') in labels &&
        !(text.endsWith('.') && isSingleWordArticleSentence(text))) || isPublicationActionLabel(text)

// In scripts without case, a capitalized first word cannot distinguish
// prose from labels. Count letters, not the number of space-delimited words.
internal fun hasUncasedProse(text: String): Boolean {
    var letters = 0
    for (c in text) {
        if (c.isUpperCase() || c.isLowerCase()) return false
        if (c.isLetter()) letters++
    }
    return letters >= 10 || (letters >= 3 && endsLikeWebSentence(text))
}

internal fun isShortArticleSentence(text: String): Boolean =
    endsLikeWebSentence(text) && (isSingleWordArticleSentence(text) ||
        (' ' in text && text.count(Char::isLetter) >= 3))

internal fun isWsjSourceLabel(sourceLabel: String?): Boolean {
    val lower = sourceLabel?.lowercase(Locale.US) ?: return false
    return lower.contains("wsj.com") || lower.contains("dowjones.com")
}

private fun isNytSourceLabel(sourceLabel: String?): Boolean {
    val lower = sourceLabel?.lowercase(Locale.US) ?: return false
    return lower.contains("nytimes.com") || lower.contains("nyti.ms")
}

// Interface labels and footer menus do not end like sentences; prose does.
internal fun endsLikeWebSentence(text: String): Boolean {
    val trimmed = text.trimEnd()
    val last = trimmed.lastOrNull() ?: return false
    return last in SENTENCE_MARKS || last in "”\"’'“」』" ||
        (last == '»' && trimmed.getOrNull(trimmed.lastIndex - 1)?.isWhitespace() == false)
}

// Related-article cards are commonly a headline followed by a sentence-shaped
// deck. Keeping this structural check beside the chrome classifier ensures the
// DOM and accessibility pipelines make the same continuation decision.
internal fun looksLikeHeadlineShapedBlock(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.length !in 8..90) {
        return false
    }
    val last = normalized.lastOrNull()
    if (last == '.' || last == '!' || last == '?') {
        return false
    }
    val tokens = normalized.split(' ').filter { it.isNotBlank() }
    if (tokens.size !in 2..14) {
        return false
    }
    val capitalized = tokens.count { it.firstOrNull()?.isUpperCase() == true }
    return capitalized * 5 >= tokens.size * 3
}

internal fun <T> hasSubstantialArticleBodyAhead(
    blocks: List<T>,
    fromIndex: Int,
    asReaderBlock: (T) -> ReaderBlock
): Boolean {
    var bodyLikeBlocks = 0
    var previousText: String? = null
    blocks.asSequence()
        .drop(fromIndex)
        .take(ARTICLE_BODY_LOOKAHEAD_LIMIT)
        .forEach { block ->
            val text = normalizeWebBlockTextForHeuristics(asReaderBlock(block).text)
            val lowerText = text.lowercase(Locale.US)
            if (lowerText.contains("copyright") && lowerText.contains("all rights reserved")) {
                return false
            }

            val precededByHeadline = previousText?.let(::looksLikeHeadlineShapedBlock) == true
            previousText = text
            if (text.length < ARTICLE_BODY_MIN_CHARS || precededByHeadline) {
                return@forEach
            }

            val endsLikeSentence = text.endsWith(".") || text.endsWith("!") ||
                text.endsWith("?") || text.endsWith("”") || text.endsWith("\"")
            if (endsLikeSentence) {
                if (text.length >= ARTICLE_BODY_DECISIVE_CHARS) {
                    return true
                }
                bodyLikeBlocks++
                if (bodyLikeBlocks >= ARTICLE_BODY_CONFIRMING_BLOCKS) {
                    return true
                }
            }
        }
    return false
}

private val embedCopyNotice = Regex(
    """(?:you\s+may\s+also\s+like\s*[:|\u2022-]?\s+)?embed\s+code\s+copied(?:\s+to\s+(?:the\s+)?clipboard)?[.!]?""",
    RegexOption.IGNORE_CASE
)

// The accessibility tree can join the recommendation label to the player's
// status announcement. Match the whole block, never a quote inside prose.
internal fun isEmbedCopyNotice(text: String): Boolean =
    text.length <= 96 && text.contains("copied", ignoreCase = true) && embedCopyNotice.matches(text.trim())

internal fun classifyArticleChromeBlock(
    text: String,
    blockType: ReaderBlockType = ReaderBlockType.Paragraph,
    bodyStarted: Boolean = false,
    source: ArticleChromeSource = ArticleChromeSource.DOM,
    sourceLabel: String? = null
): ArticleChromeDecision {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank()) {
        return ArticleChromeDecision(ArticleChromeDecisionType.DROP_UNSAFE_JUNK, "blank")
    }

    val terminalReason = articleChromeTerminalTailReason(normalized, blockType, sourceLabel)
    if (terminalReason != null) {
        return if (bodyStarted) {
            ArticleChromeDecision(ArticleChromeDecisionType.STOP_TERMINAL_TAIL, terminalReason)
        } else {
            ArticleChromeDecision(ArticleChromeDecisionType.SKIP_INLINE_CHROME, terminalReason)
        }
    }

    val inlineReason = articleChromeInlineSkipReason(normalized, blockType, source, sourceLabel)
    if (inlineReason != null) {
        return ArticleChromeDecision(ArticleChromeDecisionType.SKIP_INLINE_CHROME, inlineReason)
    }

    val unsafeReason = articleChromeUnsafeJunkReason(normalized)
    if (unsafeReason != null) {
        return ArticleChromeDecision(ArticleChromeDecisionType.DROP_UNSAFE_JUNK, unsafeReason)
    }

    return ArticleChromeDecision(ArticleChromeDecisionType.KEEP_ARTICLE, "article")
}

internal fun stripInlineArticleChromeFragments(
    text: String,
    sourceLabel: String? = null
): String {
    var current = normalizeWebBlockTextForHeuristics(text)
    if (current.isBlank()) {
        return ""
    }

    current = stripInlineSignup(stripEmbeddedPhotoCaption(current))
    current = ARTICLE_CHROME_MAILTO_REGEX.replace(current, " ")
    val wsj = isWsjSourceLabel(sourceLabel)
    val hasProfile = wsj && current.contains("author page for", ignoreCase = true)
    current = stripAuthorProfileLabel(current, wsj)
    if (hasProfile && ARTICLE_CHROME_MARKET_TICKER_REGEX.matches(current.trimEnd(',', ' '))) return ""
    if (wsj) {
        WSJ_INLINE_FRAGMENT_PATTERNS.forEach { pattern ->
            current = pattern.replace(current, " ")
        }
    }
    if (isNytSourceLabel(sourceLabel)) {
        NYT_INLINE_FRAGMENT_PATTERNS.forEach { pattern ->
            current = pattern.replace(current, " ")
        }
    }

    return normalizeWebBlockTextForHeuristics(current)
}

internal fun isArticleChromeInlineSkippable(
    text: String,
    blockType: ReaderBlockType = ReaderBlockType.Paragraph,
    source: ArticleChromeSource = ArticleChromeSource.DOM
): Boolean {
    return classifyArticleChromeBlock(
        text = text,
        blockType = blockType,
        bodyStarted = false,
        source = source
    ).shouldSkip
}

internal fun isArticleChromeTerminalTail(
    text: String,
    blockType: ReaderBlockType = ReaderBlockType.Paragraph,
    sourceLabel: String? = null
): Boolean {
    return articleChromeTerminalTailReason(
        normalized = normalizeWebBlockTextForHeuristics(text),
        blockType = blockType,
        sourceLabel = sourceLabel
    ) != null
}

private fun articleChromeInlineSkipReason(
    normalized: String,
    blockType: ReaderBlockType,
    source: ArticleChromeSource,
    sourceLabel: String? = null
): String? {
    val lower = normalized.lowercase(Locale.US)
    val padded = " $lower "

    if (isEmbedCopyNotice(normalized)) return "embed-copy-status"
    if (isSummaryWidgetLabel(normalized)) return "summary-widget-label"

    if (looksLikeSubstackProfileOrRecommendationChrome(normalized)) {
        return "substack-profile-or-recommendation"
    }

    if (lower in setOf("media", "credit", "credit...", "advertisement", "sponsored", "ad choices")) {
        return "media-or-ad-label"
    }

    if (isWsjSourceLabel(sourceLabel) && looksLikeWsjUtilityChrome(normalized)) {
        return "wsj-utility-chrome"
    }

    // WSJ's mid-article reader-prompt box ("SHARE YOUR THOUGHTS … Join the
    // conversation below."). Interface phrasing, not prose — safe to gate on both.
    if (isWsjSourceLabel(sourceLabel)) {
        val wsjLower = normalized.lowercase(Locale.US)
        if (wsjLower.startsWith("share your thoughts") && wsjLower.contains("join the conversation")) {
            return "wsj-share-your-thoughts"
        }
    }

    if (isNytSourceLabel(sourceLabel) && looksLikeNytArticleChrome(normalized)) {
        return "nyt-article-chrome"
    }

    if (looksLikeArticleChromeMediaCaption(normalized)) {
        return "media-caption"
    }

    val exactLabels = setOf(
        "comments",
        "comment",
        "replies",
        "reply",
        "restacks",
        "restack",
        "reposts",
        "repost",
        "likes",
        "like",
        "subscribe",
        "share",
        "save",
        "select discussion type",
        "open in app",
        "read in app",
        "open in the app",
        "jot something down",
        "print",
        "email",
        "copy link",
        "give this article",
        "utility bar",
        "all rights reserved",
        "quick summary",
        "view more",
        "read more",
        "the wall street journal",
        "powered by celtra",
        "market data"
    )
    if (isActionLabel(lower, exactLabels)) {
        return "short-action-label"
    }

    val inlinePrefixes = listOf(
        "view comments",
        "view comment",
        "post preview for ",
        "start your substack",
        "read distraction-free on",
        "listen to this post",
        "listen in the app",
        "read in the app",
        "listen ·",
        "share article",
        "share on ",
        "share via ",
        "social media share buttons",
        "copy link",
        "leave a comment",
        "add a comment",
        "show more replies",
        "see all comments",
        "continue reading",
        "back to top",
        "next article",
        "previous article",
        "new york times homepage",
        "skip to ",
        "skip to...",
        "give the times",
        "author page for ",
        "market data powered by celtra",
        "powered by celtra",
        "get wsj",
        "mailto:"
    )
    if (inlinePrefixes.any { lower == it.trim() || lower.startsWith(it) }) {
        return "inline-action-or-navigation"
    }

    if (lower.startsWith("view ") && lower.contains(" profile")) {
        return "profile-link"
    }

    if (ARTICLE_CHROME_REACTION_LABEL_REGEX.matches(lower)) {
        return "reaction-label"
    }

    if (ARTICLE_CHROME_REACTION_COUNT_REGEX.containsMatchIn(lower)) {
        return "reaction-count"
    }

    if (ARTICLE_CHROME_SHORT_READ_TIME_REGEX.matches(lower)) {
        return "read-time"
    }

    if (ARTICLE_CHROME_LISTEN_DURATION_REGEX.matches(lower)) {
        return "listen-duration"
    }

    // Share rows and action bars are label runs without sentence punctuation.
    // Anything that ends like a sentence is treated as prose and kept.
    val endsLikeSentence = normalized.endsWith(".") || normalized.endsWith("!") ||
        normalized.endsWith("?") || normalized.endsWith("”") || normalized.endsWith("\"")

    val actionTokens = setOf(
        "share", "sharing", "comment", "comments", "reply", "replies", "save", "bookmark",
        "print", "email", "copy", "link", "follow", "post", "facebook", "twitter", "x",
        "linkedin", "reddit", "whatsapp", "telegram", "threads", "open", "app", "menu"
    )
    val tokens = lower
        .split(ARTICLE_CHROME_TOKEN_SPLIT_REGEX)
        .map { it.trim(',', '.', ':', ';', '!', '?', '(', ')', '[', ']', '"', '\'') }
        .filter { it.isNotBlank() }

    val socialPlatformTokens = setOf(
        "facebook",
        "twitter",
        "linkedin",
        "reddit",
        "whatsapp",
        "telegram",
        "threads",
        "bluesky",
        "instagram"
    )
    // Platform names must dominate the block: a dek like "Meta brings Threads to
    // Facebook and Instagram" is prose; "Facebook Twitter LinkedIn" is a share row.
    val socialMatches = tokens.count { it in socialPlatformTokens }
    if (
        !endsLikeSentence &&
        normalized.length <= 220 &&
        tokens.size <= 12 &&
        socialMatches >= 2 &&
        (socialMatches + tokens.count { it in actionTokens && it !in socialPlatformTokens }) * 2 >= tokens.size
    ) {
        return "social-link-cluster"
    }
    val actionMatches = tokens.count { it in actionTokens }
    if (
        !endsLikeSentence &&
        normalized.length <= 180 &&
        (actionMatches >= 3 || (actionMatches >= 2 && tokens.size <= 6)) &&
        tokens.size <= 12
    ) {
        return "utility-action-cluster"
    }

    // Footer link rows like "Site Map Privacy Policy Terms of Service Contact".
    // Threshold is four so a topical heading ("Privacy Policy Terms Explained") survives.
    val siteUtilityTokens = setOf(
        "site", "index", "information", "privacy", "policy", "terms", "service", "contact",
        "accessibility", "about", "help", "center", "customer", "support"
    )
    if (
        !endsLikeSentence &&
        normalized.length <= 180 &&
        tokens.size <= 10 &&
        tokens.count { it in siteUtilityTokens } >= 4
    ) {
        return "site-utility-cluster"
    }

    // Multi-word headings made up entirely of action words ("Share Follow", "Comments 12").
    // Single-word headings are excluded: an article about X or Threads may legitimately
    // use the platform name alone as a heading.
    if (
        blockType == ReaderBlockType.Heading &&
        tokens.size in 2..4 &&
        tokens.all { it in actionTokens || it.all(Char::isDigit) }
    ) {
        return "heading-action-label"
    }

    if (source == ArticleChromeSource.ACCESSIBILITY && normalized.length <= 180) {
        val accessibilityOnlyFragments = listOf(
            " site information navigation",
            " t brand studio ",
            " nytco "
        )
        if (accessibilityOnlyFragments.any { padded.contains(it) }) {
            return "accessibility-site-chrome"
        }
    }

    return if (blockType == ReaderBlockType.Heading && normalized.length <= 100) {
        val headingInlineMarkers = listOf("newsletter", "subscribe", "more to explore")
        headingInlineMarkers.firstOrNull { lower == it || lower.startsWith("$it ") }?.let {
            "heading-inline-chrome"
        }
    } else {
        null
    }
}

private fun articleChromeTerminalTailReason(
    normalized: String,
    blockType: ReaderBlockType,
    sourceLabel: String?
): String? {
    if (normalized.isBlank()) {
        return null
    }

    val lower = normalized.lowercase(Locale.US)

    // Copyright footers need both a copyright marker and a rights/publisher phrase;
    // a body paragraph that merely discusses copyright must not truncate the article.
    if (normalized.length <= 400) {
        val mentionsCopyright = lower.contains("copyright") || normalized.contains("©")
        if (
            lower.startsWith("market data powered by celtra") ||
            (
                mentionsCopyright && (
                    lower.contains("all rights reserved") ||
                        (isWsjSourceLabel(sourceLabel) && lower.contains("dow jones & company"))
                    )
                )
        ) {
            return "copyright-footer"
        }
    }

    if (normalized.length > 320) {
        return null
    }

    if (lower.startsWith("comment by ") || lower.startsWith("reply by ")) {
        return "comment-thread"
    }

    // Bare labels get their own reason: NYT floats a standalone "Comments" chip
    // mid-article, so the capture path treats it as rescuable, while the phrase
    // markers below always mean a real comment section is starting.
    if (lower == "comments" || lower == "discussion") {
        return "comments-label"
    }

    val terminalExact = setOf(
        "discussion about this post",
        "join the discussion",
        "start the conversation"
    )
    if (lower in terminalExact) {
        return "discussion-tail"
    }

    // Also used as ordinary subheads ("Subscriptions" in an earnings story),
    // so these are rescuable when prose follows.
    if (lower == "further reading" || lower == "subscriptions") {
        return "navigation-tail"
    }

    // Footer menus are label runs; a sentence mentioning "contact us" or a
    // company's "privacy policy and terms of service" is prose.
    val proseSentence = endsLikeWebSentence(normalized)

    val terminalPrefixes = buildList {
        addAll(listOf("contact us", "site map", "site index", "site information", "skip advertisement"))
        add("market data powered by celtra")
        if (isNytSourceLabel(sourceLabel)) {
            addAll(listOf("see more on:", "t brand studio", "nytco"))
        }
    }
    if (!proseSentence && terminalPrefixes.any { lower == it || lower.startsWith(it) }) {
        return "footer-tail"
    }

    val footerTokens = listOf(
        "contact us",
        "site map",
        "subscriptions",
        "skip advertisement",
        "privacy policy",
        "terms of service"
    )
    if (!proseSentence && footerTokens.count { lower.contains(it) } >= 2) {
        return "footer-token-cluster"
    }

    if (isWsjSourceLabel(sourceLabel)) {
        if (lower.contains("get wsj's") || lower.startsWith("get wsj")) {
            return "wsj-newsletter-tail"
        }
        if (lower.startsWith("appeared in the") && lower.contains("print edition")) {
            return "wsj-print-edition-tail"
        }
        if (
            lower.contains("is a reporter for the wall street journal") ||
            lower.contains("joined the journal as")
        ) {
            return "author-bio-tail"
        }
    }

    if (isNytSourceLabel(sourceLabel)) {
        if (lower.startsWith("a version of this article appears in print")) {
            return "nyt-print-edition-tail"
        }
        val endsLikeSentence = normalized.endsWith(".") || normalized.endsWith("!") ||
            normalized.endsWith("?") || normalized.endsWith("”") || normalized.endsWith("\"")
        // "Our Coverage of …" hub cards end the readable article; a prose sentence
        // discussing the paper's coverage ends with punctuation and is kept.
        if (!endsLikeSentence && lower.startsWith("our coverage of")) {
            return "nyt-coverage-hub-tail"
        }
        if (lower == "editors' picks" || lower == "editors’ picks" || lower == "most popular") {
            return "nyt-recirculation-tail"
        }
    }

    if (blockType == ReaderBlockType.Heading) {
        // Match heading starts only: "More From The Verge" is navigation,
        // "Why You Should Read More Books" is an article heading.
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
        if (
            terminalHeadings.any { marker ->
                lower == marker || lower.startsWith("$marker ") || lower.startsWith("$marker:")
            }
        ) {
            return "terminal-heading"
        }
    }

    if (
        sourceLabel
            ?.lowercase(Locale.US)
            ?.contains("economist.com") == true &&
        lower == "more from the economist"
    ) {
        return "economist-tail"
    }

    return null
}

private fun articleChromeUnsafeJunkReason(normalized: String): String? {
    if (normalized.length > 220) {
        return null
    }

    // Structural guard: ad-frame/vendor fragments are label runs. Body prose
    // that merely mentions these tokens ("Google acquired DoubleClick in
    // 2008.") ends like a sentence and must never match.
    if (
        normalized.endsWith(".") || normalized.endsWith("!") ||
        normalized.endsWith("?") || normalized.endsWith("”") || normalized.endsWith("\"")
    ) {
        return null
    }

    val lower = normalized.lowercase(Locale.US)
    val unsafeFragments = listOf(
        "safeframe",
        "doubleclick",
        "googlesyndication",
        "cookie policy",
        "powered by celtra"
    )
    return unsafeFragments.firstOrNull { lower.contains(it) }?.let { "unsafe-$it" }
}

private fun looksLikeWsjUtilityChrome(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank() || normalized.length > 360) {
        return false
    }

    // Ticker strips and widget rows are label runs; WSJ markets prose
    // ("The Nikkei and Kospi both fell 2% on Friday.") ends like a sentence.
    if (
        normalized.endsWith(".") || normalized.endsWith("!") ||
        normalized.endsWith("?") || normalized.endsWith("”") || normalized.endsWith("\"")
    ) {
        return false
    }

    if (isMarketQuoteRibbon(normalized) ||
        ((normalized.contains("author page for", ignoreCase = true) || normalized.contains("skip to...", ignoreCase = true)) &&
            ARTICLE_CHROME_MARKET_TICKER_REGEX.containsMatchIn(normalized))
    ) {
        return true
    }

    val lower = normalized.lowercase(Locale.US)
    val widgetTokens = listOf(
        "quick summary",
        "utility bar",
        "author page for",
        "wsj's ai newsletter",
        "powered by celtra",
        "print edition",
        "view more",
        "read more"
    )
    return widgetTokens.count { lower.contains(it) } >= 2
}

private const val ARTICLE_BODY_LOOKAHEAD_LIMIT = 12
private const val ARTICLE_BODY_MIN_CHARS = 100
private const val ARTICLE_BODY_DECISIVE_CHARS = 160
private const val ARTICLE_BODY_CONFIRMING_BLOCKS = 2

// A block that IS a photo credit and nothing else ("Doug Mills/The New York Times",
// "DENIS BALIBOUSE/REUTERS", "Credit...Getty Images"). Used by the capture trimmer
// to also drop the caption sentence that immediately precedes it.
internal fun isStandalonePhotoCreditLine(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.length !in 6..90) {
        return false
    }
    val lower = normalized.lowercase(Locale.US)
    // Whole-block, name-token-shaped matches only: a merged caption+credit block
    // must NOT count, or the block before it (typically the headline) would be
    // dropped as a caption.
    return lower.startsWith("credit") ||
        ARTICLE_CHROME_STANDALONE_CAPS_CREDIT_REGEX.matches(normalized) ||
        ARTICLE_CHROME_STANDALONE_TITLECASE_CREDIT_REGEX.matches(normalized) ||
        ARTICLE_CHROME_FOR_PUBLISHER_CREDIT_REGEX.matches(normalized)
}

private fun looksLikeArticleChromeMediaCaption(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.length !in 12..280) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    if (
        lower.startsWith("photo:") ||
        lower.startsWith("photograph:") ||
        lower.startsWith("photo illustration:") ||
        lower.startsWith("illustration:") ||
        lower.startsWith("photo credit") ||
        lower.startsWith("image credit") ||
        lower.startsWith("credit...")
    ) {
        return true
    }

    return ARTICLE_CHROME_CAPTION_CREDIT_REGEX.containsMatchIn(normalized) ||
        ARTICLE_CHROME_TITLECASE_CREDIT_REGEX.containsMatchIn(normalized) ||
        ARTICLE_CHROME_FOR_PUBLISHER_CREDIT_REGEX.matches(normalized)
}

// NYT interface blocks in rendered captures. Every entry is exact or anchored to
// button/boilerplate phrasing that does not begin prose.
private fun looksLikeNytArticleChrome(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank() || normalized.length > 360) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    val exactLabels = setOf(
        "share full article",
        "supported by",
        "skip advertisement",
        "advertisement",
        "transcript",
        "new york times audio"
    )
    if (lower in exactLabels) {
        return true
    }

    val chromePrefixes = listOf(
        "you have a preview view of this article",
        "listen to this article",
        "thanks for reading the times",
        "read in the new york times audio app",
        "sign up for the ",
        "already a subscriber"
    )
    return chromePrefixes.any { lower == it.trim() || lower.startsWith(it) }
}

internal fun looksLikeSubstackProfileOrRecommendationChrome(text: String): Boolean {
    val normalized = normalizeWebBlockTextForHeuristics(text)
    if (normalized.isBlank() || normalized.length > 520) {
        return false
    }

    val lower = normalized.lowercase(Locale.US)
    val padded = " $lower "
    if (lower == "ready for more?" || lower == "tabs" || lower == "top" || lower == "latest") {
        return true
    }

    val avatarMentions = ARTICLE_CHROME_AVATAR_REGEX.findAll(normalized).count()
    if (avatarMentions >= 2) {
        return true
    }

    val recommendationTokens = listOf(
        " ready for more",
        " tabs ",
        " top ",
        " latest ",
        " substack ",
        " start your substack"
    )
    if (avatarMentions >= 1 && recommendationTokens.count { padded.contains(it) } >= 1) {
        return true
    }

    return lower.startsWith("by ") &&
        (
            lower.contains("all the rest is commentary") ||
                lower.contains("substack") ||
                lower.contains("avatar")
            )
}
