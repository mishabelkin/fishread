package org.read.mobile

import org.jsoup.nodes.Document

private val widgetId = Regex(
    """(?:quick[-_]?summary|(?:newsletter|email)[-_]?(?:signup|subscription)[-_]?(?:form|box|card)?|""" +
        """(?:social[-_]?)?share[-_]?(?:bar|toolbar|buttons)|(?:photo|image|figure)[-_]?caption|figcaption)(?:[-_]\d+)?""",
    RegexOption.IGNORE_CASE
)

internal fun marksArticleWidget(value: String): Boolean = value.isNotEmpty() && widgetId.matches(value)

internal fun removeMarkedArticleWidgets(document: Document) {
    // Match component containers, never a link or an inline label inside prose.
    document.select("section, div, aside, form, footer, figure, nav").forEach { el ->
        if ((marksArticleWidget(el.id()) || marksArticleWidget(el.attr("data-testid")) ||
                el.classNames().any(::marksArticleWidget)) &&
            el.selectFirst("article, main, [itemprop=articleBody]") == null
        ) el.remove()
    }
}

// A heading by itself is not evidence that the following paragraphs are a
// widget. Require the matching disclosure nearby and leave open ranges alone.
private val summaryStart = Regex("""^Quick Summary(?:\s+View more)?(?:\s|$)""", RegexOption.IGNORE_CASE)
private val summaryEnd = Regex(
    """\bThis summary was generated with AI and reviewed by an editor\.?(?=\s|$)""",
    RegexOption.IGNORE_CASE
)
private const val MAX_SUMMARY_BLOCKS = 8
private const val MAX_SUMMARY_CHARS = 1800

internal fun isSummaryWidgetLabel(text: String): Boolean =
    text.equals("Quick Summary", true) || text.equals("Quick Summary View more", true)

internal fun <T> removeArticleWidgets(
    blocks: List<T>,
    textOf: (T) -> String,
    withText: (T, String) -> T
): List<T> {
    val kept = ArrayList<T>(blocks.size)
    var i = 0
    while (i < blocks.size) {
        val block = blocks[i]
        val text = textOf(block).trim()
        if (summaryStart.containsMatchIn(text)) {
            var size = 0
            var closed = false
            for (j in i until minOf(blocks.size, i + MAX_SUMMARY_BLOCKS)) {
                val candidate = textOf(blocks[j])
                if (j > i && summaryStart.containsMatchIn(candidate)) break
                size += candidate.length
                if (size > MAX_SUMMARY_CHARS) break
                val end = summaryEnd.find(candidate) ?: continue
                val rest = candidate.substring(end.range.last + 1).trimStart()
                if (rest.isNotEmpty()) kept += withText(blocks[j], rest)
                i = j + 1
                closed = true
                break
            }
            if (closed) continue
        }
        if (signupGreeting.matches(text) && i + 1 < blocks.size && signupAction.matches(textOf(blocks[i + 1]))) {
            i += 2
            continue
        }
        kept += block
        i++
    }
    return kept
}

private const val GREETING = """Thanks for reading [^!\n]{1,100}!"""
private const val SIGNUP = """Subscribe for free to receive new posts and support (?:my|our) work[.!]?"""
private val signupGreeting = Regex(GREETING, RegexOption.IGNORE_CASE)
private val signupAction = Regex(SIGNUP, RegexOption.IGNORE_CASE)
private val signupPrompt = Regex("""(?:^|(?<=[.!?])\s+)(?:$GREETING\s+)?$SIGNUP(?=\s|$)""", RegexOption.IGNORE_CASE)

internal fun stripInlineSignup(text: String): String =
    if (text.contains("subscribe for free", ignoreCase = true)) signupPrompt.replace(text, " ").trim() else text

// Only remove an edge that another snapshot independently separates from the
// same paragraph. Prefix heuristics like "continue reading" are not proof.
internal fun preferBrowserBlock(current: String, incoming: String): Boolean {
    val longerIncoming = incoming.length > current.length
    val longer = if (longerIncoming) incoming else current
    val shorter = if (longerIncoming) current else incoming
    val extra = when {
        longer.startsWith("$shorter ") -> longer.substring(shorter.length + 1)
        longer.endsWith(" $shorter") -> longer.dropLast(shorter.length + 1)
        else -> return longerIncoming
    }
    if (extra.length > 220) return longerIncoming
    val decision = classifyArticleChromeBlock(extra, source = ArticleChromeSource.ACCESSIBILITY)
    return when (decision.reason) {
        "short-action-label", "reaction-label", "utility-action-cluster", "social-link-cluster",
        "summary-widget-label", "site-utility-cluster", "listen-duration" -> !longerIncoming
        else -> longerIncoming
    }
}
