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
private val ARTICLE_CHROME_AVATAR_REGEX =
    Regex("""\bavatar\b""", RegexOption.IGNORE_CASE)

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

    val inlineReason = articleChromeInlineSkipReason(normalized, blockType, source)
    if (inlineReason != null) {
        return ArticleChromeDecision(ArticleChromeDecisionType.SKIP_INLINE_CHROME, inlineReason)
    }

    val unsafeReason = articleChromeUnsafeJunkReason(normalized)
    if (unsafeReason != null) {
        return ArticleChromeDecision(ArticleChromeDecisionType.DROP_UNSAFE_JUNK, unsafeReason)
    }

    return ArticleChromeDecision(ArticleChromeDecisionType.KEEP_ARTICLE, "article")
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
    source: ArticleChromeSource
): String? {
    val lower = normalized.lowercase(Locale.US)
    val padded = " $lower "

    if (looksLikeSubstackProfileOrRecommendationChromeShared(normalized)) {
        return "substack-profile-or-recommendation"
    }

    if (lower in setOf("media", "credit", "credit...", "advertisement", "sponsored", "ad choices")) {
        return "media-or-ad-label"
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
        "share",
        "save",
        "select discussion type",
        "open in app",
        "read in app",
        "open in the app",
        "jot something down",
        "print",
        "email",
        "copy link"
    )
    if (lower in exactLabels) {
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
        "listen ",
        "listen \u00b7",
        "share this",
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
        "skip to site index",
        "give the times"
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

    val socialTokens = listOf(
        "facebook",
        "twitter",
        "x",
        "linkedin",
        "reddit",
        "whatsapp",
        "telegram",
        "threads",
        "email",
        "print",
        "copy link",
        "share"
    )
    val socialMatches = socialTokens.count { token ->
        lower == token || padded.contains(" $token ")
    }
    if (normalized.length <= 220 && socialMatches >= 2) {
        return "social-link-cluster"
    }

    val actionTokens = setOf(
        "share", "sharing", "comment", "comments", "reply", "replies", "save", "bookmark",
        "print", "email", "copy", "link", "follow", "post", "facebook", "twitter", "x",
        "linkedin", "reddit", "whatsapp", "telegram", "threads", "open", "app", "menu"
    )
    val tokens = lower
        .split(Regex("""\s+"""))
        .map { it.trim(',', '.', ':', ';', '!', '?', '(', ')', '[', ']', '"', '\'') }
        .filter { it.isNotBlank() }
    if (normalized.length <= 180 && tokens.count { it in actionTokens } >= 2 && tokens.size <= 12) {
        return "utility-action-cluster"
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
        val headingInlineMarkers = listOf("newsletter", "subscribe", "follow us", "more to explore")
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
    if (normalized.isBlank() || normalized.length > 320) {
        return null
    }

    val lower = normalized.lowercase(Locale.US)
    if (lower.startsWith("comment by ") || lower.startsWith("reply by ")) {
        return "comment-thread"
    }

    val terminalExact = setOf(
        "discussion about this post",
        "join the discussion",
        "start the conversation",
        "comments",
        "discussion"
    )
    if (lower in terminalExact) {
        return "discussion-tail"
    }

    val terminalPrefixes = listOf(
        "contact us",
        "site map",
        "site index",
        "site information",
        "subscriptions",
        "skip advertisement",
        "see more on:",
        "t brand studio",
        "nytco"
    )
    if (terminalPrefixes.any { lower == it || lower.startsWith(it) }) {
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
    if (footerTokens.count { lower.contains(it) } >= 2) {
        return "footer-token-cluster"
    }

    if (blockType == ReaderBlockType.Heading) {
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
        if (terminalHeadings.any { marker -> lower == marker || lower.contains(marker) }) {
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

    val lower = normalized.lowercase(Locale.US)
    val unsafeFragments = listOf(
        "safeframe",
        "doubleclick",
        "googlesyndication",
        "cookie policy",
        "all rights reserved"
    )
    return unsafeFragments.firstOrNull { lower.contains(it) }?.let { "unsafe-$it" }
}

private fun looksLikeSubstackProfileOrRecommendationChromeShared(text: String): Boolean {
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
                lower.contains("avatar") ||
                lower.contains("p(a|b)")
            )
}
